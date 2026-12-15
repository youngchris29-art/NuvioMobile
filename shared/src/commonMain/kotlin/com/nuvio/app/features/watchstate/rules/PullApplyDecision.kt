package com.nuvio.app.features.watchstate.rules

/*
 * Ownership spec rev 7, section 2.6 (Pulls, step 3): apply or drop a pull result. Pure.
 */

/**
 * What the ticket section captured. [providerLabel] is the provider snapshot's label at the ticket
 * (Trakt's request id, or MDBList's or Simkl's scope); null when the source is Nuvio's own.
 */
data class PullTicketFacts(
    val seq: Long,
    val sourceGeneration: Long,
    val cursor: Long,
    val providerLabel: String?,
)

/** What the apply section reads now. [admission] is `OwnerAdmission` on `Load(ticket.seq)`. */
data class PullApplyView(
    val admission: AdmissionVerdict,
    val sourceGeneration: Long,
    /** The provider label current now (null for Nuvio). */
    val providerLabel: String?,
    /** The delta cursor stored now. */
    val storedCursor: Long,
)

enum class PullDropReason { StaleLoad, SourceChanged }

sealed interface PullApplyOutcome {
    /** Merge in the section. The delta cursor advances only if [advanceCursor]; otherwise the pull is owed again. */
    data class Apply(val advanceCursor: Boolean) : PullApplyOutcome
    data class Drop(val reason: PullDropReason) : PullApplyOutcome
}

object PullApplyDecision {
    fun decide(ticket: PullTicketFacts, view: PullApplyView): PullApplyOutcome {
        if (view.admission != AdmissionVerdict.Admit) return PullApplyOutcome.Drop(PullDropReason.StaleLoad)
        if (view.sourceGeneration != ticket.sourceGeneration || view.providerLabel != ticket.providerLabel) {
            return PullApplyOutcome.Drop(PullDropReason.SourceChanged)
        }
        return PullApplyOutcome.Apply(advanceCursor = view.storedCursor == ticket.cursor)
    }
}
