package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.PullDropReason
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.TimeSource

/**
 * O1b 4.22 A, cancel before start (I2, I3): an owed pull's job cancelled before it is dispatched still
 * runs its body (`ATOMIC`), so its `finally` applies `JobEnded` and the caller's handle completes. Every
 * Default worker is held while the job is launched and cancelled, so it cannot have started first.
 */
class OwedPullCancelBeforeStartTest {
    private val calls = AtomicInteger()
    private val gate = CompletableDeferred<Unit>()
    private var release: CountDownLatch? = null

    private val runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, _, _ ->
        calls.incrementAndGet()
        gate.await()
        val ticket = (WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value
        ticket?.let { t ->
            val applied = WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) }
            PullJobEnd(t.stamp, if (applied is SectionResult.Done) OwedPullJobOutcome.Succeeded else OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad))
        }
    }

    @AfterTest
    fun tearDown() {
        release?.countDown()
        gate.complete(Unit)
        OwnerFixture.exit(slot = 1)
    }

    private fun ownerScopeJob(): Job =
        (WatchStateOwner::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(WatchStateOwner) as CoroutineScope).coroutineContext[Job]!!

    private fun ownerDriverJob(): Job? =
        WatchStateOwner::class.java.getDeclaredField("driverJob").apply { isAccessible = true }.get(WatchStateOwner) as Job?

    private fun defaultWorkers(): Int =
        System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
            ?: maxOf(2, Runtime.getRuntime().availableProcessors())

    /** Holds every Default worker until [release] counts down. */
    private fun starve(): CountDownLatch {
        val workers = defaultWorkers()
        val latch = CountDownLatch(1).also { release = it }
        val started = CountDownLatch(workers)
        repeat(workers) { CoroutineScope(Dispatchers.Default).launch { started.countDown(); latch.await() } }
        assertTrue(started.await(10, TimeUnit.SECONDS), "could not occupy all $workers Default workers")
        return latch
    }

    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (start.elapsedNow().inWholeMilliseconds > timeoutMs) fail(what)
            Thread.sleep(5)
        }
    }

    @Test
    fun aJobCancelledBeforeDispatchStillAppliesItsEndAndCompletesItsCallersHandle() {
        gate.complete(Unit)
        OwnerFixture.enter(slot = 1, watchedPull = runner)
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        eventually("the load's first owed pull applied") { calls.get() == 1 && !WatchStateOwner.isPullOwed(OwnedStoreId.Watched) }
        eventually("the owner scope is quiet") { ownerScopeJob().children.none { !it.isCompleted && it !== ownerDriverJob() } }

        val held = starve()
        val before = ownerScopeJob().children.toSet()
        // The caller's job is launched after the hold's unlock (on this thread), then cancelled at once:
        // no Default worker is free, so it has not been dispatched.
        val (handle, _) = assertIs<WatchedAdmission.Joined>(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq, sourceMatches = true, snapshot = true) })
        val launched = ownerScopeJob().children.filter { it !in before && it !== ownerDriverJob() }.toList()
        assertEquals(1, launched.size, "the caller launched one job")
        launched.single().cancel()
        assertEquals(1, calls.get(), "the job's body ran before it was cancelled")
        assertTrue(!handle.isCompleted, "the handle completed before the job ran")
        held.countDown()

        runBlocking { withTimeout(10_000) { handle.await() } }
        assertTrue(handle.isCompleted)
        assertEquals(2, calls.get(), "the cancelled job's body did not run (ATOMIC start)")
        eventually("the job ended") { launched.single().isCompleted }
    }
}
