package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.TicketApply
import kotlin.test.Test
import kotlin.test.assertEquals

/** O1b L2 (4.23, 2b-2 and 2b3-1): [ProgressPullExit.decide], every row of the table, first match wins. */
class ProgressPullExitTest {
    private val applied = TicketApply.Applied(Unit)
    private val refused = TicketApply.Dropped(PullDropReason.StaleLoad, phaseRefused = true)
    private val stale = TicketApply.Dropped(PullDropReason.StaleLoad)
    private val sourceChanged = TicketApply.Dropped(PullDropReason.SourceChanged)

    private fun decide(fetchOk: Boolean, applies: List<TicketApply<*>>, markRan: Boolean) = ProgressPullExit.decide(fetchOk, applies, markRan)

    @Test
    fun aFailedFetchIsFailedWhateverItsApplies() {
        for (applies in listOf(emptyList(), listOf(applied), listOf(refused), listOf(stale, applied))) {
            for (markRan in listOf(false, true)) assertEquals(ProgressPullExit.Failed, decide(false, applies, markRan), "$applies markRan=$markRan")
        }
    }

    @Test
    fun aPhaseRefusedDataApplyIsNotApplied() {
        assertEquals(ProgressPullExit.NotApplied, decide(true, listOf(refused), markRan = true))
        assertEquals(ProgressPullExit.NotApplied, decide(true, listOf(applied, refused, applied), markRan = true))
    }

    @Test
    fun aStaleLoadOrChangedSourceDropIsNotApplied() {
        assertEquals(ProgressPullExit.NotApplied, decide(true, listOf(stale), markRan = true))
        assertEquals(ProgressPullExit.NotApplied, decide(true, listOf(applied, sourceChanged), markRan = true))
    }

    @Test
    fun aMarkingApplyThatNeverRanIsNotApplied() {
        assertEquals(ProgressPullExit.NotApplied, decide(true, emptyList(), markRan = false))
        assertEquals(ProgressPullExit.NotApplied, decide(true, listOf(applied), markRan = false))
    }

    @Test
    fun everyDataApplyAppliedAndTheMarkRanIsApplied() {
        assertEquals(ProgressPullExit.Applied, decide(true, listOf(applied), markRan = true))
        assertEquals(ProgressPullExit.Applied, decide(true, listOf(applied, applied, applied), markRan = true))
    }
}
