package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** Spec 2.6.1 (rev 9.3): rows Q1-Q16 in isolation, the A-B-A rows, then a bounded exhaustive walk over event sequences. */
class PersistQueueTest {

    private val a = AccountKey.Account("a")
    private val b = AccountKey.Account("b")

    /** A ref of [account] at slot [key]; [inc] names its incarnation (a2: the same account, another server id). */
    private fun ref(key: Int, account: AccountKey = a, inc: String = (account as AccountKey.Account).userId) =
        ProfileRef(account, key, Incarnation.Server(inc))

    private fun req(key: Int, account: AccountKey = a, seq: Long = 1L, payload: Int = 0, owner: ProfileRef = ref(key, account)) =
        PersistRequest(key, account, seq, payload, owner)

    private fun state(
        pending: List<PersistRequest<Int, Int>> = emptyList(),
        inFlight: InFlightWrite<Int, Int>? = null,
        latestSeq: Map<Int, Long> = emptyMap(),
        closed: Set<AccountKey> = emptySet(),
        nextWriteId: Long = 1L,
        owner: Map<Int, ProfileRef> = emptyMap(),
        retained: Map<Int, PersistRequest<Int, Int>> = emptyMap(),
        fenced: Set<Long> = emptySet(),
    ): PersistQueueState<Int, Int> {
        val map = LinkedHashMap<Int, PersistRequest<Int, Int>>()
        pending.forEach { map[it.key] = it }
        return PersistQueueState(map, inFlight, latestSeq, closed, nextWriteId).copy(owner = owner, retained = retained, fenced = fenced)
    }

    private fun reduce(s: PersistQueueState<Int, Int>, e: PersistEvent<Int, Int>) = PersistQueue.reduce(s, e)

    /** Applies [events] in order; returns the final state and every output. */
    private fun run(s: PersistQueueState<Int, Int>, vararg events: PersistEvent<Int, Int>): PersistStep<Int, Int> =
        events.fold(PersistStep(s, emptyList())) { acc, e -> reduce(acc.state, e).let { PersistStep(it.state, acc.outputs + it.outputs) } }

    private fun readThrough(s: PersistQueueState<Int, Int>, key: Int, ref: ProfileRef): PersistRequest<Int, Int>? {
        val step = reduce(s, PersistEvent.ReadThrough(key, ref))
        assertEquals(s, step.state, "Q16 changes no state")
        return (step.outputs.single() as PersistOutput.ReadThroughResult<Int, Int>).request
    }

    // ---- table tests, one per row ----

    @Test
    fun q1_enqueueOfAClosedAccountIsDropped() {
        val s = state(closed = setOf(a))
        val r = req(1)
        val step = reduce(s, PersistEvent.Enqueue(r))
        assertEquals(s, step.state)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(r, PersistDropReason.Closed)), step.outputs)
    }

    @Test
    fun q1_aClosedAccountDropDoesNotTouchAnotherAccountsPendingRequestOfThatKey() {
        val pendingB = req(1, b)
        val s = state(pending = listOf(pendingB), closed = setOf(a))
        val step = reduce(s, PersistEvent.Enqueue(req(1, a, 2)))
        assertEquals(s, step.state)
    }

    @Test
    fun q2_aRequestOfTheKeysOwnerIsAcceptedAndSetsRetained() {
        val r = req(1)
        val s = state(owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.Enqueue(r))
        assertEquals(emptyList(), step.outputs)
        assertSame(r, step.state.pending.getValue(1))
        assertSame(r, step.state.retained.getValue(1), "Q2a stores the accepted request itself")
    }

    @Test
    fun q2_anotherOwnersRequestIsDroppedStaleAndChangesNothing() {
        // A stray of A enqueued while B owns the key (R-a).
        val mine = req(1, b)
        val s = state(pending = listOf(mine), owner = mapOf(1 to ref(1, b)), retained = mapOf(1 to mine))
        val stray = req(1, a, seq = 7)
        val step = reduce(s, PersistEvent.Enqueue(stray))
        assertEquals(s, step.state)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(stray, PersistDropReason.Stale)), step.outputs)
        // Another incarnation of the same account is another owner too.
        val sameAccount = req(1, b, owner = ref(1, b, "b2"))
        assertEquals(PersistOutput.Dropped(sameAccount, PersistDropReason.Stale), reduce(s, PersistEvent.Enqueue(sameAccount)).outputs.single())
    }

    @Test
    fun q2_enqueueReplacesTheKeysPendingRequestAndKeepsItsPlace() {
        val s = state(pending = listOf(req(1, seq = 1), req(2, seq = 1)))
        val newer = req(1, seq = 2)
        val step = reduce(s, PersistEvent.Enqueue(newer))
        assertEquals(listOf(1, 2), step.state.pending.keys.toList())
        assertEquals(2L, step.state.pending.getValue(1).seq)
        assertEquals(1L, step.state.pending.getValue(2).seq)
        assertSame(newer, step.state.retained.getValue(1))
        assertEquals(emptyList(), step.outputs)
    }

    @Test
    fun q2_aNewKeyGoesLast() {
        val s = state(pending = listOf(req(2)))
        val step = reduce(s, PersistEvent.Enqueue(req(1)))
        assertEquals(listOf(2, 1), step.state.pending.keys.toList())
    }

    @Test
    fun q3_pickWhileAWriteRunsStartsNothing() {
        val s = state(pending = listOf(req(2)), inFlight = InFlightWrite(4, req(1)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(s, step.state)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.NoPick), step.outputs)
    }

    @Test
    fun q4_pickOnAnEmptyQueueIsIdle() {
        val s = state()
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(s, step.state)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Idle), step.outputs)
    }

    @Test
    fun q5_aClosedHeadIsDroppedAndPickGoesOn() {
        val r1 = req(1, a)
        val r2 = req(2, b)
        val s = state(pending = listOf(r1, r2), closed = setOf(a))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(
            listOf<PersistOutput<Int, Int>>(
                PersistOutput.Dropped(r1, PersistDropReason.Closed),
                PersistOutput.Write(InFlightWrite(1, r2)),
            ),
            step.outputs,
        )
        assertEquals(InFlightWrite(1, r2), step.state.inFlight)
        assertEquals(emptyList(), step.state.pending.keys.toList())
    }

    @Test
    fun q5_everythingClosedEndsIdle() {
        val r1 = req(1, a)
        val s = state(pending = listOf(r1), closed = setOf(a))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf(PersistOutput.Dropped(r1, PersistDropReason.Closed), PersistOutput.Idle), step.outputs)
        assertEquals(null, step.state.inFlight)
    }

    @Test
    fun q6_aRequestOfAnotherOwnerThanTheKeysIsDroppedStaleAtPick() {
        // Unreachable after Q2 and Q10 (kept so the reducer is total): built directly.
        val r1 = req(1, a, seq = 9)
        val r2 = req(2, a, seq = 1)
        val s = state(pending = listOf(r1, r2), owner = mapOf(1 to ref(1, b), 2 to ref(2)))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(
            listOf<PersistOutput<Int, Int>>(
                PersistOutput.Dropped(r1, PersistDropReason.Stale),
                PersistOutput.Write(InFlightWrite(1, r2)),
            ),
            step.outputs,
        )
    }

    @Test
    fun q6_aSameRefRequestOlderThanTheInstalledLoadIsPicked() {
        // Rev 9.3: the seq no longer fences; the installed load read this request through (Q16).
        val r1 = req(1, seq = 2)
        val s = state(pending = listOf(r1), latestSeq = mapOf(1 to 3L), owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Write(InFlightWrite(1, r1))), step.outputs)
    }

    @Test
    fun q6_aRequestEqualToTheInstalledSeqIsWritten() {
        val r1 = req(1, seq = 3)
        val s = state(pending = listOf(r1), latestSeq = mapOf(1 to 3L), owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Write(InFlightWrite(1, r1))), step.outputs)
    }

    @Test
    fun q6_theOwnerOfAnotherKeyDoesNotDrop() {
        val r1 = req(1, seq = 1)
        val s = state(pending = listOf(r1), latestSeq = mapOf(2 to 9L), owner = mapOf(2 to ref(2, b)))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Write(InFlightWrite(1, r1))), step.outputs)
    }

    @Test
    fun q7_theHeadIsWrittenWithTheNextWriteId() {
        val r1 = req(1)
        val r2 = req(2)
        val s = state(pending = listOf(r1, r2), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Write(InFlightWrite(5, r1))), step.outputs)
        assertEquals(InFlightWrite(5, r1), step.state.inFlight)
        assertEquals(6L, step.state.nextWriteId)
        assertEquals(listOf(2), step.state.pending.keys.toList())
    }

    @Test
    fun q8_writeEndReleasesAndPicksTheNext() {
        val r2 = req(2)
        val s = state(pending = listOf(r2), inFlight = InFlightWrite(4, req(1)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.WriteEnd(4, true))
        assertEquals(
            listOf<PersistOutput<Int, Int>>(
                PersistOutput.WriteFinished(4, true),
                PersistOutput.Released(4),
                PersistOutput.Write(InFlightWrite(5, r2)),
            ),
            step.outputs,
        )
        assertEquals(InFlightWrite(5, r2), step.state.inFlight)
    }

    @Test
    fun q8_anIoErrorIsReportedNotRetried() {
        val s = state(inFlight = InFlightWrite(4, req(1)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.WriteEnd(4, false))
        assertEquals(
            listOf<PersistOutput<Int, Int>>(PersistOutput.WriteFinished(4, false), PersistOutput.Released(4), PersistOutput.Idle),
            step.outputs,
        )
        assertEquals(null, step.state.inFlight)
        assertEquals(emptyList(), step.state.pending.keys.toList())
    }

    @Test
    fun q8_okClearsRetainedWhenItIsTheWrittenRequest() {
        val c = req(1)
        val s = run(state(owner = mapOf(1 to ref(1))), PersistEvent.Enqueue(c), PersistEvent.Pick).state
        assertSame(c, s.retained[1])
        val end = reduce(s, PersistEvent.WriteEnd(1, true))
        assertNull(end.state.retained[1])
        assertNull(readThrough(end.state, 1, ref(1)))
    }

    @Test
    fun q8_okKeepsALaterRequestOfTheSameSeq() {
        // IT9's shape: C and D under one load (one seq); C written ok while D waits: D stays retained.
        val c = req(1, seq = 4, payload = 1)
        val d = req(1, seq = 4, payload = 2)
        val s = run(state(owner = mapOf(1 to ref(1)), latestSeq = mapOf(1 to 4L)), PersistEvent.Enqueue(c), PersistEvent.Pick, PersistEvent.Enqueue(d)).state
        val end = reduce(s, PersistEvent.WriteEnd(1, true))
        assertSame(d, end.state.retained[1], "a request accepted after the written one stays")
        assertSame(d, readThrough(end.state, 1, ref(1)))
        // D's own write fails: still retained.
        val failed = reduce(end.state, PersistEvent.WriteEnd(2, false))
        assertSame(d, failed.state.retained[1])
    }

    @Test
    fun q8_theClearIsByIdentityNotByEquality() {
        // Two requests equal in every field: D, accepted after C, is not C.
        val c = req(1, seq = 4)
        val d = req(1, seq = 4)
        assertEquals(c, d)
        val s = run(state(owner = mapOf(1 to ref(1))), PersistEvent.Enqueue(c), PersistEvent.Pick, PersistEvent.Enqueue(d)).state
        val end = reduce(s, PersistEvent.WriteEnd(1, true))
        assertSame(d, end.state.retained[1])
    }

    @Test
    fun q8_aFailedWriteKeepsRetained() {
        val c = req(1)
        val s = run(state(owner = mapOf(1 to ref(1))), PersistEvent.Enqueue(c), PersistEvent.Pick).state
        val end = reduce(s, PersistEvent.WriteEnd(1, false))
        assertSame(c, end.state.retained[1])
        assertSame(c, readThrough(end.state, 1, ref(1)))
    }

    @Test
    fun q9_writeEndWithNothingInFlightIsInvalid() {
        val s = state()
        val step = reduce(s, PersistEvent.WriteEnd(1, true))
        assertEquals(s, step.state)
        assertTrue(step.outputs.single() is PersistOutput.InvalidEvent)
    }

    @Test
    fun q9_writeEndWithAnotherIdIsInvalid() {
        val s = state(inFlight = InFlightWrite(4, req(1)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.WriteEnd(3, true))
        assertEquals(s, step.state)
        assertTrue(step.outputs.single() is PersistOutput.InvalidEvent)
    }

    @Test
    fun q10_openRaisesLatestSeqAndNeverLowersIt() {
        var s = state()
        var step = reduce(s, PersistEvent.Open(1, 3, ref(1)))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        assertEquals(mapOf(1 to ref(1)), step.state.owner)
        assertEquals(emptyList(), step.outputs)
        s = step.state
        step = reduce(s, PersistEvent.Open(1, 2, ref(1)))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(1, 3, ref(1)))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(1, 5, ref(1)))
        assertEquals(mapOf(1 to 5L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(2, 1, ref(2)))
        assertEquals(mapOf(1 to 5L, 2 to 1L), step.state.latestSeq)
    }

    @Test
    fun q10_openDoesNotWaitForAWriteInFlight() {
        val s = state(inFlight = InFlightWrite(4, req(1)), nextWriteId = 5, owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.Open(1, 2, ref(1)))
        assertEquals(s.inFlight, step.state.inFlight)
        assertEquals(emptyList(), step.outputs)
    }

    @Test
    fun q10_anOpenOfTheSameRefChangesOnlyLatestSeq() {
        val writing = req(1, payload = 1)
        val pending = req(1, payload = 2)
        val s = state(
            pending = listOf(pending),
            inFlight = InFlightWrite(4, writing),
            latestSeq = mapOf(1 to 2L),
            nextWriteId = 5,
            owner = mapOf(1 to ref(1)),
            retained = mapOf(1 to pending),
        )
        val step = reduce(s, PersistEvent.Open(1, 3, ref(1)))
        assertEquals(s.copy(latestSeq = mapOf(1 to 3L)), step.state)
        assertEquals(emptyList(), step.outputs)
    }

    @Test
    fun q10_anOpenOfAnotherRefDropsPendingRemovesRetainedAndFencesTheWritingWrite() {
        val writing = req(1, payload = 1)
        val pending = req(1, payload = 2)
        val otherKey = req(2, payload = 3)
        val s = state(
            pending = listOf(pending, otherKey),
            inFlight = InFlightWrite(4, writing),
            latestSeq = mapOf(1 to 2L),
            nextWriteId = 5,
            owner = mapOf(1 to ref(1), 2 to ref(2)),
            retained = mapOf(1 to pending, 2 to otherKey),
        )
        val step = reduce(s, PersistEvent.Open(1, 3, ref(1, b)))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(pending, PersistDropReason.Stale)), step.outputs)
        assertEquals(
            s.copy(
                pending = linkedMapOf(2 to otherKey),
                latestSeq = mapOf(1 to 3L),
                owner = mapOf(1 to ref(1, b), 2 to ref(2)),
                retained = mapOf(2 to otherKey),
                fenced = setOf(4L),
            ),
            step.state,
            "the in-flight write is kept (never waits) and marked fenced; the other key is untouched",
        )
    }

    @Test
    fun q10_anOpenOfAnotherRefLeavesARenamingWrite() {
        val renaming = InFlightWrite(4, req(1), WritePhase.Renaming)
        val s = state(inFlight = renaming, nextWriteId = 5, owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.Open(1, 3, ref(1, b)))
        assertEquals(emptySet(), step.state.fenced, "the residual: a write already renaming lands")
        assertEquals(renaming, step.state.inFlight)
        assertEquals(emptyList(), step.outputs)
    }

    @Test
    fun q10_anotherIncarnationOfTheSameAccountIsAnotherRef() {
        val pending = req(1)
        val s = state(pending = listOf(pending), owner = mapOf(1 to ref(1)), retained = mapOf(1 to pending))
        val step = reduce(s, PersistEvent.Open(1, 2, ref(1, a, "a2")))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(pending, PersistDropReason.Stale)), step.outputs)
        assertEquals(emptyMap(), step.state.retained)
    }

    @Test
    fun q10_aKeysFirstOpenDropsOrFencesAnotherOwnersRequestQueuedBeforeIt() {
        // Reachable only in T24's random schedules: the app opens at the install before any write.
        val strayPending = req(1, a)
        val pendingStep = reduce(state(pending = listOf(strayPending), retained = mapOf(1 to strayPending)), PersistEvent.Open(1, 1, ref(1, b)))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(strayPending, PersistDropReason.Stale)), pendingStep.outputs)
        assertEquals(emptyMap(), pendingStep.state.retained)
        assertEquals(emptyList(), pendingStep.state.pending.keys.toList())

        val strayWriting = req(1, a)
        val writingStep = reduce(state(inFlight = InFlightWrite(4, strayWriting), nextWriteId = 5, retained = mapOf(1 to strayWriting)), PersistEvent.Open(1, 1, ref(1, b)))
        assertEquals(setOf(4L), writingStep.state.fenced)
        assertEquals(emptyMap(), writingStep.state.retained)
        val discard = reduce(writingStep.state, PersistEvent.RenameStart(4))
        assertEquals(listOf(PersistOutput.Discard(4, DiscardReason.Fenced), PersistOutput.Released(4), PersistOutput.Idle), discard.outputs)

        // A request of the Open's own ref queued before it is kept.
        val own = req(1, b)
        val ownStep = reduce(state(pending = listOf(own), retained = mapOf(1 to own)), PersistEvent.Open(1, 1, ref(1, b)))
        assertEquals(emptyList(), ownStep.outputs)
        assertSame(own, ownStep.state.pending[1])
        assertSame(own, ownStep.state.retained[1])
    }

    @Test
    fun q11_closeDropsThePendingOfTheAccountAndReturnsAtOnceWhenNothingIsInFlight() {
        val ra = req(1, a)
        val rb = req(2, b)
        val s = state(pending = listOf(ra, rb))
        val step = reduce(s, PersistEvent.Close(a))
        assertEquals(setOf(a), step.state.closed)
        assertEquals(listOf(2), step.state.pending.keys.toList())
        assertEquals(listOf(PersistOutput.Dropped(ra, PersistDropReason.Closed), PersistOutput.CloseDone), step.outputs)
    }

    @Test
    fun q11_closeReturnsAtOnceWhenTheWriteInFlightIsAnotherAccounts() {
        val s = state(inFlight = InFlightWrite(4, req(1, b)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Close(a))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.CloseDone), step.outputs)
        assertEquals(s.inFlight, step.state.inFlight)
    }

    @Test
    fun q11_closeWaitsForTheAccountsWriteInFlight() {
        val s = state(inFlight = InFlightWrite(4, req(1, a)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Close(a))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.WaitFor(4)), step.outputs)
        assertEquals(setOf(a), step.state.closed)
        // and that write's Q8 releases the waiter, with nothing of the account picked after it
        val end = reduce(step.state, PersistEvent.WriteEnd(4, true))
        assertEquals(listOf(PersistOutput.WriteFinished(4, true), PersistOutput.Released(4), PersistOutput.Idle), end.outputs)
    }

    @Test
    fun q11_closeRemovesTheClosedAccountsRetained() {
        val ra = req(1, a)
        val rb = req(2, b)
        val s = state(retained = mapOf(1 to ra, 2 to rb), inFlight = InFlightWrite(4, ra), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Close(a))
        assertEquals(mapOf(2 to rb), step.state.retained)
    }

    /** B1 (code round 1): an account whose only state is a retained failed write is closed at once, drops it, and reads nothing through. */
    @Test
    fun q11_closeOfAnAccountWithOnlyARetainedRequestDropsItAndReadsNothingThrough() {
        val failed = req(1, a)
        val s = state(retained = mapOf(1 to failed), owner = mapOf(1 to ref(1)))
        assertSame(failed, readThrough(s, 1, ref(1)), "the failed write is read through before the close")
        val step = reduce(s, PersistEvent.Close(a))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.CloseDone), step.outputs, "nothing to wait for")
        assertEquals(emptyMap(), step.state.retained)
        assertNull(readThrough(step.state, 1, ref(1)), "the close left the failed write readable")
        assertNull(readThrough(reduce(step.state, PersistEvent.Reopen(a)).state, 1, ref(1)), "a sign-in again read the failed write through")
    }

    @Test
    fun q12_reopenClearsTheClosedFlag() {
        val s = state(closed = setOf(a, b))
        val step = reduce(s, PersistEvent.Reopen(a))
        assertEquals(setOf(b), step.state.closed)
        assertEquals(emptyList(), step.outputs)
        assertEquals(step.state, reduce(step.state, PersistEvent.Reopen(a)).state)
    }

    @Test
    fun q13_renameStartMovesTheWriteToRenaming() {
        val w = InFlightWrite(4L, req(1))
        val step = reduce(state(inFlight = w, nextWriteId = 5L), PersistEvent.RenameStart(4L))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Rename(4L)), step.outputs)
        assertEquals(WritePhase.Renaming, step.state.inFlight?.phase)
    }

    @Test
    fun q13_anOlderSameRefRequestRenames() {
        val w = InFlightWrite(4L, req(1, seq = 2))
        val s = state(inFlight = w, nextWriteId = 5L, latestSeq = mapOf(1 to 6L), owner = mapOf(1 to ref(1)))
        val step = reduce(s, PersistEvent.RenameStart(4L))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Rename(4L)), step.outputs)
    }

    @Test
    fun q13_anAbandonedWriteDiscardsAndLeavesTheQueueAlone() {
        val other = InFlightWrite(5L, req(2, account = b))
        val s = state(inFlight = other, closed = setOf(a), nextWriteId = 6L).copy(abandoned = setOf(4L))
        val step = reduce(s, PersistEvent.RenameStart(4L))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Discard(4L, DiscardReason.Abandoned)), step.outputs)
        assertEquals(s.copy(abandoned = emptySet()), step.state)
    }

    @Test
    fun q13_aFencedWriteIsDiscardedReleasedAndTheSuccessorWritten() {
        val fencedWrite = InFlightWrite(4L, req(1, a))
        val next = req(1, b)
        val s = state(pending = listOf(next), inFlight = fencedWrite, nextWriteId = 5L, owner = mapOf(1 to ref(1, b)), fenced = setOf(4L))
        val step = reduce(s, PersistEvent.RenameStart(4L))
        assertEquals(
            listOf(PersistOutput.Discard(4L, DiscardReason.Fenced), PersistOutput.Released(4L), PersistOutput.Write(InFlightWrite(5L, next))),
            step.outputs,
        )
        assertEquals(InFlightWrite(5L, next), step.state.inFlight)
        assertEquals(emptySet(), step.state.fenced)
        // A fenced discard ends without a WriteEnd: a later one of its id is invalid.
        assertTrue(reduce(step.state, PersistEvent.WriteEnd(4L, true)).outputs.single() is PersistOutput.InvalidEvent)
    }

    @Test
    fun q13_theAbandonedRowIsFirstAndAWriteBothAbandonedAndFencedIsDiscardedOnce() {
        val c = req(1, a)
        val s = run(
            state(owner = mapOf(1 to ref(1))),
            PersistEvent.Enqueue(c), PersistEvent.Pick,
            PersistEvent.Open(1, 2, ref(1, b)),
            PersistEvent.Close(a),
            PersistEvent.CloseTimeout(a, 1L, CloseClock.BoundReached),
        ).state
        assertEquals(setOf(1L), s.abandoned)
        assertEquals(setOf(1L), s.fenced)
        val discard = reduce(s, PersistEvent.RenameStart(1L))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Discard(1L, DiscardReason.Abandoned)), discard.outputs)
        assertEquals(emptySet(), discard.state.abandoned)
        assertEquals(emptySet(), discard.state.fenced)
        assertTrue(reduce(discard.state, PersistEvent.RenameStart(1L)).outputs.single() is PersistOutput.InvalidEvent, "discarded once")
    }

    @Test
    fun q13_renameStartOfAnUnknownOrRenamingWriteIsInvalid() {
        val w = InFlightWrite(4L, req(1))
        assertTrue(reduce(state(inFlight = w), PersistEvent.RenameStart(5L)).outputs.single() is PersistOutput.InvalidEvent)
        assertTrue(reduce(state(), PersistEvent.RenameStart(4L)).outputs.single() is PersistOutput.InvalidEvent)
        val renaming = w.copy(phase = WritePhase.Renaming)
        assertTrue(reduce(state(inFlight = renaming), PersistEvent.RenameStart(4L)).outputs.single() is PersistOutput.InvalidEvent)
    }

    @Test
    fun q14_atTheBoundAWriteBeforeItsRenameIsAbandonedAndTheQueueGoesOn() {
        val w = InFlightWrite(4L, req(1))
        val next = req(2, account = b)
        val s = state(pending = listOf(next), inFlight = w, closed = setOf(a), nextWriteId = 5L)
        val step = reduce(s, PersistEvent.CloseTimeout(a, 4L, CloseClock.BoundReached))
        assertEquals(
            listOf(
                PersistOutput.Abandoned(4L), PersistOutput.Released(4L), PersistOutput.CloseDone,
                PersistOutput.Write(InFlightWrite(5L, next)),
            ),
            step.outputs,
        )
        assertEquals(setOf(4L), step.state.abandoned)
        assertEquals(5L, step.state.inFlight?.writeId, "the other account's write is picked")
    }

    @Test
    fun q14_aRenamingWriteGetsTheRenameBoundThenIsLeftLate() {
        val w = InFlightWrite(4L, req(1), WritePhase.Renaming)
        val s = state(inFlight = w, closed = setOf(a), nextWriteId = 5L)
        val first = reduce(s, PersistEvent.CloseTimeout(a, 4L, CloseClock.BoundReached))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.WaitFor(4L)), first.outputs)
        assertEquals(s, first.state)
        val second = reduce(s, PersistEvent.CloseTimeout(a, 4L, CloseClock.RenameBoundReached))
        assertEquals(
            listOf<PersistOutput<Int, Int>>(PersistOutput.RenamePastBound(4L), PersistOutput.Released(4L), PersistOutput.CloseDone, PersistOutput.Idle),
            second.outputs,
        )
        assertEquals(setOf(4L), second.state.lateRename)
        assertEquals(null, second.state.inFlight)
        // Its later WriteEnd is ignored (before Q9).
        val end = reduce(second.state, PersistEvent.WriteEnd(4L, true))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.LateWriteEnd(4L)), end.outputs)
        assertEquals(emptySet(), end.state.lateRename)
    }

    @Test
    fun q14_aTimeoutAfterTheWriteEndedIsDone() {
        val step = reduce(state(closed = setOf(a)), PersistEvent.CloseTimeout(a, 4L, CloseClock.BoundReached))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.CloseDone), step.outputs)
    }

    @Test
    fun q15_anAbandonedWriteWhoseDataWriteFailedEndsIgnored() {
        val s = state(closed = setOf(a)).copy(abandoned = setOf(4L), fenced = setOf(4L))
        val end = reduce(s, PersistEvent.WriteEnd(4L, false))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.LateWriteEnd(4L)), end.outputs)
        assertEquals(emptySet(), end.state.abandoned)
        assertEquals(emptySet(), end.state.fenced)
    }

    @Test
    fun q16_theSameRefReadsItsRetainedRequestThrough() {
        val c = req(1)
        val s = run(state(owner = mapOf(1 to ref(1))), PersistEvent.Enqueue(c), PersistEvent.Pick).state
        assertSame(c, readThrough(s, 1, ref(1)))
    }

    @Test
    fun q16_anotherRefAClosedAccountAndNoneReadNothing() {
        val c = req(1)
        val s = state(pending = listOf(c), owner = mapOf(1 to ref(1)), retained = mapOf(1 to c))
        assertNull(readThrough(s, 1, ref(1, b)), "another account's ref")
        assertNull(readThrough(s, 1, ref(1, a, "a2")), "another incarnation")
        assertNull(readThrough(s, 2, ref(2)), "nothing retained for the key")
        assertNull(readThrough(s.copy(closed = setOf(a)), 1, ref(1)), "its account is closed")
        assertNull(readThrough(state(), 1, ref(1)))
    }

    @Test
    fun q16_changesNoState() {
        val c = req(1)
        val s = run(state(owner = mapOf(1 to ref(1))), PersistEvent.Enqueue(c), PersistEvent.Pick, PersistEvent.Enqueue(req(1, payload = 2))).state
        for (key in 1..2) for (r in listOf(ref(key), ref(key, b))) {
            val step = reduce(s, PersistEvent.ReadThrough(key, r))
            assertSame(s, step.state)
            assertEquals(1, step.outputs.size)
        }
    }

    @Test
    fun q16_aFailedWriteThenCloseAndReopenReadsNothing() {
        val c = req(1)
        val s = run(
            state(owner = mapOf(1 to ref(1))),
            PersistEvent.Enqueue(c), PersistEvent.Pick, PersistEvent.WriteEnd(1, false),
        ).state
        assertSame(c, readThrough(s, 1, ref(1)), "a failed write keeps it")
        val reopened = run(s, PersistEvent.Close(a), PersistEvent.Reopen(a)).state
        assertNull(readThrough(reopened, 1, ref(1)), "a Reopen restores nothing")
    }

    // ---- A-B-A on one key (R-a): Open(A), C accepted, Open(B), Open(A) ----

    @Test
    fun abaWithCPendingDropsItAtOpenBAndNeverPicksItAfterOpenA() {
        val w = req(2, payload = 1) // another key's write keeps C pending
        val c = req(1, payload = 2)
        val s = run(
            state(owner = mapOf(1 to ref(1), 2 to ref(2))),
            PersistEvent.Enqueue(w), PersistEvent.Pick,
            PersistEvent.Enqueue(c), PersistEvent.Pick,
        )
        assertSame(c, s.state.pending[1])
        val openB = reduce(s.state, PersistEvent.Open(1, 2, ref(1, b)))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(c, PersistDropReason.Stale)), openB.outputs)
        val after = run(openB.state, PersistEvent.Open(1, 3, ref(1)), PersistEvent.WriteEnd(1, true), PersistEvent.Pick)
        assertTrue(after.outputs.none { it is PersistOutput.Write && it.write.request === c }, "C is never picked: ${after.outputs}")
        assertNull(readThrough(after.state, 1, ref(1)), "nothing of C is read through by A's new load")
    }

    @Test
    fun abaWithCWritingFencesItAtOpenBAndDiscardsItAtRenameStartAfterOpenA() {
        val c = req(1)
        val s = run(
            state(owner = mapOf(1 to ref(1))),
            PersistEvent.Enqueue(c), PersistEvent.Pick,
            PersistEvent.Open(1, 2, ref(1, b)),
            PersistEvent.Open(1, 3, ref(1)),
        ).state
        assertEquals(setOf(1L), s.fenced, "a later Open of A does not clear the fence")
        val step = reduce(s, PersistEvent.RenameStart(1L))
        assertEquals(listOf(PersistOutput.Discard(1L, DiscardReason.Fenced), PersistOutput.Released(1L), PersistOutput.Idle), step.outputs)
        assertNull(step.state.inFlight)
    }

    @Test
    fun abaWithCRenamingLeavesItToLandOnce() {
        // The residual (closed by D10): already renaming at Open(B), it lands once.
        val c = req(1)
        val s = run(
            state(owner = mapOf(1 to ref(1))),
            PersistEvent.Enqueue(c), PersistEvent.Pick, PersistEvent.RenameStart(1L),
            PersistEvent.Open(1, 2, ref(1, b)),
            PersistEvent.Open(1, 3, ref(1)),
        )
        assertEquals(emptySet(), s.state.fenced)
        assertEquals(1, s.outputs.count { it == PersistOutput.Rename(1L) })
        val end = reduce(s.state, PersistEvent.WriteEnd(1L, true))
        assertEquals(listOf(PersistOutput.WriteFinished(1L, true), PersistOutput.Released(1L), PersistOutput.Idle), end.outputs)
    }

    @Test
    fun abaAStrayOfAEnqueuedWhileBOwnsTheKeyIsDropped() {
        val s = run(state(), PersistEvent.Open(1, 1, ref(1)), PersistEvent.Open(1, 2, ref(1, b))).state
        val stray = req(1)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Dropped(stray, PersistDropReason.Stale)), reduce(s, PersistEvent.Enqueue(stray)).outputs)
        // and after A's Open again, nothing of it was kept to come back
        val back = reduce(s, PersistEvent.Open(1, 3, ref(1))).state
        assertTrue(back.pending.isEmpty() && back.retained.isEmpty())
    }

    // ---- bounded exhaustive walk ----

    private data class Path(
        val state: PersistQueueState<Int, Int>,
        val enqueuedMax: Map<Int, Long>,
        val lastWriteSeq: Map<Int, Long>,
        val modelClosed: Set<AccountKey>,
        val trail: List<PersistEvent<Int, Int>>,
        /** The walk's own reading of the spec: the key's owner (the last Open's ref). */
        val modelOwner: Map<Int, ProfileRef> = emptyMap(),
        /** The newest accepted request of the key since its own successful write, an Open of another ref or a Close of its account. */
        val modelRetained: Map<Int, PersistRequest<Int, Int>> = emptyMap(),
        /** Requests accepted before an Open of another ref on their key, not then renaming (R2). */
        val openedOver: Set<PersistRequest<Int, Int>> = emptySet(),
    )

    private val depth = 5
    private var nodes = 0L

    private fun refsOf(key: Int) = listOf(ref(key, a), ref(key, b))

    /**
     * Events valid in [p]. Enqueues of one key carry a non-decreasing seq (a load's seq only grows, so
     * the request of a later load is never enqueued before an earlier load's request of the same key).
     * Each enqueue's payload is its depth, so two requests of one path are never equal.
     */
    private fun alphabet(p: Path): List<PersistEvent<Int, Int>> = buildList {
        for (key in 1..2) for (owner in refsOf(key)) for (seq in 1L..2L) {
            if (seq >= (p.enqueuedMax[key] ?: 0L)) add(PersistEvent.Enqueue(PersistRequest(key, owner.account, seq, p.trail.size, owner)))
        }
        add(PersistEvent.Pick)
        p.state.inFlight?.let {
            add(PersistEvent.WriteEnd(it.writeId, true))
            add(PersistEvent.WriteEnd(it.writeId, false))
        }
        add(PersistEvent.WriteEnd(999, true))
        p.state.inFlight?.let {
            add(PersistEvent.RenameStart(it.writeId))
            add(PersistEvent.CloseTimeout(it.request.account, it.writeId, CloseClock.BoundReached))
            add(PersistEvent.CloseTimeout(it.request.account, it.writeId, CloseClock.RenameBoundReached))
        }
        p.state.abandoned.forEach { add(PersistEvent.RenameStart(it)); add(PersistEvent.WriteEnd(it, false)) }
        p.state.lateRename.forEach { add(PersistEvent.WriteEnd(it, true)) }
        for (key in 1..2) for (owner in refsOf(key)) add(PersistEvent.Open(key, 2, owner))
        add(PersistEvent.Close(a))
        add(PersistEvent.Reopen(a))
    }

    private inline fun need(ok: Boolean, p: Path, msg: () -> String) {
        if (!ok) fail("${msg()} :: trail=${p.trail}")
    }

    private fun step(p: Path, event: PersistEvent<Int, Int>): Path {
        val before = p.state
        val result = PersistQueue.reduce(before, event)
        val after = result.state
        val out = result.outputs
        val next = p.copy(state = after, trail = p.trail + event)
        nodes++

        val writes = out.filterIsInstance<PersistOutput.Write<Int, Int>>().map { it.write }
        val invalid = out.any { it is PersistOutput.InvalidEvent }
        val modelClosed = when (event) {
            is PersistEvent.Close -> p.modelClosed + event.account
            is PersistEvent.Reopen -> p.modelClosed - event.account
            else -> p.modelClosed
        }

        // WriteEnd, RenameStart (Q13), CloseTimeout (Q14): valid exactly when stated; an invalid one is a no-op.
        val inFlightBefore = before.inFlight
        val valid = when (event) {
            is PersistEvent.WriteEnd -> inFlightBefore?.writeId == event.writeId || event.writeId in before.abandoned || event.writeId in before.lateRename
            is PersistEvent.RenameStart -> event.writeId in before.abandoned ||
                (inFlightBefore?.writeId == event.writeId && inFlightBefore.phase == WritePhase.Writing)
            else -> true
        }
        need(invalid == !valid, next) { "InvalidEvent=$invalid but valid=$valid for $event" }
        if (!valid) need(after == before && out.size == 1, next) { "an invalid event changed state or output" }

        // Q13 (restated, rev 9.3): RenameStart yields Rename unless the write is abandoned or fenced.
        val fencedDiscard = event is PersistEvent.RenameStart && valid && event.writeId !in before.abandoned && event.writeId in before.fenced
        if (event is PersistEvent.RenameStart && valid) {
            when {
                event.writeId in before.abandoned ->
                    need(out == listOf(PersistOutput.Discard(event.writeId, DiscardReason.Abandoned)), next) { "abandoned RenameStart output $out" }
                fencedDiscard ->
                    need(out.take(2) == listOf(PersistOutput.Discard(event.writeId, DiscardReason.Fenced), PersistOutput.Released(event.writeId)), next) {
                        "fenced RenameStart output $out"
                    }
                else -> need(out == listOf(PersistOutput.Rename(event.writeId)), next) { "RenameStart output $out" }
            }
        }
        // Q14: a write before its rename is never waited on past the first bound; a renaming one is never abandoned.
        if (event is PersistEvent.CloseTimeout && inFlightBefore?.writeId == event.writeId) {
            val abandoned = PersistOutput.Abandoned(event.writeId) in out
            need(abandoned == (inFlightBefore.phase == WritePhase.Writing), next) { "abandon decision wrong: $out" }
            need(after.inFlight?.writeId != event.writeId || PersistOutput.WaitFor(event.writeId) in out, next) { "kept the write without a WaitFor" }
        }
        // A write id is in at most one of in flight, abandoned and late.
        val ids = listOfNotNull(after.inFlight?.writeId) + after.abandoned + after.lateRename
        need(ids.size == ids.toSet().size, next) { "a write id in two places: $ids" }
        // A fenced write is the one in flight, still Writing, or an abandoned one.
        need(after.fenced.all { it in after.abandoned || (after.inFlight?.writeId == it && after.inFlight.phase == WritePhase.Writing) }, next) {
            "a fenced id that is neither writing nor abandoned: ${after.fenced}"
        }
        // The phase only moves forward while the same write is in flight.
        if (inFlightBefore != null && after.inFlight?.writeId == inFlightBefore.writeId) {
            need(after.inFlight.phase >= inFlightBefore.phase, next) { "phase went backwards" }
            need(after.inFlight.request == inFlightBefore.request, next) { "the write's request changed" }
        }

        // R2: a request accepted before an Open of another ref on its key is never renamed after it (unless already renaming).
        out.filterIsInstance<PersistOutput.Rename>().forEach {
            val r = inFlightBefore!!.request
            need(r !in p.openedOver, next) { "a request opened over by another ref was renamed: $r" }
        }

        // Never two writes in flight.
        need(writes.size <= 1, next) { "two Write outputs in one step" }
        if (writes.size == 1) {
            val w = writes.single()
            val freed = before.inFlight == null || (event is PersistEvent.WriteEnd && event.writeId == before.inFlight.writeId) ||
                (event is PersistEvent.CloseTimeout && after.inFlight == w) || fencedDiscard
            need(freed, next) { "a Write started while another was in flight" }
            need(after.inFlight == w, next) { "state.inFlight is not the Write output" }
            need(w.writeId == before.nextWriteId && after.nextWriteId == before.nextWriteId + 1, next) { "write id sequence broken" }
            val r = w.request
            // No request of a closed account is written after its Close.
            need(r.account !in modelClosed, next) { "a closed account's request was written: $r" }
            // Restated (rev 9.3): no Write of a request whose owner is not owner[key], or that was accepted
            // before an Open of another ref on its key.
            need(p.modelOwner[r.key]?.let { it == r.owner } ?: true, next) { "a request of another owner was picked: $r owner=${p.modelOwner[r.key]}" }
            need(r !in p.openedOver, next) { "a request opened over by another ref was picked: $r" }
            // Per key, writes never go backwards.
            need(r.seq >= (p.lastWriteSeq[r.key] ?: 0L), next) { "write seq went backwards for key ${r.key}: $r" }
        } else {
            when {
                event is PersistEvent.WriteEnd && valid && before.inFlight?.writeId == event.writeId ->
                    need(after.inFlight == null, next) { "a matching WriteEnd left a write in flight" }
                // Restated: the in-flight write is kept by a Rename; a fenced discard frees it (its successor is the Write above).
                fencedDiscard -> need(after.inFlight == null, next) { "a fenced discard left a write in flight" }
                event is PersistEvent.RenameStart && valid && before.inFlight?.writeId == event.writeId ->
                    need(after.inFlight?.writeId == event.writeId, next) { "Q13 replaced the write in flight" }
                event is PersistEvent.CloseTimeout && before.inFlight?.writeId == event.writeId ->
                    need(after.inFlight == null || after.inFlight == before.inFlight, next) { "Q14 changed the write in flight" }
                else -> need(after.inFlight == before.inFlight, next) { "inFlight changed without a Write or a matching WriteEnd" }
            }
            need(after.nextWriteId == before.nextWriteId, next) { "nextWriteId moved without a Write" }
        }

        // At most one pending request per key, filed under its own key; nothing pending for a closed account.
        need(after.pending.all { (k, v) -> v.key == k }, next) { "pending request filed under the wrong key" }
        need(after.pending.values.none { it.account in modelClosed }, next) { "a closed account has a pending request" }
        // Nothing pending of another owner than its key's.
        need(after.pending.values.all { r -> after.owner[r.key]?.let { it == r.owner } ?: true }, next) { "a pending request of another owner" }

        // Keys keep first-enqueue order.
        val accepted = event is PersistEvent.Enqueue && event.request.account !in before.closed &&
            (p.modelOwner[event.request.key]?.let { it == event.request.owner } ?: true)
        if (event is PersistEvent.Enqueue) need(accepted == out.isEmpty(), next) { "Q1/Q2 acceptance wrong: $out" }
        val removed = out.mapNotNull {
            when (it) {
                is PersistOutput.Dropped -> if (event is PersistEvent.Enqueue) null else it.request
                is PersistOutput.Write -> it.write.request
                else -> null
            }
        }
        val expectedKeys = before.pending.entries.filter { it.value !in removed }.map { it.key }.toMutableList()
        if (accepted && (event as PersistEvent.Enqueue).request.key !in expectedKeys) expectedKeys += event.request.key
        need(after.pending.keys.toList() == expectedKeys, next) { "pending key order ${after.pending.keys} != $expectedKeys" }

        // Drop reasons are honest.
        for (o in out) {
            if (o is PersistOutput.Dropped) {
                when (o.reason) {
                    PersistDropReason.Closed -> need(o.request.account in modelClosed, next) { "Dropped(Closed) of an open account: ${o.request}" }
                    PersistDropReason.Stale -> {
                        val against = if (event is PersistEvent.Open) event.ref else p.modelOwner[o.request.key]
                        need(against != null && against != o.request.owner, next) { "Dropped(Stale) of the owner's own request: ${o.request}" }
                    }
                }
            }
        }

        // Close: Done unless the write in flight is the account's, then WaitFor that write.
        if (event is PersistEvent.Close) {
            val inFlight = before.inFlight
            val terminal = out.filter { it is PersistOutput.CloseDone || it is PersistOutput.WaitFor }
            val want = if (inFlight != null && inFlight.request.account == event.account) PersistOutput.WaitFor(inFlight.writeId) else PersistOutput.CloseDone
            need(terminal == listOf(want), next) { "Close output $terminal != $want" }
            need(after.pending.values.none { it.account == event.account }, next) { "Close left a pending request" }
        }

        // Open (Q10): latestSeq max, never waits; drops the key's pending request of another owner and fences its Writing write.
        if (event is PersistEvent.Open) {
            need(after.latestSeq[event.key] == maxOf(before.latestSeq[event.key] ?: 0L, event.seq), next) { "Open latestSeq wrong" }
            val queued = before.pending[event.key]
            val wantOut = if (queued != null && queued.owner != event.ref) listOf(PersistOutput.Dropped(queued, PersistDropReason.Stale)) else emptyList()
            need(out == wantOut, next) { "Open output $out != $wantOut" }
            need(after.inFlight == before.inFlight, next) { "Open changed the write in flight" }
            val fence = inFlightBefore != null && inFlightBefore.request.key == event.key && inFlightBefore.phase == WritePhase.Writing &&
                inFlightBefore.request.owner != event.ref
            need(after.fenced == (if (fence) before.fenced + inFlightBefore!!.writeId else before.fenced), next) { "Open fenced ${after.fenced}" }
            need(after.owner[event.key] == event.ref, next) { "Open did not set the owner" }
        }

        // The walk's own model of owner, retained (Q16's definition) and R2's opened-over set.
        var modelOwner = p.modelOwner
        var modelRetained = p.modelRetained
        var openedOver = p.openedOver
        when (event) {
            is PersistEvent.Enqueue -> if (accepted) modelRetained = modelRetained + (event.request.key to event.request)
            is PersistEvent.Open -> {
                modelRetained[event.key]?.let { if (it.owner != event.ref) modelRetained = modelRetained - event.key }
                before.pending[event.key]?.let { if (it.owner != event.ref) openedOver = openedOver + it }
                inFlightBefore?.let {
                    if (it.request.key == event.key && it.phase == WritePhase.Writing && it.request.owner != event.ref) openedOver = openedOver + it.request
                }
                modelOwner = modelOwner + (event.key to event.ref)
            }
            is PersistEvent.Close -> modelRetained = modelRetained.filterValues { it.account != event.account }
            is PersistEvent.WriteEnd -> if (valid && event.ok && inFlightBefore?.writeId == event.writeId) {
                val r = inFlightBefore.request
                if (modelRetained[r.key] === r) modelRetained = modelRetained - r.key
            }
            else -> Unit
        }
        need(after.owner == modelOwner, next) { "owner ${after.owner} != model $modelOwner" }
        // Q16: every ReadThrough returns the model's retained request when it is of that ref and its account is open; no state change.
        for (key in 1..2) for (r in refsOf(key)) {
            val read = PersistQueue.reduce(after, PersistEvent.ReadThrough(key, r))
            val want = modelRetained[key]?.takeIf { it.owner == r && it.account !in modelClosed }
            need(read.state === after, next) { "ReadThrough changed state" }
            need(read.outputs == listOf(PersistOutput.ReadThroughResult(want)), next) { "ReadThrough($key, $r) = ${read.outputs}, model $want" }
        }

        val enqMax = if (event is PersistEvent.Enqueue) p.enqueuedMax + (event.request.key to maxOf(p.enqueuedMax[event.request.key] ?: 0L, event.request.seq)) else p.enqueuedMax
        val lastWrite = if (writes.size == 1) p.lastWriteSeq + (writes.single().request.key to writes.single().request.seq) else p.lastWriteSeq
        return next.copy(
            enqueuedMax = enqMax, lastWriteSeq = lastWrite, modelClosed = modelClosed,
            modelOwner = modelOwner, modelRetained = modelRetained, openedOver = openedOver,
        )
    }

    private fun walk(p: Path, remaining: Int) {
        if (remaining == 0) return
        for (event in alphabet(p)) walk(step(p, event), remaining - 1)
    }

    @Test
    fun everySequenceOfUpToFiveEventsKeepsTheInvariants() {
        nodes = 0
        walk(Path(PersistQueue.initial(), emptyMap(), emptyMap(), emptySet(), emptyList()), depth)
        println("PersistQueue exhaustive walk: depth=$depth, steps checked=$nodes")
        assertTrue(nodes > 100_000, "walk visited only $nodes steps")
    }
}
