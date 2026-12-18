package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.IdentityPhase

/*
 * O1b spec rev 4, D4 "When an owed-pull job ends" (revision 4, round 3 #2). Pure. The driver's
 * dedup by seq stops a second job while one runs, so debt that arrived after the running ticket was
 * issued is picked up when that job ends: one fresh ticket, only for debt a successful or obsolete
 * ticket could not cover. A failed job schedules nothing here; it goes through its own retry policy
 * (D7's bounded retries for `Transient`, the next `Open` or install for the rest), so failures never loop.
 */

sealed interface OwedPullJobOutcome {
    /** The apply section ran `Apply`. */
    data object Succeeded : OwedPullJobOutcome

    /** The apply section dropped the ticket (`PullApplyOutcome.Drop`): a stale seq or a changed source. */
    data class Obsolete(val reason: PullDropReason) : OwedPullJobOutcome

    /** D7's `Unavailable`, a caught failure (`WR:494`), or any other `false` return. */
    data object Failed : OwedPullJobOutcome
}

/** The store's debt when its job ends, read in one section. */
data class OwedPullDebt(
    /** The current load's seq; null when the owner is not `Loaded` (the next install runs the driver). */
    val loadSeq: Long?,
    val lastPulledSeq: Long,
    /** The watched store's [ObserverDebt]; the progress store passes null. */
    val observerDebt: ObserverDebt?,
)

/** [IssueNow]: one fresh ticket for the current load now (the phase is `Open`); [IssueAtNextOpen]: at the next return to `Open`. */
enum class OwedPullAfterJobAction { None, IssueNow, IssueAtNextOpen }

object OwedPullAfterJob {
    fun decide(
        outcome: OwedPullJobOutcome,
        ticket: PullTicketStamp,
        debt: OwedPullDebt,
        phase: IdentityPhase,
    ): OwedPullAfterJobAction {
        if (outcome == OwedPullJobOutcome.Failed) return OwedPullAfterJobAction.None
        val loadSeq = debt.loadSeq ?: return OwedPullAfterJobAction.None
        val observerAfterTicket = debt.observerDebt?.let { it.seq == loadSeq && it.at > ticket.issuedAt } == true
        val newerSeqGap = loadSeq != ticket.seq && debt.lastPulledSeq != loadSeq
        if (!observerAfterTicket && !newerSeqGap) return OwedPullAfterJobAction.None
        return if (phase is IdentityPhase.Open) OwedPullAfterJobAction.IssueNow else OwedPullAfterJobAction.IssueAtNextOpen
    }
}
