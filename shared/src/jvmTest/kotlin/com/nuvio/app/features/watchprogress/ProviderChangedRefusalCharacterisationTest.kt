package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.withLockDiagnosis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CHARACTERISATION (ownership spec O1a, 2026-12-16) of a known best-effort gap: a `providerChanged`
 * or `followedShows` publish whose owner section is rejected is dropped, and nothing retries it.
 *
 * `WatchProgressRepository`'s provider collector runs `WatchStateOwner.sectionCurrent("providerChanged") { publish() }`
 * (active provider) or `sectionCurrent("followedShows") { ... }` (inactive provider) and ignores the
 * `SectionResult`. While the identity phase is Applying or Closed, `CommitDecision` rejects the
 * section (`PhaseRejected`). The published state then stays behind for the right profile until the
 * next provider change or install. This test pins that behaviour:
 *  1. with the phase held non-Open, a provider change produces a logged `PhaseRejected` section
 *     (the log line is the deterministic observation, not a sleep);
 *  2. reopening the phase with NO further provider change publishes nothing, and the dropped change
 *     appears only together with a later, distinct provider change (the positive control). "Never"
 *     is shown by the view history recorded from before the seed: no view before the control's
 *     contains the dropped entry.
 *
 * THIS IS THE TEST THAT FLIPS when the planned republish-owed fix lands: after reopening, the
 * rejected publish is republished without a further provider change, and the "stays behind"
 * assertions here are inverted.
 *
 * Non-Open states are produced with `IdentityRuntime.setForTest`, the same hook `OwnerFixture.loadInApply`
 * uses (a drained Applying hold, and a window for Closed): a test hook, not a real apply/window path.
 * Entries use a per-run nonce so the provider StateFlow never deduplicates a seed against an earlier one.
 */
class ProviderChangedRefusalCharacterisationTest {
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private val nonce = "prp${System.nanoTime()}"
    private val logLines = Channel<String>(Channel.UNLIMITED)
    private var originalWriters: List<LogWriter>? = null
    private var originalAuth: TrackingAuthProvider? = null
    private var historyScope: CoroutineScope? = null

    private class FakeTraktAuth : TrackingAuthProvider {
        val flag = MutableStateFlow(true)
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = flag
        override fun ensureLoaded() = Unit
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("ProviderChangedRefusalCharacterisationTest")
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                logLines.trySend(message)
            }
        }
        originalWriters = Logger.config.logWriterList
        Logger.addLogWriter(writer)
    }

    @AfterTest
    fun tearDown() {
        try {
            historyScope?.cancel()
            originalWriters?.let { Logger.setLogWriters(it) }
            WatchProgressSourceCoordinator.clearLocalState()
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
            originalAuth?.let { TrackingProviderRegistry.register(it) }
            originalAuth = null
        } finally {
            try {
                WatchProgressRepository.syncAdapter = originalAdapter
                OwnerFixture.exit()
            } finally {
                PersistedSignInKeys.blank("ProviderChangedRefusalCharacterisationTest")
            }
        }
    }

    private fun series(show: String) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = show,
        parentMetaType = "series",
        videoId = "$show:1:1",
        title = show,
        seasonNumber = 1,
        episodeNumber = 1,
        lastPositionMs = 10_000L,
        durationMs = 100_000L,
        lastUpdatedEpochMs = 1_000L,
    )

    private fun viewShows(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId }

    private fun followed(): Set<String> = WatchProgressRepository.followedShows.value.mapTo(mutableSetOf()) { it.parentMetaId }

    private enum class Hold { Applying, Closed }

    /** The runtime as it was Open, so [reopen] puts it back exactly. */
    private lateinit var openState: BarrierState

    private fun hold(kind: Hold) {
        openState = IdentityRuntime.snapshot()
        check(openState.allReleased) { "the fixture must start Open: ${openState.phase}" }
        IdentityRuntime.setForTest(
            when (kind) {
                Hold.Applying -> openState.copy(
                    drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7),
                )
                Hold.Closed -> openState.copy(window = TransitionKind.ProfileSelect)
            },
        )
    }

    private fun reopen() {
        IdentityRuntime.setForTest(openState)
        assertTrue(IdentityRuntime.snapshot().allReleased)
    }

    private fun drainLogs() {
        while (logLines.tryReceive().isSuccess) Unit
    }

    /** Suspends until a log line starting with [prefix] arrives (the timeout is only a safety net). */
    private suspend fun awaitLog(prefix: String): String = withContext(Dispatchers.Default) {
        withTimeout(PersistWatcher.AWAIT_MS) {
            var line = logLines.receive()
            while (!line.startsWith(prefix)) line = logLines.receive()
            line
        }
    }

    /** Records the ids of every distinct view the owner publishes, from now on. */
    private fun recordViewHistory(): MutableList<Set<String>> {
        val history = java.util.Collections.synchronizedList(mutableListOf<Set<String>>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        historyScope = scope
        scope.launch { WatchStateOwner.view.collect { view -> history += view.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId } } }
        return history
    }

    private suspend fun <T> within(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withLockDiagnosis { withTimeout(PersistWatcher.AWAIT_MS) { block() } } }

    private suspend fun runActive(kind: Hold) {
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.TRAKT))
        val dropped = "tt-dropped-$nonce"
        val control = "tt-control-$nonce"
        val history = recordViewHistory()
        drainLogs()

        hold(kind)
        TraktProgressRepository.seedRemoteForTest(listOf(series(dropped)))
        val line = awaitLog("[WatchState] section providerChanged:")
        assertTrue("PhaseRejected" in line, "the collector's section was rejected, not run: $line")
        assertFalse(dropped in viewShows(), "nothing was published while the phase was closed")

        reopen()
        // No further provider change. A rejected section is not retried: the view stays without the entry.
        assertFalse(dropped in viewShows(), "reopening publishes nothing by itself")
        assertTrue(history.none { dropped in it }, "no view ever carried the dropped entry before the control: $history")

        // Positive control: a later distinct change. The seed carries both entries; a publish reads the
        // provider's current snapshot, so the dropped one appears only now, with the control.
        TraktProgressRepository.seedRemoteForTest(listOf(series(dropped), series(control)))
        val published = within { WatchStateOwner.view.first { v -> v.progress.entries.any { it.parentMetaId == control } } }
        val ids = published.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId }
        assertTrue(dropped in ids, "the dropped change is picked up by the next change: $ids")
        val firstWithControl = history.indexOfFirst { control in it }
        val firstWithDropped = history.indexOfFirst { dropped in it }
        assertTrue(firstWithControl >= 0 && firstWithDropped >= firstWithControl, "dropped appears with or after the control: $history")
    }

    @Test
    fun `active provider change under an Applying phase is rejected and dropped until the next change`() = runTest {
        runActive(Hold.Applying)
    }

    @Test
    fun `active provider change under a Closed phase is rejected and dropped until the next change`() = runTest {
        runActive(Hold.Closed)
    }

    @Test
    fun `inactive provider change under an Applying phase drops the followedShows publish until the next change`() = runTest {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(FakeTraktAuth())
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))
        assertEquals(WatchProgressSource.MDBLIST, WatchProgressRepository.activeSourceState.value)

        val warm = "tt-warm-$nonce"
        val dropped = "tt-dropped-$nonce"
        val control = "tt-control-$nonce"
        // Warm-up while Open: proves the inactive collector is subscribed and delivering, and lets the
        // connectedProviderIds collector's own followedShows publish (from the registration) settle.
        TraktProgressRepository.seedRemoteForTest(listOf(series(warm)))
        within { WatchProgressRepository.followedShows.first { list -> list.any { it.parentMetaId == warm } } }
        val seen = mutableListOf<Set<String>>()
        val historyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        this@ProviderChangedRefusalCharacterisationTest.historyScope = historyScope
        val history = java.util.Collections.synchronizedList(seen)
        historyScope.launch { WatchProgressRepository.followedShows.collect { list -> history += list.mapTo(mutableSetOf()) { it.parentMetaId } } }
        drainLogs()

        hold(Hold.Applying)
        TraktProgressRepository.seedRemoteForTest(listOf(series(dropped)))
        val line = awaitLog("[WatchState] section followedShows:")
        assertTrue("PhaseRejected" in line, "the collector's followedShows section was rejected: $line")
        assertFalse(dropped in followed(), "followedShows was not recomputed while the phase was closed")

        reopen()
        assertFalse(dropped in followed(), "reopening publishes nothing by itself")
        assertTrue(history.none { dropped in it }, "no followedShows value ever carried the dropped entry: $history")

        TraktProgressRepository.seedRemoteForTest(listOf(series(dropped), series(control)))
        val ids = within { WatchProgressRepository.followedShows.first { list -> list.any { it.parentMetaId == control } } }
            .mapTo(mutableSetOf()) { it.parentMetaId }
        assertTrue(dropped in ids, "the dropped change is picked up by the next change: $ids")
    }
}
