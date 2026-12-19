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
            refreshWatchedFor = { _, watchedSourceChanged, _ -> calls += Call("watched", watchedSourceChanged); true },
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

        watchedChanges = true
        runner.transition(context = context, refreshIfUnchanged = false, forceSnapshot = false)
        assertEquals(listOf(Call("progress", false), Call("watched", true)), calls, "only the watched source changed: both refresh, progress as unchanged")
    }
}
