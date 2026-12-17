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
 * O1s K-T3 (spec 2, K1; formerly the O1a characterisation of the dropped publish, now flipped into the
 * fix's test): a `providerChanged` or `followedShows` publish whose owner section is refused is an
 * owner-held debt, and the return to `Open` republishes it with NO further provider change.
 *
 * `WatchProgressRepository`'s provider collector runs `WatchStateOwner.sectionCurrentOrOwe` with
 * `Publication.Progress` (active provider) or `Publication.FollowedShows` (inactive provider). While the
 * identity phase is Applying or Closed, `CommitDecision` rejects the section (`PhaseRejected`), and the
 * owner records the publication as owed in the same commit lock hold. The driver's `IdentityGate.state`
 * collector drains it when the phase is `Open` again (trigger OpenReturned). This test pins:
 *  1. with the phase held non-Open, a provider change produces a logged `PhaseRejected` section and an
 *     `owed` line (the log lines are the deterministic observation, not a sleep), and nothing is published;
 *  2. reopening the phase, with no further provider change (the provider's version is unchanged), drains
 *     the debt: the `owed drained … by=OpenReturned` line is awaited, and then the view (active) or
 *     `followedShows` (inactive) carries the entry that was refused. The view history recorded from before
 *     the seed shows no value carried it before the reopen.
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

    /** The runtime as it was Open, so [reopen] puts it back (with the next epoch). */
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

    /**
     * Back to Open as the barrier's own settle does it: the epoch moves on with the release of the last
     * hold (BarrierModel `settle`), so the published Open state differs from the one before the hold and
     * the driver's `IdentityGate.state` collector sees it even if it never ran during the hold.
     */
    private fun reopen() {
        IdentityRuntime.setForTest(openState.copy(epoch = openState.epoch.next()))
        assertTrue(IdentityRuntime.snapshot().allReleased)
    }

    /**
     * An admitted section: drains (SectionAdmitted) any debt an earlier test left in the process-wide owner,
     * so this test's refusal is the one that logs `owed` (the line is written only when the debt is new).
     */
    private fun settle() {
        assertTrue(WatchStateOwner.sectionCurrent("settle") {} is com.nuvio.app.features.watchstate.SectionResult.Done)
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
        settle()
        val dropped = "tt-dropped-$nonce"
        val history = recordViewHistory()
        drainLogs()

        hold(kind)
        TraktProgressRepository.seedRemoteForTest(listOf(series(dropped)))
        val line = awaitLog("[WatchState] section providerChanged:")
        assertTrue("PhaseRejected" in line, "the collector's section was rejected, not run: $line")
        val owed = awaitLog("[WatchState] owed Progress")
        assertTrue("PhaseRejected" in owed, "the refusal was recorded as a debt: $owed")
        assertFalse(dropped in viewShows(), "nothing was published while the phase was closed")
        assertTrue(history.none { dropped in it }, "no view carried the refused entry while the phase was closed: $history")
        val providerVersion = TraktProgressRepository.uiState.value.version

        reopen()
        // No further provider change: the return to Open drains the debt and republishes.
        val drained = awaitLog("[WatchState] owed drained Progress by=")
        assertTrue(drained.endsWith("by=OpenReturned"), "the return to Open drained it: $drained")
        assertTrue(dropped in viewShows(), "the refused entry is republished: ${viewShows()}")
        assertEquals(providerVersion, TraktProgressRepository.uiState.value.version, "no further provider change was made")
    }

    @Test
    fun `active provider change refused under an Applying phase is republished when the phase returns to Open`() = runTest {
        runActive(Hold.Applying)
    }

    @Test
    fun `active provider change refused under a Closed phase is republished when the phase returns to Open`() = runTest {
        runActive(Hold.Closed)
    }

    @Test
    fun `inactive provider change refused under an Applying phase recomputes followedShows when the phase returns to Open`() = runTest {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(FakeTraktAuth())
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))
        assertEquals(WatchProgressSource.MDBLIST, WatchProgressRepository.activeSourceState.value)
        settle()

        val warm = "tt-warm-$nonce"
        val dropped = "tt-dropped-$nonce"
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
        val owed = awaitLog("[WatchState] owed FollowedShows")
        assertTrue("PhaseRejected" in owed, "the refusal was recorded as a debt: $owed")
        assertFalse(dropped in followed(), "followedShows was not recomputed while the phase was closed")
        assertTrue(history.none { dropped in it }, "no followedShows value carried the refused entry while closed: $history")
        val providerVersion = TraktProgressRepository.uiState.value.version

        reopen()
        val drained = awaitLog("[WatchState] owed drained FollowedShows by=")
        assertTrue(drained.endsWith("by=OpenReturned"), "the return to Open drained it: $drained")
        val ids = within { WatchProgressRepository.followedShows.first { list -> list.any { it.parentMetaId == dropped } } }
            .mapTo(mutableSetOf()) { it.parentMetaId }
        assertTrue(dropped in ids, "followedShows is recomputed with the refused entry: $ids")
        assertEquals(providerVersion, TraktProgressRepository.uiState.value.version, "no further provider change was made")
    }
}
