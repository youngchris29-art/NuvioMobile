package com.nuvio.app.features.watchstate.rules

/** O1b D4: how a ticketed pull ended, carried in its `PullJobEnd` (4.22: mapped to `PullEnd` at the job's end). */
sealed interface OwedPullJobOutcome {
    /** The apply section ran `Apply`. */
    data object Succeeded : OwedPullJobOutcome

    /** The apply section dropped the ticket (`PullApplyOutcome.Drop`): a stale seq or a changed source. */
    data class Obsolete(val reason: PullDropReason) : OwedPullJobOutcome

    /** D7's `Unavailable`, a caught failure (`WR:494`), or any other `false` return. */
    data object Failed : OwedPullJobOutcome
}
