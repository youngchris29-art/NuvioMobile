package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.trakt.TraktProgressRepository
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1s K2 (spec 2, K2; formerly the characterisation of the equality gap, now flipped into the fix's
 * test): after a reset the collector did not observe, an identical provider value IS delivered, so
 * `followedShows` IS recomputed without any further provider change.
 *
 * The inactive-provider collector in WatchProgressRepository's init reads Trakt's `uiState` StateFlow. Before
 * O1s, a StateFlow collector that missed Y -> reset -> Y resumed, saw Y == Y and emitted nothing. Now every
 * write of `TraktProgressRepository._uiState` advances `TraktProgressUiState.version` (never reset), so the
 * repeated Y is a value unequal to the one the collector last saw and the resumed collector delivers it.
 *
 * Determinism: `Dispatchers.Default` is starved (one blocked task per CPU worker) so the collector provably
 * cannot run during the reset and the repeated seed. A recompute is observed through the production probe
 * `WatchProgressRepository.followedShowsRecomputedForTest`, called by each `publishFollowedShows` recompute.
 * Each call releases a semaphore permit, so the recompute after the release is awaited (the timeout is only
 * a safety net), not inferred from a drained pool.
 *
 * Recorded test: O1b (B) (2026-12-18) changed only its recompute probe (formerly the fake Trakt auth's `ensureLoaded()`); every assertion is unchanged.
 */
class FollowedShowsEqualityGapCharacterisationTest {
    private class CountingTraktAuth : TrackingAuthProvider {
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = MutableStateFlow(true)
        override fun ensureLoaded() = Unit
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    private var originalAuth: TrackingAuthProvider? = null

    /** The recompute probe's counts: every `publishFollowedShows` recompute adds one to each. */
    private val recomputeCalls = AtomicInteger(0)
    private val recomputes = Semaphore(0)
    private var barrierFixture = false
    private val release = CountDownLatch(1)

    private val nonce = "gap${nextNonce++}"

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

    private fun installTraktAuth(fake: CountingTraktAuth) {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(fake)
    }

    private suspend fun awaitShows(predicate: (Set<String>) -> Boolean): Set<String> = withContext(Dispatchers.Default) {
        withLockDiagnosis {
            withTimeout(10_000) {
                WatchProgressRepository.followedShows.first { list -> predicate(list.mapTo(mutableSetOf()) { it.parentMetaId }) }
                    .mapTo(mutableSetOf()) { it.parentMetaId }
            }
        }
    }

    /** Default's CPU worker count: the scheduler property if set, else max(2, cores). */
    private fun defaultWorkers(): Int =
        System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
            ?: maxOf(2, Runtime.getRuntime().availableProcessors())

    /** Runs `rounds` rounds of one trivial task per worker on Default and waits for each round from this thread. */
    private fun drainDefault(rounds: Int) {
        val workers = defaultWorkers()
        repeat(rounds) {
            val done = CountDownLatch(workers)
            repeat(workers) { CoroutineScope(Dispatchers.Default).launch { done.countDown() } }
            assertTrue(done.await(10, TimeUnit.SECONDS), "Default did not drain")
        }
    }

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("FollowedShowsEqualityGapCharacterisationTest")
        WatchProgressRepository.followedShowsRecomputedForTest = {
            recomputeCalls.incrementAndGet()
            recomputes.release()
        }
    }

    @AfterTest
    fun tearDown() {
        release.countDown()
        try {
            WatchProgressRepository.providerAuthenticatedForTest = null
            WatchProgressRepository.followedShowsRecomputedForTest = null
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
            originalAuth?.let { TrackingProviderRegistry.register(it) }
            originalAuth = null
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            if (barrierFixture) OwnerFixture.exit(1)
            barrierFixture = false
            IdentityGate.barrierMode = false
        }
    }

    @Test
    fun aRepeatedProviderValueAfterAnUnobservedResetIsDeliveredSoFollowedShowsIsRecomputed() = runTest {
        val fake = CountingTraktAuth()
        installTraktAuth(fake)
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        barrierFixture = true
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))
        assertEquals(WatchProgressSource.MDBLIST, WatchProgressRepository.activeSourceState.value, "Trakt is the inactive provider")

        val y = "tt-gap-y-$nonce"
        val z = "tt-gap-z-$nonce"

        // The collector saw Y.
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        assertEquals(setOf("tt-local", y), awaitShows { y in it })
        drainDefault(rounds = 3)
        val seenVersion = TraktProgressRepository.uiState.value.version

        // Starve Default: every worker runs a task that blocks until released. Waited on from this (non-Default) thread.
        val workers = defaultWorkers()
        val started = CountDownLatch(workers)
        repeat(workers) {
            CoroutineScope(Dispatchers.Default).launch {
                started.countDown()
                release.await()
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "could not occupy all $workers Default workers")
        recomputes.drainPermits()
        val before = recomputeCalls.get()

        // Reset (R) then the identical Y, while the collector cannot run.
        TraktProgressRepository.resetStateForTest()
        TraktProgressRepository.seedRemoteForTest(listOf(series(y)))
        assertEquals(before, recomputeCalls.get(), "starved: no recompute yet")
        val repeated = TraktProgressRepository.uiState.value
        assertTrue(repeated.version > seenVersion, "the repeated Y carries a later version (${repeated.version} vs $seenVersion)")
        assertEquals(listOf(y), repeated.entries.map { it.parentMetaId }, "the rows are the same Y")

        release.countDown()

        // The fix: the resumed collector sees an unequal value and recomputes followedShows, with no further change.
        assertTrue(recomputes.tryAcquire(10, TimeUnit.SECONDS), "the repeated Y was delivered and followedShows recomputed")
        assertTrue(recomputeCalls.get() > before, "recomputed (counter ${recomputeCalls.get()} vs $before)")
        assertEquals(setOf("tt-local", y), awaitShows { y in it }, "followedShows still carries Y")

        // The collector stays alive: a distinct value recomputes too.
        TraktProgressRepository.seedRemoteForTest(listOf(series(z)))
        assertEquals(setOf("tt-local", z), awaitShows { z in it })
    }

    private companion object {
        var nextNonce = 0
    }
}
