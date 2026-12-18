package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * O1a round 7 (decision BK): a completion cascade that arrives during an account wipe must not
 * reload the outgoing account's watched file. The wipe clears memory first
 * (`WatchedRepository.clearLocalState()`, hasLoaded = false, slot 1) and erases the files later
 * (`WatchedStorage.savePayload(slot, "")`). Before the fix `markWatchedFromPlaybackCompletion`
 * called `ensureLoaded()` ahead of `IdentityGate.commitBound`, so a completion between the two
 * steps reloaded the outgoing slot-1 file and set hasLoaded; the owner check then dropped the
 * write but the reload stayed. The next account on the same slot hit the early return in
 * `onProfileChanged(1)` (`profileId == currentProfileId && hasLoaded`), kept the old account's
 * items and persisted them with its first write.
 *
 * Production lines covered: the `if (!hasLoaded) CredentialLoadGate.timed("watched",
 * "completionLoad") { loadFromDisk(...) ... }` inside the `commitBound` block of
 * `markWatchedFromPlaybackCompletion` (WatchedRepository.kt). During the wipe the phase is Closed,
 * so `commitBound` refuses and nothing loads.
 *
 * Tests 1 and 2 drive the production wrapper `IdentityImmediate.accountWipe` (the lambda is the one
 * in `AuthRepository.wipeAccountData`) with an `AccountDataCleaner` installed through
 * `AccountDataCleanerProvider`. The cleaner runs the installer's step order for the watched store
 * (step 1 memory clear, step 2 file erase); the installer object itself is appleMain-only and not
 * reachable from the JVM. The phase transitions are the real ones: the window opens under the
 * commit lock (`WindowOpened`), the body runs under the apply lock and `inWindowBody`, then
 * `WipeSucceeded` leaves the window open. The tests show the gate is closed for the whole body
 * (`IdentityGate.stamp()` is null and the published phase is not Open before step 1, at the pause
 * and after step 2). The late completion runs on another thread, started and joined inside the
 * body, so a deadlock fails the test instead of hanging. The next account opens through the real
 * `publishAuth` and `chainEnded` path, with the serial bump a sign-in makes.
 */
class CompletionCascadeWipeWindowTest {
    private class RecordingAdapter : WatchedSyncAdapter {
        val pushed = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
            pushed += profileId to items.map { it.id }
        }
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val adapter = RecordingAdapter()
    private lateinit var originalAdapter: WatchedSyncAdapter
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()

    private val other: AccountKey = AccountKey.Account("user-other")

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("CompletionCascadeWipeWindowTest")
        OwnerFixture.enter(slot = 1)
        originalAdapter = WatchedRepository.syncAdapter
        originalCleaner = AccountDataCleanerProvider.cleaner
        WatchedRepository.syncAdapter = adapter
        WatchedRepository.clearLocalState()
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        WatchedRepository.onProfileChanged(1)
        WatchedRepository.ensureLoaded()
        savedWriters = Logger.config.logWriterList
        lines.clear()
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if ("completion cascade dropped" in message) lines += message
            }
        })
        assertEquals(1, WatchedRepository.loadedProfileId)
    }

    @AfterTest
    fun leave() {
        // Review r7 (P3): every restore runs even when enter() failed part-way, so barrier mode,
        // strict lock order and the log writers never leak into later tests in this JVM.
        try {
            if (savedWriters.isNotEmpty()) Logger.setLogWriters(savedWriters)
            if (::originalAdapter.isInitialized) WatchedRepository.syncAdapter = originalAdapter
            if (::originalCleaner.isInitialized) AccountDataCleanerProvider.cleaner = originalCleaner
            WatchedRepository.clearLocalState()
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        } finally {
            try {
                OwnerFixture.exit(slot = 1)
            } finally {
                PersistedSignInKeys.blank("CompletionCascadeWipeWindowTest")
            }
        }
    }

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = "Movie $id",
        lastPositionMs = 100L, durationMs = 100L, lastUpdatedEpochMs = 1_700_000_000_000L, isCompleted = true,
    )

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun heldInMemory(id: String): Boolean = WatchedRepository.uiState.value.items.any { it.id == id }
    private fun persisted(slot: Int, id: String): Boolean = WatchedStorage.loadPayload(slot).orEmpty().contains(id)
    private fun isLoaded(): Boolean = WatchedRepository.uiState.value.isLoaded

    /** Account A's data on slot 1 (memory and file), written while the phase is Open. */
    private fun seedOutgoingAccount(): com.nuvio.app.core.identity.WorkStamp {
        val ownerA = checkNotNull(IdentityGate.stamp())
        assertNotNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-old"), syncRemote = false, owner = ownerA))
        assertTrue(persisted(1, "tt-old"), "seed: the outgoing account's item was not persisted")
        assertTrue(heldInMemory("tt-old"), "seed: the outgoing account's item was not in memory")
        return ownerA
    }

    private class Late {
        @Volatile var ran = false
        @Volatile var direct: Any? = "unset"
        @Volatile var error: Throwable? = null
    }

    private val late = Late()
    private val phases = CopyOnWriteArrayList<Pair<String, IdentityPhase>>()
    private lateinit var originalCleaner: AccountDataCleaner

    private fun recordPhase(label: String) {
        phases += label to IdentityGate.state.value.phase
        assertNull(IdentityGate.stamp(), "the gate handed out a stamp during the wipe body ($label)")
    }

    private fun assertPhaseClosedThroughout() {
        assertTrue(phases.isNotEmpty(), "no phase was recorded")
        phases.forEach { (label, phase) ->
            assertFalse(phase is IdentityPhase.Open, "phase was Open at $label: $phase")
        }
        assertFalse(IdentityGate.state.value.phase is IdentityPhase.Open, "the window did not stay open after the wipe")
    }

    /** The late completion, stamped by the outgoing account before the wipe, on another thread; joined here. */
    private fun lateCompletionOnAnotherThread(ownerA: com.nuvio.app.core.identity.WorkStamp) {
        val worker = thread(name = "late-completion") {
            try {
                runBlocking {
                    WatchingActions.onProgressEntryUpdated(movie("tt-late"), syncRemote = true, bound = true, owner = ownerA)
                }
                late.direct = WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-late-direct"), syncRemote = false, owner = ownerA)
                late.ran = true
            } catch (t: Throwable) {
                late.error = t
            }
        }
        worker.join(10_000)
        assertFalse(worker.isAlive, "the late completion did not finish inside the wipe body (deadlock?)")
    }

    private fun assertLateCompletionDropped() {
        late.error?.let { throw it }
        assertTrue(late.ran, "the late completion did not run to the end")
        assertNull(late.direct, "a completion stamped by the outgoing account committed during the wipe")
    }

    private fun eraseFiles() {
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
    }

    /** The production wrapper with a cleaner that mirrors the installer's order for this store. */
    private fun wipe(body: () -> Unit) {
        AccountDataCleanerProvider.cleaner = AccountDataCleaner { body() }
        IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }
    }

    private fun wipeStep1MemoryClear() {
        recordPhase("before step 1")
        WatchedRepository.clearLocalState()
        assertTrue(persisted(1, "tt-old"), "wipe step 1 must not have erased the file yet")
        assertFalse(heldInMemory("tt-old"), "memory still held the outgoing item after the wipe's clear")
        assertFalse(isLoaded(), "store still loaded after the wipe's clear")
    }

    private fun openNextAccount() {
        IdentityRuntime.authSerial = { 2 }
        IdentityImmediate.publishAuth(AuthState.Authenticated("user-other", null, isAnonymous = false)) { }
        IdentityImmediate.chainEnded()
        val published = IdentityGate.state.value
        assertTrue(published.phase is IdentityPhase.Open, "the gate did not open for the next account: ${published.phase}")
        assertEquals(other, published.scope.account, "the gate opened on the wrong account")
        legacyFanOutLoad(1)
    }

    private fun assertStoreUntouchedByLateCompletion() {
        assertFalse(isLoaded(), "a completion during the wipe loaded the store")
        assertFalse(heldInMemory("tt-old"), "outgoing account's watched item reloaded into memory during the wipe")
        assertFalse(heldInMemory("tt-late"), "a dropped completion landed in memory")
        assertFalse(heldInMemory("tt-late-direct"), "a dropped direct completion landed in memory")
        assertTrue(WatchedRepository.uiState.value.items.isEmpty(), "memory not empty after the wipe's clear: ${WatchedRepository.uiState.value.items.map { it.id }}")
        assertTrue(adapter.pushed.isEmpty(), "a push was recorded for a dropped completion: ${adapter.pushed.toList()}")
        assertEquals(2, lines.size, lines.toString())
    }

    private fun assertNextAccountWritesOnlyItsOwnItem() {
        assertFalse(heldInMemory("tt-old"), "outgoing account's watched item visible to the next account")
        assertTrue(isLoaded(), "the next account's load did not run")
        assertEquals(1, WatchedRepository.loadedProfileId)

        val ownerB = checkNotNull(IdentityGate.stamp())
        assertNotNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-new"), syncRemote = false, owner = ownerB))
        assertTrue(persisted(1, "tt-new"), "the next account's write was not persisted")
        assertFalse(persisted(1, "tt-old"), "outgoing account's item persisted by the next account's write")
        assertFalse(persisted(1, "tt-late"), "a dropped completion persisted with the next account's write")
        assertEquals(listOf("tt-new"), WatchedRepository.uiState.value.items.map { it.id })
    }

    @Test
    fun aCompletionBetweenTheWipesMemoryClearAndFileEraseDoesNotReloadTheOutgoingAccount() {
        val ownerA = seedOutgoingAccount()

        wipe {
            wipeStep1MemoryClear()
            recordPhase("pause (after step 1)")
            lateCompletionOnAnotherThread(ownerA)
            assertTrue(persisted(1, "tt-old"), "the file lost the outgoing item before step 2")
            eraseFiles()
            recordPhase("after step 2")
        }

        assertPhaseClosedThroughout()
        assertLateCompletionDropped()
        assertStoreUntouchedByLateCompletion()

        openNextAccount()
        assertNextAccountWritesOnlyItsOwnItem()
    }

    @Test
    fun aCompletionAfterTheFilesAreErasedButBeforeTheNextAccountOpensAlsoLeavesTheStoreUnloaded() {
        val ownerA = seedOutgoingAccount()

        wipe {
            wipeStep1MemoryClear()
            eraseFiles()
            recordPhase("pause (after step 2)")
            lateCompletionOnAnotherThread(ownerA)
        }

        assertPhaseClosedThroughout()
        assertLateCompletionDropped()
        assertStoreUntouchedByLateCompletion()

        openNextAccount()
        assertNextAccountWritesOnlyItsOwnItem()
    }

    @Test
    fun aCompletionStampedByTheOutgoingAccountAfterTheNextAccountOpensDropsAndLeavesTheNewAccountsStore() {
        val ownerA = seedOutgoingAccount()
        wipe {
            wipeStep1MemoryClear()
            eraseFiles()
            recordPhase("after step 2")
        }
        assertPhaseClosedThroughout()
        openNextAccount()
        assertTrue(isLoaded(), "the next account's load did not run")
        val ownerB = checkNotNull(IdentityGate.stamp())
        assertNotNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-new"), syncRemote = false, owner = ownerB))
        lines.clear()

        assertNull(
            WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-late"), syncRemote = false, owner = ownerA),
            "a completion stamped by the outgoing account committed in the next account's store",
        )

        assertEquals(1, lines.size, lines.toString())
        assertEquals(listOf("tt-new"), WatchedRepository.uiState.value.items.map { it.id })
        assertFalse(heldInMemory("tt-late"), "outgoing account's late completion landed in memory")
        assertFalse(persisted(1, "tt-late"), "outgoing account's late completion persisted into the next account's file")
        assertFalse(persisted(1, "tt-old"), "outgoing account's item persisted into the next account's file")
    }

    /**
     * Review r7 F5: the section loads only the owner's slot when it is still the active slot. R6 keeps
     * them equal while Open, so the mismatch is set by hand here: the cascade drops and loads nothing.
     */
    @Test
    fun anUnloadedStoreIsNotLoadedForAnOwnerSlotThatIsNotTheActiveSlot() {
        seedOutgoingAccount()
        WatchedRepository.clearLocalState()
        val owner = checkNotNull(IdentityGate.stamp())
        IdentityRuntime.activeSlot = { 2 }

        assertNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-mismatch"), syncRemote = false, owner = owner))

        assertFalse(isLoaded(), "the section loaded a slot that is not the active one")
        assertTrue(WatchedRepository.uiState.value.items.isEmpty())
        assertFalse(persisted(1, "tt-mismatch"), "the mark persisted for a non-active slot")
        assertTrue(persisted(1, "tt-old"), "the slot's file was rewritten")
        assertEquals(1, lines.size, lines.toString())
    }

    @Test
    fun controlAnUnloadedStoreLoadsInsideTheSectionWhenTheOwnerHolds() {
        seedOutgoingAccount()
        WatchedRepository.clearLocalState()
        assertFalse(isLoaded(), "control: store still loaded after the memory clear")
        assertTrue(persisted(1, "tt-old"), "control: the file lost the seeded item")

        val owner = checkNotNull(IdentityGate.stamp())
        assertNotNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-after"), syncRemote = false, owner = owner))

        assertTrue(isLoaded(), "the load inside the section did not run while the owner holds")
        assertTrue(heldInMemory("tt-old"), "the earlier item was not loaded before the write")
        assertTrue(heldInMemory("tt-after"))
        assertTrue(persisted(1, "tt-old"), "the write overwrote the file without the earlier item")
        assertTrue(persisted(1, "tt-after"))
        assertEquals(0, lines.size, lines.toString())
    }

    @Test
    fun anUnloadedStoreWithTheItemAlreadyWatchedPublishesWhatIsOnDisk() {
        seedOutgoingAccount()
        WatchedRepository.clearLocalState()
        assertFalse(isLoaded(), "unloaded store: still loaded after the memory clear")
        assertTrue(persisted(1, "tt-old"), "unloaded store: the file lost the seeded item")

        val owner = checkNotNull(IdentityGate.stamp())
        assertNotNull(
            WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-old"), syncRemote = false, owner = owner),
            "a completion for an item already watched on disk returned null",
        )

        assertTrue(isLoaded(), "the store did not load for the completion")
        assertEquals(setOf("tt-old"), WatchedRepository.uiState.value.items.map { it.id }.toSet(), "published state differs from the disk")
        assertTrue(persisted(1, "tt-old"), "the item vanished from the file")
        val payload = WatchedStorage.loadPayload(1).orEmpty()
        WatchedRepository.uiState.value.items.forEach { assertTrue(payload.contains(it.id), "published ${it.id} is not on disk") }
        assertEquals(0, lines.size, lines.toString())
    }

    /**
     * O1b W3 Stage B (D3): in barrier mode the fan-out's `watched` step no longer loads WR, so this
     * test's stand-in for the tip's fan-out load runs the legacy load with barrier mode off for the
     * call. Interim: W3's dark flows and W5's B-T7 rewrite of this class replace it.
     */
    private fun legacyFanOutLoad(slot: Int) {
        IdentityGate.barrierMode = false
        try {
            WatchedRepository.onProfileChanged(slot)
        } finally {
            IdentityGate.barrierMode = true
        }
    }
}
