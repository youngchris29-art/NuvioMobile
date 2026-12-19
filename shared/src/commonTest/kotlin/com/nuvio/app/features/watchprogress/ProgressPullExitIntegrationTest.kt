package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.DrainEnd
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProgressSnapshot
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.ProgressDeltaEvent
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1b L2 (4.23), 2b-1, 2b-2 and 2b3-1: what a barrier-mode progress pull reports (`ProgressPullExit`), through
 * the real repository paths. A refusal is driven by real barrier steps (Begin, a settled drain into
 * `Applying`), whose departure owes the store; an apply that applies nothing returns to the same load, and the
 * driver's owed pull then runs once. "A failure is recorded" is read as `pullCovered(Progress)` false outside
 * `Open` (a recorded failure of the loaded seq is the only thing that uncovers a store there).
 */
class ProgressPullExitIntegrationTest {
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter = WatchProgressRepository.syncAdapter
    private var original: TrackingProgressProvider? = null

    /** The driver's owed pulls; once [armed], each runs a real forced refresh of the active source and counts. */
    @Volatile private var armed = false
    @Volatile private var owedRuns = 0
    @Volatile private var owedSource = WatchProgressSource.NUVIO_SYNC

    /**
     * The registered MDBList provider (registered once, unlike Trakt's, which every refresh re-registers),
     * with its fetch replaced: no network, the outcome and a hold set by the test.
     */
    private inner class ControlledProvider(real: TrackingProgressProvider) : TrackingProgressProvider by real {
        @Volatile var error: String? = null
        @Volatile var duringRefresh: () -> Unit = {}

        override suspend fun refresh(force: Boolean, sourceChanged: Boolean) = duringRefresh()
        override fun snapshot(): TrackingProgressSnapshot = TrackingProgressSnapshot(hasLoadedRemoteProgress = true, errorMessage = error)
    }

    private lateinit var provider: ControlledProvider

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("ProgressPullExitIntegrationTest")
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        WatchProgressRepository.metaFetcher = { _, _ -> null }
        OwnerFixture.enter(entries = listOf(sweepEntry("tt-a")), owedPull = {
            if (armed) {
                owedRuns += 1
                WatchProgressRepository.refreshForSource(1, owedSource, sourceChanged = false, force = true)
            }
        })
        WatchProgressRepository.providerAuthenticatedForTest = { true }
        ensureTrackingProvidersRegistered()
        val real = checkNotNull(TrackingProviderRegistry.progressProvider(TrackingProviderId.MDBLIST))
        original = real
        provider = ControlledProvider(real)
        TrackingProviderRegistry.registerProgressProvider(provider)
    }

    @AfterTest
    fun tearDown() {
        try {
            armed = false
            original?.let(TrackingProviderRegistry::registerProgressProvider)
            WatchProgressRepository.providerAuthenticatedForTest = null
            WatchProgressRepository.nuvioSignedInForTest = null
            WatchProgressRepository.resetMetaFetcherForTest()
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            try {
                WatchProgressRepository.syncAdapter = originalAdapter
                OwnerFixture.exit()
            } finally {
                PersistedSignInKeys.blank("ProgressPullExitIntegrationTest")
            }
        }
    }

    private suspend fun refresh(source: WatchProgressSource, force: Boolean = true) =
        WatchProgressRepository.refreshForSource(1, source, sourceChanged = false, force = force)

    private fun owed() = WatchStateOwner.isPullOwed(OwnedStoreId.Progress)

    private fun covered() = WatchStateOwner.pullCovered(OwnedStoreId.Progress)

    /** Outside `Open` (a probe that raises no departure): whether a failure of the loaded seq is recorded. */
    private fun failureRecorded(): Boolean {
        OwnerFixture.applying()
        try {
            return !covered()
        } finally {
            OwnerFixture.reopen()
        }
    }

    /** A real profile select's Begin and a settled drain: the phase is `Applying`, and the departure owes the store. */
    private fun closeIntoApplying() {
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        assertIs<IdentityPhase.Applying>(IdentityRuntime.snapshot().phase)
    }

    /** The apply applies nothing and the barrier returns to the same load; the driver's owed pull runs once. */
    private suspend fun returnAndAwaitOnePull(source: WatchProgressSource) {
        owedSource = source
        armed = true
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1, applied = false))
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase)
        awaitCondition("the return pulled progress") { owedRuns >= 1 && !owed() }
        awaitCondition("the owner's pull jobs ended") { WatchStateOwner.pullJobsInFlightForTest() == 0 }
        assertEquals(1, owedRuns, "pulled exactly once at the return")
    }

    private suspend fun awaitCondition(what: String, condition: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!condition()) delay(5) }
        assertTrue(condition(), what)
    }

    private fun bumpProgressSource() {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        WatchStateOwner.section(Binding.Load(seq), "test.sourceChanged") { WatchStateOwner.bumpSourceGenerationLocked("test", OwnedStoreId.Progress) }
    }

    /** (1), 2b-1: a provider refresh ending with an error after an earlier mark of the seq is not marked and records its failure. */
    @Test
    fun aProviderErrorAfterAnEarlierMarkIsNotMarkedAndRecordsTheFailure() = runTest {
        assertTrue(refresh(WatchProgressSource.MDBLIST), "the first refresh applies")
        assertFalse(owed())
        provider.error = "boom"
        assertFalse(refresh(WatchProgressSource.MDBLIST))
        assertTrue(failureRecorded(), "the failure is recorded, so pullCovered(Progress) is false outside Open")
    }

    /** (2), 2b-2: a delta page refused by the phase after an earlier mark: false, no failure, owed, pulled once at the return. */
    @Test
    fun aDeltaPageRefusedByThePhaseIsNotAFailureAndIsPulledAtTheReturn() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        adapter.cursor = 3L
        assertTrue(refresh(WatchProgressSource.NUVIO_SYNC, force = false), "deltaInit applies and marks")
        assertFalse(owed())
        adapter.deltaPages.trySend(
            listOf(
                ProgressDeltaEvent(
                    eventId = 4L, operation = "upsert", progressKey = sweepEntry("tt-delta").resolvedProgressKey(),
                    contentId = "tt-delta", contentType = "movie", videoId = "tt-delta",
                    position = 40_000L, duration = 120_000L, lastWatched = 6_000L,
                ),
            ),
        )
        val gate = CompletableDeferred<Unit>()
        adapter.deltaGate = gate
        val page = async(Dispatchers.Default) { refresh(WatchProgressSource.NUVIO_SYNC, force = false) }
        awaitReceive(adapter.deltaStarted)
        closeIntoApplying()
        gate.complete(Unit)
        assertFalse(page.await(), "the refused page is not a refresh")
        assertTrue(covered(), "no failure is recorded")
        assertTrue(owed(), "the departure owes progress")
        adapter.deltaGate = null
        returnAndAwaitOnePull(WatchProgressSource.NUVIO_SYNC)
    }

    /**
     * The delta fallback: a page fetch throws, the pull falls back to a full pull whose snapshot apply marks,
     * and the exit is `Applied` (a wrong `markRan` would turn this good refresh into "not refreshed").
     */
    @Test
    fun aDeltaPageFetchThatThrowsFallsBackToAFullPullThatIsApplied() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        adapter.cursor = 3L
        assertTrue(refresh(WatchProgressSource.NUVIO_SYNC, force = false), "deltaInit applies and marks")
        adapter.deltaGate = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("test: the page fetch fails")) }
        assertTrue(refresh(WatchProgressSource.NUVIO_SYNC, force = false), "the fallback full pull is a refresh")
        adapter.deltaGate = null
        assertFalse(owed())
        assertFalse(failureRecorded())
    }

    /**
     * (3): the local source's apply refused by the phase, after an earlier mark of the seq: false, no failure,
     * pulled exactly once at the return. Round 3 (3c-5): for progress a phase refusal raises no debt of its own
     * (WatchStateOwner `observerApply`, :403-409, applies `Refused` for the watched observer only; `applyTicket`,
     * :412-446, returns `Dropped(phaseRefused = true)` and raises nothing). The departure owes the store, so
     * "owed by the refusal" has no failing test for progress, and this test does not assert it.
     */
    @Test
    fun aRefusedLocalSourceIsNotAFailureAndIsPulledAtTheReturn() = runTest {
        var close: (() -> Unit)? = null
        WatchProgressRepository.nuvioSignedInForTest = {
            close?.also { close = null }?.invoke()
            false
        }
        assertTrue(refresh(WatchProgressSource.NUVIO_SYNC), "the first local refresh applies and marks")
        assertFalse(owed(), "the first local refresh did not mark")
        close = { closeIntoApplying() }
        assertFalse(refresh(WatchProgressSource.NUVIO_SYNC))
        assertTrue(covered(), "no failure is recorded")
        returnAndAwaitOnePull(WatchProgressSource.NUVIO_SYNC)
    }

    /** (4): a refresh asked while the phase is closed, after an earlier mark: refused before its ticket, false, owed, pulled at the return. */
    @Test
    fun aRefreshAskedWhileClosedIsOwedAndPulledAtTheReturn() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { false }
        assertTrue(refresh(WatchProgressSource.NUVIO_SYNC))
        assertFalse(owed())
        closeIntoApplying()
        assertFalse(refresh(WatchProgressSource.NUVIO_SYNC))
        assertTrue(covered(), "no failure is recorded")
        assertTrue(owed())
        returnAndAwaitOnePull(WatchProgressSource.NUVIO_SYNC)
    }

    /**
     * (5): a stale-load drop (the load moves during the provider fetch): false (the absent record's
     * `NotApplied` default). Round 3 (3c-5): it asserts no failure state: the new load cannot hold a failure
     * of the old seq (the owner refuses a failure of a seq that is not loaded) and this exit never reaches
     * `ProgressPullExit.decide`, so such a check could not fail. "Not a failure" on this path has no failing test.
     */
    @Test
    fun aStaleLoadDropIsNotRefreshedAndNotAFailure() = runTest {
        provider.duringRefresh = { OwnerFixture.loadInApply(1) }
        assertFalse(refresh(WatchProgressSource.MDBLIST), "a stale-load drop read as a refresh")
        provider.duringRefresh = {}
    }

    /** (5), the source twin: the progress source changes during the provider fetch: false, and no failure is recorded. */
    @Test
    fun aChangedSourceDropIsNotRefreshedAndNotAFailure() = runTest {
        assertTrue(refresh(WatchProgressSource.MDBLIST))
        provider.duringRefresh = { bumpProgressSource() }
        assertFalse(refresh(WatchProgressSource.MDBLIST))
        provider.duringRefresh = {}
        assertFalse(failureRecorded(), "a dropped apply is not a failed fetch")
    }

    /** (6): base mode returns the helper's own Boolean, as at the tip. */
    @Test
    fun baseModeReturnsTheHelpersBoolean() = runTest {
        IdentityGate.barrierMode = false
        try {
            assertTrue(refresh(WatchProgressSource.MDBLIST))
            provider.error = "boom"
            assertFalse(refresh(WatchProgressSource.MDBLIST))
        } finally {
            IdentityGate.barrierMode = true
        }
    }

    /** (8), 2b3-1: a provider apply refused by the phase with a healthy snapshot, after an earlier mark: false, no failure, owed, pulled at the return. */
    @Test
    fun aRefusedProviderApplyWithAHealthySnapshotIsOwedAndPulledAtTheReturn() = runTest {
        assertTrue(refresh(WatchProgressSource.MDBLIST))
        assertFalse(owed())
        provider.duringRefresh = { closeIntoApplying() }
        assertFalse(refresh(WatchProgressSource.MDBLIST), "the refused apply is not a refresh")
        provider.duringRefresh = {}
        assertTrue(covered(), "no failure is recorded")
        assertTrue(owed(), "the departure owes progress")
        returnAndAwaitOnePull(WatchProgressSource.MDBLIST)
    }
}
