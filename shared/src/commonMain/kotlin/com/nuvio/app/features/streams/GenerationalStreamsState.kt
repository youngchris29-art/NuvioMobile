package com.nuvio.app.features.streams

import com.nuvio.app.core.profile.ActiveProfileProvider
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * What the load that owns the state is: the request it answers, the session search the state comes
 * from with the BUG-74 id it was built with (null while it is no session's: embedded streams, an
 * empty outcome, a lookup in progress), and the job feeding it.
 */
internal data class StreamLoadRecord(
    val requestKey: String? = null,
    val searchKey: StreamSearchKey? = null,
    val imdbVideoId: String? = null,
    val job: Job? = null,
)

/**
 * W4 (review r1): a repository's stream state together with the generation and the
 * [StreamLoadRecord] of the load that owns it, compared and swapped as ONE value. A load takes the
 * state over ([claim]: generation + 1, fresh state and record, atomically) and from then on writes
 * only through [publish] / [updateIfCurrent] with the generation it got. Because the generation sits inside the compare-and-set, a write of a
 * superseded load can never commit, not even onto a newer load's state that is EQUAL to the one it
 * read (StateFlow compares by equality, so a check outside the CAS left an ABA window).
 *
 * [view] is what the repository publishes: the state alone, with the same conflation as a plain
 * StateFlow of it (a takeover that installs an equal state emits nothing new).
 */
internal class GenerationalStreamsState(initial: StreamsUiState = StreamsUiState()) {
    data class Snapshot(val generation: Long, val state: StreamsUiState, val load: StreamLoadRecord)

    private val flow = MutableStateFlow(Snapshot(0L, initial, StreamLoadRecord()))

    val view: StateFlow<StreamsUiState> = StateView(flow)

    val value: StreamsUiState
        get() = flow.value.state

    val generation: Long
        get() = flow.value.generation

    val load: StreamLoadRecord
        get() = flow.value.load

    /** One answer of the store, good only for the owner and record it was asked about. */
    private class Observation(val generation: Long, val load: StreamLoadRecord, val served: Boolean)

    /**
     * A load asks for the state ([streamTakeover]): its new generation, or null when it may not have
     * it (a skipped repeat, or a claim older than the owner). The job of the load it replaced is
     * cancelled; for a re-entry that is its own caller, so the caller's timers end with it.
     *
     * [observe] asks whether the store still serves the record's search. It has side effects, so it
     * runs outside the swap, at most once per owner and record, and only when the answer matters.
     * [fresh] builds the new state from the replaced one; it may run more than once and must be pure.
     */
    fun claim(
        claim: StreamClaim,
        requestKey: String,
        forceRefresh: Boolean,
        observe: (StreamLoadRecord) -> Boolean,
        fresh: (StreamsUiState) -> StreamsUiState,
    ): Long? {
        var observed: Observation? = null
        while (true) {
            val current = flow.value
            // Always after the snapshot. A profile change moves the transition before it clears, so a
            // claim that read the cleared state also sees the change, and one that read the state
            // before the clear loses the swap or is itself cleared.
            val transition = ActiveProfileProvider.transition.value
            fun decide(served: Boolean): StreamTakeover = streamTakeover(
                claim = claim,
                currentGeneration = current.generation,
                currentTransition = transition,
                forceRefresh = forceRefresh,
                sameRequest = current.load.requestKey == requestKey,
                hasContent = current.state.groups.isNotEmpty() || current.state.emptyStateReason != null ||
                    current.state.isAnyLoading,
                // Cut short, so not the search held under the same key now (one that replaced it).
                served = served && !current.state.groups.searchOutcome(current.state.isAnyLoading).isUnfinished,
            )
            val answer = observed?.takeIf { it.generation == current.generation && it.load == current.load }
            if (answer == null && decide(served = true) != decide(served = false)) {
                observed = Observation(current.generation, current.load, observe(current.load))
                continue
            }
            if (decide(served = answer?.served == true) != StreamTakeover.TakeOver) return null
            val next = Snapshot(current.generation + 1, fresh(current.state), StreamLoadRecord(requestKey))
            if (flow.compareAndSet(current, next)) {
                current.load.job?.cancel()
                return next.generation
            }
        }
    }

    /**
     * No load owns the state any more: [transform] of it under the next generation (returned), with
     * an empty record. Always succeeds, and cancels the job of the load it replaced.
     */
    fun release(transform: (StreamsUiState) -> StreamsUiState): Long {
        while (true) {
            val current = flow.value
            val next = Snapshot(current.generation + 1, transform(current.state), StreamLoadRecord())
            if (flow.compareAndSet(current, next)) {
                current.load.job?.cancel()
                return next.generation
            }
        }
    }

    /**
     * Records [job] and the search it follows if [generation] still owns the state; otherwise
     * cancels [job]. Create the job lazily and start it only on true: a job that ran before it was
     * recorded could be replaced without being cancelled.
     */
    fun attach(generation: Long, job: Job, searchKey: StreamSearchKey? = null, imdbVideoId: String? = null): Boolean {
        while (true) {
            val current = flow.value
            if (current.generation != generation) {
                job.cancel()
                return false
            }
            val next = current.copy(load = StreamLoadRecord(current.load.requestKey, searchKey, imdbVideoId, job))
            if (flow.compareAndSet(current, next)) return true
        }
    }

    /**
     * Replaces the state if [generation] still owns it, except for the filter chip: that is the
     * user's, who may have picked one since the load began. A chip whose source is not among the new
     * groups is dropped once there are groups.
     */
    fun publish(generation: Long, state: StreamsUiState): Boolean = updateIfCurrent(generation) { current ->
        val chip = current.selectedFilter
        state.copy(selectedFilter = if (state.groups.isEmpty()) chip else StreamFilterRetention.validated(chip, state.groups))
    }

    /** [update], and the next identical request is no repeat of this one. */
    fun forgetRequest(transform: (StreamsUiState) -> StreamsUiState) {
        while (true) {
            val current = flow.value
            val next = current.copy(state = transform(current.state), load = current.load.copy(requestKey = null))
            if (flow.compareAndSet(current, next)) return
        }
    }

    /**
     * Applies [transform] if [generation] still owns the state; the generation is part of the
     * compared value, so a takeover in between makes the swap fail and the retry stop. [transform]
     * may run more than once and must be pure.
     */
    fun updateIfCurrent(generation: Long, transform: (StreamsUiState) -> StreamsUiState): Boolean {
        while (true) {
            val current = flow.value
            if (current.generation != generation) return false
            val next = current.copy(state = transform(current.state))
            if (flow.compareAndSet(current, next)) return true
        }
    }

    /** A change that belongs to whichever load owns the state (a filter chip, the overlay). */
    fun update(transform: (StreamsUiState) -> StreamsUiState) {
        while (true) {
            val current = flow.value
            val next = current.copy(state = transform(current.state))
            if (flow.compareAndSet(current, next)) return
        }
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class StateView(private val source: StateFlow<Snapshot>) : StateFlow<StreamsUiState> {
        override val value: StreamsUiState
            get() = source.value.state

        override val replayCache: List<StreamsUiState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<StreamsUiState>): Nothing {
            source.map { it.state }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }
}
