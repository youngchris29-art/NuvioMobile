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
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1a r6 finding 6 / R1: the completion cascade is bound to the identity the progress section ran
 * under. The cascade runs after the outermost unlock, so the identity can change before it starts;
 * the watched write then runs in its own section, checks the owner stamp and the slot, and drops.
 *
 * Production lines: WatchedRepository.kt `markWatchedFromPlaybackCompletion` (the `commitBound(owner, ...)`
 * call; the `currentProfileId != bound.stamp.token.scope.slot` check; the `log.i { "... completion
 * cascade dropped ..." }` line; the `scopeToken()` return; `push?.invoke()` after the section);
 * WatchingActions.kt `onProgressEntryUpdated` (`?: return` on a null result, the `markedFor` token
 * handed to `reconcileSeriesAfterMetaFetch`); WatchProgressRepository.kt:2044-2048 (the stamp taken
 * in the section, `bound = true`). The test drives `onProgressEntryUpdated(bound = true, owner)`
 * directly, which is what `afterOwnedUnlock` runs.
 */
class CompletionCascadeBoundTest {
    private class RecordingAdapter : WatchedSyncAdapter {
        val pushed = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        @Volatile var firstPush = CompletableDeferred<Unit>()
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
            pushed += profileId to items.map { it.id }
            firstPush.complete(Unit)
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
        PersistedSignInKeys.blank("CompletionCascadeBoundTest")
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
            PersistedSignInKeys.blank("CompletionCascadeBoundTest")
        }
    }

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = "Movie $id",
        lastPositionMs = 100L, durationMs = 100L, lastUpdatedEpochMs = 1_700_000_000_000L, isCompleted = true,
    )

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** The stamp the progress section takes while the profile is Open (WatchProgressRepository.kt:2044). */
    private fun stampWhileOpen(): WorkStamp = checkNotNull(IdentityGate.stamp())

    private fun open(account: AccountKey, slot: Int, epoch: Long): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(epoch),
    )

    private fun heldInMemory(id: String): Boolean = WatchedRepository.uiState.value.items.any { it.id == id }
    private fun persisted(slot: Int, id: String): Boolean = WatchedStorage.loadPayload(slot).orEmpty().contains(id)
    private fun dropLines(): Int = lines.size

    private fun assertDroppedWithoutAnyWrite(id: String, slotsToCheck: List<Int>) {
        assertFalse(heldInMemory(id), "mark landed in memory")
        for (slot in slotsToCheck) assertFalse(persisted(slot, id), "mark persisted for slot $slot")
        assertEquals(1, dropLines(), lines.toString())
        assertTrue(adapter.pushed.none { id in it.second }, "a push was launched for the dropped mark")
    }

    @Test
    fun controlNothingChangedTheMarkLandsIsPersistedAndPushedForSlotOne() = runBlocking {
        val owner = stampWhileOpen()

        WatchingActions.onProgressEntryUpdated(movie("tt-control"), syncRemote = true, bound = true, owner = owner)

        assertTrue(heldInMemory("tt-control"))
        assertTrue(persisted(1, "tt-control"))
        withTimeout(10_000) { adapter.firstPush.await() }
        assertEquals(listOf(1 to listOf("tt-control")), adapter.pushed.toList())
        assertEquals(0, dropLines())
    }

    @Test
    fun controlTheReturnedTokenIsTheStoresScopeTokenAtTheWrite() {
        val owner = stampWhileOpen()

        val token = WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-token"), syncRemote = false, owner = owner)

        assertNotNull(token)
        assertEquals(WatchedRepository.scopeToken(), token)
        assertEquals(1, token.profileId)
        assertTrue(persisted(1, "tt-token"))
        assertEquals(0, dropLines())
    }

    @Test
    fun aProfileSwitchBeforeTheCascadeDropsItAndTouchesNeitherSlot() {
        val owner = stampWhileOpen()
        // The fan-out moves everything to slot 2 (epoch 2) before the cascade starts.
        IdentityRuntime.setForTest(open(OwnerFixture.account, slot = 2, epoch = 2))
        IdentityRuntime.activeSlot = { 2 }
        legacyFanOutLoad(2)
        assertEquals(2, WatchedRepository.loadedProfileId)

        WatchingActions.onProgressEntryUpdated(movie("tt-switch"), syncRemote = true, bound = true, owner = owner)

        assertDroppedWithoutAnyWrite("tt-switch", listOf(1, 2))
        assertEquals(2, WatchedRepository.loadedProfileId)
    }

    @Test
    fun anAccountWipeAndAnotherAccountInTheSameSlotBeforeTheCascadeDropsIt() {
        val owner = stampWhileOpen()
        // Same slot 1: only the account (and auth serial, epoch) differ, so the slot check alone would pass.
        IdentityRuntime.setForTest(open(other, slot = 1, epoch = 2))
        IdentityRuntime.authSerial = { 2 }
        WatchedRepository.clearLocalState()
        WatchedStorage.savePayload(1, "")
        WatchedRepository.onProfileChanged(1)
        assertEquals(1, WatchedRepository.loadedProfileId)

        WatchingActions.onProgressEntryUpdated(movie("tt-wipe"), syncRemote = true, bound = true, owner = owner)

        assertDroppedWithoutAnyWrite("tt-wipe", listOf(1, 2))
        assertEquals(1, WatchedRepository.loadedProfileId)
    }

    @Test
    fun aNullOwnerDropsTheCascade() {
        WatchingActions.onProgressEntryUpdated(movie("tt-null"), syncRemote = true, bound = true, owner = null)

        assertDroppedWithoutAnyWrite("tt-null", listOf(1, 2))
        assertNull(WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-null-direct"), syncRemote = false, owner = null))
        assertFalse(persisted(1, "tt-null-direct"))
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
