package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityPhase
import kotlin.test.Test
import kotlin.test.assertEquals

/** Spec 2.6.2: admission by phase (OW34) and the publishIf comparison (OW25). */
class TraktAdmissionTest {

    private val phases: List<IdentityPhase> = buildList {
        add(IdentityPhase.Open)
        for (e in listOf(IdentityEpoch(0), IdentityEpoch(3))) {
            add(IdentityPhase.Draining(e))
            add(IdentityPhase.Closed(e))
            add(IdentityPhase.Applying(e))
            add(IdentityPhase.Recovery(e))
        }
    }

    /** Admitted exactly where an owner section is: Open and Draining; refused in Closed, Applying, Recovery. */
    private fun admits(phase: IdentityPhase): Boolean = when (phase) {
        IdentityPhase.Open -> true
        is IdentityPhase.Draining -> true
        is IdentityPhase.Closed -> false
        is IdentityPhase.Applying -> false
        is IdentityPhase.Recovery -> false
    }

    @Test
    fun admissionFollowsThePhaseForEveryShape() {
        var n = 0
        for (phase in phases) for (id in listOf(0L, 7L, 8L)) {
            val expected: TraktAdmissionOutcome = if (admits(phase)) TraktAdmissionOutcome.Admit(id) else TraktAdmissionOutcome.Refuse(phase)
            assertEquals(expected, TraktAdmission.decide(phase, id), "phase=$phase id=$id")
            n++
        }
        assertEquals(9 * 3, n)
    }

    @Test
    fun anAdmittedOperationCapturesTheCurrentIdAndMayStillPublishUntilTheNextBump() {
        for (phase in phases.filter(::admits)) {
            val admitted = TraktAdmission.decide(phase, 7L) as TraktAdmissionOutcome.Admit
            assertEquals(7L, admitted.capturedId)
            assertEquals(true, TraktAdmission.mayPublish(admitted.capturedId, 7L))
            assertEquals(false, TraktAdmission.mayPublish(admitted.capturedId, 8L))
        }
    }

    @Test
    fun mayPublishIsEqualityOfTheIds() {
        for (captured in 0L..4L) for (current in 0L..4L) {
            assertEquals(captured == current, TraktAdmission.mayPublish(captured, current), "captured=$captured current=$current")
        }
    }

    @Test
    fun aRefusalCarriesThePhaseItRefused() {
        for (phase in phases.filterNot(::admits)) {
            assertEquals(phase, (TraktAdmission.decide(phase, 1L) as TraktAdmissionOutcome.Refuse).phase)
        }
    }
}
