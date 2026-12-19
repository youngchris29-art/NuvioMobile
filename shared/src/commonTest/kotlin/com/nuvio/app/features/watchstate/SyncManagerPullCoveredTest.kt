package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.sync.ProfilePullFreshness
import com.nuvio.app.core.sync.ProfileSyncOperations
import com.nuvio.app.core.sync.ProfileSyncStep
import com.nuvio.app.core.sync.SyncManager
import com.nuvio.app.core.sync.runOrderedProfileSync
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressSourceTransitionResult
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * O1b G1: SyncManager's coverage check after both of its profile pulls,
 * `SyncManager.watchSourceRefreshComplete` (`refreshActiveWatchSource` and `pullWatchActivity` both
 * call it): `(progressRefreshed || pullCovered(Progress)) && (watchedRefreshed || pullCovered(Watched))`,
 * for all four flag combinations, in base mode and in each barrier-mode owner state. The function is
 * SyncManager's own, so an operand changed there fails this table (mutation `M11`).
 *
 * 4.22 (C1, finding 7): a recorded failure of the loaded seq is never covered, in any phase, until a
 * pull issued after it applies; the C1 rows run the step through `runOrderedProfileSync`, so the sync
 * fails and is not recorded fresh.
 */
class SyncManagerPullCoveredTest {
    private val h = OwnerHarness()

    @AfterTest
    fun tearDown() = h.stop()

    /** The four flag rows: (progressRefreshed, watchedRefreshed). */
    private val rows = listOf(true to true, true to false, false to true, false to false)

    private fun result(progressRefreshed: Boolean, watchedRefreshed: Boolean) =
        WatchProgressSourceTransitionResult(WatchProgressSource.NUVIO_SYNC, WatchProgressSource.NUVIO_SYNC, progressRefreshed, watchedRefreshed)

    private fun assertTable(state: String, progressCovered: Boolean, watchedCovered: Boolean, expected: List<Boolean>) {
        assertEquals(progressCovered, WatchStateOwner.pullCovered(OwnedStoreId.Progress), "[$state] pullCovered(Progress)")
        assertEquals(watchedCovered, WatchStateOwner.pullCovered(OwnedStoreId.Watched), "[$state] pullCovered(Watched)")
        rows.forEachIndexed { i, (p, w) ->
            assertEquals(expected[i], SyncManager.watchSourceRefreshComplete(result(p, w)), "[$state] progress=$p watched=$w")
        }
    }

    /** SyncManager's step as `refreshActiveWatchSource` runs it, through the ordered sync, for a refresh that missed [missed]. */
    private fun syncWithAMissedRefresh(missed: OwnedStoreId) = runBlocking {
        val refresh = result(progressRefreshed = missed != OwnedStoreId.Progress, watchedRefreshed = missed != OwnedStoreId.Watched)
        val none: suspend (Int) -> Unit = {}
        runOrderedProfileSync(
            profileId = 1,
            pluginsEnabled = false,
            operations = ProfileSyncOperations(
                pullAddons = none, pullPlugins = none, pullProfileSettings = none, syncProviderCredentials = none, pullLibrary = none,
                refreshActiveWatchSource = { check(SyncManager.watchSourceRefreshComplete(refresh)) { "Active watch source refresh was incomplete" } },
                pullCollections = none, pullHomeCatalogSettings = none,
            ),
        )
    }

    /** C1: [store]'s first pull of the load failed; its missed refresh fails SyncManager's step, and the sync is not recorded fresh. */
    private fun assertAFailedFirstPullFailsTheStep(store: OwnedStoreId) {
        val sync = syncWithAMissedRefresh(store)
        assertEquals(setOf(ProfileSyncStep.ActiveWatchSource), sync.failedSteps, "[$store failed] the watch-source step")
        assertEquals(ProfilePullFreshness(), ProfilePullFreshness().recordIfSuccessful(1, 1_000L, sync), "[$store failed] the sync was recorded fresh")
    }

    /** Both stores pulled for the load (each apply section marks its own store). */
    private fun markBothPulled(ref: ProfileRef) {
        markProgressPulled(ref)
        val ticket = ticket(ref, OwnedStoreId.Watched)
        WatchStateOwner.section(Binding.Profile(ref), "watchedPulled") { WatchStateOwner.markPulledLocked(ticket) }
    }

    /** 4.22: a store's ticket of the load, as its pull takes it (a mark needs the pull's own ticket). */
    private fun ticket(ref: ProfileRef, store: OwnedStoreId): LoadTicket = assertIs<SectionResult.Done<LoadTicket>>(
        WatchStateOwner.section(Binding.Profile(ref), "ticket", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, store) },
    ).value

    private fun markProgressPulled(ref: ProfileRef): SectionResult<Unit> {
        val ticket = ticket(ref, OwnedStoreId.Progress)
        return WatchStateOwner.section(Binding.Profile(ref), "pulled") { WatchStateOwner.markPulledLocked(ticket) }
    }

    @Test
    fun baseModeOnlyASucceededRefreshPasses() {
        h.stop()
        resetIdentityForTest()
        WatchStateOwner.resetForTest()
        IdentityGate.barrierMode = false
        assertTable("base", progressCovered = false, watchedCovered = false, expected = listOf(true, false, false, false))
    }

    @Test
    fun barrierModeWithThePullOwedAMissedProgressRefreshIsCovered() {
        h.start()
        h.load()
        assertEquals(true, WatchStateOwner.isPullOwed())
        assertTable("owed", progressCovered = true, watchedCovered = true, expected = listOf(true, true, true, true))
    }

    @Test
    fun barrierModeWithThePullDoneOnlyASucceededRefreshPasses() {
        h.start()
        val ref = h.load()
        assertIs<SectionResult.Done<Unit>>(markProgressPulled(ref))
        assertEquals(false, WatchStateOwner.isPullOwed())
        // The watched store still owes its own pull: a missed watched refresh is covered.
        assertTable("progress pulled", progressCovered = false, watchedCovered = true, expected = listOf(true, true, false, false))
        markBothPulled(ref)
        assertTable("both pulled", progressCovered = false, watchedCovered = false, expected = listOf(true, false, false, false))
    }

    @Test
    fun barrierModeOutsideOpenAMissedProgressRefreshIsCovered() {
        h.start()
        val ref = h.load()
        markBothPulled(ref)
        h.setRuntime(h.applying())
        assertTable("applying", progressCovered = true, watchedCovered = true, expected = listOf(true, true, true, true))
    }

    @Test
    fun barrierModeWithNothingLoadedAMissedProgressRefreshIsCovered() {
        h.start()
        assertTable("unloaded", progressCovered = true, watchedCovered = true, expected = listOf(true, true, true, true))
    }

    /** C1, watched: on a first load the watched pull fails with a cause that is not `Transient` (no retry). */
    @Test
    fun barrierModeAFailedFirstWatchedPullIsNotCoveredAndFailsTheStep() {
        h.start()
        val ref = h.load()
        WatchedRepository.pullFailed(ticket(ref, OwnedStoreId.Watched), null)
        assertTable("watched failed", progressCovered = true, watchedCovered = false, expected = listOf(true, false, true, false))
        assertAFailedFirstPullFailsTheStep(OwnedStoreId.Watched)
    }

    /** C1, progress: on a first load the progress pull took its ticket and failed. */
    @Test
    fun barrierModeAFailedFirstProgressPullIsNotCoveredAndFailsTheStep() {
        h.start()
        val ref = h.load()
        WatchStateOwner.progressPullFailed(ticket(ref, OwnedStoreId.Progress))
        assertTable("progress failed", progressCovered = false, watchedCovered = true, expected = listOf(true, true, false, false))
        assertAFailedFirstPullFailsTheStep(OwnedStoreId.Progress)
    }

    /** Finding 7: both stores' failures stay not covered once the phase closes. */
    @Test
    fun barrierModeOutsideOpenARecordedFailureIsStillNotCovered() {
        h.start()
        val ref = h.load()
        WatchStateOwner.watchedPullFailed(ticket(ref, OwnedStoreId.Watched), null)
        WatchStateOwner.progressPullFailed(ticket(ref, OwnedStoreId.Progress))
        h.setRuntime(h.applying())
        assertTable("failed, then applying", progressCovered = false, watchedCovered = false, expected = listOf(true, false, false, false))
    }

    /** A failure is cleared by a later-issued pull that applies: outside `Open` the missed refreshes are covered again. */
    @Test
    fun barrierModeALaterAppliedPullClearsTheFailure() {
        h.start()
        val ref = h.load()
        WatchStateOwner.watchedPullFailed(ticket(ref, OwnedStoreId.Watched), null)
        WatchStateOwner.progressPullFailed(ticket(ref, OwnedStoreId.Progress))
        markBothPulled(ref)
        h.setRuntime(h.applying())
        assertTable("failed, pulled again, then applying", progressCovered = true, watchedCovered = true, expected = listOf(true, true, true, true))
    }
}
