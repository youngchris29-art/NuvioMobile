package com.nuvio.app.features.watchstate.rules

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 2.6 clear step 3, Q13-Q14: the clear step's decision over every (write phase x clock). */
class CloseBoundTest {

    private val table: Map<Pair<WritePhase?, CloseClock>, CloseStep> = mapOf(
        (null to CloseClock.WithinBound) to CloseStep.Done,
        (null to CloseClock.BoundReached) to CloseStep.Done,
        (null to CloseClock.RenameBoundReached) to CloseStep.Done,
        (WritePhase.Writing to CloseClock.WithinBound) to CloseStep.Wait,
        (WritePhase.Writing to CloseClock.BoundReached) to CloseStep.Abandon,
        (WritePhase.Writing to CloseClock.RenameBoundReached) to CloseStep.Abandon,
        (WritePhase.Renaming to CloseClock.WithinBound) to CloseStep.Wait,
        (WritePhase.Renaming to CloseClock.BoundReached) to CloseStep.Wait,
        (WritePhase.Renaming to CloseClock.RenameBoundReached) to CloseStep.GiveUp,
    )

    @Test
    fun everyPhaseAndClockHasItsStatedStep() {
        val phases = listOf(null) + WritePhase.entries
        assertEquals(phases.size * CloseClock.entries.size, table.size, "the table covers every pair")
        for (phase in phases) for (clock in CloseClock.entries) {
            assertEquals(table.getValue(phase to clock), CloseBound.decide(phase, clock), "phase=$phase clock=$clock")
        }
    }

    @Test
    fun aWriteBeforeItsRenameIsNeverWaitedOnPastTheBound() {
        for (clock in CloseClock.entries - CloseClock.WithinBound) {
            assertEquals(CloseStep.Abandon, CloseBound.decide(WritePhase.Writing, clock))
        }
    }

    @Test
    fun aRenamingWriteIsNeverAbandoned() {
        for (clock in CloseClock.entries) {
            assertTrue(CloseBound.decide(WritePhase.Renaming, clock) != CloseStep.Abandon)
        }
    }
}
