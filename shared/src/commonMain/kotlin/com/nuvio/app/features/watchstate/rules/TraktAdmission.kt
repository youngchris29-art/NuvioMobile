package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.IdentityPhase

/*
 * Ownership spec rev 7, section 2.6.2: may a Trakt operation start (invariant OW34), and may a
 * captured operation still mutate the cache (OW25). Pure.
 */

sealed interface TraktAdmissionOutcome {
    /** Start; every later step of the operation runs under `publishIf(capturedId)`. */
    data class Admit(val capturedId: Long) : TraktAdmissionOutcome

    /** The phase admits no owner section: the operation does nothing, logged; it is not queued. */
    data class Refuse(val phase: IdentityPhase) : TraktAdmissionOutcome
}

object TraktAdmission {
    /** Admitted exactly where CommitDecision admits a section: not Closed, Applying or Recovery (R3). */
    fun decide(phase: IdentityPhase, currentRequestId: Long): TraktAdmissionOutcome = when (phase) {
        IdentityPhase.Open, is IdentityPhase.Draining -> TraktAdmissionOutcome.Admit(currentRequestId)
        is IdentityPhase.Closed, is IdentityPhase.Applying, is IdentityPhase.Recovery -> TraktAdmissionOutcome.Refuse(phase)
    }

    /** `publishIf`: the mutation runs only while the id the operation captured is still the current one. */
    fun mayPublish(capturedId: Long, currentRequestId: Long): Boolean = capturedId == currentRequestId
}
