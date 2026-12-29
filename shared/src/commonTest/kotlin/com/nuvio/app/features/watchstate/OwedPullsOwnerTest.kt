@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.features.trakt.TraktCredentialFixture

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainEnd
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProgressSnapshot
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchprogress.awaitReceive
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.PullDropReason
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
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

    /** A: the next watched run throws this after its gate, before its ticket (a provider load throwing). */
    @Volatile
    private var throwNext: Throwable? = null
    private var progressCalls = 0

    /** A: the next progress run throws this (WPSC's cleared-account `CancellationException`). */
    @Volatile
    private var progressThrowNext: Throwable? = null

    /** 3a1-1: when set, the watched run holds after its mark and before its end (the mark-to-end window). */
    @Volatile
    private var afterMark: CompletableDeferred<Unit>? = null

    /** 3a1-1: the next watched run fails after its ticket with a transient Trakt cause, as WR's pull does (`watchedPullFailed`, then a `Failed` end). */
    @Volatile
    private var failNext = false

    @Volatile
    private var retryDelay: Duration? = null

    private val runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, _, _ ->
        synchronized(lock) { calls += 1; runSeqs += s }
        gate?.await()
        throwNext?.let { thrown -> throwNext = null; throw thrown }
        val ticket = (WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value
        ticket?.let { t ->
            if (failNext) {
                failNext = false
                retryDelay = WatchStateOwner.watchedPullFailed(t, com.nuvio.app.features.trakt.TraktTokenUnavailableCause.Transient)
                PullJobEnd(t.stamp, OwedPullJobOutcome.Failed)
            } else {
                val applied = WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) }
                if (applied is SectionResult.Done) synchronized(lock) { appliedTicketGenerations += t.sourceGeneration }
                afterMark?.await()
                PullJobEnd(t.stamp, if (applied is SectionResult.Done) OwedPullJobOutcome.Succeeded else OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad))
            }
        }
    }

    /** The source generation of each watched pull this runner applied, in order (round 5 finding 2). */
    private val appliedTicketGenerations = mutableListOf<Long>()

    private fun appliedTicketGenerations() = synchronized(lock) { appliedTicketGenerations.toList() }

    /**
     * Round 6 hardening: no test here may reach Trakt. Both of Trakt's transport seams fail loudly for the whole class
     * (each attempt is recorded by path, no query, and tearDown fails the test on any); tearDown puts the real ones back.
     * Every test also starts with the stored and in-memory Trakt sign-in blanked and Trakt's repository handed no
     * headers, so a sign-in a killed run left behind (on the tvOS simulator that storage outlives the process) cannot
     * drive a token refresh through Trakt's own client, which neither seam covers. No test here needs real headers.
     */
    private val traktAttempts = mutableListOf<String>()

    @BeforeTest
    fun refuseTrakt() {
        fun refused(url: String): Nothing {
            val path = url.substringBefore('?').substringAfter("://").substringAfter('/', "")
            synchronized(lock) { traktAttempts += path }
            throw AssertionError("OwedPullsOwnerTest: a Trakt request was attempted (/$path)")
        }
        PersistedSignInKeys.blank("OwedPullsOwnerTest")
        TraktProgressRepository.headersProvider = { TraktCredentialFixture.answer(null) }
        TraktProgressRepository.getHook = { url, _ -> refused(url) }
        TraktProgressRepository.rawHook = { _, url, _, _ -> refused(url) }
    }

    @AfterTest
    fun tearDown() {
        IdentityLocks.lockTraceForTest = null
        traktGate?.complete(Unit)
        gate?.complete(Unit)
        afterMark?.complete(Unit)
        owedRunHold?.complete(Unit)
        progressAdapter.pullGate?.complete(Unit)
        WatchProgressSourceCoordinator.beforeOwedContextForTest = null
        try {
            if (coordinated) WatchProgressSourceCoordinator.clearLocalState()
            sourceBefore?.let { TrackingSettingsRepository.setWatchProgressSource(it, 1) }
            sourceBefore = null
        } finally {
            try {
                traktRestore?.invoke()
            } finally {
                traktRestore = null
                try {
                    OwnerFixture.exit(slot = 1)
                } finally {
                    // After the exit: a job still running until then keeps the refusing seams and no headers.
                    TraktProgressRepository.resetSeamsForTest()
                    PersistedSignInKeys.blank("OwedPullsOwnerTest")
                    originalAdapter?.let { WatchProgressRepository.syncAdapter = it }
                    originalMetaFetcher?.let { WatchProgressRepository.metaFetcher = it }
                }
            }
        }
        assertEquals(emptyList(), synchronized(lock) { traktAttempts.toList() }, "Trakt requests attempted")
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
        OwnerFixture.applying()
        var holds = 0
        IdentityLocks.lockTraceForTest = { if (it == "commit" && IdentityLocks.applyDepth > 0) holds += 1 }
        try {
            IdentityLocks.withApply { assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") }) }
        } finally {
            IdentityLocks.lockTraceForTest = null
        }
        assertEquals(1, holds, "the refused section and its Refused took more than one commit hold")
        assertTrue(owed(), "the refusal of a current emission owes a pull")
        OwnerFixture.reopen()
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
        val (handle, _) = assertIs<WatchedAdmission.Joined>(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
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
        val (handle, binding) = assertIs<WatchedAdmission.Joined>(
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
        val (handle, binding) = assertIs<WatchedAdmission.Joined>(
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
        val (first, firstBinding) = assertIs<WatchedAdmission.Joined>(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
        val (joiner, joinerBinding) = assertIs<WatchedAdmission.Joined>(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(seq(), sourceMatches = true, snapshot = true) })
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

    // ============================================================ L2 (4.23): a departure owes each store, through real reduceStep steps

    private val progressTickets = mutableListOf<LoadTicket>()

    /** Takes a progress ticket and marks it, as WatchProgressRepository's refresh does. */
    private val markingProgressRunner: suspend (Long) -> Unit = { s ->
        synchronized(lock) { progressCalls += 1 }
        takeTicket(s, OwnedStoreId.Progress)?.let { t -> synchronized(lock) { progressTickets += t }; mark(s, t) }
    }

    private fun takeTicket(s: Long, store: OwnedStoreId): LoadTicket? =
        (WatchStateOwner.section(Binding.Load(s), "test.ticket.$store", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, store) } as? SectionResult.Done)?.value

    private fun mark(s: Long, t: LoadTicket) = WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) } is SectionResult.Done

    private fun progressOwed() = WatchStateOwner.isPullOwed(OwnedStoreId.Progress)

    /** Every pull job the owner launched has ended (no fixed wait). */
    private fun awaitPullsQuiet(what: String) = eventually("$what: the owner's pull jobs ended") { WatchStateOwner.pullJobsInFlightForTest() == 0 }

    /** Both stores loaded and pulled once, every first job ended. */
    private fun enterBothPulled() {
        OwnerFixture.enter(slot = 1, watchedPull = runner, owedPull = markingProgressRunner)
        eventually("both stores' first pulls applied") { calls() == 1 && progressCalls() == 1 && !owed() && !progressOwed() }
        awaitPullsQuiet("the first pulls")
    }

    private fun begin() = IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))

    /** B3a: the profile drain's teardown was not confirmed; the barrier returns to the same `Open`. */
    private fun b3a() = IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.TeardownUnconfirmed))

    /** A no-op profile apply: the drain settles, the gate admits the apply, and it applies nothing. */
    private fun noOpApply() {
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1, applied = false))
    }

    /**
     * L2 (4.23), 2b4-1 with B3a: both stores pulled; a profile select begins (Draining, the departure); an
     * activity sync's refresh is refused for both stores (`Start` under Draining) and the sync step reads
     * both covered; B3a returns to the same load. Each store is pulled exactly once more and neither is owed.
     */
    @Test
    fun aDrainThatReturnsToTheSameLoadPullsEachStoreOnce() = returnToTheSameLoad("B3a") { b3a() }

    /** The same with a no-op profile apply (`ApplyFinished(applied = false)`) in place of B3a. */
    @Test
    fun aNoOpProfileApplyThatReturnsToTheSameLoadPullsEachStoreOnce() = returnToTheSameLoad("a no-op apply") { noOpApply() }

    private fun returnToTheSameLoad(how: String, ret: () -> Unit) {
        enterBothPulled()
        val s = seq()
        begin()
        assertIs<IdentityPhase.Draining>(IdentityRuntime.snapshot().phase)
        for (store in OwnedStoreId.entries) {
            assertNull(takeTicket(s, store), "$store's sync refresh took a ticket under Draining")
            assertTrue(WatchStateOwner.pullCovered(store), "$store: the sync step reads the refused refresh covered")
            assertTrue(WatchStateOwner.isPullOwed(store), "$store is owed by the departure while closed (P15)")
        }
        ret()
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase, how)
        eventually("$how: each store pulled at the return") { calls() == 2 && progressCalls() == 2 && !owed() && !progressOwed() }
        awaitPullsQuiet("$how: the return's pulls")
        assertEquals(2, calls(), "$how: watched pulls")
        assertEquals(2, progressCalls(), "$how: progress pulls")
        assertEquals(s, seq(), "$how: the load is the same")
    }

    /**
     * L2 (4.23), the inferred step: signed in with both stores pulled, a same-account serial change opens
     * a window, the chain ends and the window closes with nothing published. Both stores are pulled exactly
     * once and the load seq is unchanged.
     */
    @Test
    fun aSameAccountSerialWindowOwesBothStores() {
        enterBothPulled()
        val s = seq()
        IdentityImmediate.serialChanging()
        assertFalse(IdentityRuntime.snapshot().phase is IdentityPhase.Open, "the serial window closed the phase")
        assertTrue(owed() && progressOwed(), "both stores are owed by the window's departure")
        IdentityImmediate.chainEnded()
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase)
        eventually("both stores pulled after the window") { calls() == 2 && progressCalls() == 2 && !owed() && !progressOwed() }
        awaitPullsQuiet("the window's pulls")
        assertEquals(2, calls())
        assertEquals(2, progressCalls())
        assertEquals(s, seq(), "the window kept the load")
    }

    /**
     * L2 (4.23), production's shape of a refusal: a real Begin and drain, an observer emission refused while
     * the apply runs (R3; a drain admits it, R7 refuses only `Start`), then an apply that applies nothing
     * returns to the same load. The return pulls the watched store once, serving both the departure's debt
     * and the refusal's. It is not a B3a case: B3a returns from Draining, where an observer write is admitted
     * and only `Start` is refused, and a refused caller raises no debt; so no refusal debt can arise in a B3a period.
     */
    @Test
    fun aRefusalWhileClosedAndItsDepartureArePulledOnceAtTheReturn() {
        enterBothPulled()
        val emission = watchedTicket()
        begin()
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        assertIs<IdentityPhase.Applying>(IdentityRuntime.snapshot().phase) // a profile drain settles into its apply
        assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") })
        // 3c-8: the departure is the only progress demand here, so the progress store shows the departure's own debt.
        assertTrue(progressOwed(), "the departure did not owe the progress store")
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1, applied = false))
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase)
        eventually("the return pulled both stores") { calls() == 2 && progressCalls() == 2 && !owed() && !progressOwed() }
        awaitPullsQuiet("the return's pull")
        assertEquals(2, calls(), "one pull serves both the departure's and the refusal's debt")
        assertEquals(2, progressCalls(), "the departure's progress debt was not pulled exactly once")
    }

    private enum class OldEnd { Failed, Cancelled, Threw }

    /**
     * L2 (4.23) design round finding 1, P16: a job holding its ticket across a drain and B3a is joined by the
     * driver at the return. Its end (Failed with no cause, Cancelled, or Threw) never attempted the departure's
     * debt, so the store is pulled exactly once more, after the departure, and is then not owed.
     *
     * What each variant proves (round 3, 3c-2): the watched variants and progress Threw go through the newer-demand
     * rule (P16). Progress Failed does not: the progress runner here records its failure and returns no ticket,
     * and the return's request set `rewake` while it ran, so its end re-requests by that rewake; it proves rewake.
     */
    @Test
    fun anOlderJobJoinedAtTheReturnStillLeavesTheDeparturePulled() {
        for (end in OldEnd.entries) olderWatchedJob(end)
        olderProgressJob(failed = true)
        olderProgressJob(failed = false)
    }

    private fun olderWatchedJob(oldEnd: OldEnd) {
        val held = CompletableDeferred<Unit>()
        val progressHeld = CompletableDeferred<Unit>()
        var holdProgress = false
        val tickets = mutableListOf<LoadTicket>()
        val watched: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, _, _ ->
            val t = takeTicket(s, OwnedStoreId.Watched)
            val first = t != null && synchronized(lock) { tickets += t; tickets.size == 1 }
            if (first) held.await()
            when {
                t == null -> null
                first && oldEnd == OldEnd.Failed -> PullJobEnd(t.stamp, OwedPullJobOutcome.Failed)
                first && oldEnd == OldEnd.Cancelled -> throw CancellationException("test: the old job is cancelled")
                first -> error("test: the old job threw")
                else -> PullJobEnd(t.stamp, if (mark(s, t)) OwedPullJobOutcome.Succeeded else OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad))
            }
        }
        try {
            OwnerFixture.enter(slot = 1, watchedPull = watched, owedPull = { s -> if (holdProgress) progressHeld.await(); markingProgressRunner(s) })
            eventually("$oldEnd: the old job took its ticket") { synchronized(lock) { tickets.size } == 1 }
            eventually("$oldEnd: the first progress pull ended") { !progressOwed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
            holdProgress = true
            begin()
            b3a()
            WatchStateOwner.runOwedPullIfNeeded() // the driver's request at the return joins the running job
            // 3c-1: a launch stores its handle in the deciding hold, so the count is exact here: the old watched job
            // and the departure's progress job (held). A watched job launched beside the old one makes it 3.
            assertEquals(2, WatchStateOwner.pullJobsInFlightForTest(), "$oldEnd: the return launched beside the running job")
            progressHeld.complete(Unit)
            held.complete(Unit)
            eventually("$oldEnd: one more pull after the departure") { synchronized(lock) { tickets.size } == 2 && !owed() }
            awaitPullsQuiet("$oldEnd: the re-request")
            assertEquals(2, synchronized(lock) { tickets.size }, "$oldEnd: exactly one more pull")
        } finally {
            progressHeld.complete(Unit)
            held.complete(Unit)
            OwnerFixture.exit(slot = 1)
        }
    }

    /** The progress store's run: its old job fails ([failed], `progressPullFailed`) or throws after its ticket. */
    private fun olderProgressJob(failed: Boolean) {
        val held = CompletableDeferred<Unit>()
        val tickets = mutableListOf<LoadTicket>()
        val progress: suspend (Long) -> Unit = { s ->
            val t = takeTicket(s, OwnedStoreId.Progress)
            val first = t != null && synchronized(lock) { tickets += t; tickets.size == 1 }
            if (first) {
                held.await()
                if (failed) WatchStateOwner.progressPullFailed(checkNotNull(t)) else error("test: the old progress job threw")
            } else if (t != null) mark(s, t)
        }
        val what = if (failed) "progress Failed" else "progress Threw"
        try {
            OwnerFixture.enter(slot = 1, watchedPull = runner, owedPull = progress)
            eventually("$what: the old job took its ticket") { synchronized(lock) { tickets.size } == 1 }
            begin()
            b3a()
            WatchStateOwner.runOwedPullIfNeeded()
            held.complete(Unit)
            eventually("$what: one more pull after the departure") { synchronized(lock) { tickets.size } == 2 && !progressOwed() }
            awaitPullsQuiet("$what: the re-request")
            assertEquals(2, synchronized(lock) { tickets.size }, "$what: exactly one more pull")
        } finally {
            held.complete(Unit)
            OwnerFixture.exit(slot = 1)
        }
    }

    // ================================================================================== 4.24 P17 (3a1-1)
    // An owed run is never a demand. The progress job's body is the real coordinator's owed run
    // (`WatchProgressSourceCoordinator.owedProgressPull`, the installer's own reference), whose transition makes
    // its watched request through `WR.requestPull`; the watched job is this class's [runner]. The departure and
    // the return go through real barrier steps. [owedRunHold] holds each owed run in the test's runner, before
    // `owedProgressPull`, so the hold does not depend on the seq the mutations remove; case 6 uses the
    // coordinator's own seam, between the view read and the context.

    private val progressAdapter = RecordingSyncAdapter()
    private var originalAdapter: ProgressSyncAdapter? = null
    private var originalMetaFetcher: (suspend (String, String) -> com.nuvio.app.features.details.MetaDetails?)? = null

    /** The seq of each watched run, in launch order (case 6 counts the moved load's runs). */
    private val runSeqs = mutableListOf<Long>()

    private fun runsOf(s: Long) = synchronized(lock) { runSeqs.count { it == s } }
    private var coordinated = false

    @Volatile
    private var owedRunHold: CompletableDeferred<Unit>? = null

    /** Each owed run's seq and how it ended ("ran" or "cancelled"), with its transition's result when it ran. */
    private val owedRuns = mutableListOf<Pair<Long, String>>()

    @Volatile
    private var owedRunResult: Boolean? = null

    private val coordinatedOwedRun: suspend (Long) -> Unit = { s ->
        try {
            owedRunHold?.await()
            WatchProgressSourceCoordinator.owedProgressPull(s)
            owedRunResult = WatchProgressSourceCoordinator.uiState.value.lastRefreshSucceeded
            synchronized(lock) { owedRuns += s to "ran" }
        } catch (e: CancellationException) {
            synchronized(lock) { owedRuns += s to "cancelled" }
            throw e
        }
    }

    private fun owedRuns() = synchronized(lock) { owedRuns.toList() }

    /** Watched fetches since [enterCoordinated] ended. */
    @Volatile
    private var base = 0

    private fun fetches() = calls() - base

    /** Slot 1 loaded with the coordinator's owed run; the load's first pulls have ended. */
    private fun enterCoordinated(signedIn: Boolean = false) {
        coordinated = true
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = progressAdapter
        WatchProgressRepository.nuvioSignedInForTest = { signedIn }
        originalMetaFetcher = WatchProgressRepository.metaFetcher
        WatchProgressRepository.metaFetcher = { _, _ -> null }
        OwnerFixture.enter(slot = 1, watchedPull = runner, owedPull = coordinatedOwedRun)
        WatchProgressRepository.nuvioSignedInForTest = { signedIn }
        // No count at the entry: under M36 the load's own first owed run is a demand and may pull twice; each case
        // counts from here, so orders 2 and 3 carry the kill themselves.
        eventually("the load's first pulls ended") { calls() >= 1 && !owed() && !progressOwed() && WatchStateOwner.pullJobsInFlightForTest() == 0 && owedRuns().size == 1 }
        base = calls()
        synchronized(lock) { owedRuns.clear() }
        owedRunResult = null
        while (progressAdapter.pullStarted.tryReceive().isSuccess) Unit
    }

    /**
     * 12-19 (the tvOS leg): the owed run's watched caller reaches the owner 0.5 to 0.7 s after its transition starts on
     * native, so a fixed wait missed the join. This arms a signal for the caller's own request instead: the outermost
     * commit lock taken with `WatchedRepository.requestPull` on the stack (its one caller is the coordinator's watched
     * request; the owner launches the return's job without it). The match depends on that function's NAME and on a
     * symbolised stack, which is why [awaitCallerAtJoin] fails loudly when the signal never fires. Arm it after the
     * entry (the entry's own owed run makes the same request). The hook only completes a deferred and never throws
     * (a throw would leak the commit depth); tearDown clears it.
     */
    private fun armCallerAtJoin(): CompletableDeferred<Unit> {
        val reached = CompletableDeferred<Unit>()
        IdentityLocks.lockTraceForTest = { lock ->
            if (lock == "commit" && !reached.isCompleted && "requestPull" in Throwable().stackTraceToString()) reached.complete(Unit)
        }
        return reached
    }

    /** Waits for [armCallerAtJoin]'s signal; a timeout is a failure (the seam broke), never a silent pass or a sleep. */
    private fun awaitCallerAtJoin(reached: CompletableDeferred<Unit>) {
        val fired = runBlocking { withTimeoutOrNull(5_000) { reached.await(); true } } ?: false
        IdentityLocks.lockTraceForTest = null
        assertTrue(fired, "the owed run's watched caller never took the commit lock with WatchedRepository.requestPull on the stack (renamed, or a stack without symbols)")
    }

    /** A real profile select's Begin and a settled drain (the departure owes both stores), then an apply that applies nothing. */
    private fun departAndReturn() {
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        assertIs<IdentityPhase.Applying>(IdentityRuntime.snapshot().phase)
        assertTrue(owed() && progressOwed(), "the departure owes both stores")
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1, applied = false))
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase)
    }

    private fun demand(): kotlinx.coroutines.Deferred<com.nuvio.app.features.watchprogress.WatchProgressSourceTransitionResult> =
        CoroutineScope(Dispatchers.Default).async { WatchProgressSourceCoordinator.refreshActiveSource(profileId = 1, force = true) }

    /** Progress pulls started since the last call (4c-12: the recording adapter signals one per progress refresh; signed in only). */
    private fun progressPulls(): Int {
        var n = 0
        while (progressAdapter.pullStarted.tryReceive().isSuccess) n++
        return n
    }

    /**
     * The return's owed run ran once and was told both stores refreshed; [watched] watched fetches since the entry.
     * [progress] (4c-12, spec 4.24 "one progress refresh"): progress pulls since the entry, for a signed-in entry.
     */
    private fun assertReturnPulledOnce(watched: Int, what: String, progress: Int? = null) {
        eventually("$what: the return's jobs ended") { WatchStateOwner.pullJobsInFlightForTest() == 0 && owedRuns().isNotEmpty() }
        assertEquals(watched, fetches(), "$what: watched fetches since the entry")
        progress?.let { assertEquals(it, progressPulls(), "$what: progress refreshes since the entry") }
        assertFalse(owed(), "$what: the watched store is still owed")
        assertFalse(progressOwed(), "$what: the progress store is still owed")
        assertEquals(listOf(seq() to "ran"), owedRuns(), "$what: the owed run")
        assertEquals(true, owedRunResult, "$what: the owed run's transition was not told both stores refreshed")
    }

    /**
     * Order 1: the owed run's watched caller arrives before the return's watched job applies (sense 1: it joins).
     * The job is held until the caller has taken the commit lock for its request ([armCallerAtJoin]); the join is
     * decided in that hold, and the job cannot end before it (its ticket section needs the same lock). The join's
     * pin is `OwedPullsTest.anOwedRunCallerOfAnOwedStoreJoinsOrStartsTheOneJob`.
     */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhicheverLegFinishesFirstOrder1() {
        enterCoordinated(signedIn = true)
        gate = CompletableDeferred()
        val callerAtJoin = armCallerAtJoin()
        departAndReturn()
        eventually("the return's watched job is running") { fetches() == 1 }
        awaitCallerAtJoin(callerAtJoin)
        checkNotNull(gate).complete(Unit)
        assertReturnPulledOnce(watched = 1, what = "order 1", progress = 1)
    }

    /** Order 2: the caller arrives after the watched apply and before the job's end. It is served at once (M36: a demand that waits). */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhicheverLegFinishesFirstOrder2() {
        enterCoordinated(signedIn = true)
        afterMark = CompletableDeferred()
        owedRunHold = CompletableDeferred()
        departAndReturn()
        eventually("the return's watched job applied and holds before its end") { fetches() == 1 && !owed() }
        checkNotNull(owedRunHold).complete(Unit)
        eventually("the owed run was answered while the watched job still ran", timeoutMs = 5_000) { owedRuns().isNotEmpty() }
        checkNotNull(afterMark).complete(Unit)
        assertReturnPulledOnce(watched = 1, what = "order 2", progress = 1)
    }

    /** Order 3: the caller arrives after the watched job's end. It is served (M36: a demand that launches a second pull). */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhicheverLegFinishesFirstOrder3() {
        enterCoordinated(signedIn = true)
        owedRunHold = CompletableDeferred()
        departAndReturn()
        eventually("the return's watched job ended and the owed run is held") { fetches() == 1 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
        checkNotNull(owedRunHold).complete(Unit)
        assertReturnPulledOnce(watched = 1, what = "order 3", progress = 1)
    }

    /** The failure case: the return's watched job fails (transient). The owed run joined it (sense 1) and is told not refreshed; D7 schedules its one retry, unchanged (M36c). */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhicheverLegFinishesFirstWhenTheWatchedPullFails() {
        enterCoordinated()
        gate = CompletableDeferred()
        failNext = true
        val callerAtJoin = armCallerAtJoin()
        departAndReturn()
        eventually("the return's watched job is running") { fetches() == 1 }
        awaitCallerAtJoin(callerAtJoin)
        checkNotNull(gate).complete(Unit)
        eventually("the owed run ended") { owedRuns().isNotEmpty() && WatchStateOwner.pullJobsInFlightForTest() == 0 }
        // The count first, so a caller that missed the join names itself rather than reading as a wrong result.
        assertEquals(1, fetches(), "the owed run's caller arrived after the failed job ended and started its own pull (late caller, not a join), or the failure launched a pull beside its retry")
        assertEquals(false, owedRunResult, "a failed watched pull was reported refreshed")
        assertTrue(retryDelay != null, "a transient failure scheduled no retry (D7)")
        assertEquals(listOf(seq() to "ran"), owedRuns())
    }

    /** Case 5a: a demand's watched leg ran before the departure and it holds both mutexes; the owed run waits behind it and is served. */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceBehindADemandWhoseWatchedLegRanFirst() {
        enterCoordinated(signedIn = true)
        val held = CompletableDeferred<Unit>()
        progressAdapter.pullGate = held
        val demand = demand()
        runBlocking { awaitReceive(progressAdapter.pullStarted) } // the demand holds both mutexes
        eventually("the demand's own watched pull ended") { fetches() == 1 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 0 }
        departAndReturn()
        eventually("the return's watched job ended, the owed run waits") { fetches() == 2 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
        held.complete(Unit)
        assertTrue(runBlocking { withTimeout(10_000) { demand.await() } }.watchedHistoryRefreshed, "the demand")
        assertReturnPulledOnce(watched = 2, what = "5a: the demand's fetch and the return's")
    }

    /** Case 5b: a demand asks after the return's watched job ended (its own pull); the owed run waits behind it and adds none (M36: a third). */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhenADemandAsksAfterTheReturnsPullEnded() {
        enterCoordinated(signedIn = true)
        owedRunHold = CompletableDeferred()
        departAndReturn()
        eventually("the return's watched job ended, the owed run is held") { fetches() == 1 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
        val held = CompletableDeferred<Unit>()
        progressAdapter.pullGate = held
        val demand = demand()
        runBlocking { awaitReceive(progressAdapter.pullStarted) }
        eventually("the demand's own watched pull ended") { fetches() == 2 && !owed() }
        checkNotNull(owedRunHold).complete(Unit) // the owed run now waits behind the demand
        held.complete(Unit)
        assertTrue(runBlocking { withTimeout(10_000) { demand.await() } }.watchedHistoryRefreshed, "the demand")
        assertReturnPulledOnce(watched = 2, what = "5b: the driver's fetch and the demand's")
    }

    /** Case 5c: a demand is admitted in the return job's mark-to-end window: told not refreshed (sense 2), the end's re-request pulls; the owed run adds none. */
    @Test
    fun aReturnToTheSameLoadPullsWatchedOnceWhenADemandJoinsTheReturnsJobAfterItsApply() {
        enterCoordinated(signedIn = true)
        owedRunHold = CompletableDeferred()
        val window = CompletableDeferred<Unit>()
        afterMark = window
        departAndReturn()
        eventually("the return's watched job applied and holds before its end") { fetches() == 1 && !owed() }
        val held = CompletableDeferred<Unit>()
        progressAdapter.pullGate = held
        val demand = demand()
        runBlocking { awaitReceive(progressAdapter.pullStarted) }
        eventually("the demand raised its debt and joined the running job") { owed() }
        checkNotNull(owedRunHold).complete(Unit) // the owed run waits behind the demand
        afterMark = null
        window.complete(Unit)
        eventually("the end's re-request applied") { fetches() == 2 && !owed() }
        held.complete(Unit)
        assertFalse(runBlocking { withTimeout(10_000) { demand.await() } }.watchedHistoryRefreshed, "a demand joined in the mark-to-end window is told not refreshed (sense 2)")
        assertReturnPulledOnce(watched = 2, what = "5c: the driver's fetch and its re-request")
    }

    /** The control: the same order-3 position taken by a demand (no owed seq) launches its own watched pull. */
    @Test
    fun aDemandAfterTheReturnsWatchedPullLaunchesItsOwn() {
        enterCoordinated()
        owedRunHold = CompletableDeferred()
        departAndReturn()
        eventually("the return's watched job ended and the owed run is held") { fetches() == 1 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
        assertTrue(runBlocking { withTimeout(10_000) { demand().await() } }.watchedHistoryRefreshed)
        assertEquals(2, fetches(), "a demand after the return's pull did not launch its own")
        checkNotNull(owedRunHold).complete(Unit)
        assertReturnPulledOnce(watched = 2, what = "the control")
    }

    /** The control in order 2: a demand in the mark-to-end window joins, is told not refreshed, and the end re-requests (two launches). */
    @Test
    fun aDemandInTheReturnsMarkToEndWindowIsReRequested() {
        enterCoordinated()
        owedRunHold = CompletableDeferred()
        val window = CompletableDeferred<Unit>()
        afterMark = window
        departAndReturn()
        eventually("the return's watched job applied and holds before its end") { fetches() == 1 && !owed() }
        val demand = demand()
        eventually("the demand raised its debt") { owed() }
        afterMark = null
        window.complete(Unit)
        assertFalse(runBlocking { withTimeout(10_000) { demand.await() } }.watchedHistoryRefreshed)
        eventually("the end's re-request applied") { fetches() == 2 && !owed() }
        checkNotNull(owedRunHold).complete(Unit)
        assertReturnPulledOnce(watched = 2, what = "the order-2 control")
    }

    /**
     * Case 6, variant 1 (M36d): a same-slot reinstall to q' between the owed run's view read and its context. The run
     * of q is bound to q and ends Cancelled by the transition's earlier-load check; q' is pulled once, by its own job.
     */
    @Test
    fun anOwedRunWhoseLoadMovesBeforeItsContextIsCancelled() {
        enterCoordinated()
        val q = seq()
        var reinstalled = false
        // The owed run starts on its own thread. Its reload puts the phase back to Applying for a moment, so it waits
        // until departAndReturn has read Open; without this, that check could land inside the reload and fail.
        val returned = CompletableDeferred<Unit>()
        WatchProgressSourceCoordinator.beforeOwedContextForTest = {
            if (!reinstalled) {
                reinstalled = true
                returned.await()
                OwnerFixture.loadInApply(1)
                WatchStateOwner.runOwedPullIfNeeded()
            }
        }
        try {
            departAndReturn()
        } finally {
            returned.complete(Unit)
        }
        eventually("both owed runs ended") { owedRuns().size == 2 && WatchStateOwner.pullJobsInFlightForTest() == 0 && !owed() && !progressOwed() }
        val moved = seq()
        assertTrue(moved > q, "the reinstall did not move the load")
        assertEquals(setOf(q to "cancelled", moved to "ran"), owedRuns().toSet(), "the moved run was not cancelled, or q' was not pulled by its own run")
        assertEquals(1, runsOf(moved), "q' was not pulled exactly once")
        assertEquals(true, owedRunResult, "q''s own run")
    }

    /** Case 6, variant 2: the reinstall is made while the owed run of q waits on the coordinator's mutex behind a demand. */
    @Test
    fun anOwedRunWhoseLoadMovesWhileItWaitsOnTheMutexIsCancelled() {
        enterCoordinated(signedIn = true)
        val q = seq()
        val held = CompletableDeferred<Unit>()
        progressAdapter.pullGate = held
        val demand = demand()
        runBlocking { awaitReceive(progressAdapter.pullStarted) }
        eventually("the demand's own watched pull ended") { fetches() == 1 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 0 }
        departAndReturn()
        eventually("the return's watched job ended, the owed run of q waits") { fetches() == 2 && !owed() && WatchStateOwner.pullJobsInFlightForTest() == 1 }
        OwnerFixture.loadInApply(1)
        WatchStateOwner.runOwedPullIfNeeded()
        held.complete(Unit)
        runBlocking { withTimeout(10_000) { runCatching { demand.await() } } }
        eventually("both owed runs ended") { owedRuns().size == 2 && WatchStateOwner.pullJobsInFlightForTest() == 0 && !owed() && !progressOwed() }
        val moved = seq()
        assertEquals(setOf(q to "cancelled", moved to "ran"), owedRuns().toSet())
        assertEquals(3, fetches(), "watched fetches: the demand's, the return's (q) and q''s own")
        assertEquals(1, runsOf(moved), "q' was not pulled exactly once")
    }

    // ================================================================================== O1b2 W4 (BUG-295)
    // The owed job's one follow-up (decision DD, shape (ii)). The change is made through the source setting, a field
    // of the context the observer and the job both read; a provider connection or an auth change reaches the same
    // comparison (`OwedFollowUpTest` covers every field). Every source other than the fixture's resolves to the same
    // effective source here (no tracker signed in), so only the requested source moves.

    @Volatile
    private var sourceBefore: WatchProgressSource? = null

    private fun setSource(source: WatchProgressSource) {
        if (sourceBefore == null) sourceBefore = TrackingSettingsRepository.uiState.value.watchProgressSource
        TrackingSettingsRepository.setWatchProgressSource(source, 1)
    }

    /** Sources other than the current setting, in a fixed order. */
    private fun otherSources(): List<WatchProgressSource> = WatchProgressSource.entries - TrackingSettingsRepository.uiState.value.watchProgressSource

    /** The requested source of the last transition the coordinator ran (its context). */
    private fun shown(): WatchProgressSource = WatchProgressSourceCoordinator.uiState.value.requestedSource

    private fun jobsEnded() = owedRuns().isNotEmpty() && WatchStateOwner.pullJobsInFlightForTest() == 0

    /**
     * Arms a signal for a commit-lock hold with [frame] on the stack; for `runOwedPullIfNeeded`, arm it after the
     * return (the driver makes the same call): the observer's emission reached the owner as `Request(Owed)`, so the
     * running job consumed it. Same stack match as [armCallerAtJoin].
     */
    private fun armCommitFrom(frame: String): CompletableDeferred<Unit> {
        val reached = CompletableDeferred<Unit>()
        IdentityLocks.lockTraceForTest = { lock ->
            if (lock == "commit" && !reached.isCompleted && frame in Throwable().stackTraceToString()) reached.complete(Unit)
        }
        return reached
    }

    private fun awaitCommitFrom(reached: CompletableDeferred<Unit>, what: String) {
        val fired = runBlocking { withTimeoutOrNull(5_000) { reached.await(); true } } ?: false
        IdentityLocks.lockTraceForTest = null
        assertTrue(fired, what)
    }

    /** The return's owed job J resolved its context and holds in its progress pull; returns the gate. */
    private fun returnAndHoldTheOwedJob(): CompletableDeferred<Unit> {
        val held = CompletableDeferred<Unit>()
        progressAdapter.pullGate = held
        departAndReturn()
        runBlocking { awaitReceive(progressAdapter.pullStarted) }
        return held
    }

    /** A change while J holds: the observer's emission is consumed by J (its `Request(Owed)` only re-wakes J). */
    private fun changeConsumedByTheOwedJob(source: WatchProgressSource) = changeConsumedByTheOwedJob { setSource(source) }

    /** As above, for any [change] the observer's context reads (round 5 finding 2: a tracker's sign-in). */
    private fun changeConsumedByTheOwedJob(change: () -> Unit) {
        val consumed = armCommitFrom("runOwedPullIfNeeded")
        change()
        awaitCommitFrom(consumed, "the observer's emission never reached the owner as Request(Owed) while the owed job ran")
    }

    /** R-295a: J missed a change made after it resolved its context; its one follow-up attempts it (M68, M71). */
    @Test
    fun anOwedJobThatMissedASourceChangeRunsOneFollowUp() {
        enterCoordinated(signedIn = true)
        val changed = otherSources().first()
        val held = returnAndHoldTheOwedJob()
        changeConsumedByTheOwedJob(changed)
        held.complete(Unit)
        eventually("the owed job and its follow-up ended") { jobsEnded() }
        assertEquals(changed, shown(), "the change made while the owed job ran was never attempted (BUG-295)")
        assertEquals(true, WatchProgressSourceCoordinator.uiState.value.lastRefreshSucceeded, "the follow-up's result")
        assertEquals(1, progressPulls(), "progress pulls after the owed job's own: the follow-up's, once")
        assertEquals(2, fetches(), "watched fetches: the return's and the follow-up's")
        assertEquals(listOf(seq() to "ran"), owedRuns())
        assertFalse(owed() || progressOwed(), "a store is still owed")
    }

    /** R-295b (P17 kept): an owed job whose context did not change runs nothing more. */
    @Test
    fun anOwedJobWhoseContextDidNotChangeRunsNoFollowUp() {
        enterCoordinated(signedIn = true)
        val before = shown()
        departAndReturn()
        assertReturnPulledOnce(watched = 1, what = "no change", progress = 1)
        assertEquals(before, shown())
    }

    /** R-295d (CD kept): a failed owed job with an unchanged context gets no follow-up; D7's retry is the only further pull (M69). */
    @Test
    fun aFailedOwedJobIsNotRetriedByTheFollowUp() {
        enterCoordinated(signedIn = true)
        gate = CompletableDeferred()
        failNext = true
        val callerAtJoin = armCallerAtJoin()
        departAndReturn()
        eventually("the return's watched job is running") { fetches() == 1 }
        awaitCallerAtJoin(callerAtJoin)
        checkNotNull(gate).complete(Unit)
        eventually("the owed run ended") { jobsEnded() }
        assertEquals(1, fetches(), "a watched pull followed the failed owed job (a retry outside D7's spacing)")
        assertEquals(1, progressPulls(), "a progress pull followed the failed owed job")
        assertEquals(false, owedRunResult, "a failed watched pull was reported refreshed")
        assertTrue(retryDelay != null, "a transient failure scheduled no retry (D7)")
    }

    /** Case (a): a change during the follow-up, once the store no longer owes, is attempted by the observer after it. */
    @Test
    fun aChangeDuringTheFollowUpIsAppliedAfterIt() {
        enterCoordinated(signedIn = true)
        val (first, second) = otherSources().let { it[0] to it[1] }
        val held = returnAndHoldTheOwedJob()
        changeConsumedByTheOwedJob(first)
        val followUpHeld = CompletableDeferred<Unit>()
        progressAdapter.pullGate = followUpHeld
        held.complete(Unit)
        runBlocking { awaitReceive(progressAdapter.pullStarted) } // the follow-up's progress pull holds
        eventually("the owed job's progress applied") { !progressOwed() }
        assertEquals(first, shown(), "the follow-up runs for the first change")
        setSource(second) // the observer's ordinary branch waits on the coordinator's mutex
        followUpHeld.complete(Unit)
        eventually("the observer attempted the second change after the follow-up") { shown() == second && jobsEnded() && !WatchProgressSourceCoordinator.uiState.value.isRefreshing }
        assertEquals(1, progressPulls(), "progress pulls after the follow-up's: the observer's transition, once")
        assertEquals(listOf(seq() to "ran"), owedRuns())
    }

    /**
     * Case (b), a characterisation (best-effort, logged): the owed job's progress pull failed, a first change ran as
     * its follow-up, and a second change made during the follow-up, while the store still owed, re-woke the job. The
     * follow-up's apply leaves nothing owed, so the second change waits for the next trigger (here a demand).
     */
    @Test
    fun aSecondChangeDuringAFailedOwedRunsFollowUpWaitsForTheNextTrigger() {
        enterCoordinated(signedIn = true)
        val (first, second) = otherSources().let { it[0] to it[1] }
        gate = CompletableDeferred() // the return's watched job holds; the owed job's watched caller joins it
        var failPull = true
        progressAdapter.onPull = { if (failPull) { failPull = false; throw IllegalStateException("test: the owed job's progress pull fails") } }
        val callerAtJoin = armCallerAtJoin()
        departAndReturn()
        awaitCallerAtJoin(callerAtJoin)
        assertTrue(progressOwed(), "the owed job's failed progress pull left the store owed")
        changeConsumedByTheOwedJob(first)
        val followUpHeld = CompletableDeferred<Unit>()
        progressAdapter.pullGate = followUpHeld
        checkNotNull(gate).complete(Unit)
        runBlocking { awaitReceive(progressAdapter.pullStarted) } // the follow-up's progress pull holds; the store still owes
        assertTrue(progressOwed(), "the store owes during the follow-up")
        changeConsumedByTheOwedJob(second)
        followUpHeld.complete(Unit)
        eventually("the owed job and its follow-up ended") { jobsEnded() && !progressOwed() }
        assertEquals(first, shown(), "the follow-up ran for the first change")
        assertEquals(second, TrackingSettingsRepository.uiState.value.watchProgressSource)
        assertEquals(listOf(seq() to "ran"), owedRuns(), "the re-woken job found nothing owed and ran no second job")
        assertTrue(runBlocking { withTimeout(10_000) { demand().await() } }.succeeded, "the next trigger")
        assertEquals(second, shown(), "the next trigger attempts the second change")
    }

    /** R-295c (best-effort, DH): a pause set before the job's comparison means no follow-up; the resume replays one transition (M72). */
    @Test
    fun aFollowUpIsSkippedWhenPausedBeforeIt() {
        enterCoordinated(signedIn = true)
        val before = shown()
        val changed = otherSources().first()
        val held = returnAndHoldTheOwedJob()
        changeConsumedByTheOwedJob(changed)
        WatchProgressSourceCoordinator.pauseAutomaticTransitions()
        held.complete(Unit)
        eventually("the owed job ended") { jobsEnded() }
        assertEquals(before, shown(), "a follow-up ran while transitions were paused")
        assertEquals(0, progressPulls(), "a progress pull followed the owed job while paused")
        WatchProgressSourceCoordinator.resumeAutomaticTransitions()
        eventually("the resume replayed one transition") { shown() == changed && !WatchProgressSourceCoordinator.uiState.value.isRefreshing && WatchStateOwner.pullJobsInFlightForTest() == 0 }
        assertEquals(1, progressPulls(), "the resume's replay pulled progress once")
    }

    /**
     * The follow-up is a transition, as the observer's (beta.29 ran one per context), never a forced refresh (M70): the
     * owed job attempted a first change and failed; the setting went back during it, to the context the coordinator last
     * applied. The follow-up for that context finds it applied and pulls nothing; D7's retry stays the only watched pull.
     */
    @Test
    fun aFollowUpForTheLastAppliedContextPullsNothing() {
        enterCoordinated(signedIn = true)
        val applied = TrackingSettingsRepository.uiState.value.watchProgressSource
        val first = otherSources().first()
        gate = CompletableDeferred()
        failNext = true
        WatchProgressSourceCoordinator.beforeOwedContextForTest = { setSource(first) } // the owed job resolves the first change
        val callerAtJoin = armCallerAtJoin()
        departAndReturn()
        eventually("the return's watched job is running") { fetches() == 1 }
        awaitCallerAtJoin(callerAtJoin)
        WatchProgressSourceCoordinator.beforeOwedContextForTest = null
        setSource(applied) // back to the applied context while the owed job holds
        checkNotNull(gate).complete(Unit)
        eventually("the owed job and every transition ended") { jobsEnded() && !WatchProgressSourceCoordinator.uiState.value.isRefreshing }
        assertEquals(applied, shown(), "the follow-up for the applied context")
        assertEquals(1, progressPulls(), "progress pulls: the owed job's only; the follow-up for the applied context refreshed")
        assertEquals(1, fetches(), "watched fetches: the failed return's only")
        assertTrue(retryDelay != null, "D7 scheduled its retry")
    }

    // ================================================================== O1b2 W4, Codex round 5 finding 2
    // The cases above change only the requested source; the effective source stays Nuvio Sync. Here a tracker signs in
    // or out while the owed job runs, so the follow-up's context has a new EFFECTIVE source: it must activate that
    // source on both stores (each store's source generation moves once) and pull both under the new generation, once.
    //
    // The tracker is Trakt with a sign-in the test switches, and no network: every owned progress refresh re-registers
    // Trakt's real progress provider (ensureTrackingProvidersRegistered) and then loads every registered sign-in
    // (TrackingProviderRegistry.ensureLoaded) before it picks the provider, so the fake sign-in's load puts the offline
    // progress provider back each time. Trakt's own auth registers once (its object's init), so the fake sign-in stays.
    // The offline provider's refresh succeeds with no rows, counts itself and holds on [traktGate]; Trakt's own
    // repository gets no headers, so any real Trakt refresh returns before it builds a request.

    private class OfflineTraktProgress(real: TrackingProgressProvider, private val onRefresh: suspend () -> Unit) : TrackingProgressProvider by real {
        override fun ensureLoaded() = Unit
        override fun onActivated() = Unit
        override suspend fun refresh(force: Boolean, sourceChanged: Boolean) = onRefresh()
        override fun snapshot() = TrackingProgressSnapshot(hasLoadedRemoteProgress = true)
    }

    /**
     * The registry has no unregister: [TrackingProviderRegistry.register] adds an auth provider to its profile-store set for
     * good, so re-registering the original restores the lookup and the observer but leaves this object in the set for the
     * rest of the process (Codex round 6 finding 2). tearDown therefore [retire]s it: signed out, holding no provider (the
     * offline one's refresh callback reaches the test instance), every lifecycle method a no-op.
     */
    private class SwitchableTraktAuth(signedIn: Boolean, progress: TrackingProgressProvider) : TrackingAuthProvider {
        val signedIn = MutableStateFlow(signedIn)

        @Volatile
        private var progress: TrackingProgressProvider? = progress
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ, TrackingCapability.WATCHED_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = this.signedIn
        override fun ensureLoaded() {
            progress?.let(TrackingProviderRegistry::registerProgressProvider)
        }
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit

        fun retire() {
            progress = null
            signedIn.value = false
        }
    }

    @Volatile
    private var traktRestore: (() -> Unit)? = null

    @Volatile
    private var traktGate: CompletableDeferred<Unit>? = null
    private val traktRefreshStarted = Channel<Unit>(Channel.UNLIMITED)
    private var traktRefreshes = 0

    private fun traktRefreshes() = synchronized(lock) { traktRefreshes }

    /**
     * Trakt switchable and offline (see above), requested; tearDown restores the auth and the providers (the class's
     * setup has blanked the real sign-in and nulled Trakt's headers; its tearDown restores the seams).
     */
    private fun installTrakt(signedIn: Boolean): SwitchableTraktAuth {
        ensureTrackingProvidersRegistered()
        val original = checkNotNull(TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT))
        val progress = OfflineTraktProgress(checkNotNull(TrackingProviderRegistry.progressProvider(TrackingProviderId.TRAKT))) {
            synchronized(lock) { traktRefreshes += 1 }
            traktRefreshStarted.trySend(Unit)
            traktGate?.await()
        }
        val fake = SwitchableTraktAuth(signedIn, progress)
        traktRestore = {
            // Retired first: a caller still holding the fake can no longer put the offline provider back over the real one.
            fake.retire()
            try {
                TraktProgressRepository.resetStateForTest()
            } finally {
                TrackingProviderRegistry.register(original)
                ensureTrackingProvidersRegistered() // Trakt's real progress provider back
            }
            assertSame(original, TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT), "the registry's Trakt lookup is the original again")
            fake.ensureLoaded() // what a caller still holding the fake would do
            assertTrue(TrackingProviderRegistry.progressProvider(TrackingProviderId.TRAKT) !is OfflineTraktProgress, "Trakt's real progress provider is back, and the retired fake cannot replace it")
            assertEquals(false, fake.isAuthenticated.value, "the retired fake is signed out")
        }
        TrackingProviderRegistry.register(fake)
        fake.ensureLoaded()
        if (TrackingSettingsRepository.uiState.value.watchProgressSource != WatchProgressSource.TRAKT) setSource(WatchProgressSource.TRAKT)
        // Where it can fail: the real Trakt sign-in, loaded from its storage now, is signed out before any job runs.
        original.ensureLoaded()
        assertFalse(original.isAuthenticated.value, "no real Trakt sign-in under the fake")
        return fake
    }

    private fun effective(): WatchProgressSource = WatchProgressSourceCoordinator.uiState.value.effectiveSource

    /** Each store's source generation (progress, watched), read under the commit lock. */
    private fun generations(): Pair<Long, Long> = IdentityLocks.withCommit {
        WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Progress) to WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched)
    }

    /**
     * The one follow-up activated [source] on both stores and pulled both under its generation: each store's generation
     * moved once from the owed job's ([before]); the watched pulls the runner applied since [ticketsFrom] are the owed
     * job's under the old generation and the follow-up's under the new one; the follow-up's transition refreshed both
     * stores (a progress apply under a stale generation is refused, so a refreshed progress leg ran under the new one).
     */
    private fun assertOneFollowUpActivated(source: WatchProgressSource, before: Pair<Long, Long>, ticketsFrom: Int) {
        eventually("the owed job and its follow-up ended") { jobsEnded() && !WatchProgressSourceCoordinator.uiState.value.isRefreshing }
        assertEquals(source, effective(), "the follow-up's effective source")
        assertEquals(true, WatchProgressSourceCoordinator.uiState.value.lastRefreshSucceeded, "the follow-up's transition did not refresh both stores")
        assertEquals(source, WatchProgressRepository.activeSourceState.value, "the progress store's source")
        assertEquals(source, WatchedRepository.scopeToken().source, "the watched store's source")
        val (progressBefore, watchedBefore) = before
        assertEquals(progressBefore + 1 to watchedBefore + 1, generations(), "each store's source generation moves once, by the follow-up's activation")
        assertEquals(listOf(watchedBefore, watchedBefore + 1), appliedTicketGenerations().drop(ticketsFrom), "watched pulls applied: the owed job's under the old generation, the follow-up's under the new one")
        assertEquals(2, fetches(), "watched fetches: the owed job's and the follow-up's")
        assertEquals(listOf(seq() to "ran"), owedRuns())
        assertFalse(owed() || progressOwed(), "a store is still owed")
    }

    /** A tracker signs in while the owed job runs: its follow-up activates the tracker and pulls through it, once. */
    @Test
    fun anOwedJobThatMissedATrackerSigningInActivatesTheTrackerInItsFollowUp() {
        val trakt = installTrakt(signedIn = false)
        enterCoordinated(signedIn = true)
        assertEquals(WatchProgressSource.NUVIO_SYNC, effective(), "Trakt requested but signed out: Nuvio Sync is effective")
        val traktAtEntry = traktRefreshes()
        val ticketsFrom = appliedTicketGenerations().size
        val held = returnAndHoldTheOwedJob() // its Nuvio Sync progress pull holds
        val before = generations()
        changeConsumedByTheOwedJob { trakt.signedIn.value = true }
        held.complete(Unit)
        assertOneFollowUpActivated(WatchProgressSource.TRAKT, before, ticketsFrom)
        assertEquals(1, traktRefreshes() - traktAtEntry, "Trakt progress refreshes: the follow-up's, once")
        assertEquals(0, progressPulls(), "Nuvio Sync progress pulls after the owed job's own")
    }

    /** A tracker signs out while the owed job runs: its follow-up activates Nuvio Sync and pulls through it, once. */
    @Test
    fun anOwedJobThatMissedATrackerSigningOutActivatesNuvioSyncInItsFollowUp() {
        val trakt = installTrakt(signedIn = true)
        enterCoordinated(signedIn = true)
        assertEquals(WatchProgressSource.TRAKT, effective(), "Trakt requested and signed in: Trakt is effective")
        val traktAtEntry = traktRefreshes()
        while (traktRefreshStarted.tryReceive().isSuccess) Unit
        val ticketsFrom = appliedTicketGenerations().size
        traktGate = CompletableDeferred()
        departAndReturn()
        runBlocking { awaitReceive(traktRefreshStarted) } // the owed job's Trakt progress refresh holds
        val before = generations()
        changeConsumedByTheOwedJob { trakt.signedIn.value = false }
        checkNotNull(traktGate).complete(Unit)
        assertOneFollowUpActivated(WatchProgressSource.NUVIO_SYNC, before, ticketsFrom)
        assertEquals(1, traktRefreshes() - traktAtEntry, "Trakt progress refreshes after the entry: the owed job's only")
        assertEquals(1, progressPulls(), "Nuvio Sync progress pulls: the follow-up's, once")
    }
}
