package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.trakt.TraktTokenClass
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.PullJobEnd
import kotlin.time.Duration

/*
 * O1b spec 4.22 (draft 5, corrected), D4 "owed pulls": one pure state machine for both stores' pulls,
 * applied by the owner under the commit lock; its outputs (launches, settlements, retry timers) run
 * after the unlock (2.11). The watched store has a mark with its source generation, a demand (debt),
 * an unresolved failure, a job slot and a per-load retry; progress has a seq-only mark, a failure read
 * only by `covered`, and a job slot, as at the tip. The watched-only parts stay null for progress. Under L2
 * (4.23) both stores carry a debt: a departure from `Open` owes each store a pull of its load.
 * Every `issuedAt`, `at` and token draws from the one counter here, so `issuedAt > at` means "issued after".
 */

/** What the pull rules read from a ticket: its load [seq], [issuedAt] on the owner's counter, and the store's source [generation]. */
data class PullTicketStamp(val seq: Long, val issuedAt: Long, val generation: Long)

/** The latest-issued applied pull; [generation] is null for progress. */
data class PullMark(val seq: Long, val generation: Long?, val issuedAt: Long)

/** A demand on load [seq] at counter [at] (both: a departure from `Open`; watched: an observer refusal, or a caller that found nothing owed). */
data class PullDebt(val seq: Long, val at: Long)

/** An unresolved failure of load [seq], at the latest failed ticket's [at]. */
data class PullFailure(val seq: Long, val at: Long)

/** The running job; [generation] null for progress. [rewake]: an owed request joined it (re-request once on `NoTicket`). */
data class PullJob(val seq: Long, val generation: Long?, val token: Long, val snapshot: Boolean, val rewake: Boolean = false)

/** D7's retries for one load and source [generation] (2a2-1: another generation's retry reads as absent): [used] of the cap, and whether a timer is [waiting]. */
data class PullRetry(val seq: Long, val generation: Long, val used: Int, val waiting: Boolean)

data class StorePulls(
    val mark: PullMark? = null,
    val debt: PullDebt? = null,
    val failed: PullFailure? = null,
    val job: PullJob? = null,
    val retry: PullRetry? = null,
)

data class OwedPullsState(val progress: StorePulls = StorePulls(), val watched: StorePulls = StorePulls(), val counter: Long = 0) {
    operator fun get(store: OwnedStoreId): StorePulls = if (store == OwnedStoreId.Watched) watched else progress

    fun with(store: OwnedStoreId, s: StorePulls): OwedPullsState = if (store == OwnedStoreId.Watched) copy(watched = s) else copy(progress = s)

    /** The counter's next value, drawn: a ticket's `issuedAt`, a debt's `at` or a job token. */
    fun draw(): Pair<OwedPullsState, Long> = copy(counter = counter + 1) to counter + 1
}

/**
 * What an event reads in its section: the loaded seq (null when not `Loaded`), the event's store's
 * current source generation, whether the phase is `Open`, whether that store has a runner, and strict mode.
 */
data class PullView(val loaded: Long?, val generation: Long, val open: Boolean, val runnerInstalled: Boolean, val strict: Boolean)

/** A caller's admission: it is told "refreshed" only for a pull of ([seq], [generation]) issued after [at]. */
data class CallerBinding(val seq: Long, val generation: Long, val at: Long)

enum class PullEnd { Succeeded, Obsolete, Failed, Threw, NoTicket, Cancelled }

sealed interface PullsEvent {
    data class Install(val seq: Long) : PullsEvent
    data object Clear : PullsEvent
    data class Applied(val store: OwnedStoreId, val ticket: PullTicketStamp) : PullsEvent
    data class Refused(val store: OwnedStoreId, val seq: Long, val generation: Long) : PullsEvent
    data class Failed(val store: OwnedStoreId, val ticket: PullTicketStamp, val cause: TraktTokenUnavailableCause?) : PullsEvent
    data class RetryFired(val store: OwnedStoreId, val seq: Long, val generation: Long) : PullsEvent

    /** L2 (4.23): the phase left `Open` (the departure hook, under the commit lock). It owes [store] a pull of the loaded seq. */
    data class Departed(val store: OwnedStoreId) : PullsEvent
    data class RequestOwed(val store: OwnedStoreId) : PullsEvent
    /** [owedRun] (4.24 P17): the caller is an owed run's own leg, never a demand; false for every demand caller. */
    data class RequestCaller(val store: OwnedStoreId, val seq: Long, val sourceMatches: Boolean, val snapshot: Boolean, val owedRun: Boolean = false) : PullsEvent

    /** [seq] and [generation] are the launched job's, carried from its `Launch`; [ticket] is its end's ticket (null for no ticket). */
    data class JobEnded(val store: OwnedStoreId, val token: Long, val seq: Long, val generation: Long?, val end: PullEnd, val ticket: PullTicketStamp? = null) : PullsEvent
}

sealed interface PullsOutput {
    data class Launch(val store: OwnedStoreId, val token: Long, val seq: Long, val generation: Long?, val snapshot: Boolean) : PullsOutput

    /** Only a caller is joined: an owed request's join is consumed (the driver discards it). */
    data class Join(val token: Long, val binding: CallerBinding) : PullsOutput

    /** 4.24 P17: an owed run's caller of a store that owes nothing: answered refreshed, nothing raised or launched. */
    data object Served : PullsOutput

    /** Remove [token]'s handle under the lock; complete it after the unlock. */
    data class Settle(val token: Long) : PullsOutput
    data class ScheduleRetry(val seq: Long, val generation: Long, val delay: Duration) : PullsOutput
}

data class PullsStep(val state: OwedPullsState, val outputs: List<PullsOutput>)

object OwedPulls {
    /** The seq [store] owes a pull of, or null. */
    fun owed(s: StorePulls, store: OwnedStoreId, v: PullView): Long? {
        val q = v.loaded ?: return null
        val mark = s.mark
        if (mark == null || mark.seq != q) return q
        if (store == OwnedStoreId.Progress) return q.takeIf { s.debt?.seq == q }
        if (mark.generation != v.generation || s.debt?.seq == q || s.failed?.seq == q) return q
        return null
    }

    /** `pullCovered`: no failure of the loaded seq, and (not `Open`, nothing loaded, or owed). The failure is checked first. */
    fun covered(s: StorePulls, store: OwnedStoreId, v: PullView): Boolean {
        if (v.loaded != null && s.failed?.seq == v.loaded) return false
        return !v.open || v.loaded == null || owed(s, store, v) != null
    }

    /** The caller's result: its joined or launched job succeeded with a ticket of its binding issued after its `at`. */
    fun callerResult(binding: CallerBinding, end: PullJobEnd?): Boolean =
        end != null && end.outcome == OwedPullJobOutcome.Succeeded && end.ticket.seq == binding.seq &&
            end.ticket.generation == binding.generation && end.ticket.issuedAt > binding.at

    fun reduce(state: OwedPullsState, event: PullsEvent, v: PullView): PullsStep = when (event) {
        is PullsEvent.Install -> install(state, event.seq)
        PullsEvent.Clear -> PullsStep(OwedPullsState(counter = state.counter), emptyList())
        is PullsEvent.Applied -> PullsStep(state.with(event.store, applied(state[event.store], event, v)), emptyList())
        is PullsEvent.Refused -> watchedOnly(state, event.store, v) { refused(state, event, v) }
        is PullsEvent.Failed -> failed(state, event, v)
        is PullsEvent.RetryFired -> watchedOnly(state, event.store, v) { retryFired(state, event, v) }
        is PullsEvent.RequestOwed -> requestOwed(state, event.store, v, mutableListOf())
        is PullsEvent.RequestCaller -> watchedOnly(state, event.store, v) { caller(state, event, v) }
        is PullsEvent.JobEnded -> jobEnded(state, event, v)
        is PullsEvent.Departed -> departed(state, event.store, v)
    }

    /** L2 (4.23): a debt of the loaded seq for [store], and no output; with nothing loaded it changes nothing (P15). */
    private fun departed(state: OwedPullsState, store: OwnedStoreId, v: PullView): PullsStep {
        val q = v.loaded ?: return PullsStep(state, emptyList())
        val (next, at) = state.draw()
        return PullsStep(next.with(store, next[store].copy(debt = PullDebt(q, at))), emptyList())
    }

    /** Rule C and the one state type: a watched-only event addressed to progress throws in strict mode and changes nothing. */
    private fun watchedOnly(state: OwedPullsState, store: OwnedStoreId, v: PullView, step: () -> PullsStep): PullsStep {
        if (store == OwnedStoreId.Watched) return step()
        check(!v.strict) { "[WatchState] a watched-only pull event for $store" }
        return PullsStep(state, emptyList())
    }

    /** The mark is kept (it is of an older seq, so the store is owed); a debt only of [seq]; failure and retry dropped; a running job is kept. */
    private fun install(state: OwedPullsState, seq: Long): PullsStep {
        fun drop(s: StorePulls) = s.copy(debt = s.debt?.takeIf { it.seq == seq }, failed = null, retry = null)
        return PullsStep(state.copy(progress = drop(state.progress), watched = drop(state.watched)), emptyList())
    }

    /** The forward-only mark: an older-issued apply keeps the newer mark. Debt and failure of the seq cleared if issued after them. */
    private fun applied(s: StorePulls, e: PullsEvent.Applied, v: PullView): StorePulls {
        val t = e.ticket
        if (t.seq != v.loaded || (e.store == OwnedStoreId.Watched && t.generation != v.generation)) return s
        val generation = t.generation.takeIf { e.store == OwnedStoreId.Watched }
        val mark = s.mark
        val moved = if (mark == null || mark.seq != t.seq || t.issuedAt > mark.issuedAt) PullMark(t.seq, generation, t.issuedAt) else mark
        val debt = s.debt?.takeUnless { it.seq == t.seq && t.issuedAt > it.at }
        val failed = s.failed?.takeUnless { it.seq == t.seq && t.issuedAt > it.at }
        return s.copy(mark = moved, debt = debt, failed = failed)
    }

    /** Stale load and changed source win over the phase: only a refusal of the loaded seq and current generation raises a debt. */
    private fun refused(state: OwedPullsState, e: PullsEvent.Refused, v: PullView): PullsStep {
        if (e.seq != v.loaded || e.generation != v.generation) return PullsStep(state, emptyList())
        val (next, at) = state.draw()
        return PullsStep(next.with(e.store, next[e.store].copy(debt = PullDebt(e.seq, at))), emptyList())
    }

    /** The stale-failure rule: refused when the seq is not loaded, (watched) its generation is left, or a mark of the seq is issued at or after it. */
    private fun stale(s: StorePulls, store: OwnedStoreId, seq: Long, generation: Long?, at: Long, v: PullView): Boolean =
        seq != v.loaded || (store == OwnedStoreId.Watched && generation != v.generation) ||
            (s.mark?.seq == seq && s.mark.issuedAt >= at)

    private fun record(s: StorePulls, store: OwnedStoreId, seq: Long, generation: Long?, at: Long, v: PullView): StorePulls? {
        if (stale(s, store, seq, generation, at, v)) return null
        return s.copy(failed = PullFailure(seq, maxOf(s.failed?.takeIf { it.seq == seq }?.at ?: 0L, at)))
    }

    /** Every cause is recorded (unless stale); a watched `Transient` under the cap with no timer waiting schedules one retry. */
    private fun failed(state: OwedPullsState, e: PullsEvent.Failed, v: PullView): PullsStep {
        val t = e.ticket
        val recorded = record(state[e.store], e.store, t.seq, t.generation, t.issuedAt, v) ?: return PullsStep(state, emptyList())
        if (e.store != OwnedStoreId.Watched) return PullsStep(state.with(e.store, recorded), emptyList())
        val retry = recorded.retry?.takeIf { it.seq == t.seq && it.generation == t.generation } ?: PullRetry(t.seq, t.generation, 0, false)
        val delay = e.cause?.takeIf { !retry.waiting }?.let { TraktTokenClass.retryDelay(it, retry.used) }
            ?: return PullsStep(state.with(e.store, recorded), emptyList())
        val next = recorded.copy(retry = PullRetry(t.seq, t.generation, retry.used + 1, true))
        return PullsStep(state.with(e.store, next), listOf(PullsOutput.ScheduleRetry(t.seq, t.generation, delay)))
    }

    /**
     * The retry's timer ended: it pulls what the store owes, as an owed request (F3: it joins a running job of its key).
     * A timer of an older load or source generation clears only its own retry's wait and pulls nothing (2a2-1, P7).
     */
    private fun retryFired(state: OwedPullsState, e: PullsEvent.RetryFired, v: PullView): PullsStep {
        val s = state.watched
        val next = state.with(OwnedStoreId.Watched, s.copy(retry = s.retry?.let { if (it.seq == e.seq && it.generation == e.generation) it.copy(waiting = false) else it }))
        if (e.seq != v.loaded || e.generation != v.generation) return PullsStep(next, emptyList())
        return requestOwed(next, OwnedStoreId.Watched, v, mutableListOf())
    }

    private fun admitted(v: PullView) = v.loaded != null && v.open && v.runnerInstalled

    private fun keyMatches(job: PullJob, store: OwnedStoreId, seq: Long, v: PullView) =
        job.seq == seq && (store == OwnedStoreId.Progress || job.generation == v.generation)

    /** A new job in the slot; a job of another key is left running unmatched, and its own end settles its handle. */
    private fun launch(state: OwedPullsState, store: OwnedStoreId, seq: Long, snapshot: Boolean, v: PullView, out: MutableList<PullsOutput>): Pair<OwedPullsState, Long> {
        val (next, token) = state.draw()
        val generation = v.generation.takeIf { store == OwnedStoreId.Watched }
        out += PullsOutput.Launch(store, token, seq, generation, snapshot)
        return next.with(store, next[store].copy(job = PullJob(seq, generation, token, snapshot))) to token
    }

    private fun requestOwed(state: OwedPullsState, store: OwnedStoreId, v: PullView, out: MutableList<PullsOutput>): PullsStep {
        if (!admitted(v)) return PullsStep(state, out)
        val q = checkNotNull(v.loaded)
        val s = state[store]
        val job = s.job
        if (job != null && keyMatches(job, store, q, v)) return PullsStep(state.with(store, s.copy(job = job.copy(rewake = true))), out)
        if (owed(s, store, v) == null) return PullsStep(state, out)
        return PullsStep(launch(state, store, q, snapshot = true, v, out).first, out)
    }

    /**
     * The caller contract (draft 5). Sense 1, the store owes this load's pull: join or start the one job,
     * covering the demands it had (`at`). Sense 2, it owes nothing: the request is a demand (a debt), and
     * a launch takes the caller's own snapshot flag. An owed run's caller is never sense 2 (P17): it is `Served`.
     */
    private fun caller(state: OwedPullsState, e: PullsEvent.RequestCaller, v: PullView): PullsStep {
        if (!admitted(v) || e.seq != v.loaded || !e.sourceMatches) return PullsStep(state, emptyList())
        val s = state.watched
        val owes = owed(s, e.store, v) != null
        if (!owes && e.owedRun) return PullsStep(state, listOf(PullsOutput.Served))
        var next = state
        val at = if (owes) {
            maxOf(s.debt?.takeIf { it.seq == e.seq }?.at ?: 0L, s.failed?.takeIf { it.seq == e.seq }?.at ?: 0L)
        } else {
            val (drawn, raised) = state.draw()
            next = drawn.with(e.store, s.copy(debt = PullDebt(e.seq, raised)))
            raised
        }
        val binding = CallerBinding(e.seq, v.generation, at)
        val job = next.watched.job
        if (job != null && keyMatches(job, e.store, e.seq, v)) return PullsStep(next, listOf(PullsOutput.Join(job.token, binding)))
        val out = mutableListOf<PullsOutput>()
        val (launched, token) = launch(next, e.store, e.seq, snapshot = if (owes) true else e.snapshot, v, out)
        out += PullsOutput.Join(token, binding)
        return PullsStep(launched, out)
    }

    /** Always settles [PullsEvent.JobEnded.token]. A matched end clears the slot first, then decides; an unmatched one leaves it. */
    private fun jobEnded(state: OwedPullsState, e: PullsEvent.JobEnded, v: PullView): PullsStep {
        val out = mutableListOf<PullsOutput>(PullsOutput.Settle(e.token))
        val s = state[e.store]
        val job = s.job
        if (job == null || job.token != e.token) {
            return when (e.end) {
                PullEnd.Succeeded, PullEnd.Obsolete -> requestOwed(state, e.store, v, out)
                PullEnd.Threw -> PullsStep(state.with(e.store, record(s, e.store, e.seq, e.generation, e.token, v) ?: s), out)
                PullEnd.Failed, PullEnd.NoTicket, PullEnd.Cancelled -> PullsStep(state, out)
            }
        }
        val cleared = s.copy(job = null)
        val after = state.with(e.store, cleared)
        // Step 1 ruling, one rule for every end kind (totality only): when this end's own failure (Failed at its
        // ticket, Threw at its token) is refused by the stale rule's later-mark term alone, the end re-requests.
        val failedAt = if (e.end == PullEnd.Failed) e.ticket?.issuedAt else e.token.takeIf { e.end == PullEnd.Threw }
        if (failedAt != null && s.mark?.seq == e.seq && s.mark.issuedAt >= failedAt && !stale(s, e.store, e.seq, e.generation, Long.MAX_VALUE, v)) return requestOwed(after, e.store, v, out)
        val ended = when (e.end) {
            PullEnd.Succeeded, PullEnd.Obsolete -> return requestOwed(after, e.store, v, out)
            PullEnd.NoTicket -> if (job.rewake) return requestOwed(after, e.store, v, out) else after
            PullEnd.Threw -> after.with(e.store, record(cleared, e.store, e.seq, e.generation, e.token, v) ?: cleared)
            PullEnd.Failed, PullEnd.Cancelled -> after
        }
        // L2 (4.23), the newer-demand rule (P16): a debt of this seq newer than the ended attempt (its ticket, else its
        // token, a lower bound) was never served by it, so the end re-requests; the new job's attempt is after the debt.
        val newer = s.debt?.let { it.seq == e.seq && it.at > (e.ticket?.issuedAt ?: e.token) } == true
        return if (newer) requestOwed(ended, e.store, v, out) else PullsStep(ended, out)
    }
}
