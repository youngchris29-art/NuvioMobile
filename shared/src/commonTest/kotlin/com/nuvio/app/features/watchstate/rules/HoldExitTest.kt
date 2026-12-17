package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.HoldCause
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Codex r8 P2 (spec r8, 2.10): the pure rule that decides what a Held slot does next. A list hold and
 * the recovery hold never retry from the load path; a quarantine that left the live file retries once.
 */
class HoldExitTest {

    /** The independent oracle: the table as written in the ruling, not the production expression. */
    private fun oracle(cause: HoldCause, retriesUsed: Int): HoldExitAction = when (cause) {
        HoldCause.List -> HoldExitAction.Stay
        HoldCause.Recovery -> HoldExitAction.Stay
        HoldCause.QuarantineLeftLive -> if (retriesUsed < 1) HoldExitAction.Retry else HoldExitAction.Exhausted
    }

    @Test
    fun theRetryBudgetIsOne() {
        assertEquals(1, HoldExit.MAX_RETRIES, "[Codex r8 P2] HoldExit.MAX_RETRIES is 1: one retry per episode")
    }

    @Test
    fun everyCauseAndRetryCountDecidesAsTheTable() {
        for (cause in HoldCause.entries) {
            for (used in 0..3) {
                assertEquals(
                    oracle(cause, used),
                    HoldExit.decide(cause, used),
                    "[Codex r8 P2] HoldExit.decide($cause, retriesUsed=$used)",
                )
            }
        }
    }

    @Test
    fun theCauseSetIsExactlyTheThreeTheTableCovers() {
        assertEquals(
            setOf(HoldCause.List, HoldCause.Recovery, HoldCause.QuarantineLeftLive),
            HoldCause.entries.toSet(),
            "[Codex r8 P2] a new HoldCause needs a HoldExit row and a test row",
        )
    }

    @Test
    fun listAndRecoveryHoldsNeverLeaveThroughTheLoadPath() {
        for (cause in listOf(HoldCause.List, HoldCause.Recovery)) {
            for (used in 0..3) {
                assertEquals(HoldExitAction.Stay, HoldExit.decide(cause, used), "[Codex r8 P2] $cause stays at retriesUsed=$used")
            }
        }
    }

    @Test
    fun aLeftLiveHoldRetriesOnceThenIsExhausted() {
        assertEquals(HoldExitAction.Retry, HoldExit.decide(HoldCause.QuarantineLeftLive, 0), "[Codex r8 P2] the first left-live hold retries")
        for (used in 1..3) {
            assertEquals(HoldExitAction.Exhausted, HoldExit.decide(HoldCause.QuarantineLeftLive, used), "[Codex r8 P2] left-live at retriesUsed=$used is exhausted")
        }
    }
}
