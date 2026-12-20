package com.nuvio.app.features.mdblist

import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingHistoryItem
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.watched.watchedProviderRefreshOrNull
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O3a-mdb-min F1 (BUG-282, spec revision 3, section 4): MDBList's watched pull fails instead of
 * returning an empty or self-written list when the published projection is not an initialised
 * snapshot's for the pull's own, current scope. The cases are the spec's table in section 2:
 * (a) case 2, (b) case 1, (c) case 3, (d) case 4 at `projectionFor` level, (e) case 5. The two
 * consumer tests that run without the watched owner are here; the owned and base-mode pulls are
 * in jvmTest `MdbListPullFailConsumersTest`.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MdbListWatchedPullFailTest {
    private fun adapter(h: MdbListSyncTestHarness) = MdbListWatchedSyncAdapter(
        h.repository, MdbListHistoryService(h.http.api, h.repository), mdbListTestEpisodeMappings(), h.http.store, h.activeProfile,
    )

    private suspend fun expectUnavailable(block: suspend () -> Unit) {
        val error = expectMdbListFailure<MdbListApiException>(block)
        assertEquals("sync_unavailable", error.code)
    }

    /** (a), case 2: an uninitialised snapshot whose refresh failed throws, as it did before the wave. */
    @Test
    fun anUninitialisedSnapshotWithAFailedRefreshThrows() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.repository.ensureLoaded()
        h.remote.error = IOException("test: MDBList is down")
        expectUnavailable { adapter(h).pull(1, 100) }
        assertEquals(listOf("activities"), h.remote.calls, "the refresh ran and failed")
        assertNotNull(h.repository.state.value.error)
    }

    /** (b), case 1: an initialised snapshot whose refresh failed serves its cached rows, as it did before the wave. */
    @Test
    fun anInitialisedSnapshotWithAFailedRefreshServesItsCachedRows() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed(h.snapshot().copy(checkedAtEpochMs = h.http.now - MdbListSyncRepository.AUTOMATIC_INTERVAL_MS))
        h.repository.ensureLoaded()
        h.remote.error = IOException("test: MDBList is down")
        val rows = adapter(h).pull(1, 100)
        assertEquals(listOf("tt1"), rows.map { it.id }, "the cached rows")
        assertEquals(listOf("activities"), h.remote.calls, "the refresh ran and failed")
        assertNotNull(h.repository.state.value.error)
    }

    /**
     * (c), case 3, on the spec's stated fixture seam: a persisted uninitialised snapshot checked a
     * minute ago, so the automatic refresh does not run and the pull reads with no error set. Before
     * the wave this was an empty success.
     */
    @Test
    fun anUninitialisedSnapshotWhoseRefreshDidNotRunThrows() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed(h.snapshot().copy(watched = emptyList(), isInitialized = false, checkedAtEpochMs = h.http.now - 60_000L))
        h.repository.ensureLoaded()
        expectUnavailable { adapter(h).pull(1, 100) }
        assertTrue(h.remote.calls.isEmpty(), "the refresh ran: ${h.remote.calls}")
        assertNull(h.repository.state.value.error, "the pull read with an error set")
    }

    /**
     * (d), case 4, asserted at `projectionFor` (the pull's own scope check can cancel first): the
     * projection was published for an older generation of the same profile and the argument scope is
     * the current one. Only the published scope's own check rejects it.
     */
    @Test
    fun aProjectionPublishedForAnOlderGenerationIsNotServed() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed()
        h.repository.ensureLoaded()
        val older = h.repository.currentScope()
        assertNotNull(h.repository.projectionFor(older), "the loaded projection is served for its own scope")
        h.http.connected()
        h.http.store.saveUser(MdbListUser(42, "viewer"), h.http.store.scope())
        val current = h.repository.currentScope()
        assertTrue(current != older && current.profileId == older.profileId)
        assertEquals(older, h.repository.progressState.value.scope, "the collector already republished (the test must read before it runs)")
        assertNull(h.repository.projectionFor(current), "a projection published for an older generation was served")
    }

    /**
     * (e), case 5 (design round 2): an uninitialised snapshot whose refresh failed; a history write
     * commits a confirmed row and its commit clears the error; then the pull reads, with no refresh of
     * its own. Before the wave it served the row the app wrote itself. It now throws and merges
     * nothing; the row stays in the snapshot and comes back with the next successful pull.
     *
     * Build note (2026-12-20): the spec's schedule coalesces the pull behind the failing refresh. Codex
     * (code round 1) reads that schedule as reachable in production: the failed refresh releases the
     * mutex and the waiting history write commits before the coalesced pull resumes. This test does not
     * drive it: on the test dispatcher the coalesced pull resumed first (traced: the pull ended, then
     * the write saved) and read the error-only state, case 2. It drives the same read state instead:
     * the snapshot was checked a minute ago, so the failing refresh is a manual one and the pull's
     * automatic refresh is skipped as fresh once the error is cleared.
     */
    @Test
    fun aRowWrittenIntoAnUninitialisedSnapshotIsNotServedUntilASyncCompletes() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed(h.snapshot().copy(watched = emptyList(), isInitialized = false, checkedAtEpochMs = h.http.now - 60_000L))
        h.repository.ensureLoaded()
        val watched = adapter(h)
        h.remote.error = IOException("test: MDBList is down")
        h.repository.refresh(TrackingRefreshIntent.USER_INITIATED)
        assertNotNull(h.repository.state.value.error, "the refresh did not fail")
        h.http.reply(body = """{"updated":{"movies":1},"plays":[{"type":"movie","ids":{"imdb":"tt1","tmdb":1},"watched_at":"$MDBLIST_TEST_TIME","added":true}]}""")
        assertTrue(MdbListHistoryService(h.http.api, h.repository).add(h.repository.currentScope(), listOf(historyItem(1))).isComplete)
        val state = h.repository.state.value
        assertTrue(state.error == null && !state.hasLoaded && state.snapshot?.watched?.size == 1, "the fixture is not case 5: $state")

        val outcome = runCatching { watched.pull(1, 100) }
        assertEquals(1, h.remote.calls.count { it == "activities" }, "the pull ran a refresh of its own: ${h.remote.calls}")
        val error = outcome.exceptionOrNull()
        assertTrue(error is MdbListApiException && error.code == "sync_unavailable", "the pull served ${outcome.getOrNull()?.map { it.id }}")
        assertEquals(listOf("tt1"), h.repository.currentSnapshot()?.watched?.map { it.media.ids.imdb }, "the written row is kept")

        h.remote.error = null
        h.remote.watched = listOf(mdbListTestMovie())
        h.repository.refresh(TrackingRefreshIntent.USER_INITIATED)
        assertEquals(listOf("tt1"), watched.pull(1, 100).map { it.id }, "the next successful pull returns the row")
    }

    /** C-4, the observer's route: a failed pull is a null refresh, and the failure is the MDBList one. */
    @Test
    fun theObserversRefreshOfAFailedPullIsNull() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed(h.snapshot().copy(isInitialized = false, checkedAtEpochMs = h.http.now - 60_000L))
        h.repository.ensureLoaded()
        val failures = mutableListOf<Throwable>()
        val fresh = watchedProviderRefreshOrNull(refresh = { adapter(h).pull(1, 100) }, onFailure = { failures += it })
        assertNull(fresh, "the observer got rows: ${fresh?.map { it.id }}")
        assertEquals("sync_unavailable", (failures.single() as MdbListApiException).code)
    }

    private fun historyItem(id: Long) = TrackingHistoryItem(
        TrackingMediaReference(TrackingMediaKind.MOVIE, "Movie $id", ids = TrackingExternalIds(imdb = "tt$id")),
        mdbListTimestamp(MDBLIST_TEST_TIME),
    )
}
