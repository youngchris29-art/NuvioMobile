package com.nuvio.app.features.streams

/** What can be said of a source search, or of one source of it; see [streamSearchOutcome]. */
enum class StreamSearchOutcome {
    Loading,

    /** Something to use, and every source answered. */
    Results,

    /** Something to use, but a source never answered. */
    PartialResults,

    /** Every source answered, with nothing to use. */
    Empty,

    /** Nothing to use, but a source never answered: "no sources" would be a guess. */
    Unfinished,
    ;

    /** The search ended before every source answered. */
    val isUnfinished: Boolean get() = this == PartialResults || this == Unfinished
}

/** One source, to a reader: [hasResults] is whether it sent something THAT reader can use. */
data class StreamSourceState(val isLoading: Boolean, val hasResults: Boolean, val interrupted: Boolean)

/**
 * The one answer to "is this search loading, done, empty or unfinished", for every text, count and
 * check that depends on it. [searching]: the search as a whole is under way, also while it has no
 * sources to show for it yet (a lookup, a restart). [sources]: only those the reader cares about.
 */
fun streamSearchOutcome(searching: Boolean, sources: List<StreamSourceState>): StreamSearchOutcome {
    if (searching || sources.any { it.isLoading }) return StreamSearchOutcome.Loading
    val unanswered = sources.any { it.interrupted }
    return if (sources.any { it.hasResults }) {
        if (unanswered) StreamSearchOutcome.PartialResults else StreamSearchOutcome.Results
    } else {
        if (unanswered) StreamSearchOutcome.Unfinished else StreamSearchOutcome.Empty
    }
}

/** The outcome over these sources' streams as they came. */
internal fun List<AddonStreamGroup>.searchOutcome(searching: Boolean): StreamSearchOutcome =
    streamSearchOutcome(searching, map { StreamSourceState(it.isLoading, it.streams.isNotEmpty(), it.interrupted) })

/**
 * Auto-play found nothing it can take in this state: whether that is only because a source inside
 * its scope never answered.
 */
fun StreamsUiState.autoPlaySearchIsUnfinished(source: StreamAutoPlaySource): Boolean =
    streamSearchOutcome(
        searching = false,
        sources = groups.inAutoPlayScope(source, installedAddonIds)
            .map { StreamSourceState(it.isLoading, hasResults = false, it.interrupted) },
    ).isUnfinished
