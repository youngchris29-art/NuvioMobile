package com.nuvio.app.features.watchstate

import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.simkl.SimklMutationRepository
import com.nuvio.app.features.simkl.SimklTestHooks
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleCoordinator
import com.nuvio.app.features.trakt.TraktScrobbleRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O2 B1b, T-B29 (g) (docs/batch-open-reports-brief-o2-b1b.md section 5, point 2 of the coordinator's
 * list): an identity change **between** a check and the send. First at the coordinator's pause point
 * after `connectedScrobblers(owner)` returned all three trackers, then per provider after its own
 * issuer and before its first attempt. Each runs once with a switch to slot 2 and once with the
 * same-slot replacement's Held window (no epoch move). No scrobble request goes out.
 *
 * The Simkl cases also stand as "the `preSendCheck` case after a switch". The MDBList Held case keeps
 * the store's scope current (same slot, no generation bump), so only the owner check can refuse.
 * MDBList's `GET /user` and token refresh are not part of the claim.
 */
class TrackerSendWindowTest {
    private val rig = B1bTrackerRig("TrackerSendWindowTest")

    @BeforeTest
    fun enter() {
        rig.enter()
        rig.acceptStops()
    }

    @AfterTest
    fun leave() = rig.leave()

    private fun change(heldWindow: Boolean) = if (heldWindow) rig.holdSlotOneReplaced() else rig.switchToSlotTwo()

    private fun assertNoScrobble(case: String) =
        assertEquals(emptyList(), rig.scrobbleSends(), "$case: no scrobble request to any tracker")

    // ── At the coordinator's pause point ───────────────────────────────────────────────────

    private fun atTheCoordinator(heldWindow: Boolean) = runBlocking {
        withTimeout(60_000) {
            val chosen = CompletableDeferred<Int>()
            val release = CompletableDeferred<Unit>()
            TrackingScrobbleCoordinator.afterRecipientsForTest = { recipients ->
                chosen.complete(recipients.size)
                release.await()
            }
            val call = async(Dispatchers.Default) {
                TrackingScrobbleCoordinator.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop())
            }
            assertEquals(3, chosen.await(), "A holds: all three trackers are chosen")
            change(heldWindow)
            release.complete(Unit)
            call.await()
            assertNoScrobble(if (heldWindow) "held window at the coordinator" else "switch at the coordinator")
        }
    }

    @Test
    fun aSwitchAfterTheCoordinatorsCheckSendsNothing() = atTheCoordinator(heldWindow = false)

    @Test
    fun aSameSlotReplacementAfterTheCoordinatorsCheckSendsNothing() = atTheCoordinator(heldWindow = true)

    @Test
    fun controlWithNoChangeTheCoordinatorSendsToAllThree() = runBlocking {
        withTimeout(60_000) {
            TrackingScrobbleCoordinator.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop())
            assertEquals(
                setOf("trakt /scrobble/stop access-1", "simkl /scrobble/stop simkl-1", "mdblist /scrobble/stop mdb-1"),
                rig.scrobbleSends().toSet(),
            )
        }
    }

    /**
     * Waits until a coroutine is queued on [mutex] (held by the test): the call under test is then past its issuer
     * and waits before its first attempt, so the change that follows reaches the attempt check, not the issuer.
     * Reads the semaphore's raw permit count (negative = waiters), there being no public way.
     */
    private suspend fun awaitAWaiter(mutex: Mutex, what: String) {
        val field = generateSequence<Class<*>>(mutex.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name.startsWith("_availablePermits") && it.type == Int::class.javaPrimitiveType }
            ?.apply { isAccessible = true }
            ?: error("no permit field on ${mutex.javaClass.name}: the wait cannot be observed")
        withTimeout(15_000) { while (field.getInt(mutex) >= 0) delay(5) }
        assertTrue(field.getInt(mutex) < 0, what)
    }

    // ── Trakt: after the issuer (credentialFor and the sign-in binding), before the attempt ──────

    /** The stop outbox's session lock: the seam has its credential and binding, and waits here before its first attempt. */
    private fun traktOutboxLock(): Mutex {
        val engine = TraktScrobbleRepository::class.java.getDeclaredField("engine").apply { isAccessible = true }.get(TraktScrobbleRepository)
        val outbox = engine.javaClass.getDeclaredMethod("getOutbox").invoke(engine)
        return outbox.javaClass.getDeclaredField("sessionMutex").apply { isAccessible = true }.get(outbox) as Mutex
    }

    private fun traktAfterItsIssuer(heldWindow: Boolean) = runBlocking {
        withTimeout(60_000) {
            val lock = traktOutboxLock()
            withTimeout(15_000) { lock.lock() }
            val call = async(Dispatchers.Default) { TraktScrobbleRepository.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
            awaitAWaiter(lock, "Trakt's seam is past its issuer, waiting on the outbox")
            change(heldWindow)
            lock.unlock()
            call.await()
            assertNoScrobble(if (heldWindow) "Trakt, held window" else "Trakt, switch")
        }
    }

    @Test
    fun traktASwitchAfterItsIssuerSendsNothing() = traktAfterItsIssuer(heldWindow = false)

    @Test
    fun traktASameSlotReplacementAfterItsIssuerSendsNothing() = traktAfterItsIssuer(heldWindow = true)

    // ── Simkl: after stampIfHolds, before preSendCheck ───────────────────────────────────────

    private fun simklAfterItsIssuer(heldWindow: Boolean) = runBlocking {
        withTimeout(60_000) {
            val reached = CountDownLatch(1)
            val released = CountDownLatch(1)
            SimklTestHooks.pauseForTest = { point ->
                if (point == SimklTestHooks.AFTER_ENTRY_CHECK && reached.count > 0L) {
                    reached.countDown()
                    check(released.await(30, TimeUnit.SECONDS)) { "hold timed out" }
                }
            }
            val call = async(Dispatchers.Default) {
                runCatching { SimklMutationRepository.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
            }
            assertTrue(reached.await(30, TimeUnit.SECONDS), "Simkl's stamp was issued for A")
            change(heldWindow)
            released.countDown()
            call.await()
            assertNoScrobble(if (heldWindow) "Simkl, held window" else "Simkl, switch (preSendCheck)")
        }
    }

    @Test
    fun simklASwitchAfterItsIssuerIsRefusedByPreSendCheck() = simklAfterItsIssuer(heldWindow = false)

    @Test
    fun simklASameSlotReplacementAfterItsIssuerSendsNothing() = simklAfterItsIssuer(heldWindow = true)

    // ── MDBList: after scopeFor, before the POST's attempt check ─────────────────────────────

    private fun mdbListSyncMutex(): Mutex {
        val sync = MdbListTracker.sync
        return sync.javaClass.getDeclaredField("mutex").apply { isAccessible = true }.get(sync) as Mutex
    }

    private fun mdbListAfterItsIssuer(heldWindow: Boolean) = runBlocking {
        withTimeout(60_000) {
            val mutex = mdbListSyncMutex()
            withTimeout(15_000) { mutex.lock() } // a load's own sync work may still hold it: wait for it
            val call = async(Dispatchers.Default) {
                runCatching { MdbListTracker.writes.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
            }
            awaitAWaiter(mutex, "MDBList's scrobble is past scopeFor, waiting on the sync lock")
            change(heldWindow)
            if (heldWindow) assertEquals(1, MdbListTracker.store.scope().profileId, "the store's scope is still slot 1's")
            mutex.unlock()
            call.await()
            assertNoScrobble(if (heldWindow) "MDBList, held window (the attempt check)" else "MDBList, switch")
        }
    }

    @Test
    fun mdbListASwitchAfterItsIssuerSendsNothing() = mdbListAfterItsIssuer(heldWindow = false)

    @Test
    fun mdbListASameSlotReplacementAfterItsIssuerIsRefusedByTheAttemptCheck() = mdbListAfterItsIssuer(heldWindow = true)
}
