package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Spec 2.6.1: rows Q1-Q12 in isolation, then a bounded exhaustive walk over event sequences. */
class PersistQueueTest {

    private val a = AccountKey.Account("a")
    private val b = AccountKey.Account("b")

    private fun req(key: Int, account: AccountKey = a, seq: Long = 1L) = PersistRequest(key, account, seq, 0)

    private fun state(
        pending: List<PersistRequest<Int, Int>> = emptyList(),
        inFlight: InFlightWrite<Int, Int>? = null,
        latestSeq: Map<Int, Long> = emptyMap(),
        closed: Set<AccountKey> = emptySet(),
        nextWriteId: Long = 1L,
    ): PersistQueueState<Int, Int> {
        val map = LinkedHashMap<Int, PersistRequest<Int, Int>>()
        pending.forEach { map[it.key] = it }
        return PersistQueueState(map, inFlight, latestSeq, closed, nextWriteId)
    }

    private fun reduce(s: PersistQueueState<Int, Int>, e: PersistEvent<Int, Int>) = PersistQueue.reduce(s, e)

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
    fun q2_enqueueReplacesTheKeysPendingRequestAndKeepsItsPlace() {
        val s = state(pending = listOf(req(1, seq = 1), req(2, seq = 1)))
        val step = reduce(s, PersistEvent.Enqueue(req(1, seq = 2)))
        assertEquals(listOf(1, 2), step.state.pending.keys.toList())
        assertEquals(2L, step.state.pending.getValue(1).seq)
        assertEquals(1L, step.state.pending.getValue(2).seq)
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
    fun q6_aRequestOlderThanTheInstalledLoadIsDroppedStale() {
        val r1 = req(1, seq = 2)
        val r2 = req(2, seq = 1)
        val s = state(pending = listOf(r1, r2), latestSeq = mapOf(1 to 3L))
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
    fun q6_aRequestEqualToTheInstalledSeqIsWritten() {
        val r1 = req(1, seq = 3)
        val s = state(pending = listOf(r1), latestSeq = mapOf(1 to 3L))
        val step = reduce(s, PersistEvent.Pick)
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Write(InFlightWrite(1, r1))), step.outputs)
    }

    @Test
    fun q6_theLatestSeqOfAnotherKeyDoesNotDrop() {
        val r1 = req(1, seq = 1)
        val s = state(pending = listOf(r1), latestSeq = mapOf(2 to 9L))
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
        var step = reduce(s, PersistEvent.Open(1, 3))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        assertEquals(emptyList(), step.outputs)
        s = step.state
        step = reduce(s, PersistEvent.Open(1, 2))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(1, 3))
        assertEquals(mapOf(1 to 3L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(1, 5))
        assertEquals(mapOf(1 to 5L), step.state.latestSeq)
        step = reduce(step.state, PersistEvent.Open(2, 1))
        assertEquals(mapOf(1 to 5L, 2 to 1L), step.state.latestSeq)
    }

    @Test
    fun q10_openDoesNotWaitForAWriteInFlight() {
        val s = state(inFlight = InFlightWrite(4, req(1)), nextWriteId = 5)
        val step = reduce(s, PersistEvent.Open(1, 2))
        assertEquals(s.inFlight, step.state.inFlight)
        assertEquals(emptyList(), step.outputs)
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
    fun q13_anAbandonedWriteDiscardsAndLeavesTheQueueAlone() {
        val other = InFlightWrite(5L, req(2, account = b))
        val s = state(inFlight = other, closed = setOf(a), nextWriteId = 6L).copy(abandoned = setOf(4L))
        val step = reduce(s, PersistEvent.RenameStart(4L))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.Discard(4L)), step.outputs)
        assertEquals(s.copy(abandoned = emptySet()), step.state)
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
    fun anAbandonedWriteWhoseDataWriteFailedEndsIgnored() {
        val s = state(closed = setOf(a)).copy(abandoned = setOf(4L))
        val end = reduce(s, PersistEvent.WriteEnd(4L, false))
        assertEquals(listOf<PersistOutput<Int, Int>>(PersistOutput.LateWriteEnd(4L)), end.outputs)
        assertEquals(emptySet(), end.state.abandoned)
    }

    // ---- bounded exhaustive walk ----

    private data class Path(
        val state: PersistQueueState<Int, Int>,
        val enqueuedMax: Map<Int, Long>,
        val lastWriteSeq: Map<Int, Long>,
        val modelClosed: Set<AccountKey>,
        val trail: List<PersistEvent<Int, Int>>,
    )

    private val depth = 5
    private var nodes = 0L

    /**
     * Events valid in [p]. Enqueues of one key carry a non-decreasing seq (a load's seq only grows, so
     * the request of a later load is never enqueued before an earlier load's request of the same key).
     */
    private fun alphabet(p: Path): List<PersistEvent<Int, Int>> = buildList {
        for (key in 1..2) for (acct in listOf(a, b)) for (seq in 1L..2L) {
            if (seq >= (p.enqueuedMax[key] ?: 0L)) add(PersistEvent.Enqueue(PersistRequest(key, acct, seq, 0)))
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
        add(PersistEvent.Open(1, 2))
        add(PersistEvent.Open(2, 2))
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

        // Q13: an abandoned write never renames.
        if (event is PersistEvent.RenameStart && valid) {
            val want = if (event.writeId in before.abandoned) PersistOutput.Discard(event.writeId) else PersistOutput.Rename(event.writeId)
            need(out == listOf(want), next) { "RenameStart output $out != $want" }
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
        // The phase only moves forward while the same write is in flight.
        if (inFlightBefore != null && after.inFlight?.writeId == inFlightBefore.writeId) {
            need(after.inFlight.phase >= inFlightBefore.phase, next) { "phase went backwards" }
            need(after.inFlight.request == inFlightBefore.request, next) { "the write's request changed" }
        }

        // Never two writes in flight.
        need(writes.size <= 1, next) { "two Write outputs in one step" }
        if (writes.size == 1) {
            val w = writes.single()
            val freed = before.inFlight == null || (event is PersistEvent.WriteEnd && event.writeId == before.inFlight.writeId) ||
                (event is PersistEvent.CloseTimeout && after.inFlight == w)
            need(freed, next) { "a Write started while another was in flight" }
            need(after.inFlight == w, next) { "state.inFlight is not the Write output" }
            need(w.writeId == before.nextWriteId && after.nextWriteId == before.nextWriteId + 1, next) { "write id sequence broken" }
            val r = w.request
            // No request of a closed account is written after its Close.
            need(r.account !in modelClosed, next) { "a closed account's request was written: $r" }
            // No Write below the installed latestSeq of its key.
            need(r.seq >= (before.latestSeq[r.key] ?: 0L), next) { "stale write picked: $r latest=${before.latestSeq[r.key]}" }
            // Per key, writes never go backwards.
            need(r.seq >= (p.lastWriteSeq[r.key] ?: 0L), next) { "write seq went backwards for key ${r.key}: $r" }
        } else {
            when {
                event is PersistEvent.WriteEnd && valid && before.inFlight?.writeId == event.writeId ->
                    need(after.inFlight == null, next) { "a matching WriteEnd left a write in flight" }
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

        // Keys keep first-enqueue order.
        val removed = out.mapNotNull {
            when (it) {
                is PersistOutput.Dropped -> if (event is PersistEvent.Enqueue) null else it.request
                is PersistOutput.Write -> it.write.request
                else -> null
            }
        }
        val expectedKeys = before.pending.entries.filter { it.value !in removed }.map { it.key }.toMutableList()
        if (event is PersistEvent.Enqueue && event.request.account !in before.closed && event.request.key !in expectedKeys) {
            expectedKeys += event.request.key
        }
        need(after.pending.keys.toList() == expectedKeys, next) { "pending key order ${after.pending.keys} != $expectedKeys" }

        // Drop reasons are honest.
        for (o in out) {
            if (o is PersistOutput.Dropped) {
                when (o.reason) {
                    PersistDropReason.Closed -> need(o.request.account in modelClosed, next) { "Dropped(Closed) of an open account: ${o.request}" }
                    PersistDropReason.Stale -> need(o.request.seq < (before.latestSeq[o.request.key] ?: 0L), next) { "Dropped(Stale) not stale: ${o.request}" }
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

        // Open: max, never waits, no outputs.
        if (event is PersistEvent.Open) {
            need(after.latestSeq[event.key] == maxOf(before.latestSeq[event.key] ?: 0L, event.seq), next) { "Open latestSeq wrong" }
            need(out.isEmpty(), next) { "Open produced output" }
        }

        val enqMax = if (event is PersistEvent.Enqueue) p.enqueuedMax + (event.request.key to maxOf(p.enqueuedMax[event.request.key] ?: 0L, event.request.seq)) else p.enqueuedMax
        val lastWrite = if (writes.size == 1) p.lastWriteSeq + (writes.single().request.key to writes.single().request.seq) else p.lastWriteSeq
        return next.copy(enqueuedMax = enqMax, lastWriteSeq = lastWrite, modelClosed = modelClosed)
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
