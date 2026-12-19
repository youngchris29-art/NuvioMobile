package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchstate.rules.CallerBinding
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.PullDropReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * O1b 4.22, the note's owner-level integration tests (the follow-up test commit): the real owner, the
 * `OwedPulls` machine and the real stores under the owner fixture, with a test watched runner that
 * takes its ticket and marks in its own sections, as WR's pull does. A source change is the watched
 * generation's bump (what the owner sees of `activateSourceFor`), and a failure is WR's real failure
 * path (`WatchedRepository.pullFailed`, D7's retry on WR's account scope; the wait is the test's).
 *
 * In jvmTest because "nothing more was launched" is read through [awaitOwnerJobsQuiet] (reflective).
 */
class OwedPullsOwnerIntegrationTest {
    private val calls = AtomicInteger()
    private val ticketed = AtomicInteger()
    private val marked = AtomicInteger()

    /** Each run's snapshot flag, in launch order. */
    private val flags = CopyOnWriteArrayList<Boolean>()

    /** Held before the ticket (every run, unless [gates] names its launch generation). */
    @Volatile private var gate: CompletableDeferred<Unit>? = null
    @Volatile private var gates: Map<Long, CompletableDeferred<Unit>> = emptyMap()
    @Volatile private var afterTicket: CompletableDeferred<Unit>? = null
    @Volatile private var afterMark: CompletableDeferred<Unit>? = null

    /** A run whose launch generation is this one throws after its gate, before its ticket. */
    @Volatile private var throwFor: Long? = null

    /** While set, a run that takes its ticket fails through WR's failure path with [failCause]. */
    @Volatile private var failing = false
    @Volatile private var failCause: TraktTokenUnavailableCause? = null

    private val waits = CopyOnWriteArrayList<Duration>()
    private val waiting = AtomicInteger()
    private val mostWaiting = AtomicInteger()
    private val releases = Channel<Unit>(Channel.UNLIMITED)
    private val savedWait = WatchedRepository.retryWait
    private var open: BarrierState? = null

    private val runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, generation, snapshot ->
        calls.incrementAndGet()
        flags += snapshot
        (generation?.let { gates[it] } ?: gate)?.await()
        if (generation != null && generation == throwFor) throw IllegalStateException("an old generation's pull threw")
        val ticket = (WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value
        ticket?.let { t ->
            ticketed.incrementAndGet()
            afterTicket?.await()
            if (failing) {
                WatchedRepository.pullFailed(t, failCause)
                PullJobEnd(t.stamp, OwedPullJobOutcome.Failed)
            } else {
                val applied = WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) }
                marked.incrementAndGet()
                afterMark?.await()
                PullJobEnd(t.stamp, if (applied is SectionResult.Done) OwedPullJobOutcome.Succeeded else OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad))
            }
        }
    }

    @BeforeTest
    fun setUp() {
        WatchedRepository.clearLocalState()
        // D7's wait: recorded, released one at a time by the test, and then (as the real 60 s and 5 min
        // waits guarantee) only once the failing job has ended, so the retry never joins it.
        WatchedRepository.retryWait = { wait ->
            waits += wait
            mostWaiting.accumulateAndGet(waiting.incrementAndGet(), ::maxOf)
            try {
                releases.receive()
            } finally {
                waiting.decrementAndGet()
            }
            ownerJobsEnded()
        }
    }

    @AfterTest
    fun tearDown() {
        try {
            (listOfNotNull(gate, afterTicket, afterMark) + gates.values).forEach { it.complete(Unit) }
            WatchedRepository.clearLocalState()
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchedRepository.retryWait = savedWait
            releases.close()
        }
    }

    // ================================================================================== helpers

    private fun enter(watchedPull: (suspend (Long, Long?, Boolean) -> PullJobEnd?)? = runner) = OwnerFixture.enter(slot = 1, watchedPull = watchedPull)

    /** Slot 1 loaded; the driver's first owed pull at `Open` has applied and its job has ended. */
    private fun entered() {
        enter()
        eventually("the load's first owed pull applied") { calls.get() == 1 && !owed() }
        awaitOwnerJobsQuiet("the load's first owed pull")
    }

    private fun seq(): Long = assertNotNull(WatchStateOwner.loadedSeq())

    private fun owed() = WatchStateOwner.isPullOwed(OwnedStoreId.Watched)

    private fun covered(store: OwnedStoreId = OwnedStoreId.Watched) = WatchStateOwner.pullCovered(store)

    /** 4.22 (C1): a recorded failure of the load: the store is owed and a missed refresh is not covered. */
    private fun failureRecorded() = owed() && !covered()

    private fun generation(): Long = IdentityLocks.withCommit { WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched) }

    private fun ticket(store: OwnedStoreId): LoadTicket = assertIs<SectionResult.Done<LoadTicket>>(
        WatchStateOwner.section(Binding.Load(seq()), "test.ticket", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, store) },
    ).value

    private fun mark(ticket: LoadTicket) {
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.section(Binding.Load(ticket.seq), "test.pulled") { WatchStateOwner.markPulledLocked(ticket) })
    }

    private fun bumpSource() {
        assertIs<SectionResult.Done<Long>>(
            WatchStateOwner.section(Binding.Load(seq()), "test.source") { WatchStateOwner.bumpSourceGenerationLocked("test.source", OwnedStoreId.Watched) },
        )
    }

    /** A watched caller of the loaded seq and its source (WR.requestPull's hold); admitted or the test fails. */
    private fun request(snapshot: Boolean): Pair<CompletableDeferred<PullJobEnd?>, CallerBinding> = assertNotNull(
        IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = snapshot) },
        "the caller was not admitted",
    )

    private fun end(handle: CompletableDeferred<PullJobEnd?>): PullJobEnd? = runBlocking { withTimeout(10_000) { handle.await() } }

    private fun result(caller: Pair<CompletableDeferred<PullJobEnd?>, CallerBinding>): Boolean = OwedPulls.callerResult(caller.second, end(caller.first))

    private fun applying() {
        val current = IdentityRuntime.snapshot()
        open = current
        IdentityRuntime.setForTest(
            current.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
    }

    private fun reopen() = IdentityRuntime.setForTest(checkNotNull(open))

    /**
     * The next `Open`: the reopen, then the driver's Open step (`runOwedPullIfNeeded`) applied here. A
     * close and reopen to the same Open value can be conflated by the gate's StateFlow, so the driver's
     * collector may never see the reopen; a driver run that does see it only joins what this one launched.
     */
    private fun nextOpen() {
        reopen()
        WatchStateOwner.runOwedPullIfNeeded()
    }

    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(5)
        assertTrue(condition(), what)
    }

    // ============================================================================ F1(b), wakes

    /**
     * F1(b): a refusal debt recorded while a job holds a ticket issued before it, and the return to
     * `Open`'s driver run around that job's end. Removing the job and deciding are one event, so the
     * debt is pulled exactly once more, whichever of the driver run and the end comes first.
     */
    @Test
    fun aDebtAndADriverRunAroundAJobsEndArePulledExactlyOnceMore() {
        entered()
        val held = CompletableDeferred<Unit>().also { afterTicket = it }
        val caller = request(snapshot = true)
        eventually("the caller's pull took its ticket") { ticketed.get() == 2 }
        val emission = ticket(OwnedStoreId.Watched)
        applying()
        assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") })
        assertTrue(owed(), "the refusal owes a pull")
        reopen()
        afterTicket = null
        held.complete(Unit)
        assertTrue(result(caller), "the caller's own pull applied after its request")
        eventually("the debt was pulled") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the debt's pull")
        WatchStateOwner.runOwedPullIfNeeded()
        awaitOwnerJobsQuiet("a later trigger")
        assertEquals(3, calls.get(), "exactly one further pull")
    }

    // ============================================================================ F2, B4, B3 (D7)

    /** F2: after a pull applied, the source changes and the new source's pull fails `Transient`; the retry pulls after its wait. */
    @Test
    fun aSourceChangesTransientFailureIsPulledByTheRetryAfterItsWait() {
        entered()
        bumpSource()
        assertTrue(owed(), "a source change owes the new source's pull")
        failing = true
        failCause = TraktTokenUnavailableCause.Transient
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the new source's pull failed and its retry waits") { waits.size == 1 && failureRecorded() }
        awaitOwnerJobsQuiet("the failed pull")
        assertEquals(2, calls.get(), "nothing pulled while the retry waits")
        failing = false
        releases.trySend(Unit)
        eventually("the retry pulled the new source") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the retry's pull")
        assertEquals(listOf(60.seconds), waits.toList())
        assertFalse(failureRecorded(), "the retry's pull cleared the failure")
    }

    /** F2's variant: the new source's pull fails `NotOwned`, which is not retried; the next `Open` pulls it. */
    @Test
    fun aSourceChangesNotOwnedFailureIsNotRetriedAndTheNextOpenPullsIt() {
        entered()
        bumpSource()
        failing = true
        failCause = TraktTokenUnavailableCause.NotOwned
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the new source's pull failed") { calls.get() == 2 && failureRecorded() }
        // Code review round 2 (2c-3): a retry is launched on WR's account scope, so both scopes are awaited in one pass.
        awaitOwnerAndWatchedQuiet("the failed pull")
        assertTrue(waits.isEmpty(), "NotOwned was retried: $waits")
        assertEquals(2, calls.get())
        failing = false
        applying()
        // The reopen is to an identical Open value, which the real barrier never produces (settle bumps the epoch), so the Open step is applied by hand.
        nextOpen()
        eventually("the next Open pulled the new source") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the next Open's pull")
        assertEquals(3, calls.get())
    }

    /** B4: after a pull applied, a same-source refresh fails `Transient`; the caller is told "not refreshed", and the retry pulls after its wait. */
    @Test
    fun aSameSourceRefreshsTransientFailureIsPulledByTheRetryAfterItsWait() {
        entered()
        failing = true
        failCause = TraktTokenUnavailableCause.Transient
        val caller = request(snapshot = false)
        assertFalse(result(caller), "a failed refresh was reported refreshed")
        eventually("the retry waits") { waits.size == 1 && failureRecorded() }
        awaitOwnerJobsQuiet("the failed refresh")
        assertEquals(2, calls.get(), "nothing pulled while the retry waits")
        failing = false
        releases.trySend(Unit)
        eventually("the retry pulled") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the retry's pull")
        assertEquals(listOf(60.seconds), waits.toList())
        assertEquals(listOf(true, false, true), flags.toList(), "the retry's pull is an owed snapshot")
    }

    /**
     * B3: load A's late `Transient` failure lands after load B's failure scheduled B's first retry. It
     * is refused (A is not loaded), so B's budget is untouched: B gets two retries (60 s, then 5 min),
     * one waiting at a time, and its third failure schedules nothing.
     */
    @Test
    fun anOlderLoadsLateFailureLeavesTheNewLoadsRetryBudgetAlone() {
        entered()
        val seqA = seq()
        val lateA = ticket(OwnedStoreId.Watched)
        failing = true
        failCause = TraktTokenUnavailableCause.Transient
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(seq() > seqA, "a newer load")
        eventually("B's first pull failed and its first retry waits") { waits.size == 1 }
        awaitOwnerJobsQuiet("B's first pull")
        WatchedRepository.pullFailed(lateA, TraktTokenUnavailableCause.Transient)
        releases.trySend(Unit)
        eventually("B's first retry failed and its second waits") { waits.size == 2 && calls.get() == 3 }
        releases.trySend(Unit)
        eventually("B's second retry pulled") { calls.get() == 4 }
        // 2c-3: a third retry would be launched on WR's account scope as the owner job fails; both are awaited.
        awaitOwnerAndWatchedQuiet("B's second retry")
        assertEquals(listOf(60.seconds, 5.minutes), waits.toList(), "A's failure changed B's retries")
        assertEquals(1, mostWaiting.get(), "two retries waited at once")
        assertEquals(0, waiting.get(), "a third retry waits")
        assertTrue(failureRecorded(), "B's last failure is recorded")
    }

    // ===================================================================== the caller contract

    /**
     * The rare case (sense 2): the store owes nothing while a job is held between its mark and its end.
     * A caller of the same load and source in that window joins it and raises its debt, so the store
     * is owed and covered while the job holds; it is told "not refreshed" (the job's ticket predates its
     * request), and the job's end launches one owed snapshot pull, after which nothing is owed.
     */
    @Test
    fun aCallerBetweenAJobsMarkAndItsEndIsToldNotRefreshedAndOneOwedSnapshotFollows() {
        entered()
        val held = CompletableDeferred<Unit>().also { afterMark = it }
        val first = request(snapshot = false)
        eventually("the first caller's pull marked and holds before its end") { marked.get() == 2 }
        assertFalse(owed(), "the job's mark left the store owing nothing")
        val second = request(snapshot = false)
        assertTrue(first.first === second.first, "the caller in the window did not join the running job")
        assertTrue(owed(), "the caller's request raised no debt")
        assertTrue(covered(), "an owed store with nothing failed is not covered")
        afterMark = null
        held.complete(Unit)
        assertTrue(result(first), "the first caller's own pull applied after its request")
        assertFalse(result(second), "the window's caller was told a pull issued before its request refreshed it")
        eventually("one owed pull followed") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the owed pull")
        assertEquals(3, calls.get())
        assertEquals(listOf(true, false, true), flags.toList(), "the owed pull is a snapshot")
    }

    /**
     * A sense-1 join: a sense-2 caller's delta pull runs, not yet applied, and the driver's
     * `Request(Owed)` and a second caller arrive. The store is owed by the first caller's debt, so both
     * join; the job applies with no later demand, both callers are told "refreshed", the runner ran
     * once, and the joiner's snapshot flag did not change the running job.
     */
    @Test
    fun aCallerWhileASenseTwoPullRunsJoinsItAndIsToldRefreshedWithOnePull() {
        entered()
        val held = CompletableDeferred<Unit>().also { gate = it }
        val first = request(snapshot = false)
        eventually("the first caller's pull is running") { calls.get() == 2 }
        WatchStateOwner.runOwedPullIfNeeded()
        val second = request(snapshot = true)
        assertTrue(first.first === second.first, "the second caller did not join the running job")
        gate = null
        held.complete(Unit)
        assertTrue(result(first))
        assertTrue(result(second), "the joined caller was told not refreshed")
        awaitOwnerJobsQuiet("the joined pull")
        assertEquals(2, calls.get(), "the join started a second pull")
        assertEquals(listOf(true, false), flags.toList(), "a join changed the running job's flag")
        assertFalse(owed())
    }

    /** J: with no watched runner installed, the driver's `Request(Owed)` and a caller change nothing, and the caller is told "not refreshed". */
    @Test
    fun withNoWatchedRunnerTheDriverAndACallerChangeNothing() {
        enter(watchedPull = null)
        // Code review round 2 (2c-4): this class's counting runner is not installed here, and the store is
        // owed through its null mark whatever runs, so neither can show a job. A job launched with no
        // runner throws before any ticket and records a failure (`Threw`), which uncovers the store, so
        // coverage is read before the requests and again once every owner job has ended.
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Watched), "a failure was recorded before the requests")
        WatchStateOwner.runOwedPullIfNeeded()
        assertNull(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) }, "a caller was admitted with no runner")
        assertFalse(runBlocking { withTimeout(10_000) { WatchedRepository.requestPull(seq(), WatchProgressSource.NUVIO_SYNC, snapshot = true) } })
        awaitOwnerJobsQuiet("the requests")
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Watched), "a request with no runner ran a job that failed")
    }

    /** Waiters: two callers join one job; the first's wait is cancelled, and the second still gets the job's result. */
    @Test
    fun aCancelledWaiterLeavesTheOtherCallerOfTheSameJobItsResult() {
        entered()
        val held = CompletableDeferred<Unit>().also { gate = it }
        val first = request(snapshot = true)
        val second = request(snapshot = true)
        assertTrue(first.first === second.first)
        val scope = CoroutineScope(Dispatchers.Default)
        val cancelled = scope.async { first.first.await() }
        val kept = scope.async { OwedPulls.callerResult(second.second, second.first.await()) }
        cancelled.cancel()
        gate = null
        held.complete(Unit)
        assertTrue(runBlocking { withTimeout(10_000) { kept.await() } }, "the remaining caller lost the job's result")
        assertFalse(first.first.isCancelled, "a waiter's cancel cancelled the job's handle")
        awaitOwnerJobsQuiet("the job")
        assertEquals(2, calls.get())
    }

    /**
     * The harness reset's window: a pull launch decided before a test reset, and run after it, finds its
     * handle gone and starts nothing, even with a runner installed again before it runs; its waiter's
     * handle completes with null. `afterCommitUnlock`'s queue is per thread and in order, so the reset
     * and the reinstall are queued ahead of the request's launch in one hold.
     */
    @Test
    fun aPullLaunchQueuedBehindATestResetStartsNothingAndItsWaiterGetsNull() {
        entered()
        val caller = IdentityLocks.withCommit {
            IdentityLocks.afterCommitUnlock { WatchStateOwner.resetForTest() }
            IdentityLocks.afterCommitUnlock { WatchStateOwner.install(OwnerFixture.realStores, runner) {} }
            request(snapshot = true)
        }
        assertNull(end(caller.first), "the dropped handle was not completed with null")
        awaitOwnerJobsQuiet("whatever the queued launch started")
        assertEquals(1, calls.get(), "a launch decided before the reset ran its runner after it")
    }

    // ===================================================================== B: no-ticket ends

    /** B, a refused `Start`: the job's ticket is refused by the phase; its end clears the slot and settles the handle with null, and nothing launches until `Open`. */
    @Test
    fun aJobRefusedItsTicketByThePhaseSettlesNullAndLaunchesNothingUntilOpen() {
        entered()
        val held = CompletableDeferred<Unit>().also { gate = it }
        val caller = request(snapshot = true)
        eventually("the caller's pull is running") { calls.get() == 2 }
        applying()
        gate = null
        held.complete(Unit)
        assertNull(end(caller.first), "a pull with no ticket has no end value")
        awaitOwnerJobsQuiet("the refused job")
        assertEquals(2, calls.get(), "a job launched outside Open")
        assertTrue(owed(), "the caller's debt is still owed")
        nextOpen()
        eventually("the next Open pulled (the slot was cleared)") { calls.get() == 3 && !owed() }
        awaitOwnerJobsQuiet("the next Open's pull")
        assertEquals(3, calls.get())
    }

    /** B, a stale seq: a job of load A takes no ticket after B's install; its handle settles with null, and B is fetched once. */
    @Test
    fun aJobOfAnOlderLoadTakesNoTicketSettlesNullAndTheNewLoadIsFetchedOnce() {
        entered()
        val held = CompletableDeferred<Unit>().also { gate = it }
        val caller = request(snapshot = true)
        eventually("A's caller pull is running") { calls.get() == 2 }
        OwnerFixture.loadInApply(1, transitionId = 2)
        eventually("B's owed pull is running") { calls.get() == 3 }
        gate = null
        held.complete(Unit)
        assertNull(end(caller.first), "A's job took a ticket")
        eventually("B's pull applied") { !owed() }
        awaitOwnerJobsQuiet("both jobs")
        assertEquals(3, calls.get(), "B was fetched more than once")
        assertEquals(2, ticketed.get(), "only the first load's pull and B's took a ticket")
    }

    // =========================================================================== findings 4, 6, 7

    /**
     * Finding 4 (progress): a pull that marks and then returns false records no failure, and an older
     * failure that ends after a newer pull applied is ignored. Read with the phase closed, where covered
     * is exactly "no failure recorded"; the last failure, which nothing covers, shows it is recorded.
     */
    @Test
    fun aProgressFailureAfterItsOwnOrALaterMarkIsNotRecorded() {
        entered()
        val markedThenFalse = ticket(OwnedStoreId.Progress)
        mark(markedThenFalse)
        WatchStateOwner.progressPullFailed(markedThenFalse)
        val older = ticket(OwnedStoreId.Progress)
        val newer = ticket(OwnedStoreId.Progress)
        mark(newer)
        WatchStateOwner.progressPullFailed(older)
        applying()
        assertTrue(covered(OwnedStoreId.Progress), "a pull that marked, or an older failure after a newer mark, recorded a failure")
        reopen()
        WatchStateOwner.progressPullFailed(ticket(OwnedStoreId.Progress))
        applying()
        assertFalse(covered(OwnedStoreId.Progress), "a failure no later pull covers was not recorded")
        reopen()
        awaitOwnerJobsQuiet("the reopens")
    }

    /**
     * Finding 6: a job of the old generation, left running unmatched by the source change's own job,
     * throws. Its failure is refused (a left generation; no later mark covers it), so nothing is
     * recorded; the new generation's job then applies.
     */
    @Test
    fun anOldGenerationsJobThatThrowsUnmatchedRecordsNoFailure() {
        entered()
        val old = generation()
        val oldHeld = CompletableDeferred<Unit>()
        gates = mapOf(old to oldHeld)
        throwFor = old
        val oldCaller = request(snapshot = true)
        eventually("the old generation's job is running") { calls.get() == 2 }
        bumpSource()
        val newHeld = CompletableDeferred<Unit>()
        gates = gates + (generation() to newHeld)
        val newCaller = request(snapshot = true)
        assertTrue(oldCaller.first !== newCaller.first, "the source change's caller joined the old generation's job")
        eventually("the new generation's job is running") { calls.get() == 3 }
        oldHeld.complete(Unit)
        assertNull(end(oldCaller.first), "a thrown pull has no end value")
        assertTrue(covered(), "the old generation's throw was recorded as a failure")
        assertTrue(owed(), "the new generation's pull is still owed")
        newHeld.complete(Unit)
        assertTrue(result(newCaller))
        eventually("the new generation's pull applied") { !owed() }
        awaitOwnerJobsQuiet("both jobs")
        assertEquals(3, calls.get())
    }

    /** Finding 7: a recorded failure keeps `pullCovered` false after the phase closes, for each store. */
    @Test
    fun aRecordedFailureIsNotCoveredAfterThePhaseCloses() {
        entered()
        assertNull(WatchStateOwner.watchedPullFailed(ticket(OwnedStoreId.Watched), null), "a failure with no cause scheduled a retry")
        WatchStateOwner.progressPullFailed(ticket(OwnedStoreId.Progress))
        assertFalse(covered(OwnedStoreId.Watched))
        assertFalse(covered(OwnedStoreId.Progress))
        applying()
        assertFalse(covered(OwnedStoreId.Watched), "a watched failure was covered once the phase closed")
        assertFalse(covered(OwnedStoreId.Progress), "a progress failure was covered once the phase closed")
        // The reopen is to an identical Open value, which the real barrier never produces (settle bumps the epoch), so the Open step is applied by hand.
        nextOpen()
        eventually("the next Open pulled the failed watched store") { calls.get() == 2 && !owed() }
        awaitOwnerJobsQuiet("the next Open's pull")
    }
}
