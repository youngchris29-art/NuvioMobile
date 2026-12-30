package com.nuvio.app.features.streams

import com.nuvio.app.core.profile.ProfileTransition

/** Who asks to own a repository's stream state; see [streamTakeover]. */
internal sealed interface StreamClaim {
    /** The user or a screen asked. [transition] is the one in the load's own world stamp. */
    data class Request(val transition: ProfileTransition) : StreamClaim

    /** A load continuing itself, after the id lookup or a refused search. [generation] is its own. */
    data class Reentry(val generation: Long) : StreamClaim
}

internal enum class StreamTakeover {
    /** The state already shows this request: keep it. */
    Skip,

    /** The claim is older than what owns the state now: nothing is written and nothing cancelled. */
    Refuse,

    TakeOver,
}

/**
 * The one decision for every load that wants the state, from values only, so it can run inside the
 * compare-and-set loop of [GenerationalStreamsState.claim].
 *
 * A re-entry owns the state or it does not; it never skips. A request asked before or during a
 * profile or account change is refused: the change's clear stands. [served] (the store still serves
 * the search the state came from) counts only for a repeat of the request that has content.
 */
internal fun streamTakeover(
    claim: StreamClaim,
    currentGeneration: Long,
    currentTransition: ProfileTransition,
    forceRefresh: Boolean,
    sameRequest: Boolean,
    hasContent: Boolean,
    served: Boolean,
): StreamTakeover = when (claim) {
    is StreamClaim.Reentry -> if (claim.generation == currentGeneration) StreamTakeover.TakeOver else StreamTakeover.Refuse
    is StreamClaim.Request -> when {
        claim.transition.changing || claim.transition != currentTransition -> StreamTakeover.Refuse
        !forceRefresh && sameRequest && hasContent && served -> StreamTakeover.Skip
        else -> StreamTakeover.TakeOver
    }
}
