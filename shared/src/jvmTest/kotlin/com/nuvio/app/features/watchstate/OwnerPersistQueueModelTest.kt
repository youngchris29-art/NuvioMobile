package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.spinUntil
import com.nuvio.app.features.watchstate.rules.PersistEvent
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistQueue
import com.nuvio.app.features.watchstate.rules.PersistQueueState
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Ownership spec T24 (runner half): the real [OwnerPersistQueue] against the pure [PersistQueue]
 * model over seeded random interleavings of enqueue, write end (success and IO error), open, close
 * and reopen, with every write held mid-write until the schedule ends it.
 *
 * The runner's scope is Unconfined, so a write starts and resumes on the thread that makes it
 * runnable: the schedule is single-threaded and deterministic, except `close` of an account whose
 * write is in flight, which blocks by design and runs on a helper thread.
 */
class OwnerPersistQueueModelTest {
    private val accounts = listOf(AccountKey.Account("q-a"), AccountKey.Account("q-b"))

    @BeforeTest
    fun setUp() {
        IdentityLocks.strictLockOrder = true // an InvalidEvent in the runner throws
    }

    @AfterTest
    fun tearDown() {
        IdentityLocks.strictLockOrder = true
    }

    @Test
    fun theRunnerMatchesTheModelOverSeededRandomSchedules() {
        for (seed in 1..250) runSchedule(seed)
    }

    @Test
    fun aCloseWaitsForItsAccountsWriteInFlightAndReleasesWhenItEnds() {
        // A pinned schedule of the blocking path: enqueue, close while in flight, more enqueues, end.
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val gate = CompletableDeferred<Boolean>()
        val queue = OwnerPersistQueue<Int, String>("t24-pinned", scope) { gate.await() }
        try {
            val a = accounts[0]
            queue.enqueue(PersistRequest(1, a, 1, "w1"))
            queue.enqueue(PersistRequest(1, a, 2, "w2")) // pending behind w1
            var closed: Boolean? = null
            val closer = thread { closed = queue.close(a, timeoutMs = 15_000) }
            // Close reduced (the pending request is gone and the account is closed) before it waits.
            spinUntil(15_000) { queue.accountsWithWork() == setOf(a) && closerBlocked(closer) }
            queue.enqueue(PersistRequest(1, a, 3, "w3")) // refused: closed
            assertEquals(setOf(a), queue.accountsWithWork(), "only w1 is still in flight")
            gate.complete(true)
            closer.join(15_000)
            assertEquals(true, closed)
            assertTrue(queue.accountsWithWork().isEmpty())
        } finally {
            gate.complete(true)
            scope.cancel()
        }
    }

    private fun closerBlocked(t: Thread) = t.state == Thread.State.WAITING || t.state == Thread.State.TIMED_WAITING || t.state == Thread.State.BLOCKED

    private class Held(val gate: CompletableDeferred<Boolean> = CompletableDeferred())

    private fun runSchedule(seed: Int) {
        val rnd = Random(seed)
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val held = Collections.synchronizedMap(mutableMapOf<String, Held>())
        val startedPayloads = Collections.synchronizedList(mutableListOf<String>())
        val running = AtomicInteger(0)
        val maxRunning = AtomicInteger(0)
        val outputs = Collections.synchronizedList(mutableListOf<PersistOutput<Int, String>>())

        val queue = OwnerPersistQueue<Int, String>("t24-$seed", scope) { request ->
            val entry = Held().also { held[request.payload] = it }
            startedPayloads += request.payload
            maxRunning.accumulateAndGet(running.incrementAndGet()) { x, y -> maxOf(x, y) }
            try {
                entry.gate.await()
            } finally {
                running.decrementAndGet()
            }
        }
        queue.onOutput = { outputs += it }

        var model: PersistQueueState<Int, String> = PersistQueue.initial()
        val expected = mutableListOf<PersistOutput<Int, String>>()
        val closeThreads = mutableListOf<Pair<Thread, BooleanArray>>()
        val closedNow = mutableSetOf<AccountKey>()
        val openSeq = mutableMapOf<Int, Long>()
        var nextPayload = 0
        var lastChecked = 0

        fun step(event: PersistEvent<Int, String>) {
            val step = PersistQueue.reduce(model, event)
            model = step.state
            expected += step.outputs
            // Q13: on the Unconfined scope a started write stages at once (the lambda writer stages
            // nothing) and begins its rename before it suspends on its gate.
            step.outputs.filterIsInstance<PersistOutput.Write<Int, String>>().forEach { step(PersistEvent.RenameStart(it.write.writeId)) }
        }

        /** The properties of 2.6.1 on every write the model starts, at the moment it starts. */
        fun checkNewWrites() {
            expected.subList(lastChecked, expected.size).forEach { output ->
                if (output is PersistOutput.Write) {
                    val request = output.write.request
                    assertFalse(request.account in closedNow, "seed $seed: a write of a closed account was picked: $request")
                    val latest = openSeq[request.key]
                    assertTrue(latest == null || request.seq >= latest, "seed $seed: a request older than an installed load was picked: $request")
                }
            }
            lastChecked = expected.size
        }

        fun endWrite(ok: Boolean) {
            val inFlight = checkNotNull(model.inFlight)
            step(PersistEvent.WriteEnd(inFlight.writeId, ok))
            held.getValue(inFlight.request.payload).gate.complete(ok)
            checkNewWrites()
        }

        repeat(70) {
            when (rnd.nextInt(100)) {
                in 0..39 -> {
                    val request = PersistRequest(rnd.nextInt(1, 4), accounts[rnd.nextInt(accounts.size)], rnd.nextLong(1, 7), "p${nextPayload++}")
                    step(PersistEvent.Enqueue(request))
                    step(PersistEvent.Pick)
                    queue.enqueue(request)
                    checkNewWrites()
                }
                in 40..64 -> if (model.inFlight != null) endWrite(ok = rnd.nextInt(4) != 0)
                in 65..74 -> {
                    val key = rnd.nextInt(1, 4)
                    val seq = rnd.nextLong(1, 7)
                    step(PersistEvent.Open(key, seq))
                    openSeq[key] = maxOf(openSeq[key] ?: seq, seq)
                    queue.open(key, seq)
                }
                in 75..84 -> {
                    val account = accounts[rnd.nextInt(accounts.size)]
                    step(PersistEvent.Reopen(account))
                    closedNow -= account
                    queue.reopen(account)
                }
                else -> {
                    val account = accounts[rnd.nextInt(accounts.size)]
                    val waits = model.inFlight?.request?.account == account
                    step(PersistEvent.Close(account))
                    closedNow += account
                    if (waits) {
                        val result = BooleanArray(1)
                        val t = thread(name = "t24-close-$seed") { result[0] = queue.close(account, timeoutMs = 20_000) }
                        closeThreads += t to result
                        // The close reduced (and reported WaitFor) before it blocks: wait for that output.
                        spinUntil(15_000) { outputs.size >= expected.size }
                    } else {
                        assertTrue(queue.close(account), "seed $seed: a close with nothing in flight returns at once")
                    }
                    checkNewWrites()
                }
            }
            assertEquals(expected, outputs.toList(), "seed $seed: the runner diverged from the model")
        }

        // End the schedule: every write held is ended, which also releases every waiting close.
        while (model.inFlight != null) endWrite(ok = true)
        closeThreads.forEach { (t, result) ->
            t.join(20_000)
            assertFalse(t.isAlive, "seed $seed: a close never returned")
            assertTrue(result[0], "seed $seed: a close timed out")
        }
        scope.cancel()

        assertEquals(expected, outputs.toList(), "seed $seed: outputs")
        assertTrue(maxRunning.get() <= 1, "seed $seed: two writes were in flight at once")
        assertTrue(outputs.none { it is PersistOutput.InvalidEvent }, "seed $seed: an invalid event")
        val picked = expected.filterIsInstance<PersistOutput.Write<Int, String>>().map { it.write.request.payload }
        assertEquals(picked, startedPayloads.toList(), "seed $seed: the runner started exactly the writes the model picked")
        assertEquals(0, running.get())
        // The stated losses are the only ways a request does not reach a write: replaced while pending
        // (Q2, not an output), dropped stale (Q6) or closed (Q1, Q5, Q11): every drop is an output.
        val dropped = expected.filterIsInstance<PersistOutput.Dropped<Int, String>>()
        assertTrue(dropped.all { it.reason.name == "Stale" || it.reason.name == "Closed" })
    }
}
