package com.nuvio.app.features.watchstate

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
 * equals the tip's `succeeded || progressPullCovered(progressRefreshed, watchedRefreshed)` for all
 * four flag combinations, in base mode and in each barrier-mode owner state. `pullCovered(Watched)`
 * is false until W4, so a watched refresh must still succeed.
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

    private fun assertTable(state: String, progressCovered: Boolean, expected: List<Boolean>) {
        assertEquals(progressCovered, WatchStateOwner.pullCovered(OwnedStoreId.Progress), "[$state] pullCovered(Progress)")
        assertEquals(false, WatchStateOwner.pullCovered(OwnedStoreId.Watched), "[$state] pullCovered(Watched) is false until W4")
        rows.forEachIndexed { i, (p, w) ->
            val now = smCheck(p, w)
            assertEquals(tipCheck(p, w, progressCovered), now, "[$state] progress=$p watched=$w: equals the tip")
            assertEquals(expected[i], now, "[$state] progress=$p watched=$w")
        }
    }

    @Test
    fun baseModeOnlyASucceededRefreshPasses() {
        h.stop()
        resetIdentityForTest()
        WatchStateOwner.resetForTest()
        IdentityGate.barrierMode = false
        assertTable("base", progressCovered = false, expected = listOf(true, false, false, false))
    }

    @Test
    fun barrierModeWithThePullOwedAMissedProgressRefreshIsCovered() {
        h.start()
        h.load()
        assertEquals(true, WatchStateOwner.isPullOwed())
        assertTable("owed", progressCovered = true, expected = listOf(true, false, true, false))
    }

    @Test
    fun barrierModeWithThePullDoneOnlyASucceededRefreshPasses() {
        h.start()
        val ref = h.load()
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.section(Binding.Profile(ref), "pulled") { WatchStateOwner.markPulledLocked() })
        assertEquals(false, WatchStateOwner.isPullOwed())
        assertTable("pulled", progressCovered = false, expected = listOf(true, false, false, false))
    }

    @Test
    fun barrierModeOutsideOpenAMissedProgressRefreshIsCovered() {
        h.start()
        val ref = h.load()
        WatchStateOwner.section(Binding.Profile(ref), "pulled") { WatchStateOwner.markPulledLocked() }
        h.setRuntime(h.applying())
        assertTable("applying", progressCovered = true, expected = listOf(true, false, true, false))
    }

    @Test
    fun barrierModeWithNothingLoadedAMissedProgressRefreshIsCovered() {
        h.start()
        assertTable("unloaded", progressCovered = true, expected = listOf(true, false, true, false))
    }
}
