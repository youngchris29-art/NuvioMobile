package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.mdblist.MDBLIST_TEST_TIME
import com.nuvio.app.features.mdblist.MdbListItemType
import com.nuvio.app.features.mdblist.MdbListPlayback
import com.nuvio.app.features.mdblist.MdbListScrobbleService
import com.nuvio.app.features.mdblist.MdbListSyncTestHarness
import com.nuvio.app.features.mdblist.MdbListTrackingProgressProvider
import com.nuvio.app.features.mdblist.mdbListTestEpisodeMappings
import com.nuvio.app.features.mdblist.mdbListTestMovie
import com.nuvio.app.features.tracking.ProviderLabel
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Ownership spec O1a 2.6.2, "Cached rows first after a switch", conditions 1 and 4: the first
 * refresh after settle publishes the provider's cached rows before the network refresh, in the
 * pull's own apply section; a switch that moves the load before that apply drops it.
 *
 * Real MDBList provider over [MdbListSyncTestHarness]. The registered wrapper stands in for the
 * Applying phase, where a provider gives no label: it hands out no label until the refresh reaches
 * the availability check (the seam between activation's publish and the providerCached apply), so
 * activation publishes nothing and the providerCached apply is the only way the rows can appear.
 * Once labels are on, the wrapper answers with profile 1's label whatever slot is asked, so an
 * apply that was not bound to the pull's ticket would publish profile 1's rows under profile 2's
 * load. Its `refresh` holds on a gate and never touches the network.
 */
class ProviderCachedFirstTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val h = MdbListSyncTestHarness(scope)
    private val rig = ProviderOwnerRig()
    private lateinit var wrapper: CachedFirstProvider
    private lateinit var real: MdbListTrackingProgressProvider

    private class CachedFirstProvider(private val real: MdbListTrackingProgressProvider) : TrackingProgressProvider by real {
        @kotlin.concurrent.Volatile
        var labelsOn = false
        val refreshEntered = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()

        override fun captureLabel(slot: Int): ProviderLabel? = if (labelsOn) real.captureLabel(1) else null

        override suspend fun refresh(force: Boolean, sourceChanged: Boolean) {
            refreshEntered.complete(Unit)
            refreshGate.await()
        }
    }

    private fun playbackOf(n: Long) = MdbListPlayback(7L + n, MdbListItemType.MOVIE, mdbListTestMovie(n).media, 40f, MDBLIST_TEST_TIME)

    @BeforeTest
    fun setUp() {
        h.seed(h.snapshot().copy(watched = emptyList(), playback = listOf(playbackOf(1))), profileId = 1)
        h.seed(h.snapshot(accountId = 99).copy(watched = emptyList(), playback = listOf(playbackOf(2))), profileId = 2)
        rig.enter()
        com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered()
        val original = checkNotNull(TrackingProviderRegistry.progressProvider(TrackingProviderId.MDBLIST))
        real = MdbListTrackingProgressProvider(
            h.repository, MdbListScrobbleService(h.http.api, h.repository), mdbListTestEpisodeMappings(), h.http.store, h.activeProfile, {},
        )
        wrapper = CachedFirstProvider(real)
        rig.register(original, wrapper)
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchProgressRepository.providerAuthenticatedForTest = null
            wrapper.refreshGate.complete(Unit)
            rig.exit()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun <T> awaitReal(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(10_000) { block() } }

    private fun parentIds(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId }


    /**
     * Starts the refresh for slot 1 on a background coroutine. [atAvailabilityCheck] runs inside it,
     * after activation published and before the providerCached apply; it returns the view's parents
     * as the check saw them.
     */
    private fun startRefresh(atAvailabilityCheck: () -> Unit): Pair<kotlinx.coroutines.Deferred<Boolean>, CompletableDeferred<Set<String>>> {
        val seenAtCheck = CompletableDeferred<Set<String>>()
        WatchProgressRepository.providerAuthenticatedForTest = {
            if (!seenAtCheck.isCompleted) {
                seenAtCheck.complete(parentIds())
                atAvailabilityCheck()
            }
            true
        }
        val refresh = scope.async {
            WatchProgressRepository.refreshForSource(
                profileId = 1,
                source = WatchProgressSource.MDBLIST,
                sourceChanged = false,
                force = false,
            )
        }
        return refresh to seenAtCheck
    }

    @Test
    fun theCachedProviderRowsPublishBeforeTheNetworkRefreshFinishes() = runTest {
        h.switch(1, 42)
        h.awaitCollectorPublished("the switch to profile 1") { real.snapshot().entries.size } // BUG-282: not a self-load
        assertEquals(1, real.snapshot().entries.size, "the provider cache holds profile 1's row: ${h.repository.currentSnapshot()}")
        val (refresh, seenAtCheck) = startRefresh { wrapper.labelsOn = true }

        awaitReal { wrapper.refreshEntered.await() }
        assertEquals(emptySet(), awaitReal { seenAtCheck.await() }, "no label in the Applying phase, so activation published no provider rows")
        awaitReal { WatchStateOwner.view.first { v -> v.progress.entries.any { it.parentMetaId == "tt1" } } }
        assertEquals(setOf("tt1"), parentIds(), "the providerCached apply published the cached rows while refresh is still held")
        assertEquals(false, refresh.isCompleted, "the network refresh has not finished")

        wrapper.refreshGate.complete(Unit)
        awaitReal { refresh.await() }
        assertEquals(setOf("tt1"), parentIds())
    }

    @Test
    fun aSwitchBeforeTheCachedApplyDropsItAndPublishesNothing() = runTest {
        h.switch(1, 42)
        h.awaitCollectorPublished("the switch to profile 1") { real.snapshot().entries.size } // BUG-282: not a self-load
        assertEquals(1, real.snapshot().entries.size, "the provider cache holds profile 1's row: ${h.repository.currentSnapshot()}")
        val (refresh, seenAtCheck) = startRefresh {
            // The switch lands between the pull's ticket and its providerCached apply; labels come
            // on after it, as they do once the new load settles.
            rig.loadOwner(2)
            wrapper.labelsOn = true
        }

        awaitReal { wrapper.refreshEntered.await() }
        assertEquals(emptySet(), awaitReal { seenAtCheck.await() })
        assertEquals(emptySet(), parentIds(), "the apply bound to load 1's ticket was refused: none of profile 1's rows reach profile 2's view")

        wrapper.refreshGate.complete(Unit)
        // O1b L2 (4.23), WPR integration test (7): the dropped apply is not a refresh, and not a failure.
        assertEquals(false, awaitReal { refresh.await() }, "a refresh whose apply was dropped reports false")
        assertEquals(emptySet(), parentIds(), "the providerRefresh apply is refused too")
    }
}
