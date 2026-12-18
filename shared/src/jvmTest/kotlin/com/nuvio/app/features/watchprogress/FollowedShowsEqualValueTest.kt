package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.mdblist.MdbListSyncRepository
import com.nuvio.app.features.mdblist.MdbListSyncSnapshot
import com.nuvio.app.features.mdblist.MdbListSyncState
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.simkl.SimklAuthRepository
import com.nuvio.app.features.simkl.SimklBarrierFixture
import com.nuvio.app.features.simkl.SimklMedia
import com.nuvio.app.features.simkl.SimklPlaybackSession
import com.nuvio.app.features.simkl.SimklProgressRepository
import com.nuvio.app.features.simkl.SimklSyncRepository
import com.nuvio.app.features.simkl.SimklSyncSnapshot
import com.nuvio.app.features.simkl.SimklSyncUiState
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.Publication
import com.nuvio.app.features.watchstate.rules.VersionedStateFlow
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.withLockDiagnosis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * O1s K-T5 (spec 2, K2; spec 3, "Races considered"): a tracker's equal rows written again after a
 * change the `followedShows` collectors did not observe are delivered, so `followedShows` carries the
 * tracker's shows again with NO further tracker change.
 *
 * Before O1s a `StateFlow` collector that missed "Y, reset, Y" (or "A's Y, B's equal Y") resumed on a
 * value equal to the one it last saw and delivered nothing. Every write of the three trackers' states
 * (`TraktProgressUiState`, `SimklSyncUiState`, `MdbListSyncState`) now advances a version that never
 * resets, so the last write is always unequal to what the collector saw.
 *
 * Collectors are held by starving `Dispatchers.Default` (one blocked task per worker), the dispatcher of
 * WatchProgressRepository's collectors and Simkl's projection collector; nothing else is timed.
 *
 * Trakt (barrier mode, the real owner over two profile rows, [ProviderOwnerRig]): profiles A (slot 1) and B
 * (slot 2) each hold their own local show; Trakt holds the same row Y for both. Cases: the switch to B with
 * B's equal rows installed while the collector is held (the version of the apply-start reset is never
 * observed); the version of the reset consumed before B's equal rows are installed; a same-slot reload;
 * a wipe of the tracker's rows and their equal re-install; a failed apply (its apply-start reset, no
 * install) then the retried apply. After each, `followedShows` holds the loaded profile's local show and Y.
 *
 * Simkl (base mode): the sync state is written through `SimklSyncRepository._state` (the real
 * `VersionedStateFlow`, read by reflection; no production writer places a chosen snapshot without a
 * network round trip). A reset and the equal install conflate before Simkl's projection collector runs;
 * and the reset's version is consumed before the equal install. `followedShows` carries Y's Simkl row.
 *
 * MDBList (base mode), LIMIT: its rows come from `MdbListProgressProjection`, which has no test
 * constructor, and MDBList is not signed in here, so its rows never join `followedShows`. The case shows
 * the delivery itself: the state is written through `MdbListTracker.sync.mutableState` (reflection, the
 * real `VersionedStateFlow`), a reset and an equal state conflate while the collectors are held, and the
 * recompute of `followedShows` that follows is observed ([recomputes] counts every recompute through
 * `WatchProgressRepository.followedShowsRecomputedForTest`).
 */
class FollowedShowsEqualValueTest {
    private class FakeAuth(id: TrackingProviderId, initial: Boolean) : TrackingAuthProvider {
        val flag = MutableStateFlow(initial)
        override val descriptor = TrackingProviderDescriptor(
            id = id,
            displayName = id.name,
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = flag
        override fun ensureLoaded() = Unit
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    private val nonce = "fsev${System.nanoTime()}"
    private val y = "tt-y-$nonce"
    private val aLocal = "tt-a-local-$nonce"
    private val bLocal = "tt-b-local-$nonce"

    /** One permit per recompute of `followedShows` (the production probe; O1b (B) left `ensureLoaded` out of it). */
    private val recomputes = Semaphore(0)

    private val restoreAuth = mutableListOf<() -> Unit>()
    private var rig: ProviderOwnerRig? = null
    private var starveRelease: CountDownLatch? = null
    private var simklTouched = false
    private var simklFixture: SimklBarrierFixture? = null
    private var mdbListTouched = false

    private fun series(show: String, updated: Long = 1_000L) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = show,
        parentMetaType = "series",
        videoId = "$show:1:1",
        title = show,
        seasonNumber = 1,
        episodeNumber = 1,
        lastPositionMs = 10_000L,
        durationMs = 100_000L,
        lastUpdatedEpochMs = updated,
    )

    private fun register(fake: FakeAuth): FakeAuth {
        ensureTrackingProvidersRegistered()
        val original = TrackingProviderRegistry.authProvider(fake.descriptor.id)
        TrackingProviderRegistry.register(fake)
        restoreAuth += { original?.let { TrackingProviderRegistry.register(it) } }
        return fake
    }

    private fun shows(): Set<String> = WatchProgressRepository.followedShows.value.mapTo(mutableSetOf()) { it.parentMetaId }

    private fun awaitShows(predicate: (Set<String>) -> Boolean): Set<String> = runBlocking {
        withContext(Dispatchers.Default) {
            withLockDiagnosis {
                withTimeout(10_000) {
                    WatchProgressRepository.followedShows.first { list -> predicate(list.mapTo(mutableSetOf()) { it.parentMetaId }) }
                        .mapTo(mutableSetOf()) { it.parentMetaId }
                }
            }
        }
    }

    /** Occupies every Default worker until [unstarve]: no collector on Default runs meanwhile. */
    private fun starve() {
        val workers = System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
            ?: maxOf(2, Runtime.getRuntime().availableProcessors())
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

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("FollowedShowsEqualValueTest")
        WatchProgressRepository.followedShowsRecomputedForTest = { recomputes.release() }
    }

    @AfterTest
    fun tearDown() {
        unstarve()
        WatchProgressRepository.followedShowsRecomputedForTest = null
        try {
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
            if (simklTouched) SimklSyncRepository.clearLocalState()
            if (mdbListTouched) mdbListState.value = MdbListSyncState()
            restoreAuth.reversed().forEach { it() }
            restoreAuth.clear()
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            val r = rig
            rig = null
            try {
                r?.exit()
            } finally {
                simklFixture?.tearDown()
                simklFixture = null
            }
            IdentityGate.barrierMode = false
            PersistedSignInKeys.blank("FollowedShowsEqualValueTest")
        }
    }

    // ================================================================================ Trakt, A and B

    /** The rig loaded for A (slot 1), both slots' files holding their local show, Trakt connected and holding Y. */
    private fun enterTrakt(): FakeAuth {
        val trakt = register(FakeAuth(TrackingProviderId.TRAKT, initial = true))
        val r = ProviderOwnerRig()
        rig = r
        r.enter()
        for ((slot, local) in listOf(1 to aLocal, 2 to bLocal)) {
            val ref = checkNotNull(ProfileRef.of(OwnerFixture.account, r.rows.first { it.profileIndex == slot }))
            OwnerFixture.writeFile(slot, listOf(series(local)), ref.toStoredStamp())
        }
        r.loadOwner(1)
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        assertEquals(setOf(aLocal, y), awaitShows { aLocal in it && y in it }, "A's show and the tracker's Y are followed")
        return trakt
    }

    /** A failed apply of [slot]: Applying, the apply-start hooks (Trakt's reset among them), no load, then Open. */
    private fun failedApply(slot: Int) {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        try {
            IdentityLocks.withCommit { IdentityRuntime.applyStartHooks.forEach { it() } }
        } finally {
            IdentityRuntime.setForTest(open)
        }
        assertTrue(TraktProgressRepository.uiState.value.entries.isEmpty(), "the failed apply's start reset Trakt (slot $slot not loaded)")
    }

    @Test
    fun trakt_aSwitchToBWithEqualRowsInstalledWhileTheCollectorIsHeldFollowsBsTrackerShows() {
        enterTrakt()
        starve()
        rig!!.loadOwner(2)
        assertFalse(y in shows(), "the switch republished without the tracker rows (Trakt was reset at the apply start): ${shows()}")
        TraktProgressRepository.seedRemoteForTest(listOf(series(y))) // B's rows, equal to A's
        unstarve()
        assertEquals(setOf(bLocal, y), awaitShows { bLocal in it && y in it }, "B's show and B's tracker rows are followed")
    }

    @Test
    fun trakt_theResetsVersionConsumedBeforeBsEqualRowsAreInstalledStillDeliversThem() {
        enterTrakt()
        rig!!.loadOwner(2)
        // The collector consumes the reset's version (no tracker rows) before B's equal rows arrive.
        assertEquals(setOf(bLocal), awaitShows { it == setOf(bLocal) })
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        assertEquals(setOf(bLocal, y), awaitShows { y in it })
    }

    @Test
    fun trakt_aSameSlotReloadWithEqualRowsFollowsTheTrackerShowsAgain() {
        enterTrakt()
        starve()
        rig!!.loadOwner(1)
        assertFalse(y in shows(), "the reload republished without the tracker rows: ${shows()}")
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        unstarve()
        assertEquals(setOf(aLocal, y), awaitShows { y in it })
    }

    @Test
    fun trakt_aWipeOfTheTrackerRowsAndTheirEqualReinstallRecomputesFollowedShows() {
        enterTrakt()
        val seen = TraktProgressRepository.uiState.value.version
        starve()
        recomputes.drainPermits()
        TraktProgressRepository.resetStateForTest()
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        assertTrue(TraktProgressRepository.uiState.value.version > seen, "the equal rows carry a later version")
        unstarve()
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "the equal re-install was delivered and followedShows recomputed")
        assertEquals(setOf(aLocal, y), awaitShows { y in it })
    }

    @Test
    fun trakt_aFailedThenRetriedApplyWithEqualRowsFollowsBsTrackerShows() {
        enterTrakt()
        starve()
        failedApply(2)
        rig!!.loadOwner(2)
        assertFalse(y in shows(), "the retried switch republished without the tracker rows: ${shows()}")
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        unstarve()
        assertEquals(setOf(bLocal, y), awaitShows { bLocal in it && y in it })
    }

    // ======================================================================================= Simkl

    private fun simklSession(id: Long) = SimklPlaybackSession(
        id = id,
        progress = 40.0,
        pausedAt = "2026-12-01T00:00:00.000Z",
        type = "movie",
        movie = SimklMedia(title = "Equal $id", runtime = 100, ids = mapOf("simkl" to JsonPrimitive(id + 1_000), "imdb" to JsonPrimitive("tt95$id"))),
    )

    @Suppress("UNCHECKED_CAST")
    private val simklState: VersionedStateFlow<SimklSyncUiState> by lazy {
        SimklSyncRepository::class.java.getDeclaredField("_state").apply { isAccessible = true }
            .get(SimklSyncRepository) as VersionedStateFlow<SimklSyncUiState>
    }

    private fun simklRows(sessionId: Long) = SimklSyncUiState(
        snapshot = SimklSyncSnapshot(isInitialized = true, playback = listOf(simklSession(sessionId))),
        hasLoaded = true,
    )

    private fun simklKeys(): Set<String?> = WatchProgressRepository.followedShows.value.mapTo(mutableSetOf()) { it.progressKey }

    private fun awaitSimklKey(key: String, present: Boolean) = runBlocking {
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { WatchProgressRepository.followedShows.first { list -> list.any { it.progressKey == key } == present } }
        }
    }

    /** Base mode, Simkl connected (fake auth), its sync state holding [sessionId]'s row, followed. */
    private fun enterSimkl(sessionId: Long): String {
        IdentityGate.barrierMode = false
        register(FakeAuth(TrackingProviderId.SIMKL, initial = true))
        simklTouched = true
        WatchProgressRepository.ensureLoaded()
        SimklProgressRepository.ensureLoaded()
        val key = "simkl-playback:$sessionId"
        simklState.value = simklRows(sessionId)
        awaitSimklKey(key, present = true)
        return key
    }

    @Test
    fun simkl_aResetAndAnEqualInstallConflatingBeforeTheProjectionCollectorRunsAreDelivered() {
        val key = enterSimkl(31L)
        val projected = SimklProgressRepository.uiState.value.sourceVersion
        starve()
        simklState.value = SimklSyncUiState() // the reset (a switch's or a wipe's)
        simklState.value = simklRows(31L) // B's equal rows
        assertEquals(projected, SimklProgressRepository.uiState.value.sourceVersion, "held: the projection collector has not run")
        unstarve()
        // The projection collector resumes on a sync value unequal to the one it saw, so the projection and
        // then followedShows are recomputed; the row is still there, now from the equal install.
        runBlocking {
            withContext(Dispatchers.Default) {
                withTimeout(10_000) { SimklProgressRepository.uiState.first { it.sourceVersion > projected } }
            }
        }
        assertEquals(simklState.value.version, SimklProgressRepository.uiState.value.sourceVersion, "the projection is the equal install's")
        awaitSimklKey(key, present = true)
        assertTrue(key in simklKeys())
    }

    @Test
    fun simkl_theResetsVersionConsumedBeforeTheEqualInstallStillDeliversIt() {
        val key = enterSimkl(32L)
        simklState.value = SimklSyncUiState()
        awaitSimklKey(key, present = false)
        simklState.value = simklRows(32L)
        awaitSimklKey(key, present = true)
    }

    /**
     * Simkl in barrier mode (spec 4.2): the owner loaded for A over [ProviderOwnerRig], Simkl signed in for A
     * through [SimklBarrierFixture] and loaded from A's stored snapshot, so `snapshotFor` reads A's rows
     * under the loaded stamp. With every collector held (Default starved), followedShows is recomputed
     * from the test thread over a reset sync state (through the same `sectionCurrentOrOwe` entry the
     * collector calls), so it drops the row; then the equal rows are written back. Only the delivery of that
     * equal value, through Simkl's projection collector and the inactive-provider collector, can bring the
     * row back; nothing else changes.
     */
    @Test
    fun simkl_inBarrierModeAnEqualValueWrittenAfterAnUnobservedResetReachesFollowedShows() {
        val fx = SimklBarrierFixture()
        simklFixture = fx
        fx.setUp()
        fx.connect(SimklBarrierFixture.A, SimklBarrierFixture.TOKEN_X)
        fx.storeSnapshot(SimklBarrierFixture.A, SimklBarrierFixture.seeded(showId = 301, playback = listOf(simklSession(41L))))
        val r = ProviderOwnerRig()
        rig = r
        r.enter()
        SimklAuthRepository.onProfileChanged(SimklBarrierFixture.A)
        SimklSyncRepository.onProfileChanged()
        simklTouched = true
        val key = "simkl-playback:41"
        awaitSimklKey(key, present = true)
        val rows = simklState.value
        val publishFollowedShows = WatchProgressRepository::class.java.getDeclaredMethod("publishFollowedShows")
            .apply { isAccessible = true }
            .let { method -> { method.invoke(WatchProgressRepository); Unit } }

        starve()
        simklState.value = SimklSyncUiState() // the reset
        val recomputed = WatchStateOwner.sectionCurrentOrOwe("followedShows", Publication.FollowedShows, publishFollowedShows)
        assertTrue(recomputed is SectionResult.Done, "recomputed over the reset: $recomputed")
        assertFalse(key in simklKeys(), "the reset dropped the row: ${simklKeys()}")
        simklState.value = rows.copy(projectionVersion = 0L) // the equal rows (the step assigns the version)
        assertEquals(rows.snapshot, simklState.value.snapshot)
        assertTrue(simklState.value.version > rows.version, "the equal rows carry a later version")
        unstarve()

        awaitSimklKey(key, present = true)
    }

    // ===================================================================================== MDBList

    @Suppress("UNCHECKED_CAST")
    private val mdbListState: VersionedStateFlow<MdbListSyncState> by lazy {
        MdbListSyncRepository::class.java.getDeclaredField("mutableState").apply { isAccessible = true }
            .get(MdbListTracker.sync) as VersionedStateFlow<MdbListSyncState>
    }

    @Test
    fun mdbList_aResetAndAnEqualStateConflatingWhileTheCollectorsAreHeldAreDeliveredAndRecomputeFollowedShows() {
        IdentityGate.barrierMode = false
        register(FakeAuth(TrackingProviderId.TRAKT, initial = true))
        mdbListTouched = true
        WatchProgressRepository.ensureLoaded()
        val rows = MdbListSyncState(snapshot = MdbListSyncSnapshot(accountId = 7L, isInitialized = true))
        mdbListState.value = rows
        // The collector saw these rows: one recompute follows the write.
        recomputes.drainPermits()
        mdbListState.value = rows.copy(isLoading = true)
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "the MDBList collector is live")
        mdbListState.value = rows
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "and saw the rows")
        val seen = mdbListState.value.version

        starve()
        recomputes.drainPermits()
        mdbListState.value = MdbListSyncState() // the reset
        mdbListState.value = rows // the equal rows
        assertTrue(mdbListState.value.version > seen, "the equal rows carry a later version")
        unstarve()
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "the equal rows were delivered and followedShows recomputed")
    }
}
