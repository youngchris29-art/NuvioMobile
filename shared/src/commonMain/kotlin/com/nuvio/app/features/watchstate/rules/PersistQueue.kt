package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey

/*
 * Ownership spec rev 7, section 2.6.1: the persist queue's reducer (rows Q1-Q12). Pure and total:
 * an event in a state the table does not list yields InvalidEvent, which tests assert never occurs
 * in a valid schedule. One writer per queue; one pending request per key (each request is a whole
 * file snapshot, so only the newest matters).
 */

/** One whole-file write. [key] is the slot for the store queues and the account for the outbox. */
data class PersistRequest<K, P>(val key: K, val account: AccountKey, val seq: Long, val payload: P)

data class InFlightWrite<K, P>(val writeId: Long, val request: PersistRequest<K, P>)

/** Immutable queue state. [pending] keeps keys in first-enqueue order (a replaced request keeps its key's place). */
data class PersistQueueState<K, P>(
    val pending: LinkedHashMap<K, PersistRequest<K, P>> = linkedMapOf(),
    val inFlight: InFlightWrite<K, P>? = null,
    val latestSeq: Map<K, Long> = emptyMap(),
    val closed: Set<AccountKey> = emptySet(),
    val nextWriteId: Long = 1L,
)

sealed interface PersistEvent<out K, out P> {
    data class Enqueue<K, P>(val request: PersistRequest<K, P>) : PersistEvent<K, P>
    data object Pick : PersistEvent<Nothing, Nothing>
    data class WriteEnd(val writeId: Long, val ok: Boolean) : PersistEvent<Nothing, Nothing>
    data class Open<K>(val key: K, val seq: Long) : PersistEvent<K, Nothing>
    data class Close(val account: AccountKey) : PersistEvent<Nothing, Nothing>
    data class Reopen(val account: AccountKey) : PersistEvent<Nothing, Nothing>
}

enum class PersistDropReason { Closed, Stale }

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

    /** Q8: waiters of a `Close` for this write are released. */
    data class Released(val writeId: Long) : PersistOutput<Nothing, Nothing>

    /** Q11: nothing of the account is in flight; `close` returns at once. */
    data object CloseDone : PersistOutput<Nothing, Nothing>

    /** Q11: `close` waits for this write's Q8. */
    data class WaitFor(val writeId: Long) : PersistOutput<Nothing, Nothing>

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
        is PersistEvent.Open -> {
            // Q10: never waits.
            val now = state.latestSeq[event.key]
            val next = if (now == null || event.seq > now) state.latestSeq + (event.key to event.seq) else state.latestSeq
            PersistStep(state.copy(latestSeq = next), emptyList())
        }
        is PersistEvent.Close -> close(state, event.account)
        // Q12
        is PersistEvent.Reopen -> PersistStep(state.copy(closed = state.closed - event.account), emptyList())
    }

    private fun <K, P> enqueue(state: PersistQueueState<K, P>, request: PersistRequest<K, P>): PersistStep<K, P> {
        // Q1
        if (request.account in state.closed) {
            return PersistStep(state, listOf(PersistOutput.Dropped(request, PersistDropReason.Closed)))
        }
        // Q2: LinkedHashMap keeps an existing key's insertion position on replacement.
        val pending = LinkedHashMap(state.pending).apply { put(request.key, request) }
        return PersistStep(state.copy(pending = pending), emptyList())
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
        // Q6
        val latest = state.latestSeq[head.key]
        if (latest != null && head.seq < latest) {
            outputs += PersistOutput.Dropped(head, PersistDropReason.Stale)
            return pick(state.copy(pending = rest), outputs)
        }
        // Q7
        val write = InFlightWrite(state.nextWriteId, head)
        outputs += PersistOutput.Write(write)
        return PersistStep(state.copy(pending = rest, inFlight = write, nextWriteId = state.nextWriteId + 1), outputs)
    }

    private fun <K, P> writeEnd(state: PersistQueueState<K, P>, event: PersistEvent.WriteEnd): PersistStep<K, P> {
        val inFlight = state.inFlight
        // Q9
        if (inFlight == null || inFlight.writeId != event.writeId) {
            return PersistStep(state, listOf(PersistOutput.InvalidEvent("WriteEnd(${event.writeId}) with in flight ${inFlight?.writeId}")))
        }
        // Q8: then Pick.
        val outputs = mutableListOf<PersistOutput<K, P>>(
            PersistOutput.WriteFinished(event.writeId, event.ok),
            PersistOutput.Released(event.writeId),
        )
        return pick(state.copy(inFlight = null), outputs)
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
        return PersistStep(state.copy(pending = pending, closed = state.closed + account), outputs)
    }
}
