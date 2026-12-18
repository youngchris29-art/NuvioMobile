package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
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
import kotlin.test.assertTrue

/**
 * O1b W5 B-T7 (D5, spec 2.7): barrier mode's completion cascade is a sibling leaf in the upsert's
 * owner section, after the progress leaf returned. There is no after-unlock hop any more, so no
 * identity change can land between the progress write and the watched write; the cascade never
 * loads (no store load, no `TrackingSettingsRepository.ensureLoaded()`), and with tracking settings
 * not loaded it makes the local mark and skips the remote push, logged.
 *
 * Production lines: WatchProgressRepository.kt upsert (the `loadedTxnLocked()` call into
 * `WatchingActions.onProgressEntryCompletedLocked`); WatchedRepository.kt `markFromCompletionLocked`
 * (the `isLoaded` check and its log line, the push handed to `txn.afterUnlock`).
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
    private val progressAdapter = RecordingSyncAdapter()
    private lateinit var originalAdapter: WatchedSyncAdapter
    private lateinit var originalProgressAdapter: ProgressSyncAdapter
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("CompletionCascadeBoundTest")
        originalProgressAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = progressAdapter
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
                if ("[WatchState]" in message) lines += message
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
            WatchProgressRepository.syncAdapter = originalProgressAdapter
            PersistedSignInKeys.blank("CompletionCascadeBoundTest")
        }
    }

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = "Movie $id",
        lastPositionMs = 100L, durationMs = 100L, lastUpdatedEpochMs = 1_700_000_000_000L, isCompleted = true,
    )

    /** The player's completed save for [id] (position at the end): the upsert that runs the cascade. */
    private fun completeThroughTheUpsert(id: String, profileId: Int = 1, syncRemote: Boolean = true) =
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(id, profileId), sweepSnapshot(1_200_000L), syncRemote = syncRemote)

    private fun watchedInView(id: String): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == id }
    private fun progressInView(id: String): Boolean = WatchStateOwner.view.value.progress.entries.any { it.videoId == id }
    private fun persisted(slot: Int, id: String): Boolean = WatchedStorage.loadPayload(slot).orEmpty().contains(id)
    private fun persistedSoon(slot: Int, id: String): Boolean {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            if (persisted(slot, id)) return true
            Thread.sleep(10)
        }
        return false
    }
    private fun skipLines(): List<String> = lines.filter { "completion cascade push skipped" in it }

    @Test
    fun theCompletedUpsertWritesBothStoresAndPushesTheMarkForSlotOne() = runBlocking {
        completeThroughTheUpsert("tt-control")

        assertTrue(progressInView("tt-control"), "progress row")
        assertTrue(watchedInView("tt-control"), "watched mark")
        assertTrue(persistedSoon(1, "tt-control"))
        withTimeout(10_000) { adapter.firstPush.await() }
        assertEquals(listOf(1 to listOf("tt-control")), adapter.pushed.toList())
        assertEquals(emptyList(), skipLines())
    }

    @Test
    fun withoutSyncRemoteTheMarkLandsAndNothingIsPushed() {
        completeThroughTheUpsert("tt-local", syncRemote = false)

        assertTrue(watchedInView("tt-local"))
        assertTrue(persistedSoon(1, "tt-local"))
        Thread.sleep(200)
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    @Test
    fun trackingSettingsNotLoadedMakesTheLocalMarkSkipsThePushAndNeverLoadsThem() {
        TrackingSettingsRepository.clearLocalState()
        assertFalse(TrackingSettingsRepository.isLoaded)

        val done = try {
            WatchStateOwner.sectionCurrent("test.cascade") { txn ->
                WatchingActions.onProgressEntryCompletedLocked(movie("tt-unloaded"), syncRemote = true, txn = txn)
            }.also { assertFalse(TrackingSettingsRepository.isLoaded, "the cascade loaded the tracking settings") }
        } finally {
            TrackingSettingsRepository.ensureLoaded() // later tests in this JVM read them
        }

        assertTrue(done is SectionResult.Done, done.toString())
        assertTrue(watchedInView("tt-unloaded"), "the local mark")
        assertTrue(persistedSoon(1, "tt-unloaded"))
        assertEquals(1, skipLines().size, lines.toString())
        Thread.sleep(200)
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    @Test
    fun aSaveForAProfileThatIsNoLongerLoadedWritesNeitherStore() {
        // The fan-out moved everything to slot 2 before the player's save for slot 1 arrived.
        IdentityRuntime.setForTest(open(slot = 2, epoch = 2))
        IdentityRuntime.activeSlot = { 2 }
        ownerLoad(2)

        completeThroughTheUpsert("tt-switch", profileId = 1)

        assertFalse(progressInView("tt-switch"), "progress row")
        assertFalse(watchedInView("tt-switch"), "watched mark")
        awaitWatchedPersisted("CompletionCascadeBoundTest.aSaveForAProfileThatIsNoLongerLoaded")
        for (slot in 1..2) assertFalse(persisted(slot, "tt-switch"), "persisted for slot $slot")
        assertTrue(lines.any { "save dropped" in it && "tt-switch" in it }, lines.toString())
        Thread.sleep(200)
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    private fun open(slot: Int, epoch: Long): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(OwnerFixture.account, slot),
        latestAccount = OwnerFixture.account,
        epoch = IdentityEpoch(epoch),
    )

    /** The owner's load of [slot] (both stores), applied from the runtime's current Open state. */
    private fun ownerLoad(slot: Int) {
        val rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows.first { it.profileIndex == slot })
        OwnerFixture.loadInApply(slot, transitionId = 2, open = IdentityRuntime.snapshot())
    }
}
