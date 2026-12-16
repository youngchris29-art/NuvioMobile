package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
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
 * `markWatchedFromPlaybackCompletion` (WatchedRepository.kt). During the wipe the phase is Closed
 * (`BarrierState.window = TransitionKind.AccountWipe`), so `commitBound` refuses and nothing loads.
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
        try {
            Logger.setLogWriters(savedWriters)
            WatchedRepository.syncAdapter = originalAdapter
            WatchedRepository.clearLocalState()
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            OwnerFixture.exit(slot = 1)
        } finally {
            PersistedSignInKeys.blank("CompletionCascadeWipeWindowTest")
        }
    }

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = "Movie $id",
        lastPositionMs = 100L, durationMs = 100L, lastUpdatedEpochMs = 1_700_000_000_000L, isCompleted = true,
    )

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun open(account: AccountKey, slot: Int, epoch: Long): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(epoch),
    )

    /** The phase while an account wipe's window is open: Closed, so `commitBound` refuses. */
    private fun wipeWindow(account: AccountKey, slot: Int, epoch: Long): BarrierState =
        open(account, slot, epoch).copy(window = TransitionKind.AccountWipe, windowsOpened = 1)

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

    /** Wipe step 1: the window opens and memory is cleared; the files are still there. */
    private fun beginWipeMemoryClearedFilesIntact() {
        IdentityRuntime.setForTest(wipeWindow(OwnerFixture.account, slot = 1, epoch = 1))
        WatchedRepository.clearLocalState()
        assertTrue(persisted(1, "tt-old"), "wipe step 1 must not have erased the file yet")
        assertFalse(heldInMemory("tt-old"), "memory still held the outgoing item after the wipe's clear")
        assertFalse(isLoaded(), "store still loaded after the wipe's clear")
    }

    private fun eraseFiles() {
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
    }

    private fun openNextAccount() {
        IdentityRuntime.setForTest(open(other, slot = 1, epoch = 2))
        IdentityRuntime.authSerial = { 2 }
        WatchedRepository.onProfileChanged(1)
    }

    private fun lateCompletionFromOutgoing(ownerA: com.nuvio.app.core.identity.WorkStamp) = runBlocking {
        WatchingActions.onProgressEntryUpdated(movie("tt-late"), syncRemote = true, bound = true, owner = ownerA)
        assertNull(
            WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-late-direct"), syncRemote = false, owner = ownerA),
            "a completion stamped by the outgoing account committed during the wipe",
        )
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
        beginWipeMemoryClearedFilesIntact()

        lateCompletionFromOutgoing(ownerA)
        assertStoreUntouchedByLateCompletion()

        eraseFiles()
        openNextAccount()
        assertNextAccountWritesOnlyItsOwnItem()
    }

    @Test
    fun aCompletionAfterTheFilesAreErasedButBeforeTheNextAccountOpensAlsoLeavesTheStoreUnloaded() {
        val ownerA = seedOutgoingAccount()
        beginWipeMemoryClearedFilesIntact()
        eraseFiles()

        lateCompletionFromOutgoing(ownerA)
        assertStoreUntouchedByLateCompletion()

        openNextAccount()
        assertNextAccountWritesOnlyItsOwnItem()
    }

    @Test
    fun aCompletionStampedByTheOutgoingAccountAfterTheNextAccountOpensDropsAndLeavesTheNewAccountsStore() {
        val ownerA = seedOutgoingAccount()
        beginWipeMemoryClearedFilesIntact()
        eraseFiles()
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
}
