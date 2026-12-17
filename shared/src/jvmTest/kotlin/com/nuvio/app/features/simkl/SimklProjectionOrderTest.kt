package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.watchstate.rules.VersionedStateFlow
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * O1s K-T8 (spec 2, R3-3): `SimklProgressRepository.publish` accepts a sync state only forward. Two
 * publishes with sync versions n and n+1, the older held INSIDE the projection until the newer has been
 * accepted: the published projection keeps n+1. Each of the three callers of `publish` (the collector on
 * `SimklSyncRepository.state`, `ensureLoaded`, `refresh`) is the held older publish in one case and the
 * accepted newer one in another.
 *
 * Seams, all on the test side (no production hook was added):
 *  - The sync states n and n+1 are written through `SimklSyncRepository._state` (a `VersionedStateFlow`,
 *    read by reflection), so they pass through the real version step and carry real versions; no
 *    production writer can place a chosen snapshot there without a network round trip.
 *  - The older state's `playback` is a [LatchedPlayback] list. The projection
 *    (`toSimklProgressEntries`) iterates it inside `publish`'s `_uiState.update` lambda; its `iterator()`
 *    holds the chosen thread there, and only when called from the projection (checked on the stack), so a
 *    `StateFlow` equality check elsewhere never holds. The newer state is set while the older is held.
 *  - Which caller publishes the newer state is fixed by starving `Dispatchers.Default` (the collector's
 *    dispatcher) when the newer must come from `ensureLoaded` or `refresh`.
 * Limit: the hold is at the projection's first iteration, before the new value is built and compared;
 * an interleaving inside `MutableStateFlow.update`'s compare-and-set itself is not reachable from a test.
 * The guard also stops a re-projection on the retry: the held thread iterates the latched list once.
 */
class SimklProjectionOrderTest {
    private var originalProfileProvider = ActiveProfileProvider.provider
    private val starveRelease = CountDownLatch(1)

    /** Holds the first projection-time iteration on a thread [holds] accepts. */
    private class ProjectionLatch(private val holds: (Thread) -> Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldIterations = AtomicInteger(0)
        private val heldOnce = AtomicBoolean(false)

        @Volatile
        var heldThread: Thread? = null

        fun onIterate() {
            val current = Thread.currentThread()
            val inProjection = current.stackTrace.any { it.methodName.contains("toSimklProgressEntries") }
            if (!inProjection || !holds(current)) return
            if (heldThread == null || heldThread == current) heldIterations.incrementAndGet()
            if (heldOnce.compareAndSet(false, true)) {
                heldThread = current
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the latch was never released" }
            }
        }
    }

    /** An empty playback list whose iteration from the projection can be held. */
    private class LatchedPlayback(private val latch: ProjectionLatch) : AbstractList<SimklPlaybackSession>() {
        override val size: Int get() = 0
        override fun get(index: Int): SimklPlaybackSession = throw IndexOutOfBoundsException("$index")
        override fun iterator(): Iterator<SimklPlaybackSession> {
            latch.onIterate()
            return emptyList<SimklPlaybackSession>().iterator()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private val syncFlow: VersionedStateFlow<SimklSyncUiState> by lazy {
        SimklSyncRepository::class.java.getDeclaredField("_state")
            .apply { isAccessible = true }
            .get(SimklSyncRepository) as VersionedStateFlow<SimklSyncUiState>
    }

    /** Writes a loaded sync state through the real version step; [tag] marks it in the projection's errorMessage. */
    private fun setSync(tag: String, playback: List<SimklPlaybackSession> = emptyList()): SimklSyncUiState {
        syncFlow.value = SimklSyncUiState(
            snapshot = SimklSyncSnapshot(isInitialized = true, playback = playback),
            hasLoaded = true,
            errorMessage = tag,
        )
        return syncFlow.value
    }

    @BeforeTest
    fun setUp() {
        IdentityGate.barrierMode = false
        PersistedSignInKeys.blank("SimklProjectionOrderTest")
        originalProfileProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }
        SimklSyncRepository.clearLocalState()
        SimklSyncRepository.ensureLoaded()
        // Touch the projection so its collector is running before the race.
        SimklProgressRepository.ensureLoaded()
        assertFalse(SimklAuthRepository.isAuthenticated.value, "refresh must not reach the network here")
    }

    @AfterTest
    fun tearDown() {
        starveRelease.countDown()
        SimklSyncRepository.clearLocalState()
        ActiveProfileProvider.provider = originalProfileProvider
        PersistedSignInKeys.blank("SimklProjectionOrderTest")
    }

    private fun awaitAccepted(version: Long) = runBlocking {
        withTimeout(10_000) { SimklProgressRepository.uiState.first { it.sourceVersion >= version } }
    }

    /** Occupies every Default worker until [starveRelease]; the collector cannot run meanwhile. */
    private fun starveDefault() {
        val workers = System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
            ?: maxOf(2, Runtime.getRuntime().availableProcessors())
        val started = CountDownLatch(workers)
        repeat(workers) {
            CoroutineScope(Dispatchers.Default).launch {
                started.countDown()
                starveRelease.await()
            }
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "could not occupy all $workers Default workers")
    }

    private fun assertKeptNewer(newer: SimklSyncUiState, latch: ProjectionLatch) {
        val published = SimklProgressRepository.uiState.value
        assertEquals(newer.version, published.sourceVersion, "the projection keeps the newer sync state")
        assertEquals("newer", published.errorMessage, "the newer state's projection is published")
        assertEquals(1, latch.heldIterations.get(), "the older publish never re-projected over the newer one")
    }

    @Test
    fun anOlderEnsureLoadedHeldInTheProjectionDoesNotReplaceTheCollectorsNewerPublish() {
        val latch = ProjectionLatch { it.name.startsWith("simkl-older-ensureLoaded") }
        val older = setSync("older", LatchedPlayback(latch))
        awaitAccepted(older.version)
        val caller = thread(name = "simkl-older-ensureLoaded", isDaemon = true) { SimklProgressRepository.ensureLoaded() }
        assertTrue(latch.entered.await(10, TimeUnit.SECONDS), "ensureLoaded reached the projection with n")

        // Newer: only the collector publishes it (no other caller runs).
        val newer = setSync("newer")
        assertEquals(older.version + 1, newer.version)
        awaitAccepted(newer.version)
        assertEquals("newer", SimklProgressRepository.uiState.value.errorMessage, "the collector accepted n+1 while n is held")

        latch.release.countDown()
        caller.join(10_000)
        assertFalse(caller.isAlive)
        assertKeptNewer(newer, latch)
    }

    @Test
    fun anOlderRefreshHeldInTheProjectionDoesNotReplaceEnsureLoadedsNewerPublish() {
        // Coroutine debug mode suffixes the thread name with " @coroutine#n" inside runBlocking.
        val latch = ProjectionLatch { it.name.startsWith("simkl-older-refresh") }
        val older = setSync("older", LatchedPlayback(latch))
        awaitAccepted(older.version)
        val caller = thread(name = "simkl-older-refresh", isDaemon = true) {
            runBlocking { SimklProgressRepository.refresh(TrackingRefreshIntent.AUTOMATIC) }
        }
        assertTrue(latch.entered.await(10, TimeUnit.SECONDS), "refresh reached the projection with n")

        // Newer: the collector is starved, so ensureLoaded is the one that publishes it.
        starveDefault()
        val newer = setSync("newer")
        assertEquals(older.version + 1, newer.version)
        SimklProgressRepository.ensureLoaded()
        assertEquals(newer.version, SimklProgressRepository.uiState.value.sourceVersion, "ensureLoaded accepted n+1 while n is held")

        latch.release.countDown()
        caller.join(10_000)
        assertFalse(caller.isAlive)
        assertKeptNewer(newer, latch)
        starveRelease.countDown()
        // The collector, released, publishes n+1 again (an equal projection); the result stands.
        awaitAccepted(newer.version)
        assertKeptNewer(newer, latch)
    }

    @Test
    fun anOlderCollectorPublishHeldInTheProjectionDoesNotReplaceRefreshsNewerPublish() {
        val latch = ProjectionLatch { it.name.startsWith("DefaultDispatcher-worker") }
        val older = setSync("older", LatchedPlayback(latch))
        assertTrue(latch.entered.await(10, TimeUnit.SECONDS), "the collector reached the projection with n")
        val held = checkNotNull(latch.heldThread)

        // Newer: refresh publishes it from this thread while the collector is held.
        val newer = setSync("newer")
        assertEquals(older.version + 1, newer.version)
        runBlocking { SimklProgressRepository.refresh(TrackingRefreshIntent.AUTOMATIC) }
        assertEquals(newer.version, SimklProgressRepository.uiState.value.sourceVersion, "refresh accepted n+1 while n is held")

        latch.release.countDown()
        // The held collector cannot be joined: wait until its thread has left the projection repository.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (held.stackTrace.any { it.className.startsWith(SimklProgressRepository::class.java.name) }) {
            check(System.nanoTime() < deadline) { "the held collector did not finish" }
            Thread.onSpinWait()
        }
        awaitAccepted(newer.version)
        assertKeptNewer(newer, latch)
    }
}
