package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.ProgressDeltaEvent
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 1, fix 3: the delta cursor is written only inside the page's
 * section. A page fetched under one load and returning after the load moved must leave the new
 * load's stored cursor alone.
 *
 * HONEST LIMIT: the two assignments that fix 3 removed ran after the page's section, with no
 * suspension point and no test seam between the unlock and the assignments, so no schedule from a
 * test can place a load move inside that window. With the assignments restored this test still
 * passes: the stale page is dropped by the section's ticket check before they are reached. It pins
 * the observable contract (stale page, same-slot reload and switch: the new load's cursor is not the
 * page's), not the removed lines.
 */
class WatchProgressDeltaCursorTest {
    private val adapter = RecordingSyncAdapter()
    private val watcher = PersistWatcher()
    private val rig = ProviderOwnerRig()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter

    @BeforeTest
    fun setUp() {
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        rig.enter(adapter)
        watcher.attach()
    }

    @AfterTest
    fun tearDown() {
        try {
            watcher.detach()
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            rig.exit()
            WatchProgressRepository.syncAdapter = originalAdapter
        }
    }

    private fun serverRecord(id: String) = ProgressSyncRecord(
        contentId = id, contentType = "movie", videoId = id, position = 50_000L, duration = 120_000L, lastWatched = 5_000L,
    )

    private fun page(vararg ids: Long) = ids.map { id ->
        ProgressDeltaEvent(
            eventId = id, operation = "upsert", progressKey = sweepEntry("tt-d$id").resolvedProgressKey(),
            contentId = "tt-d$id", contentType = "movie", videoId = "tt-d$id",
            position = 40_000L, duration = 120_000L, lastWatched = 6_000L,
        )
    }

    private suspend fun refresh(slot: Int = 1) = WatchProgressRepository.refreshForSource(
        profileId = slot, source = WatchProgressSource.NUVIO_SYNC, sourceChanged = false, force = false,
    )

    /** Signed in, delta initialised at cursor 3 (the first refresh), then a held page of events 8 and 9. */
    private suspend fun initialiseAndHoldPage(): CompletableDeferred<Unit> {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        WatchProgressRepository.metaFetcher = { _, id -> MetaDetails(id = id, type = "movie", name = "Fetched $id", poster = "https://example.com/$id/p.jpg", background = "https://example.com/$id/b.jpg") }
        adapter.cursor = 3L
        adapter.records = listOf(serverRecord("tt-srv"))
        assertTrue(refresh())
        watcher.awaitFile { it.deltaInitialized && it.deltaCursorEventId == 3L }
        adapter.deltaPages.trySend(page(8L, 9L))
        val gate = CompletableDeferred<Unit>()
        adapter.deltaGate = gate
        return gate
    }

    @Test
    fun aDeltaPageReturningAfterASameSlotReloadLeavesTheNewLoadsCursorAlone() = runTest {
        val gate = initialiseAndHoldPage()
        val held = async(Dispatchers.Default) { refresh() }
        awaitReceive(adapter.deltaStarted)
        val seqBefore = WatchStateOwner.loadStateForTest().seq

        OwnerFixture.loadInApply(1) // the same slot loads again: a new load, the stored cursor is read back as 3
        assertTrue(WatchStateOwner.loadStateForTest().seq > seqBefore, "the load moved")
        val fileBefore = readStoredFile()
        assertEquals(3L, fileBefore?.deltaCursorEventId)
        val viewBefore = WatchStateOwner.view.value

        gate.complete(Unit)
        held.await()

        assertEquals(viewBefore, WatchStateOwner.view.value, "the stale page changed the new load's view")
        assertNull(WatchStateOwner.view.value.progress.entries.firstOrNull { it.videoId == "tt-d9" })
        // A persist of the new load (a save) carries the in-memory cursor; the stale page did not move it.
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-save"), sweepSnapshot(60_000L), syncRemote = false)
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-save" } }
        assertEquals(3L, file.deltaCursorEventId, "the new load's cursor is not the stale page's 9")
        assertTrue(file.deltaInitialized)
    }

    @Test
    fun aDeltaPageReturningAfterASwitchLeavesTheNewProfilesCursorAlone() = runTest {
        val gate = initialiseAndHoldPage()
        val held = async(Dispatchers.Default) { refresh() }
        awaitReceive(adapter.deltaStarted)

        // Switch the owner to slot 2 (a stamped, empty file with no cursor).
        rig.loadOwner(2)
        assertEquals(2, WatchStateOwner.view.value.ref?.slot, "slot 2 is loaded")

        gate.complete(Unit)
        held.await()

        // Slot 2's file is the one the load stamped: no cursor, not initialised, nothing from slot 1's page.
        val slot2 = readStoredFile(2)
        assertEquals(0L, slot2?.deltaCursorEventId, "slot 2's cursor is untouched by slot 1's page")
        assertEquals(false, slot2?.deltaInitialized)
        assertTrue(slot2?.entries.orEmpty().none { it.videoId.startsWith("tt-d") })
        assertTrue(WatchStateOwner.view.value.progress.entries.none { it.videoId.startsWith("tt-d") })
        assertEquals(3L, readStoredFile(1)?.deltaCursorEventId, "slot 1's file keeps its own cursor")
    }

    // O1b 4.24 P18 (3a3-1): the snapshot's cursor moves in the snapshot's own section, before its persist;
    // each case reads the stored state back from disk.

    private fun signIn() {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        // 4c-2: no metadata, so no metadata job persists memory again after the snapshot's write and the file read
        // back is that write's (as in WatchProgressPullExitTest).
        WatchProgressRepository.metaFetcher = { _, _ -> null }
        adapter.records = listOf(serverRecord("tt-srv"))
    }

    private suspend fun forcedRefresh() = WatchProgressRepository.refreshForSource(
        profileId = 1, source = WatchProgressSource.NUVIO_SYNC, sourceChanged = false, force = true,
    )

    /** M41: a forced snapshot with a cursor stores the cursor with the snapshot's own write. */
    @Test
    fun aForcedSnapshotPersistsItsCursor() = runTest {
        signIn()
        adapter.cursor = 7L
        assertTrue(forcedRefresh())
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-srv" } }
        assertEquals(7L, file.deltaCursorEventId, "the forced snapshot's write did not carry its cursor")
        assertTrue(file.deltaInitialized, "the forced snapshot's write did not initialise the delta")
    }

    /** M41: a delta initialisation snapshot stores its cursor with the snapshot's own write. */
    @Test
    fun anInitialisationSnapshotPersistsItsCursor() = runTest {
        signIn()
        adapter.cursor = 3L
        assertTrue(refresh())
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-srv" } }
        assertEquals(3L, file.deltaCursorEventId, "the initialisation snapshot's write did not carry its cursor")
        assertTrue(file.deltaInitialized, "the initialisation snapshot's write did not initialise the delta")
    }

    /** M42: a snapshot with no cursor keeps the reset to cursor 0, not initialised. */
    @Test
    fun aSnapshotWithNoCursorResetsTheCursor() = runTest {
        signIn()
        adapter.cursor = 3L
        assertTrue(refresh())
        watcher.awaitFile { it.deltaInitialized && it.deltaCursorEventId == 3L }

        adapter.cursor = null
        adapter.records = listOf(serverRecord("tt-srv2"))
        assertTrue(forcedRefresh())
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-srv2" } }
        assertEquals(0L, file.deltaCursorEventId, "a snapshot with no cursor kept the old cursor")
        assertFalse(file.deltaInitialized, "a snapshot with no cursor left the delta initialised")
    }

    /** Delete events for keys nobody holds: they change no entry and move the cursor. */
    private fun deletes(ids: LongRange) = ids.map { id ->
        ProgressDeltaEvent(
            eventId = id, operation = "delete", progressKey = "absent-$id", contentId = "absent-$id", contentType = "movie",
            videoId = "absent-$id", position = 0L, duration = 0L, lastWatched = 0L,
        )
    }

    /** A delta pull of [first] (a full page) and [second], held at the second page's fetch; returns its gate and the pull. */
    private suspend fun kotlinx.coroutines.CoroutineScope.pullHeldAtSecondPage(first: LongRange, second: LongRange): Pair<CompletableDeferred<Unit>, kotlinx.coroutines.Deferred<Boolean>> {
        adapter.deltaPages.trySend(deletes(first))
        adapter.deltaPages.trySend(deletes(second))
        val firstGate = CompletableDeferred<Unit>()
        adapter.deltaGate = firstGate
        val pull = async(Dispatchers.Default) { refresh() }
        awaitReceive(adapter.deltaStarted)
        val secondGate = CompletableDeferred<Unit>()
        adapter.deltaGate = secondGate
        firstGate.complete(Unit)
        awaitReceive(adapter.deltaStarted)
        return secondGate to pull
    }

    /** The in-memory cursor as a later persist of the same load carries it (a save, read back from disk). */
    private suspend fun cursorAfterASave(videoId: String): Long {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(videoId), sweepSnapshot(60_000L), syncRemote = false)
        return watcher.awaitFile { payload -> payload.entries.any { it.videoId == videoId } }.deltaCursorEventId
    }

    /** F4 beside P18: each delta page moves the cursor in its own section; a refused second page leaves the first page's. */
    @Test
    fun twoDeltaPagesEachMoveTheCursorInTheirOwnSection() = runTest {
        signIn()
        adapter.cursor = 3L
        assertTrue(refresh())
        watcher.awaitFile { it.deltaInitialized && it.deltaCursorEventId == 3L }

        val (gate, pull) = pullHeldAtSecondPage(4L..903L, 904L..905L)
        assertEquals(903L, cursorAfterASave("tt-save-1"), "the first page did not move the cursor in its section")
        gate.complete(Unit)
        assertTrue(pull.await())
        assertEquals(905L, watcher.awaitFile { it.deltaCursorEventId == 905L }.deltaCursorEventId)

        val (refusedGate, refusedPull) = pullHeldAtSecondPage(906L..1805L, 1806L..1806L)
        assertEquals(1805L, cursorAfterASave("tt-save-2"), "the first page did not move the cursor in its section")
        OwnerFixture.applying()
        try {
            refusedGate.complete(Unit)
            assertFalse(refusedPull.await(), "a refused second page reported applied")
        } finally {
            OwnerFixture.reopen()
        }
        assertEquals(1805L, cursorAfterASave("tt-save-3"), "a refused second page moved the cursor")
    }
}
