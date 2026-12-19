package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.tracking.WatchProgressSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * O1b L2 (4.23): the coordinator's skip of an unchanged context also requires the watched source to be
 * unchanged. With only the watched source changed, both stores refresh, and progress refreshes as unchanged.
 * The runner is built with the coordinator's own seams, as WatchProgressSourceCoordinatorTest (composeApp) does.
 */
class WatchProgressSourceSkipTest {
    private data class Call(val store: String, val changed: Boolean)

    @Test
    fun aWatchedSourceChangeUnderAnEqualContextRefreshesWatched() = runTest {
        val calls = mutableListOf<Call>()
        var watchedChanges = false
        val runner = WatchProgressSourceTransitionRunner(
            invalidateCache = { _, _ -> },
            activateProgressSource = {},
            activateWatchedSource = {},
            activateProgressSourceFor = {},
            refreshProgress = { _, _, _, _ -> error("the context-bound refresh is set") },
            refreshWatched = { _, _, _ -> error("the context-bound refresh is set") },
            refreshProgressFor = { _, sourceChanged, _ -> calls += Call("progress", sourceChanged); true },
            activateWatchedSourceFor = { watchedChanges },
            refreshWatchedFor = { _, watchedSourceChanged, _, _ -> calls += Call("watched", watchedSourceChanged); true },
        )
        val context = WatchProgressSourceContext(
            profileId = 1,
            requestedSource = WatchProgressSource.NUVIO_SYNC,
            effectiveSource = WatchProgressSource.NUVIO_SYNC,
            isNuvioAuthenticated = true,
        )

        runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(listOf(Call("progress", false), Call("watched", false)), calls, "the first transition refreshes both")
        calls.clear()

        runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(emptyList(), calls, "an unchanged context with an unchanged watched source is skipped")
        // 4c-3 (P20): a skip forgets nothing, so a third equal transition is skipped too (an unconditional forget refreshes it).
        runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(emptyList(), calls, "a skip forgot the last success: the next equal transition refreshed")

        watchedChanges = true
        runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(listOf(Call("progress", false), Call("watched", true)), calls, "only the watched source changed: both refresh, progress as unchanged")
    }

    private val context = WatchProgressSourceContext(
        profileId = 1,
        requestedSource = WatchProgressSource.NUVIO_SYNC,
        effectiveSource = WatchProgressSource.NUVIO_SYNC,
        isNuvioAuthenticated = true,
    )

    /** A runner over the coordinator's seams: [applied] is the progress store's source, [watchedChanges] the watched activation's answer, [fail] the legs whose next refresh fails. */
    private class Harness {
        val calls = mutableListOf<String>()
        var applied: WatchProgressSource? = WatchProgressSource.NUVIO_SYNC
        var watchedChanges = false
        val fail = mutableSetOf<String>()
        val runner = WatchProgressSourceTransitionRunner(
            currentAppliedSource = { applied },
            invalidateCache = { _, _ -> },
            activateProgressSource = {},
            activateWatchedSource = {},
            activateProgressSourceFor = { applied = it.effectiveSource },
            refreshProgress = { _, _, _, _ -> error("the context-bound refresh is set") },
            refreshWatched = { _, _, _ -> error("the context-bound refresh is set") },
            refreshProgressFor = { _, _, _ -> calls += "progress"; !fail.remove("progress") },
            activateWatchedSourceFor = { watchedChanges.also { watchedChanges = false } },
            refreshWatchedFor = { _, _, _, _ -> calls += "watched"; !fail.remove("watched") },
        )
    }

    /**
     * O1b 4.24 P20 (3a3-3): a watched activation that repairs a misaligned source, then a failed watched fetch;
     * the next transition of the same context finds the sources aligned and must refresh both legs, not skip.
     */
    @Test
    fun aFailedWatchedRepairIsNotSkipped() = runTest {
        val h = Harness()
        h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        h.watchedChanges = true
        h.fail += "watched"
        h.calls.clear()
        val repair = h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(false, repair.watchedHistoryRefreshed, "the repair's watched fetch did not fail")
        h.calls.clear()

        h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(listOf("progress", "watched"), h.calls, "a failed watched repair was skipped at the next transition")
    }

    /** The progress half: a misaligned progress source is repaired by the activation, its fetch fails, and the next transition refreshes both. */
    @Test
    fun aFailedProgressRepairIsNotSkipped() = runTest {
        val h = Harness()
        h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        h.applied = WatchProgressSource.TRAKT
        h.fail += "progress"
        h.calls.clear()
        val repair = h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(false, repair.progressRefreshed, "the repair's progress fetch did not fail")
        h.calls.clear()

        h.runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(listOf("progress", "watched"), h.calls, "a failed progress repair was skipped at the next transition")
    }
}
