package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.resetIdentityForTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * O1b D1 (rev 4.3, "SyncManager"): SyncManager's coverage check after both of its profile pulls
 * (`SyncManager.kt` ~473 and ~485),
 * `(progressRefreshed || pullCovered(Progress)) && (watchedRefreshed || pullCovered(Watched))`,
 * for all four flag combinations, in base mode and in each barrier-mode owner state.
 *
 * O1b W4 (D4) changes the watched rows deliberately: `pullCovered(Watched)` is now real, the progress
 * rule for the watched store (the phase is not `Open`, nothing is loaded, or the load still owes the
 * watched pull, its observer debt included). Where the watched store is covered, a missed watched
 * refresh passes, which the tip never allowed; where it is not, the check still equals the tip's
 * `succeeded || progressPullCovered(...)`.
 *
 * The check is inline in SyncManager's private operations, so [smCheck] restates its expression;
 * [tipCheck] restates the tip's (`e2b67b6fae`, WSO:385-395) over the same owner state.
 */
class SyncManagerPullCoveredTest {
    private val h = OwnerHarness()

    @AfterTest
    fun tearDown() = h.stop()

    /** The four flag rows: (progressRefreshed, watchedRefreshed). */
    private val rows = listOf(true to true, true to false, false to true, false to false)

    private fun smCheck(progressRefreshed: Boolean, watchedRefreshed: Boolean): Boolean =
        (progressRefreshed || WatchStateOwner.pullCovered(OwnedStoreId.Progress)) &&
            (watchedRefreshed || WatchStateOwner.pullCovered(OwnedStoreId.Watched))

    /** The tip: `succeeded || progressPullCovered(p, w)`, where the tip's cover needed `w && !p` and the progress cover. */
    private fun tipCheck(progressRefreshed: Boolean, watchedRefreshed: Boolean, progressCovered: Boolean): Boolean {
        val succeeded = progressRefreshed && watchedRefreshed
        val tipCovered = IdentityGate.barrierMode && watchedRefreshed && !progressRefreshed && progressCovered
        return succeeded || tipCovered
    }

    private fun assertTable(state: String, progressCovered: Boolean, watchedCovered: Boolean, expected: List<Boolean>) {
        assertEquals(progressCovered, WatchStateOwner.pullCovered(OwnedStoreId.Progress), "[$state] pullCovered(Progress)")
        assertEquals(watchedCovered, WatchStateOwner.pullCovered(OwnedStoreId.Watched), "[$state] pullCovered(Watched)")
        rows.forEachIndexed { i, (p, w) ->
            val now = smCheck(p, w)
            if (!watchedCovered) assertEquals(tipCheck(p, w, progressCovered), now, "[$state] progress=$p watched=$w: equals the tip")
            assertEquals(expected[i], now, "[$state] progress=$p watched=$w")
        }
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
}
