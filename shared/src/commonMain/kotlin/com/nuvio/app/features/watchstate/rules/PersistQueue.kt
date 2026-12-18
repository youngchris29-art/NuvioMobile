package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.ProfileRef

/*
 * Ownership spec rev 9.3, section 2.6.1: the persist queue's reducer (rows Q1-Q16). Pure and total:
 * an event in a state the table does not list yields InvalidEvent, which tests assert never occurs
 * in a valid schedule. One writer per queue; one pending request per key (each request is a whole
 * file snapshot, so only the newest matters). The fence is by owner, decided at the install's Open
 * (Q10) and kept in [PersistQueueState.fenced], so a later Open of an earlier ref (A-B-A) brings
 * nothing back.
 */

/**
 * One whole-file write. [key] is the slot for the store queues and the account for the outbox.
 * [owner] is the ref whose stamp the payload carries, set by the caller from that same value; the
 * reducer compares owners by equality and never reads [payload].
 */
data class PersistRequest<K, P>(val key: K, val account: AccountKey, val seq: Long, val payload: P, val owner: ProfileRef)

/** Q13: a write is [WritePhase.Writing] until its rename starts (`renaming` in the spec). */
enum class WritePhase { Writing, Renaming }

data class InFlightWrite<K, P>(
    val writeId: Long,
    val request: PersistRequest<K, P>,
    val phase: WritePhase = WritePhase.Writing,
)

/** Immutable queue state. [pending] keeps keys in first-enqueue order (a replaced request keeps its key's place). */
data class PersistQueueState<K, P>(
    val pending: LinkedHashMap<K, PersistRequest<K, P>> = linkedMapOf(),
    val inFlight: InFlightWrite<K, P>? = null,
    /** Raised by Q10; no fence row reads it (rev 9.3). */
    val latestSeq: Map<K, Long> = emptyMap(),
    val closed: Set<AccountKey> = emptySet(),
    val nextWriteId: Long = 1L,
    /** Q14: writes abandoned at the clear step's bound; each deletes its temporary file (Q13). */
    val abandoned: Set<Long> = emptySet(),
    /** Q14: writes whose rename outlasted the second bound; their later `WriteEnd` is ignored. */
    val lateRename: Set<Long> = emptySet(),
    /** Q10: the ref of the newest installed load of each key. */
    val owner: Map<K, ProfileRef> = emptyMap(),
    /** Q2a: the newest accepted request of each key not yet followed by its own successful write (Q8). */
    val retained: Map<K, PersistRequest<K, P>> = emptyMap(),
    /** Q10: writes fenced by an Open of another ref before their rename; discarded at Q13. */
    val fenced: Set<Long> = emptySet(),
)

sealed interface PersistEvent<out K, out P> {
    data class Enqueue<K, P>(val request: PersistRequest<K, P>) : PersistEvent<K, P>
    data object Pick : PersistEvent<Nothing, Nothing>
    data class WriteEnd(val writeId: Long, val ok: Boolean) : PersistEvent<Nothing, Nothing>
    data class Open<K>(val key: K, val seq: Long, val ref: ProfileRef) : PersistEvent<K, Nothing>
    data class Close(val account: AccountKey) : PersistEvent<Nothing, Nothing>
    data class Reopen(val account: AccountKey) : PersistEvent<Nothing, Nothing>

    /** Q13: the writer's temporary file is complete; before its rename. */
    data class RenameStart(val writeId: Long) : PersistEvent<Nothing, Nothing>

    /** Q14: a bound of a `WaitFor` passed ([clock]: the first bound or the rename bound). */
    data class CloseTimeout(val account: AccountKey, val writeId: Long, val clock: CloseClock) : PersistEvent<Nothing, Nothing>

    /** Q16: the load step's first read for a store; changes no state. */
    data class ReadThrough<K>(val key: K, val ref: ProfileRef) : PersistEvent<K, Nothing>
}

enum class PersistDropReason { Closed, Stale }

/** Q13: why a write ends without its rename. */
enum class DiscardReason { Abandoned, Fenced }

sealed interface PersistOutput<out K, out P> {
    data class Dropped<K, P>(val request: PersistRequest<K, P>, val reason: PersistDropReason) : PersistOutput<K, P>

    /** Start this write outside the lock: encode, write to a temporary file, rename. */
    data class Write<K, P>(val write: InFlightWrite<K, P>) : PersistOutput<K, P>

    /** Q3: a write is running; nothing else starts. */
    data object NoPick : PersistOutput<Nothing, Nothing>

    /** Q4: nothing pending. */
    data object Idle : PersistOutput<Nothing, Nothing>

    /** Q8: the write ended; an IO error is logged and not retried. */
    data class WriteFinished(val writeId: Long, val ok: Boolean) : PersistOutput<Nothing, Nothing>

    /** Q8, Q13: waiters of a `Close` for this write are released. */
    data class Released(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q11: nothing of the account is in flight; `close` returns at once. */
    data object CloseDone : PersistOutput<Nothing, Nothing>

    /** Q11: `close` waits for this write's Q8. */
    data class WaitFor(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q13: rename the temporary file now (outside the lock), then `WriteEnd`. */
    data class Rename(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q13: the write was abandoned or fenced: delete its temporary file; no rename, no `WriteEnd`. */
    data class Discard(val writeId: Long, val reason: DiscardReason) : PersistOutput<Nothing, Nothing>

    /** Q14: abandoned at the first bound; the queue goes on. */
    data class Abandoned(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q14: the rename outlasted the second bound (the clear step's best-effort case); the queue goes on. */
    data class RenamePastBound(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** A `WriteEnd` of an abandoned or late write: ignored (checked before Q9). */
    data class LateWriteEnd(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q16: the retained request the load reads through, or null. */
    data class ReadThroughResult<K, P>(val request: PersistRequest<K, P>?) : PersistOutput<K, P>

    /** Q9: an event the table does not list for this state. */
    data class InvalidEvent(val description: String) : PersistOutput<Nothing, Nothing>
}

data class PersistStep<K, P>(val state: PersistQueueState<K, P>, val outputs: List<PersistOutput<K, P>>)

object PersistQueue {
    fun <K, P> initial(): PersistQueueState<K, P> = PersistQueueState()

    fun <K, P> reduce(state: PersistQueueState<K, P>, event: PersistEvent<K, P>): PersistStep<K, P> = when (event) {
        is PersistEvent.Enqueue -> enqueue(state, event.request)
        PersistEvent.Pick -> pick(state, mutableListOf())
        is PersistEvent.WriteEnd -> writeEnd(state, event)
        is PersistEvent.Open -> open(state, event)
        is PersistEvent.Close -> close(state, event.account)
        // Q12
        is PersistEvent.Reopen -> PersistStep(state.copy(closed = state.closed - event.account), emptyList())
        is PersistEvent.RenameStart -> renameStart(state, event.writeId)
        is PersistEvent.CloseTimeout -> closeTimeout(state, event)
        // Q16
        is PersistEvent.ReadThrough -> PersistStep(state, listOf(PersistOutput.ReadThroughResult(readThrough(state, event.key, event.ref))))
    }

    /** Q16: the key's retained request when it is [ref]'s and its account is open; changes no state. */
    fun <K, P> readThrough(state: PersistQueueState<K, P>, key: K, ref: ProfileRef): PersistRequest<K, P>? =
        state.retained[key]?.takeIf { it.owner == ref && it.account !in state.closed }

    private fun <K, P> open(state: PersistQueueState<K, P>, event: PersistEvent.Open<K>): PersistStep<K, P> {
        // Q10: never waits. Each request is compared by its own owner, so a key's first Open is covered too.
        val key = event.key
        val now = state.latestSeq[key]
        val latestSeq = if (now == null || event.seq > now) state.latestSeq + (key to event.seq) else state.latestSeq
        val outputs = mutableListOf<PersistOutput<K, P>>()
        var pending = state.pending
        val queued = state.pending[key]
        if (queued != null && queued.owner != event.ref) {
            pending = LinkedHashMap(state.pending).apply { remove(key) }
            outputs += PersistOutput.Dropped(queued, PersistDropReason.Stale)
        }
        val retained = if (state.retained[key]?.let { it.owner != event.ref } == true) state.retained - key else state.retained
        val inFlight = state.inFlight
        // A write already Renaming is left to land (the residual, closed by D10).
        val fence = inFlight != null && inFlight.request.key == key && inFlight.phase == WritePhase.Writing && inFlight.request.owner != event.ref
        val fenced = if (fence) state.fenced + inFlight!!.writeId else state.fenced
        return PersistStep(
            state.copy(pending = pending, latestSeq = latestSeq, owner = state.owner + (key to event.ref), retained = retained, fenced = fenced),
            outputs,
        )
    }

    private fun <K, P> renameStart(state: PersistQueueState<K, P>, writeId: Long): PersistStep<K, P> {
        // Q13 row 1: abandoned at the bound: the writer deletes its temporary file and ends.
        if (writeId in state.abandoned) {
            return PersistStep(
                state.copy(abandoned = state.abandoned - writeId, fenced = state.fenced - writeId),
                listOf(PersistOutput.Discard(writeId, DiscardReason.Abandoned)),
            )
        }
        val inFlight = state.inFlight
        if (inFlight != null && inFlight.writeId == writeId && inFlight.phase == WritePhase.Writing) {
            // Q13 row 2: fenced by another ref's Open: discarded, the waiters released, the next request picked.
            if (writeId in state.fenced) {
                return pick(
                    state.copy(inFlight = null, fenced = state.fenced - writeId),
                    mutableListOf(PersistOutput.Discard(writeId, DiscardReason.Fenced), PersistOutput.Released(writeId)),
                )
            }
            // Q13 row 3.
            return PersistStep(state.copy(inFlight = inFlight.copy(phase = WritePhase.Renaming)), listOf(PersistOutput.Rename(writeId)))
        }
        return PersistStep(state, listOf(PersistOutput.InvalidEvent("RenameStart($writeId) with in flight ${inFlight?.writeId} ${inFlight?.phase}")))
    }

    private fun <K, P> closeTimeout(state: PersistQueueState<K, P>, event: PersistEvent.CloseTimeout): PersistStep<K, P> {
        val inFlight = state.inFlight
        // Q14 row 4: it ended in time (Q8 already released the wait).
        if (inFlight == null || inFlight.writeId != event.writeId) return PersistStep(state, listOf(PersistOutput.CloseDone))
        val id = event.writeId
        return when (CloseBound.decide(inFlight.phase, event.clock)) {
            CloseStep.Done, CloseStep.Wait -> PersistStep(state, listOf(PersistOutput.WaitFor(id)))
            // Q14 row 1.
            CloseStep.Abandon -> pick(
                state.copy(inFlight = null, abandoned = state.abandoned + id),
                mutableListOf(PersistOutput.Abandoned(id), PersistOutput.Released(id), PersistOutput.CloseDone),
            )
            // Q14 row 3.
            CloseStep.GiveUp -> pick(
                state.copy(inFlight = null, lateRename = state.lateRename + id),
                mutableListOf(PersistOutput.RenamePastBound(id), PersistOutput.Released(id), PersistOutput.CloseDone),
            )
        }
    }

    private fun <K, P> enqueue(state: PersistQueueState<K, P>, request: PersistRequest<K, P>): PersistStep<K, P> {
        // Q1
        if (request.account in state.closed) {
            return PersistStep(state, listOf(PersistOutput.Dropped(request, PersistDropReason.Closed)))
        }
        // Q2: nothing accepted while another ref owns the key enters pending.
        val owner = state.owner[request.key]
        if (owner != null && owner != request.owner) {
            return PersistStep(state, listOf(PersistOutput.Dropped(request, PersistDropReason.Stale)))
        }
        // Q2a: LinkedHashMap keeps an existing key's insertion position on replacement.
        val pending = LinkedHashMap(state.pending).apply { put(request.key, request) }
        return PersistStep(state.copy(pending = pending, retained = state.retained + (request.key to request)), emptyList())
    }

    private tailrec fun <K, P> pick(
        state: PersistQueueState<K, P>,
        outputs: MutableList<PersistOutput<K, P>>,
    ): PersistStep<K, P> {
        // Q3
        if (state.inFlight != null) return PersistStep(state, outputs + PersistOutput.NoPick)
        // Q4
        val head = state.pending.entries.firstOrNull()?.value ?: return PersistStep(state, outputs + PersistOutput.Idle)
        val rest = LinkedHashMap(state.pending).apply { remove(head.key) }
        // Q5
        if (head.account in state.closed) {
            outputs += PersistOutput.Dropped(head, PersistDropReason.Closed)
            return pick(state.copy(pending = rest), outputs)
        }
        // Q6: unreachable after Q2 and Q10, kept so the reducer stays total. A same-ref request older
        // than the installed load is not dropped: that load read its content through (Q16).
        val owner = state.owner[head.key]
        if (owner != null && owner != head.owner) {
            outputs += PersistOutput.Dropped(head, PersistDropReason.Stale)
            return pick(state.copy(pending = rest), outputs)
        }
        // Q7
        val write = InFlightWrite(state.nextWriteId, head)
        outputs += PersistOutput.Write(write)
        return PersistStep(state.copy(pending = rest, inFlight = write, nextWriteId = state.nextWriteId + 1), outputs)
    }

    private fun <K, P> writeEnd(state: PersistQueueState<K, P>, event: PersistEvent.WriteEnd): PersistStep<K, P> {
        // Q14: a late rename's end is ignored (checked before Q9).
        if (event.writeId in state.lateRename) {
            return PersistStep(state.copy(lateRename = state.lateRename - event.writeId), listOf(PersistOutput.LateWriteEnd(event.writeId)))
        }
        // Q15: an abandoned write whose data write failed never reaches Q13 and ends here.
        if (event.writeId in state.abandoned) {
            return PersistStep(
                state.copy(abandoned = state.abandoned - event.writeId, fenced = state.fenced - event.writeId),
                listOf(PersistOutput.LateWriteEnd(event.writeId)),
            )
        }
        val inFlight = state.inFlight
        // Q9
        if (inFlight == null || inFlight.writeId != event.writeId) {
            return PersistStep(state, listOf(PersistOutput.InvalidEvent("WriteEnd(${event.writeId}) with in flight ${inFlight?.writeId}")))
        }
        // Q8: on ok, retained is cleared only when it is the written request itself (identity); then Pick.
        val key = inFlight.request.key
        val retained = if (event.ok && state.retained[key] === inFlight.request) state.retained - key else state.retained
        val outputs = mutableListOf<PersistOutput<K, P>>(
            PersistOutput.WriteFinished(event.writeId, event.ok),
            PersistOutput.Released(event.writeId),
        )
        return pick(state.copy(inFlight = null, retained = retained, fenced = state.fenced - event.writeId), outputs)
    }

    private fun <K, P> close(state: PersistQueueState<K, P>, account: AccountKey): PersistStep<K, P> {
        // Q11
        val pending = LinkedHashMap<K, PersistRequest<K, P>>()
        val outputs = mutableListOf<PersistOutput<K, P>>()
        state.pending.forEach { (key, request) ->
            if (request.account == account) outputs += PersistOutput.Dropped(request, PersistDropReason.Closed) else pending[key] = request
        }
        val inFlight = state.inFlight
        outputs += if (inFlight != null && inFlight.request.account == account) PersistOutput.WaitFor(inFlight.writeId) else PersistOutput.CloseDone
        val retained = state.retained.filterValues { it.account != account }
        return PersistStep(state.copy(pending = pending, closed = state.closed + account, retained = retained), outputs)
    }
}
