package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.Publication
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.withLockDiagnosis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1s K-T2 (spec 2, K1; spec 3, "Races considered") and the seam half of K-T7: the real owner and the
 * real WatchProgressRepository collectors over [OwnerFixture]. A refused collector publication is an
 * owner-held debt (`WatchStateOwner.sectionCurrentOrOwe`), recorded in the commit lock hold that
 * refused it and drained by the trigger its outcome meets.
 *
 * Observation is by the owner's log lines (`[WatchState] owed <Publication> …` when recorded,
 * `[WatchState] owed drained <Publication> by=<Trigger>` when drained), which are written on the thread
 * that records or drains, plus the published view and `followedShows`. Phases are set with
 * `IdentityRuntime.setForTest` (as `OwnerFixture.loadInApply` does).
 *
 * Holds used, none of them a production hook:
 *  - the commit lock held by the test thread (a reentrant JVM monitor); another thread waiting for it is
 *    read with `ThreadMXBean` (BLOCKED on that monitor, with the waiting method on its stack);
 *  - `Dispatchers.Default` starved (one blocked task per worker), which holds every collector at once.
 * Under starvation the debt is recorded, or a FollowedShows section run, from the test thread through the
 * same entry the collector calls (`sectionCurrentOrOwe`), with WatchProgressRepository's own private
 * `publish` / `publishFollowedShows` (reflection) as the publisher.
 *
 * Each test starts with an admitted section ("settle"), which drains any debt an earlier test left in
 * the process-wide owner (`WatchStateOwner.resetForTest` does not clear the owed set).
 */
class OwedPublicationSeamTest {
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private val nonce = "ops${System.nanoTime()}"
    private val logLines = Channel<String>(Channel.UNLIMITED)
    private var originalWriters: List<LogWriter>? = null
    private var originalAuth: TrackingAuthProvider? = null
    private var originalProfiles: ProfileState? = null
    private var starveRelease: CountDownLatch? = null

    /** One permit per recompute of `followedShows` (the production probe; O1b (B) left `ensureLoaded` out of it). */
    private val recomputes = java.util.concurrent.Semaphore(0)

    private class FakeTraktAuth(initial: Boolean) : TrackingAuthProvider {
        val flag = MutableStateFlow(initial)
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
        PersistedSignInKeys.blank("OwedPublicationSeamTest")
        WatchProgressRepository.followedShowsRecomputedForTest = { recomputes.release() }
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
        unstarve()
        WatchProgressRepository.followedShowsRecomputedForTest = null
        try {
            originalWriters?.let { Logger.setLogWriters(it) }
            originalProfiles?.let { ProfileRepository.setStateForTest(it) }
            originalProfiles = null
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
                PersistedSignInKeys.blank("OwedPublicationSeamTest")
            }
        }
    }

    // ------------------------------------------------------------------------------------ helpers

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

    private fun installTraktAuth(fake: FakeTraktAuth) {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(fake)
    }

    /** The owner loaded for slot 1 with [source] active, any earlier debt drained, the log channel empty. */
    private fun enter(source: WatchProgressSource) {
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, source))
        assertEquals(source, WatchProgressRepository.activeSourceState.value)
        settle()
    }

    /** An admitted section: drains whatever is owed (SectionAdmitted), then empties the log channel. */
    private fun settle() {
        assertIs<SectionResult.Done<*>>(WatchStateOwner.sectionCurrent("settle") {})
        drainDefault(rounds = 3)
        drainLogs()
    }

    /** The runtime as it was Open, so [reopen] puts it back (with the next epoch). */
    private lateinit var openState: BarrierState

    private fun holdApplying() {
        openState = IdentityRuntime.snapshot()
        check(openState.allReleased) { "the fixture must start Open: ${openState.phase}" }
        IdentityRuntime.setForTest(
            openState.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7)),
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

    /** Polls [condition] from this thread until it holds (the timeout is only a safety net). */
    private fun awaitView(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + PersistWatcher.AWAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out: $what" }
            Thread.sleep(2)
        }
    }

    private fun drainLogs() {
        while (logLines.tryReceive().isSuccess) Unit
    }

    /** The lines logged so far, without waiting (lines are written on the thread that logs). */
    private fun loggedNow(): List<String> = buildList {
        while (true) add(logLines.tryReceive().getOrNull() ?: break)
    }

    /** Suspends until a log line starting with [prefix] arrives (the timeout is only a safety net). */
    private fun awaitLog(prefix: String): String = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(PersistWatcher.AWAIT_MS) {
                var line = logLines.receive()
                while (!line.startsWith(prefix)) line = logLines.receive()
                line
            }
        }
    }

    private fun <T> within(block: suspend () -> T): T = runBlocking {
        withContext(Dispatchers.Default) { withLockDiagnosis { withTimeout(PersistWatcher.AWAIT_MS) { block() } } }
    }

    private fun defaultWorkers(): Int =
        System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
            ?: maxOf(2, Runtime.getRuntime().availableProcessors())

    /** Runs `rounds` rounds of one trivial task per Default worker and waits for each round from this thread. */
    private fun drainDefault(rounds: Int) {
        val workers = defaultWorkers()
        repeat(rounds) {
            val done = CountDownLatch(workers)
            repeat(workers) { CoroutineScope(Dispatchers.Default).launch { done.countDown() } }
            assertTrue(done.await(10, TimeUnit.SECONDS), "Default did not drain")
        }
    }

    private fun starve() {
        val workers = defaultWorkers()
        val release = CountDownLatch(1)
        starveRelease = release
        val started = CountDownLatch(workers)
        repeat(workers) {
            CoroutineScope(Dispatchers.Default).launch {
                started.countDown()
                release.await()
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "could not occupy all $workers Default workers")
    }

    private fun unstarve() {
        starveRelease?.countDown()
        starveRelease = null
    }

    /** Waits until some thread is BLOCKED entering the commit lock with [method] on its stack. */
    private fun awaitCommitWaiter(method: String) {
        val bean = ManagementFactory.getThreadMXBean()
        val commit = System.identityHashCode(IdentityLocks.commit)
        val deadline = System.currentTimeMillis() + PersistWatcher.AWAIT_MS
        while (true) {
            val waiting = bean.dumpAllThreads(false, false).any { info ->
                info.threadState == Thread.State.BLOCKED &&
                    info.lockInfo?.identityHashCode == commit &&
                    info.stackTrace.any { it.methodName == method }
            }
            if (waiting) return
            check(System.currentTimeMillis() < deadline) { "no thread waited for the commit lock in $method" }
            Thread.sleep(2)
        }
    }

    /** WatchProgressRepository's own private publisher [name] (`publish` or `publishFollowedShows`). */
    private fun repositoryPublisher(name: String): () -> Unit {
        val method = WatchProgressRepository::class.java.getDeclaredMethod(name).apply { isAccessible = true }
        return { method.invoke(WatchProgressRepository) }
    }

    /** The owner reads the active row from ProfileRepository (the ActiveRowChanged trigger's source). */
    private fun followProfileRepository() {
        originalProfiles = ProfileRepository.state.value
        ProfileRepository.setStateForTest(OwnerFixture.profiles)
        WatchStateOwner.profileState = { ProfileRepository.state.value }
    }

    // ------------------------------------------------------- each collector: refused while applying

    @Test
    fun theProgressCollectorsRefusalWhileAWindowAppliesDrainsAtTheReturnToOpen() {
        enter(WatchProgressSource.TRAKT)
        val show = "tt-progress-$nonce"
        holdApplying()
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        assertTrue("PhaseRejected" in awaitLog("[WatchState] owed Progress"))
        assertFalse(show in viewShows())

        reopen()
        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=OpenReturned"))
        assertTrue(show in viewShows(), "republished: ${viewShows()}")
    }

    @Test
    fun theInactiveProviderCollectorsRefusalWhileAWindowAppliesDrainsAtTheReturnToOpen() {
        installTraktAuth(FakeTraktAuth(initial = true))
        enter(WatchProgressSource.MDBLIST)
        val show = "tt-inactive-$nonce"
        holdApplying()
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        assertTrue("PhaseRejected" in awaitLog("[WatchState] owed FollowedShows"))
        assertFalse(show in followed())

        reopen()
        assertTrue(awaitLog("[WatchState] owed drained FollowedShows by=").endsWith("by=OpenReturned"))
        assertTrue(show in followed(), "recomputed: ${followed()}")
    }

    @Test
    fun theConnectedProvidersCollectorsRefusalWhileAWindowAppliesDrainsAtTheReturnToOpen() {
        val fake = FakeTraktAuth(initial = false)
        installTraktAuth(fake)
        enter(WatchProgressSource.MDBLIST)
        val show = "tt-connected-$nonce"
        // Trakt holds the row but is not connected: the recompute this seed causes leaves it out.
        recomputes.drainPermits()
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "the seed's own recompute ran")
        drainDefault(rounds = 3)
        assertFalse(show in followed())
        drainLogs()

        holdApplying()
        drainDefault(rounds = 3)
        fake.flag.value = true // connectedProviderIds changes; the registry collector's section is refused
        assertTrue("PhaseRejected" in awaitLog("[WatchState] section followedShows:"))
        assertTrue("PhaseRejected" in awaitLog("[WatchState] owed FollowedShows"))
        assertFalse(show in followed())

        reopen()
        assertTrue(awaitLog("[WatchState] owed drained FollowedShows by=").endsWith("by=OpenReturned"))
        assertTrue(show in followed(), "recomputed with the newly connected provider: ${followed()}")
    }

    // ------------------------------------------------------------- the refusal racing the Open collector

    /** Order A: the refusal is recorded first; the Open collector then waits for the commit lock and drains. */
    @Test
    fun aRefusalRecordedBeforeTheOpenCollectorTakesTheLockIsDrainedWhenItDoes() {
        enter(WatchProgressSource.TRAKT)
        val show = "tt-order-a-$nonce"
        holdApplying()
        drainDefault(rounds = 3) // the driver has seen the Applying phase
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        awaitLog("[WatchState] owed Progress")

        IdentityLocks.withCommit {
            reopen()
            awaitCommitWaiter("runOwedPullIfNeeded") // the Open collector, held entering the lock
            assertFalse(show in viewShows(), "not drained while the collector is held")
            assertTrue(loggedNow().none { it.startsWith("[WatchState] owed drained") })
        }
        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=OpenReturned"))
        assertTrue(show in viewShows(), "republished: ${viewShows()}")
    }

    /**
     * Order B: the collector's section waits for the commit lock while the phase is still Applying; the
     * phase returns to Open and the Open collector waits too; then both run, in either order. The section
     * is decided against Open in its own hold, so nothing is owed, and the publish runs.
     */
    @Test
    fun aRefusalDecidedAfterTheReturnToOpenIsNotOwedAndPublishes() {
        enter(WatchProgressSource.TRAKT)
        // Code review round 2 (2c-10): as in the Held test below, one known emission, awaited by its own
        // published row, puts every earlier providerChanged emission behind us, so none is refused inside
        // the Applying window and logs the lines this test's last checks reject.
        val sync = "tt-order-b-sync-$nonce"
        TraktProgressRepository.seedRemoteForTest(listOf(series(sync)))
        awaitView("the known emission's providerChanged section published") { sync in viewShows() }
        drainLogs()
        val show = "tt-order-b-$nonce"
        holdApplying()
        drainDefault(rounds = 3) // the driver has seen the Applying phase
        IdentityLocks.withCommit {
            TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
            awaitCommitWaiter("sectionCurrentOrOwe") // the provider collector, held before its decision
            reopen()
            awaitCommitWaiter("runOwedPullIfNeeded") // the Open collector, held too
        }
        within { WatchStateOwner.view.first { v -> v.progress.entries.any { it.parentMetaId == show } } }
        drainDefault(rounds = 3)
        val lines = loggedNow()
        assertTrue(lines.none { it.startsWith("[WatchState] owed Progress") }, "nothing was owed: $lines")
        assertTrue(lines.none { it.startsWith("[WatchState] section providerChanged:") }, "the section was admitted: $lines")
    }

    // ------------------------------------------------------------------- NoActiveProfile, ActiveRowChanged

    @Test
    fun aNoActiveProfileRefusalInOpenDrainsWhenTheActiveRowReturnsWithoutAnInstall() {
        enter(WatchProgressSource.TRAKT)
        followProfileRepository()
        settle()
        val installed = WatchStateOwner.installedSeq.value
        val show = "tt-no-active-$nonce"

        ProfileRepository.setStateForTest(OwnerFixture.profiles.copy(activeProfile = null))
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        val owed = awaitLog("[WatchState] owed Progress")
        assertTrue("NoActiveProfile" in owed, owed)
        assertFalse(show in viewShows())

        ProfileRepository.setStateForTest(OwnerFixture.profiles)
        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=ActiveRowChanged"))
        assertTrue(show in viewShows(), "republished: ${viewShows()}")
        assertEquals(installed, WatchStateOwner.installedSeq.value, "no install ran")
    }

    /**
     * K-T7's seam half: the active row is removed and restored while the ActiveRowChanged collector is held
     * (Default starved), with a NoActiveProfile debt recorded in between and no install. The collector
     * resumes on the restored row only (A, none, A conflated), whose revision it has not seen, and drains.
     */
    @Test
    fun anActiveRowRemovedAndRestoredWhileTheCollectorIsHeldDrainsTheDebtWhenItResumes() {
        enter(WatchProgressSource.TRAKT)
        followProfileRepository()
        settle()
        val installed = WatchStateOwner.installedSeq.value
        val revision = ProfileRepository.state.value.activeRowRevision

        starve()
        ProfileRepository.setStateForTest(OwnerFixture.profiles.copy(activeProfile = null))
        val refused = WatchStateOwner.sectionCurrentOrOwe("providerChanged", Publication.Progress, repositoryPublisher("publish"))
        assertEquals(SectionResult.Refused(com.nuvio.app.features.watchstate.rules.AdmissionReason.NoActiveProfile), refused)
        ProfileRepository.setStateForTest(OwnerFixture.profiles)
        assertEquals(revision + 2, ProfileRepository.state.value.activeRowRevision, "A, none, A: two revisions")
        assertTrue(loggedNow().none { it.startsWith("[WatchState] owed drained") }, "held: nothing drained yet")
        unstarve()

        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=ActiveRowChanged"))
        assertEquals(installed, WatchStateOwner.installedSeq.value, "no install ran")
    }

    /**
     * The conflated return to Open (spec 4.2, K1 invariant): OpenReturned relies on every return to Open
     * being a new public value (the settle's epoch bump, and on a B3a return `releases`, identity spec
     * revision 55). This test takes the epoch-bumping return. The `IdentityGate.state` collector is held (Default
     * starved) across Open(e), Applying, Open(e+1); the debt is recorded while Applying. The collector
     * resumes on Open(e+1) only, never having seen Applying, and drains it because the epoch differs.
     */
    @Test
    fun aDebtRecordedWhileTheOpenCollectorIsHeldAcrossACloseAndReopenDrainsByOpenReturned() {
        enter(WatchProgressSource.TRAKT)
        val installed = WatchStateOwner.installedSeq.value
        val before = IdentityRuntime.snapshot()

        starve()
        holdApplying()
        val refused = WatchStateOwner.sectionCurrentOrOwe("providerChanged", Publication.Progress, repositoryPublisher("publish"))
        assertEquals(SectionResult.PhaseRejected(com.nuvio.app.core.identity.RejectReason.WritesClosed), refused)
        reopen()
        assertEquals(before.epoch.next(), IdentityRuntime.snapshot().epoch, "Open(e) -> Applying -> Open(e+1)")
        assertTrue(loggedNow().none { it.startsWith("[WatchState] owed drained") }, "held: nothing drained yet")
        unstarve()

        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=OpenReturned"))
        assertEquals(installed, WatchStateOwner.installedSeq.value, "no install ran")
    }

    // ------------------------------------------------------------------------------------------- Held

    /**
     * A refusal while the slot is Held (A1, `NotLoaded`) is owed across the reload. The load step runs only
     * inside an apply (phase Applying or Closed: `reserveLocked` refuses any other), so the install drains
     * nothing; the apply's return to Open drains the debt (spec 4.2, K1).
     */
    @Test
    fun aRefusalWhileTheSlotIsHeldIsStillOwedAfterTheInstallAndDrainsWhenTheApplyReturnsToOpen() {
        enter(WatchProgressSource.TRAKT)
        // The providerChanged collector handles Trakt's emissions in order, and the first section to see
        // the replaced row below holds the slot. One known emission, awaited by its own published row,
        // puts every earlier emission (the activation's, an earlier test's reset) behind us first.
        val sync = "tt-held-sync-$nonce"
        TraktProgressRepository.seedRemoteForTest(listOf(series(sync)))
        awaitView("the known emission's providerChanged section published") { sync in viewShows() }
        drainLogs()
        // The slot's row is replaced: the next section marks the load replaced and holds the slot (A4).
        val replacement = OwnerFixture.row(1, id = "srv-replacement-$nonce")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replacement), activeProfile = replacement)
        assertIs<SectionResult.Refused>(WatchStateOwner.sectionCurrent("relist") {})
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest())
        drainLogs()

        val show = "tt-held-$nonce"
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        val owed = awaitLog("[WatchState] owed Progress")
        assertTrue("NotLoaded" in owed, owed)
        assertFalse(show in viewShows())

        // The requested reload: an apply of the slot, the real load step, the install.
        holdApplying()
        IdentityLocks.withApply { WatchStateOwner.load() }
        assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest())
        val atInstall = loggedNow()
        assertTrue(atInstall.any { it.startsWith("[WatchState] installed") }, "the load installed: $atInstall")
        assertTrue(atInstall.none { it.startsWith("[WatchState] owed drained") }, "still owed after the install: $atInstall")

        reopen()
        assertTrue(awaitLog("[WatchState] owed drained Progress by=").endsWith("by=OpenReturned"))
        // The drained publish ran for the reloaded load (its source is chosen again after an install, so the
        // view's rows are not asserted here; the republish of rows is pinned by the other cases).
        assertEquals(WatchStateOwner.installedSeq.value, WatchStateOwner.loadedSeq(), "the reloaded load is current")
    }

    // ------------------------------------------------------------------- one publication's Done only

    @Test
    fun aDoneOfFollowedShowsDoesNotClearAnOwedProgress() {
        enter(WatchProgressSource.TRAKT)
        val show = "tt-owed-progress-$nonce"
        holdApplying()
        TraktProgressRepository.seedRemoteForTest(listOf(series(show)))
        awaitLog("[WatchState] owed Progress")

        starve() // the Open collector cannot drain when the phase returns
        reopen()
        val done = WatchStateOwner.sectionCurrentOrOwe("followedShows", Publication.FollowedShows, repositoryPublisher("publishFollowedShows"))
        assertIs<SectionResult.Done<*>>(done)
        // Progress was still owed after FollowedShows' Done: the admitted section's drain republished it.
        val lines = loggedNow()
        assertTrue(lines.any { it == "[WatchState] owed drained Progress by=SectionAdmitted" }, "Progress drained after the Done: $lines")
        assertTrue(show in viewShows(), "republished: ${viewShows()}")
        unstarve()
    }
}
