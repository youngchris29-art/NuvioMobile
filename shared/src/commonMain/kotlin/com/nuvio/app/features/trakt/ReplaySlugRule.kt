package com.nuvio.app.features.trakt

/*
 * O2 Stage B, B2 (docs/batch-open-reports-spec-o2.md 2.4.5, 2.5.5): the replay's account check, one pure
 * decision for the owned and the Slot drain (`ReplaySlugRuleTest`). Fork-only.
 */

/** The connected account's slug as the drain read it. [Refused]: the owner no longer holds, or another sign-in. */
sealed interface SlugRead {
    data object Refused : SlugRead
    data class Issued(val slug: String?) : SlugRead
}

enum class ReplaySlugVerdict {
    /** Keep the entry and end the drain (the account cannot be checked now). */
    StopKept,

    /** The entry has no slug (B10): go on to the verdict unchecked. */
    SkipCompare,

    /** The slug is not known yet: refresh the account once, then read again. */
    Refresh,

    /** Same account: go on to the verdict. */
    Continue,

    /** Queued for another Trakt account: the gated removal. */
    Drop,
}

object ReplaySlugRule {
    /** [Refused] wins over everything, a null entry slug included. */
    fun decide(entrySlug: String?, read: SlugRead, refreshTried: Boolean): ReplaySlugVerdict = when {
        read is SlugRead.Refused -> ReplaySlugVerdict.StopKept
        entrySlug == null -> ReplaySlugVerdict.SkipCompare
        else -> when (val current = (read as SlugRead.Issued).slug) {
            null -> if (refreshTried) ReplaySlugVerdict.StopKept else ReplaySlugVerdict.Refresh
            else -> if (current.equals(entrySlug, ignoreCase = true)) ReplaySlugVerdict.Continue else ReplaySlugVerdict.Drop
        }
    }
}
