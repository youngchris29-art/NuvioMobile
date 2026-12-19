package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.DrainEnd
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1b 4.24 P18 (3a3-1, BUG-291): a snapshot refused by the phase moves no delta cursor. The phase closes during
 * the snapshot's fetch (a real Begin and a settled drain, whose departure owes the store) and returns to the same
 * load right after the snapshot's refusal ([WatchStateOwner.afterPhaseRefusalForTest]), so a cursor write in a
 * second section of the same pull would be admitted. Run on the forced path (`snapshotCursor`, M37b) and the
 * delta initialisation path (`deltaInit`, M37).
 */
class WatchProgressPullExitTest {
    private val adapter = RecordingSyncAdapter()
    private val watcher = PersistWatcher()
    private var originalAdapter = WatchProgressRepository.syncAdapter

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchProgressPullExitTest")
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        WatchProgressRepository.metaFetcher = { _, _ -> null }
        OwnerFixture.enter(entries = listOf(sweepEntry("tt-a")))
        WatchProgressRepository.nuvioSignedInForTest = { true }
        watcher.attach()
    }

    @AfterTest
    fun tearDown() {
        try {
            watcher.detach()
            WatchStateOwner.afterPhaseRefusalForTest = null
            adapter.onPull = {}
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            try {
                WatchProgressRepository.syncAdapter = originalAdapter
                OwnerFixture.exit()
            } finally {
                PersistedSignInKeys.blank("WatchProgressPullExitTest")
            }
        }
    }

    /** One pull whose snapshot fetch closes the phase and whose snapshot's refusal returns to the same load. */
    private suspend fun refusedSnapshot(force: Boolean): Boolean {
        adapter.onPull = {
            adapter.onPull = {}
            IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
            IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
            assertIs<IdentityPhase.Applying>(IdentityRuntime.snapshot().phase)
        }
        var refusedAt: String? = null
        WatchStateOwner.afterPhaseRefusalForTest = { site ->
            WatchStateOwner.afterPhaseRefusalForTest = null
            refusedAt = site
            IdentityRuntime.reduce(BarrierEvent.ApplyGate())
            IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1, applied = false))
        }
        val result = WatchProgressRepository.refreshForSource(1, WatchProgressSource.NUVIO_SYNC, sourceChanged = false, force = force)
        assertEquals("snapshot", refusedAt, "the snapshot's own section was not the one refused")
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase, "the pull did not continue after a return to Open")
        return result
    }

    /** The in-memory cursor as a later persist of the same load carries it (a save, read back from disk). */
    private suspend fun storedAfterASave(videoId: String): StoredWatchProgressPayload {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(videoId), sweepSnapshot(60_000L), syncRemote = false)
        return watcher.awaitFile { payload -> payload.entries.any { it.videoId == videoId } }
    }

    @Test
    fun aRefusedSnapshotMovesNoCursor() = runTest {
        adapter.records = listOf(ProgressSyncRecord(contentId = "tt-srv", contentType = "movie", videoId = "tt-srv", position = 50_000L, duration = 120_000L, lastWatched = 5_000L))
        adapter.cursor = 7L

        // The forced path (the old `snapshotCursor` section).
        assertFalse(refusedSnapshot(force = true), "a refused forced snapshot reported applied")
        assertTrue(WatchStateOwner.isPullOwed(OwnedStoreId.Progress), "the departure no longer owes the store")
        val afterForced = storedAfterASave("tt-save-1")
        assertEquals(0L, afterForced.deltaCursorEventId, "a refused forced snapshot moved the cursor")
        assertFalse(afterForced.deltaInitialized, "a refused forced snapshot initialised the delta")
        assertTrue(afterForced.entries.none { it.videoId == "tt-srv" })

        // The delta initialisation path (the old `deltaInit` section): the delta is still not initialised.
        assertFalse(refusedSnapshot(force = false), "a refused initialisation snapshot reported applied")
        assertTrue(WatchStateOwner.isPullOwed(OwnedStoreId.Progress), "the departure no longer owes the store")
        val afterInit = storedAfterASave("tt-save-2")
        assertEquals(0L, afterInit.deltaCursorEventId, "a refused initialisation snapshot moved the cursor")
        assertFalse(afterInit.deltaInitialized, "a refused initialisation snapshot initialised the delta")
        assertTrue(afterInit.entries.none { it.videoId == "tt-srv" })
    }
}
