package com.nuvio.app.features.streams

import com.nuvio.app.core.profile.ActiveProfileProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review r1 (finding 2): a superseded load's write can never commit, because the owning
 * generation is inside the compared value. The ABA sequence is driven exactly: the old write
 * reads the state and passes its ownership check, a new load installs an EQUAL initial state, and
 * the old write then tries to commit.
 */
class GenerationalStreamsStateTest {
    private val loading = StreamsUiState(
        groups = listOf(AddonStreamGroup("a", "addon:a", emptyList(), isLoading = true)),
        isAnyLoading = true,
    )
    private val oldEpisodeGroup = AddonStreamGroup("a", "addon:a", listOf(SearchFixtures.stream("addon:a", "old-episode")))

    private fun StreamsUiState.withOld() = copy(groups = listOf(oldEpisodeGroup), isAnyLoading = false)

    @Test
    fun oldWriteNeverCommitsOntoAnEqualNewerState() {
        val state = GenerationalStreamsState()
        val oldLoad = state.release { loading }
        var newLoad = -1L
        val committed = state.updateIfCurrent(oldLoad) { read ->
            // The old completion has read the state and passed its check; now a new load installs
            // an equal initial state before the old completion commits.
            if (newLoad < 0) newLoad = state.release { loading }
            read.withOld()
        }

        assertFalse(committed)
        assertEquals(loading, state.value)
        assertEquals(newLoad, state.generation)
        assertTrue(state.updateIfCurrent(newLoad) { it.withOld() }, "the new load still writes")
    }

    @Test
    fun theSameSequenceOnAPlainStateFlowWithAnOutsideCheckAcceptsTheOldWrite() {
        // Control: the pattern this replaced (generation checked outside StateFlow's compare-and-set).
        val flow = MutableStateFlow(loading)
        var generation = 1L
        val oldLoad = generation
        var interleaved = false
        while (true) {
            val read = flow.value
            if (generation != oldLoad) break
            val next = read.withOld()
            if (!interleaved) {
                interleaved = true
                generation += 1
                flow.value = loading.copy() // the newer load's equal initial state
            }
            if (flow.compareAndSet(read, next)) break
        }
        assertEquals(listOf(oldEpisodeGroup), flow.value.groups, "the old episode's group landed in the new load")
    }

    @Test
    fun publishRefusesAnOldGenerationAndUpdateKeepsTheOwner() {
        val state = GenerationalStreamsState()
        val first = state.release { loading }
        val second = state.release { it.copy(requestToken = "next") }
        assertFalse(state.publish(first, StreamsUiState()))
        state.update { it.copy(selectedFilter = "addon:a") }
        assertEquals(second, state.generation)
        assertEquals("addon:a", state.value.selectedFilter)
        assertTrue(state.publish(second, StreamsUiState()))
    }

    @Test
    fun viewConflatesLikeAPlainStateFlow() = runTest {
        val state = GenerationalStreamsState()
        val seen = mutableListOf<StreamsUiState>()
        val job = launch { state.view.take(3).toList(seen) }
        runCurrent()
        state.release { loading }
        runCurrent()
        state.release { loading } // equal state under a new generation: nothing new to observe
        runCurrent()
        state.update { it.withOld() }
        runCurrent()

        assertEquals(listOf(StreamsUiState(), loading, loading.withOld()), seen)
        assertEquals(loading.withOld(), state.view.value)
        job.cancel()
    }

    // MARK: who may own the state

    private fun GenerationalStreamsState.request(
        key: String,
        forceRefresh: Boolean = false,
        observe: (StreamLoadRecord) -> Boolean = { true },
        fresh: (StreamsUiState) -> StreamsUiState = { loading },
    ): Long? = claim(StreamClaim.Request(ActiveProfileProvider.transition.value), key, forceRefresh, observe, fresh)

    private fun GenerationalStreamsState.reenter(
        generation: Long,
        key: String = "old",
        fresh: (StreamsUiState) -> StreamsUiState = { loading },
    ): Long? = claim(StreamClaim.Reentry(generation), key, forceRefresh = false, observe = { true }, fresh = fresh)

    private val searchKey = SearchFixtures.targets().key(1)

    /** Runs [action] on the first call only: a transform the swap runs again must not repeat it. */
    private fun once(action: () -> Unit): () -> Unit {
        var done = false
        return { if (!done) { done = true; action() } }
    }

    @Test
    fun aRefusedReentryLeavesTheOwnerUntouched() {
        val state = GenerationalStreamsState()
        val oldJob = Job()
        val newJob = Job()
        val old = assertNotNull(state.request("old"))
        assertTrue(state.attach(old, oldJob))
        val new = assertNotNull(state.request("new"))
        assertTrue(oldJob.isCancelled, "the request replaced it")
        assertTrue(state.attach(new, newJob, searchKey, "tt1"))

        assertNull(state.reenter(old))
        assertEquals(new, state.generation)
        assertEquals(loading, state.value)
        assertEquals(StreamLoadRecord("new", searchKey, "tt1", newJob), state.load, "no field of the owner is lost")
        assertTrue(newJob.isActive, "and its job goes on")
        state.release { StreamsUiState() }
        assertTrue(newJob.isCancelled, "which a clear still reaches")
    }

    @Test
    fun aReentryLosesToAClaimInsideItsOwnSwap() {
        val state = GenerationalStreamsState()
        val old = assertNotNull(state.request("old"))
        var new: Long? = null
        val newer = once { new = state.request("new") }
        assertNull(state.reenter(old) { newer(); loading.withOld() })
        assertEquals(new, state.generation)
        assertEquals("new", state.load.requestKey)
        assertEquals(loading, state.value)
    }

    @Test
    fun aClaimRetriedAfterAnAttachCancelsTheAttachedJob() {
        val state = GenerationalStreamsState()
        val old = assertNotNull(state.request("old"))
        val oldJob = Job()
        val attach = once { assertTrue(state.attach(old, oldJob)) }
        val new = state.request("new") { attach(); loading }
        assertEquals(new, state.generation)
        assertTrue(oldJob.isCancelled, "the job of the snapshot that was swapped out")
        assertNull(state.load.job)
    }

    @Test
    fun aClaimCancelsNothingBeforeItsSwapSucceeds() {
        val state = GenerationalStreamsState()
        val old = assertNotNull(state.request("old"))
        val oldJob = Job()
        state.attach(old, oldJob)
        state.request("new") { assertTrue(oldJob.isActive); loading }
        assertTrue(oldJob.isCancelled)
    }

    @Test
    fun aContinuationCancelsItsCallersChildren() = runTest {
        val state = GenerationalStreamsState()
        val first = assertNotNull(state.request("old"))
        val nextJob = Job()
        var second: Long? = null
        val caller = launch(start = CoroutineStart.LAZY) {
            launch { awaitCancellation() }                          // a timer that never ends by itself
            second = state.reenter(first)
            assertTrue(state.attach(second!!, nextJob), "the caller still runs to its end")
        }
        assertTrue(state.attach(first, caller))
        caller.start()
        runCurrent()
        assertTrue(caller.isCompleted, "the caller and its timer ended")
        assertTrue(nextJob.isActive, "the new pass is not affected")
        assertEquals(second, state.generation)
        nextJob.cancel()
    }

    @Test
    fun attachRefusesAndCancelsAJobOfAnOldGeneration() = runTest {
        val state = GenerationalStreamsState()
        val old = assertNotNull(state.request("old"))
        val new = assertNotNull(state.request("new"))
        var ran = false
        val oldJob = launch(start = CoroutineStart.LAZY) { ran = true }
        assertFalse(state.attach(old, oldJob, searchKey, "tt1"))
        assertTrue(oldJob.isCancelled)
        oldJob.start()
        runCurrent()
        assertFalse(ran, "a refused job never runs")
        assertEquals(StreamLoadRecord("new"), state.load)
        assertEquals(new, state.generation)
    }

    @Test
    fun aReleasedStateRefusesEveryEarlierReentry() {
        val state = GenerationalStreamsState()
        val first = assertNotNull(state.request("old"))
        val second = assertNotNull(state.reenter(first))
        val job = Job()
        state.attach(second, job)
        state.release { StreamsUiState() }
        assertTrue(job.isCancelled)
        for (generation in listOf(first, second)) {
            assertNull(state.reenter(generation))
            assertFalse(state.publish(generation, loading))
        }
        assertEquals(StreamsUiState(), state.value)
        assertEquals(StreamLoadRecord(), state.load)
    }

    @Test
    fun theStoreIsObservedOncePerRecordAndNeverInsideTheSwap() {
        val state = GenerationalStreamsState()
        state.request("same")
        var observations = 0

        // The state changes under the observation, but not its owner: the answer still counts.
        assertNull(state.request("same", observe = {
            observations++
            state.update { it.copy(selectedFilter = "addon:a") }
            true
        }))
        assertEquals(1, observations)

        // The owner changes under it: the answer was about another record, so the store is asked again.
        val changeOwner = once { state.request("same", forceRefresh = true) }
        observations = 0
        assertNull(state.request("same", observe = { observations++; changeOwner(); true }))
        assertEquals(2, observations)

        // The swap is retried: the store is not asked from inside it, nor again for it.
        var swapping = false
        var attempts = 0
        val contend = once { state.update { it.copy(selectedFilter = "addon:b") } }
        observations = 0
        assertNotNull(state.request(
            "same",
            observe = { assertFalse(swapping); observations++; false },
            fresh = { swapping = true; attempts++; contend(); swapping = false; loading },
        ))
        assertEquals(2, attempts)
        assertEquals(1, observations)

        // An answer that cannot matter is never asked for.
        observations = 0
        state.request("other", observe = { observations++; true })
        state.request("other", forceRefresh = true, observe = { observations++; true })
        assertEquals(0, observations)
    }

    @Test
    fun aClearBetweenTheSnapshotAndTheSwapRefusesTheOldWorldsClaim() {
        val state = GenerationalStreamsState()
        val change = once { ActiveProfileProvider.changing { state.release { StreamsUiState() } } }
        assertNull(state.request("old") { change(); loading })
        assertEquals(StreamsUiState(), state.value)
        assertEquals(StreamLoadRecord(), state.load)
    }

    /** The other half: a claim that came first is erased by the clear, and nothing it publishes lands. */
    @Test
    fun aClearAfterTheClaimRefusesEveryLaterPublication() {
        val state = GenerationalStreamsState()
        val old = assertNotNull(state.request("old"))
        ActiveProfileProvider.changing { state.release { StreamsUiState() } }
        // Embedded streams and the early outcomes go through the same publish.
        assertFalse(state.publish(old, StreamsUiState().withOld()))
        assertFalse(state.publish(old, StreamsUiState(emptyStateReason = StreamsEmptyStateReason.NoAddonsInstalled)))
        assertNull(state.reenter(old))
        assertEquals(StreamsUiState(), state.value)
    }

    @Test
    fun publishKeepsTheCurrentChipAndDropsAnUnknownOne() {
        val state = GenerationalStreamsState()
        val load = assertNotNull(state.request("old"))
        state.update { it.copy(selectedFilter = "addon:a") }
        state.publish(load, StreamsUiState(isAnyLoading = true))
        assertEquals("addon:a", state.value.selectedFilter, "no groups yet: nothing to check it against")
        state.publish(load, loading)
        assertEquals("addon:a", state.value.selectedFilter)
        state.update { it.copy(selectedFilter = null) }
        state.publish(load, loading.copy(selectedFilter = "addon:a"))
        assertNull(state.value.selectedFilter, "the user's choice wins over the load's")
        state.update { it.copy(selectedFilter = "addon:gone") }
        state.publish(load, loading)
        assertNull(state.value.selectedFilter)
    }

    @Test
    fun aForgottenRequestIsNoRepeatButItsLoadGoesOn() {
        val state = GenerationalStreamsState()
        val load = assertNotNull(state.request("same"))
        val job = Job()
        state.attach(load, job, searchKey, "tt1")
        state.forgetRequest { it.copy(requestToken = "consumed") }
        assertEquals("consumed", state.value.requestToken)
        assertEquals(StreamLoadRecord(null, searchKey, "tt1", job), state.load)
        assertEquals(load, state.generation)
        assertTrue(job.isActive)
        assertNotNull(state.request("same"), "searched again")
    }
}
