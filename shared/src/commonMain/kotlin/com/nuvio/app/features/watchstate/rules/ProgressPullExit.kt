package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.TicketApply

/** O1b L2 (4.23, 2b-2 and 2b3-1): what a barrier-mode progress pull reports, from its fetch and its data applies. */
enum class ProgressPullExit {
    /** The fetch failed: not refreshed, the failure is recorded. */
    Failed,

    /** A data apply was refused or dropped, or the marking apply never ran: not refreshed, no failure. */
    NotApplied,

    /** Every data apply ran and the marking apply ran: refreshed. */
    Applied;

    companion object {
        /** [fetchOk]: the helper's own Boolean. [applies]: each data apply's outcome. [markRan]: a marking apply was reached. First match wins. */
        fun decide(fetchOk: Boolean, applies: List<TicketApply<*>>, markRan: Boolean): ProgressPullExit = when {
            !fetchOk -> Failed
            applies.any { it is TicketApply.Dropped } || !markRan -> NotApplied
            else -> Applied
        }
    }
}
