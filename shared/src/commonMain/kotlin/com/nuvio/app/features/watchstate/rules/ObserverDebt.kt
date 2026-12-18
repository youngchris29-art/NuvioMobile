package com.nuvio.app.features.watchstate.rules

/*
 * O1b spec rev 4, D4 "Observer debt, scoped to a seq" (round 1 #6). Pure. An observer emission the
 * phase refused is owed to a later pull of the same load; only a ticket issued after the refusal
 * covers it, and a newer install makes it moot (that load owes its own pull).
 */

/** What the debt rules read from a pull ticket: its load [seq] and [issuedAt], the owner's debt counter at issue. */
data class PullTicketStamp(val seq: Long, val issuedAt: Long)

sealed interface ObserverDebtEvent {
    /**
     * An observer emission of load [seq]. [apply] is `PullApplyDecision` on the emission's seq and
     * source generation, decided first; [phaseRefused] is whether the phase refused its section
     * (`CommitDecision` R3). [counter] is the owner's monotonic debt counter value for this event.
     */
    data class Emission(
        val seq: Long,
        val apply: PullApplyOutcome,
        val phaseRefused: Boolean,
        val counter: Long,
    ) : ObserverDebtEvent

    /** A pull whose apply section ran `Apply` for [ticket]. */
    data class PullApplied(val ticket: PullTicketStamp) : ObserverDebtEvent

    /** An install of load [seq]. */
    data class Installed(val seq: Long) : ObserverDebtEvent
}

/** The watched store's observer debt: an emission of load [seq] refused by the phase at debt counter [at]. */
data class ObserverDebt(val seq: Long, val at: Long) {
    companion object {
        /** The debt after [event]; null is no debt. */
        fun decide(event: ObserverDebtEvent, debt: ObserverDebt?): ObserverDebt? = when (event) {
            // Stale load and changed source win over phase: a dropped emission leaves no debt.
            is ObserverDebtEvent.Emission ->
                if (event.apply is PullApplyOutcome.Apply && event.phaseRefused) ObserverDebt(event.seq, event.counter) else debt
            // Only a ticket of the same load issued after the refusal covers it.
            is ObserverDebtEvent.PullApplied ->
                if (debt != null && event.ticket.seq == debt.seq && event.ticket.issuedAt > debt.at) null else debt
            is ObserverDebtEvent.Installed -> debt?.takeIf { it.seq == event.seq }
        }
    }
}
