package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.PullDropReason
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.TimeSource

/**
 * O1b 4.22: the owner's wiring of the `OwedPulls` machine, on the real owner and stores. In commonTest,
 * so the commit lock's reentrancy (the one hold of C) runs on the Apple lock too, on the tvOS leg.
 *
 * The watched runner here takes its ticket and marks the store in its own sections, as WR's pull does,
 * after an optional [gate]; [calls] counts its runs (each is one fetch).
 */
class OwedPullsOwnerTest {
    private val lock = SynchronizedObject()
    private var calls = 0

    @Volatile
    private var gate: CompletableDeferred<Unit>? = null
    private var open: BarrierState? = null

    /** A: the next watched run throws this after its gate, before its ticket (a provider load throwing). */
    @Volatile
    private var throwNext: Throwable? = null
    private var progressCalls = 0

    /** A: the next progress run throws this (WPSC's cleared-account `CancellationException`). */
    @Volatile
    private var progressThrowNext: Throwable? = null

    private val runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, _, _ ->
        synchronized(lock) { calls += 1 }
        gate?.await()
        throwNext?.let { thrown -> throwNext = null; throw thrown }
        val ticket = (WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value
        ticket?.let { t ->
            val applied = WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) }
            PullJobEnd(t.stamp, if (applied is SectionResult.Done) OwedPullJobOutcome.Succeeded else OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad))
        }
    }

    @AfterTest
    fun tearDown() {
        IdentityLocks.lockTraceForTest = null
        gate?.complete(Unit)
        OwnerFixture.exit(slot = 1)
    }

    private val progressRunner: suspend (Long) -> Unit = {
        synchronized(lock) { progressCalls += 1 }
        progressThrowNext?.let { thrown -> progressThrowNext = null; throw thrown }
    }

    private fun calls() = synchronized(lock) { calls }

    private fun progressCalls() = synchronized(lock) { progressCalls }

    /** A first-pull-free entry: slot 1 loaded with both runners, nothing awaited. */
    private fun enterLoaded() = OwnerFixture.enter(slot = 1, watchedPull = runner, owedPull = progressRunner)

    private fun owed() = WatchStateOwner.isPullOwed(OwnedStoreId.Watched)

    private fun seq(): Long = assertNotNull(WatchStateOwner.loadedSeq())

    /** Slot 1 loaded with the watched runner; the driver's first owed pull at `Open` has applied. */
    private fun enter() {
        enterLoaded()
        eventually("the load's first owed pull applied") { calls() == 1 && !owed() }
    }

    private fun applying() {
        val current = IdentityRuntime.snapshot()
        open = current
        IdentityRuntime.setForTest(
            current.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
    }

    private fun reopen() = IdentityRuntime.setForTest(checkNotNull(open))

    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (start.elapsedNow().inWholeMilliseconds > timeoutMs) fail(what)
            runBlocking { delay(5) }
        }
    }

    private fun watchedTicket(): LoadTicket = assertNotNull(
        (WatchStateOwner.section(Binding.Load(seq()), "test.ticket", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value,
    )

    /**
     * F1(a), rule C: an observer emission refused by the phase raises its debt in the refused section's
     * own commit hold, so nothing can run between the refusal and `Refused` (the old second section let
     * a return to `Open` and its driver run in that gap, find nothing owed, and pull nothing). The
     * apply lock, held by this thread only, marks this thread's commit acquisitions. The return to
     * `Open` then pulls the debt once.
     */
    @Test
    fun aPhaseRefusalAndItsDebtShareOneCommitHoldSoTheReturnToOpenPullsOnce() {
        enter()
        val emission = watchedTicket()
        applying()
        var holds = 0
        IdentityLocks.lockTraceForTest = { if (it == "commit" && IdentityLocks.applyDepth > 0) holds += 1 }
        try {
            IdentityLocks.withApply { assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") }) }
        } finally {
            IdentityLocks.lockTraceForTest = null
        }
        assertEquals(1, holds, "the refused section and its Refused took more than one commit hold")
        assertTrue(owed(), "the refusal of a current emission owes a pull")
        reopen()
        eventually("the return to Open pulled the debt") { calls() == 2 && !owed() }
        assertEquals(2, calls(), "one pull followed the refusal")
    }

    /**
     * Finding 5: a handle is completed only after the commit lock is released, so its completion
     * handlers (and an undispatched waiter) never run under the lock, and one that takes the lock works.
     */
    @Test
    fun aHandleIsSettledAfterTheUnlockSoItsCompletionHandlerRunsOutsideTheCommitLock() {
        enter()
        gate = CompletableDeferred()
        val (handle, _) = assertNotNull(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
        var depth = -1
        var relocked = false
        handle.invokeOnCompletion {
            depth = IdentityLocks.commitDepth
            relocked = runCatching { WatchStateOwner.isPullOwed(OwnedStoreId.Watched) }.isSuccess
        }
        checkNotNull(gate).complete(Unit)
        runBlocking { withTimeout(10_000) { handle.await() } }
        eventually("the completion handler ran") { depth != -1 }
        assertEquals(0, depth, "the handle was completed under the commit lock")
        assertTrue(relocked, "the completion handler could not take the commit lock")
        assertEquals(2, calls())
    }

    /**
     * B2 and finding 3: a watched request holding load A's seq, made after B's install, is refused and
     * reports nothing (it never joins B's pull); B, whose driver started its owed pull at `Open`, is
     * fetched once, and a later trigger starts no second B.
     */
    @Test
    fun aRequestHoldingAnOlderLoadsSeqIsRefusedAfterAnInstallAndTheNewLoadIsFetchedOnce() {
        enter()
        val seqA = seq()
        gate = CompletableDeferred()
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(seq() > seqA, "a newer load")
        eventually("B's owed pull is running") { calls() == 2 }
        val request = CoroutineScope(Dispatchers.Default).async { WatchedRepository.requestPull(seqA, WatchProgressSource.NUVIO_SYNC, snapshot = true) }
        checkNotNull(gate).complete(Unit)
        assertFalse(runBlocking { withTimeout(10_000) { request.await() } }, "A's request was told B's pull refreshed it")
        eventually("B's pull applied") { !owed() }
        WatchStateOwner.runOwedPullIfNeeded()
        // Code review round 2 (2c-6): a B job launched in error counts only once it runs, so every job is joined first.
        endOwnerJoiningItsPulls()
        assertEquals(2, calls(), "one B fetch")
    }

    /**
     * I12 (H): on a load's first `Open` the driver's owed pull is running when the transition's caller
     * asks for the same load and source. The caller joins it (no second pull), and is told "refreshed",
     * because the pull takes its ticket after the caller's admission. The runner ran once.
     */
    @Test
    fun aCallerOnAFirstOpenJoinsTheDriversRunningPullSoTheLoadIsFetchedOnce() {
        gate = CompletableDeferred()
        enterLoaded()
        eventually("the driver's owed pull at Open is running") { calls() == 1 }
        val (handle, binding) = assertNotNull(
            IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = false) },
            "the caller was not admitted",
        )
        checkNotNull(gate).complete(Unit)
        val end = runBlocking { withTimeout(10_000) { handle.await() } }
        assertTrue(OwedPulls.callerResult(binding, end), "the caller that joined the first pull was told it was not refreshed")
        assertEquals(1, calls(), "the caller started a second pull")
        assertFalse(owed(), "the load still owes its pull")
    }

    /** I12's variant: the driver's pull applied before the caller asked, so the caller's own pull runs (two pulls, as at the tip). */
    @Test
    fun aCallerAfterTheDriversPullAppliedStartsItsOwnPullAndIsToldRefreshed() {
        enter()
        val (handle, binding) = assertNotNull(
            IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = false) },
        )
        val end = runBlocking { withTimeout(10_000) { handle.await() } }
        assertTrue(OwedPulls.callerResult(binding, end))
        assertEquals(2, calls())
    }

    /**
     * A, throw (watched): a runner that throws before its ticket settles its handle once, so the
     * caller and its joiner both return "not refreshed"; the slot clears and the throw is recorded as a
     * failure (owed, not covered); the next request launches a pull, which clears it.
     */
    @Test
    fun aWatchedRunnerThatThrowsSettlesItsCallerAndJoinerRecordsAFailureAndTheNextRequestPulls() {
        enter()
        gate = CompletableDeferred()
        throwNext = IllegalStateException("a provider load threw")
        val (first, firstBinding) = assertNotNull(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
        val (joiner, joinerBinding) = assertNotNull(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
        assertTrue(first === joiner, "the second caller did not join the running job")
        eventually("the caller's pull is running") { calls() == 2 }
        checkNotNull(gate).complete(Unit)
        val end = runBlocking { withTimeout(10_000) { first.await() } }
        assertNull(end, "a thrown pull has no end value")
        assertFalse(OwedPulls.callerResult(firstBinding, end))
        assertFalse(OwedPulls.callerResult(joinerBinding, runBlocking { withTimeout(10_000) { joiner.await() } }))
        eventually("the throw is recorded") { owed() && !WatchStateOwner.pullCovered(OwnedStoreId.Watched) }
        gate = null
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the next request pulled and cleared the failure") { calls() == 3 && !owed() }
        assertEquals(3, calls())
    }

    /**
     * A, throw (progress): the progress runner throwing `CancellationException` (WPSC's cleared-account
     * throw) clears its slot and records no failure; the next request launches a second pull.
     */
    @Test
    fun aProgressRunnerThatThrowsCancellationClearsItsSlotRecordsNoFailureAndTheNextRequestPulls() {
        progressThrowNext = CancellationException("the account was cleared")
        enterLoaded()
        eventually("the driver's progress pull ran and was cancelled") { progressCalls() == 1 && progressThrowNext == null }
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Progress), "a cancelled progress pull recorded a failure")
        assertTrue(WatchStateOwner.isPullOwed(OwnedStoreId.Progress), "the load's progress pull is still owed")
        // The job's end lands after its throw; a request made before it only marks the running job, so
        // ask until one launches. A slot the cancellation never cleared launches nothing.
        eventually("the next request launched a second progress pull (the slot was cleared)") {
            WatchStateOwner.runOwedPullIfNeeded()
            progressCalls() >= 2
        }
        // Code review round 2 (2c-7): the check above can run before the cancelled job's end is applied;
        // a second launch needs the slot cleared, so the first job's end has been applied by now.
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Progress), "the cancelled progress pull's end recorded a failure")
    }
}
