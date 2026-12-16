package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/*
 * Codex O1a round 4 #5: a source transition is bound to the load its context was built for
 * (W-12). The runner activates the context's source for that load and then refreshes. If the same
 * slot reloads between the coordinator's check and the activation, the activation is refused, but
 * the refresh must not then activate the old transition's source for the newer load.
 * The reload is injected at the runner's activation seam (no sleeps).
 */
class SourceTransitionLoadSeqTest {
    @AfterTest
    fun tearDown() = OwnerFixture.exit()

    private fun runner(reloadBeforeActivation: Boolean, staleSeq: Long) = WatchProgressSourceTransitionRunner(
        currentAppliedSource = { WatchProgressRepository.activeSourceState.value },
        invalidateCache = { _, _ -> },
        activateProgressSource = {},
        activateWatchedSource = {},
        activateProgressSourceFor = { context ->
            if (reloadBeforeActivation) OwnerFixture.loadInApply(1, transitionId = 2)
            WatchProgressRepository.activateSourceFor(staleSeq, context.effectiveSource)
        },
        refreshProgress = { _, _, _, _ -> error("the coordinator's wiring refreshes through refreshProgressFor") },
        refreshWatched = { _, _, _ -> true },
        // As WatchProgressSourceCoordinator wires it: the refresh carries the context's load seq.
        refreshProgressFor = { context, changed, force ->
            WatchProgressRepository.refreshForSource(context.profileId, context.effectiveSource, changed, force, context.loadSeq)
        },
    )

    private fun context(target: WatchProgressSource, seq: Long) =
        WatchProgressSourceContext(profileId = 1, requestedSource = target, effectiveSource = target, isNuvioAuthenticated = false, loadSeq = seq)

    @Test
    fun control_aTransitionForTheCurrentLoadActivatesItsSource() = runTest {
        OwnerFixture.enter(slot = 1)
        val before = WatchProgressRepository.activeSourceState.value
        val target = if (before == WatchProgressSource.TRAKT) WatchProgressSource.NUVIO_SYNC else WatchProgressSource.TRAKT
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        runner(reloadBeforeActivation = false, staleSeq = seq)
            .transition(context(target, seq), refreshIfUnchanged = true, forceSnapshot = false)
        assertEquals(target, WatchProgressRepository.activeSourceState.value)
    }

    @Test
    fun aTransitionForAnEarlierLoadActivatesNothingForTheNewerLoad() = runTest {
        OwnerFixture.enter(slot = 1)
        val before = WatchProgressRepository.activeSourceState.value
        val target = if (before == WatchProgressSource.TRAKT) WatchProgressSource.NUVIO_SYNC else WatchProgressSource.TRAKT
        val staleSeq = checkNotNull(WatchStateOwner.loadedSeq())
        runner(reloadBeforeActivation = true, staleSeq = staleSeq)
            .transition(context(target, staleSeq), refreshIfUnchanged = true, forceSnapshot = false)
        assertNotEquals(staleSeq, WatchStateOwner.loadedSeq(), "the slot reloaded")
        assertEquals(before, WatchProgressRepository.activeSourceState.value, "the earlier load's source leaked into the newer load")
    }
}
