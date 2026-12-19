package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.trakt.TraktTokenClass
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.PullJobEnd
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * O1b 4.22 T25 (invariant): the `OwedPulls` machine driven by a small simulated owner over seeded random
 * schedules, against a shadow oracle kept apart from the machine. Every failure message starts with the
 * property's tag (`[P4]`) and names the seed and step, so a failing seed can be replayed with [runSeed].
 *
 * A watched job takes a ticket only of its launch key (step 1 ruling, I16): when the store's generation has
 * moved since its launch, its ticket step ends `NoTicket`. The simulated owner is test code and is never
 * mutated. Two modelling choices, both production's:
 * a job is cancelled only when its load is no longer loaded (a stale load or a cleared account, 4.22 K),
 * and an install, a clear and an observer refusal happen only while the phase is not `Open`. A source
 * change while `Open` is followed by its transition's caller request, as WPSC's `runTransition` makes one.
 *
 * The synthetic out-of-order tickets ([Sim.synthetic]) stand for WatchedRepository's direct barrier pull
 * (`refreshForSource`'s barrier branch), which takes and applies a ticket outside any owed job and which
 * only tests reach. They are applied or failed only while a job of their key is running. An apply or
 * failure with no such job is not generated: the machine does not answer events production cannot
 * produce (decision CV, best-effort, declined; a no-job apply can leave a later debt with nothing pending).
 * They are drawn and applied only while the phase is `Open`, as a ticket is (`Start` is refused in every other phase).
 *
 * L2 (4.23): every move of the phase from `Open` applies `Departed` to both stores, with or without a load in
 * place, and the oracle owes each store a pull issued after it (P4, P15). A matched end leaves no debt newer
 * than its own attempt with no job running (P16). Retries belong to their load and source generation (P7).
 */
class OwedPullsModelTest {
    @Test
    fun theMachineKeepsItsPropertiesOverEverySchedule() {
        val counters = Counters()
        for (seed in 1..SEEDS) runSeed(seed, counters)
        counters.assertNotVacuous()
    }

    private fun runSeed(seed: Int, counters: Counters) {
        val sim = Sim(Random(seed), counters)
        try {
            sim.run(STEPS)
        } catch (e: AssertionError) {
            throw AssertionError("${e.message} (seed $seed, step ${sim.step}; last events ${sim.trace})", e)
        } catch (e: IllegalStateException) {
            throw AssertionError("[throw] ${e.message} (seed $seed, step ${sim.step}; last events ${sim.trace})", e)
        }
    }

    private class Counters {
        val values = linkedMapOf<String, Int>()
        fun hit(name: String) { values[name] = (values[name] ?: 0) + 1 }

        fun assertNotVacuous() {
            val missing = NAMES.filter { (values[it] ?: 0) == 0 }
            println("[T25 counts] $values") // the counts go to the test's own output, read in reviews
            if (missing.isNotEmpty()) fail("[vacuous] never reached: $missing; counts $values")
        }

        companion object {
            val NAMES = listOf(
                "sense-1 join told refreshed", "sense-1 told not refreshed for a refusal debt",
                "sense-2 launched", "sense-2 joined in the mark-to-end window, told not refreshed",
                "caller refused: not open", "caller refused: no runner", "caller refused: stale seq", "caller refused: other source",
                "delta launch", "join with a differing flag", "refusal of a left generation",
                "rewake re-request", "stale failure refused: Watched", "stale failure refused: Progress",
                "end NoTicket", "end Threw", "end Cancelled", "end unmatched",
                "load reached the retry cap", "phase flap while a job ran", "waiter cancelled",
                "progress pull marked then returned false", "request refused: no runner",
                "NoTicket: launch generation left before the ticket",
                "departure with a load", "departure with nothing loaded",
                // 3c-7: one floor per end kind; Cancelled is out of scope (only a runner of a left seq is cancelled
                // here, and Install drops other-seq debts: CU, BUG-286).
                "newer-demand re-request: Failed", "newer-demand re-request: Threw", "newer-demand re-request: NoTicket",
                // 4.24 reopen window: a NoTicket end between the reopen and its driver, for each store.
                "newer-demand re-request: NoTicket, Watched", "newer-demand re-request: NoTicket, Progress",
                "owed-run caller served", "owed-run caller joined as sense 1",
                "retry of an older load or source fired",
                "driver after the reopen, in its own hold", "driver of an earlier reopen ran closed",
                // 4c-7: the current load's (the 4.24 reopen window); a left load's apply is dropped, its failure not floored.
                "out-of-job progress apply, current load", "out-of-job progress failure, current load",
                "P3 checked at quiescence",
                // Round 4 ruling on M3: the end only the rewake re-requests (an owed store, no newer debt of its seq).
                "NoTicket end with rewake and no newer debt",
            )
        }
    }

    private class Runner(
        val store: OwnedStoreId,
        val token: Long,
        val seq: Long,
        val generation: Long?,
        val snapshot: Boolean,
    ) {
        var ticket: PullTicketStamp? = null
        var end: PullEnd? = null
        var applied = false
    }

    /**
     * Code review round 2 (2c-8): [seq] and [generation] are the shadow model's own, read when it admitted
     * the caller, so P5 checks the reducer's [binding] against them instead of trusting it.
     */
    private class Waiter(
        val token: Long, val binding: CallerBinding, val sense: Int, val demandAt: Long, val debtAtAdmission: Boolean, val joined: Boolean,
        val seq: Long, val generation: Long,
    )

    private class Sim(val rnd: Random, val c: Counters) {
        var step = 0
        var st = OwedPullsState()
        var loaded: Long? = null
        var nextSeq = 0L
        var open = false

        /** 4.24: the reopen and the driver's `Request(Owed)` are two holds; a reopen may leave its driver to a later move. */
        var driverPending = false
        val gen = longArrayOf(0, 0)
        val runnerOn = booleanArrayOf(true, true)
        val runners = mutableListOf<Runner>()
        val timers = mutableListOf<Pair<Long, Long>>()
        val completions = mutableMapOf<Long, Int>()
        val settled = mutableSetOf<Long>()
        val ends = mutableMapOf<Long, PullJobEnd?>()
        val waiters = mutableListOf<Waiter>()
        val synth = mutableListOf<Pair<OwnedStoreId, PullTicketStamp>>()
        val rewoken = mutableSetOf<Long>()
        val ruleFired = mutableSetOf<Triple<OwnedStoreId, Long, Long>>() // P10(b): (store, seq, debt at) behind each newer-demand launch
        val retriesScheduled = mutableMapOf<Pair<Long, Long>, Int>()
        var loads = 0
        val trace = ArrayDeque<String>()

        // The oracle, apart from the machine: per store, the latest demand still waiting for a pull issued
        // after it (watched; progress: the install and, under L2, a departure), the unresolved failure, and
        // the latest-issued applied pull of each seq.
        val need = arrayOfNulls<Long>(2)
        val fail = arrayOfNulls<Long>(2)
        val appliedMax = mutableMapOf<Pair<OwnedStoreId, Long>, Long>()

        fun view(store: OwnedStoreId) = PullView(loaded, gen[store.ordinal], open, runnerOn[store.ordinal], strict = true)

        fun oracleOwes(store: OwnedStoreId) = loaded != null && need[store.ordinal] != null

        fun run(steps: Int) {
            while (step < steps) {
                if (step % 100 == 0) forceLoad() else randomAction()
                checkAlways()
                step++
            }
            if (driverPending) runDriver()
            drain()
            if (open) close()
            apply(PullsEvent.Clear, OwnedStoreId.Watched)
            clearOracle()
            drain()
            for ((token, n) in completions) if (n != 1) fail("[P1] handle $token completed $n times")
            if (loads < 3) fail("[model] only $loads loads")
        }

        // ------------------------------------------------------------------ actions

        fun forceLoad() {
            if (open) close()
            install()
            reopen()
        }

        fun randomAction() {
            when (rnd.nextInt(19)) {
                0 -> if (!open) install() else close()
                1 -> if (!open) { apply(PullsEvent.Clear, OwnedStoreId.Watched); clearOracle() } else close()
                2, 3 -> if (open) close() else reopen()
                4 -> sourceChange()
                5 -> if (!open) refusal() else runnerStep()
                // Production: an automatic transition's owed request (WatchProgressSourceCoordinator.observeOwnedTransitions,
                // on a source, provider, auth or view change) reaches the owner in Open while the owed job runs, and joins it.
                6 -> requestOwed(if (rnd.nextBoolean()) OwnedStoreId.Watched else OwnedStoreId.Progress)
                7, 8 -> caller(loaded?.let { if (rnd.nextInt(5) == 0) it - 1 else it } ?: 0L, rnd.nextInt(6) != 0, rnd.nextBoolean(), owedRun = rnd.nextInt(3) == 0)
                9, 10, 11, 12 -> runnerStep()
                13 -> synthetic()
                14 -> watchedOnlyToProgress()
                15 -> toggleRunner()
                16 -> fireTimer()
                17 -> cancelWaiter()
                else -> if (driverPending && rnd.nextBoolean()) runDriver() else runnerStep()
            }
        }

        fun install() {
            val q = ++nextSeq
            loads++
            val c0 = st.counter
            loaded = q
            gen[0]++
            gen[1]++
            apply(PullsEvent.Install(q), OwnedStoreId.Watched)
            need[0] = c0
            need[1] = c0
            fail[0] = null
            fail[1] = null
        }

        fun clearOracle() {
            loaded = null
            need[0] = null
            need[1] = null
            fail[0] = null
            fail[1] = null
        }

        fun close() {
            if (runners.isNotEmpty()) c.hit("phase flap while a job ran")
            open = false
            // L2 (4.23): the departure hook runs after the phase write, for both stores, loaded or not.
            c.hit(if (loaded != null) "departure with a load" else "departure with nothing loaded")
            for (s in OwnedStoreId.entries) {
                val c0 = st.counter
                val step = apply(PullsEvent.Departed(s), s)
                if (step.outputs.isNotEmpty()) fail("[P15] a departure had outputs: ${step.outputs}")
                if (loaded != null) need[s.ordinal] = c0
            }
        }

        fun reopen() {
            open = true
            // 4.24: the driver is its own move; runner steps (a NoTicket end among them) may land in Open before it.
            // 4c-6: a reopen that runs its driver itself supersedes an earlier pending one, so P3 is skipped no longer.
            if (rnd.nextInt(3) == 0) driverPending = true else { driverPending = false; driver() }
        }

        fun runDriver() {
            driverPending = false
            c.hit(if (open) "driver after the reopen, in its own hold" else "driver of an earlier reopen ran closed")
            driver()
        }

        fun driver() {
            requestOwed(OwnedStoreId.Progress)
            requestOwed(OwnedStoreId.Watched)
        }

        fun sourceChange() {
            val c0 = st.counter
            gen[OwnedStoreId.Watched.ordinal]++
            if (loaded != null) need[OwnedStoreId.Watched.ordinal] = c0
            if (open && loaded != null) caller(loaded!!, sourceMatches = true, snapshot = rnd.nextBoolean())
        }

        fun refusal() {
            val q = loaded ?: return
            val seq = if (rnd.nextInt(4) == 0) q - 1 else q
            val g = gen[OwnedStoreId.Watched.ordinal].let { if (rnd.nextInt(4) == 0) it - 1 else it }
            val c0 = st.counter
            apply(PullsEvent.Refused(OwnedStoreId.Watched, seq, g), OwnedStoreId.Watched)
            if (seq == q && g == gen[OwnedStoreId.Watched.ordinal]) need[OwnedStoreId.Watched.ordinal] = c0
            else if (seq == q) c.hit("refusal of a left generation")
        }

        fun requestOwed(store: OwnedStoreId) {
            val before = st
            val step = apply(PullsEvent.RequestOwed(store), store)
            if (!runnerOn[store.ordinal]) {
                c.hit("request refused: no runner")
                if (step.state != before || step.outputs.isNotEmpty()) fail("[P14] a request for a store with no runner changed something")
            }
        }

        fun caller(seq: Long, sourceMatches: Boolean, snapshot: Boolean, owedRun: Boolean = false) {
            val w = OwnedStoreId.Watched
            val v = view(w)
            val reason = when {
                !v.open -> "caller refused: not open"
                !v.runnerInstalled -> "caller refused: no runner"
                loaded == null || seq != loaded -> "caller refused: stale seq"
                !sourceMatches -> "caller refused: other source"
                else -> null
            }
            val c0 = st.counter
            val owes = oracleOwes(w)
            val demandAt = need[w.ordinal]
            val debt = st.watched.debt?.seq == seq
            val running = runners.firstOrNull { it.store == w && it.end == null && it.seq == seq && it.generation == gen[w.ordinal] && it.token == st.watched.job?.token }
            val before = st
            val step = apply(PullsEvent.RequestCaller(w, seq, sourceMatches, snapshot, owedRun), w)
            if (reason != null) {
                c.hit(reason)
                if (step.state != before || step.outputs.isNotEmpty()) fail("[P5] a refused caller ($reason) changed something")
                return
            }
            // P17 (4.24): an owed run's caller of a store that owes nothing is served and changes nothing; no other caller is served.
            if (owedRun && !owes) {
                c.hit("owed-run caller served")
                if (step.outputs != listOf(PullsOutput.Served)) fail("[P17] an owed-run caller of a store that owes nothing got ${step.outputs}")
                if (step.state != before) fail("[P17] an owed-run caller of a store that owes nothing changed the state")
                return
            }
            if (PullsOutput.Served in step.outputs) fail("[P17] a caller was served (owedRun=$owedRun, owes=$owes)")
            if (owedRun) c.hit("owed-run caller joined as sense 1")
            val join = step.outputs.filterIsInstance<PullsOutput.Join>().singleOrNull() ?: fail("[P5] an admitted caller got no join: ${step.outputs}")
            val launch = step.outputs.filterIsInstance<PullsOutput.Launch>().singleOrNull()
            if (owes) {
                if (launch != null && !launch.snapshot) fail("[P13] a sense-1 caller launched a delta")
                if (running != null && launch != null) fail("[P12] a sense-1 caller launched while a job of its key ran")
                waiters += Waiter(join.token, join.binding, 1, checkNotNull(demandAt), debt, launch == null, seq, gen[w.ordinal])
            } else {
                need[w.ordinal] = c0
                if (launch != null) {
                    c.hit("sense-2 launched")
                    if (launch.snapshot != snapshot) fail("[P13] a sense-2 caller launched with ${launch.snapshot}, asked $snapshot")
                }
                waiters += Waiter(join.token, join.binding, 2, c0, debt, launch == null, seq, gen[w.ordinal])
            }
            if (launch == null) {
                val job = runners.firstOrNull { it.token == join.token }
                if (job != null && job.snapshot != snapshot) c.hit("join with a differing flag")
            }
        }

        fun runnerStep() {
            val r = runners.randomOrNull(rnd) ?: return
            val stale = r.seq != loaded
            val pending = r.end
            if (pending != null) return endRunner(r)
            val t = r.ticket
            if (t == null) {
                when {
                    rnd.nextInt(12) == 0 -> r.end = PullEnd.Threw
                    stale && rnd.nextInt(3) == 0 -> r.end = PullEnd.Cancelled
                    !open || stale -> r.end = PullEnd.NoTicket
                    r.store == OwnedStoreId.Watched && r.generation != gen[r.store.ordinal] -> {
                        c.hit("NoTicket: launch generation left before the ticket")
                        r.end = PullEnd.NoTicket
                    }
                    else -> {
                        val (next, issued) = st.draw()
                        st = next
                        r.ticket = PullTicketStamp(r.seq, issued, gen[r.store.ordinal])
                    }
                }
                return
            }
            when (val roll = rnd.nextInt(10)) {
                in 0..5 -> applyRunner(r, t)
                6, 7 -> failRunner(r, t)
                8 -> if (r.store == OwnedStoreId.Progress) {
                    c.hit("progress pull marked then returned false")
                    applyRunner(r, t)
                    progressFailed(t)
                } else applyRunner(r, t)
                else -> {
                    if (stale && roll == 9 && rnd.nextBoolean()) { r.end = PullEnd.Cancelled; return }
                    if (r.store == OwnedStoreId.Progress) progressFailed(t)
                    r.end = PullEnd.Threw
                }
            }
        }

        fun valid(store: OwnedStoreId, t: PullTicketStamp) =
            t.seq == loaded && (store == OwnedStoreId.Progress || t.generation == gen[store.ordinal])

        fun applyRunner(r: Runner, t: PullTicketStamp) {
            val ok = open && valid(r.store, t)
            if (ok) applied(r.store, t)
            r.applied = ok
            r.end = if (r.store == OwnedStoreId.Progress) PullEnd.NoTicket else if (ok) PullEnd.Succeeded else PullEnd.Obsolete
        }

        fun failRunner(r: Runner, t: PullTicketStamp) {
            if (r.store == OwnedStoreId.Progress) {
                progressFailed(t)
                r.end = PullEnd.NoTicket
            } else {
                failure(OwnedStoreId.Watched, t, CAUSES[rnd.nextInt(CAUSES.size)])
                r.end = PullEnd.Failed
            }
        }

        fun progressFailed(t: PullTicketStamp) = failure(OwnedStoreId.Progress, t, null)

        fun applied(store: OwnedStoreId, t: PullTicketStamp) {
            apply(PullsEvent.Applied(store, t), store)
            if (!valid(store, t)) return
            val i = store.ordinal
            val n = need[i]
            if (n != null && t.issuedAt > n) need[i] = null
            val f = fail[i]
            if (f != null && t.issuedAt > f) fail[i] = null
            appliedMax[store to t.seq] = maxOf(appliedMax[store to t.seq] ?: 0L, t.issuedAt)
        }

        /** The oracle's stale-failure rule, read before the event. */
        fun oracleStale(store: OwnedStoreId, seq: Long, generation: Long?, at: Long) =
            seq != loaded || (store == OwnedStoreId.Watched && generation != gen[store.ordinal]) ||
                (appliedMax[store to seq] ?: -1L) >= at

        fun noteFailure(store: OwnedStoreId, seq: Long, generation: Long?, at: Long) {
            if (oracleStale(store, seq, generation, at)) {
                c.hit("stale failure refused: $store")
                return
            }
            val i = store.ordinal
            fail[i] = maxOf(fail[i] ?: 0L, at)
            if (store == OwnedStoreId.Watched) need[i] = maxOf(need[i] ?: 0L, at)
        }

        fun failure(store: OwnedStoreId, t: PullTicketStamp, cause: TraktTokenUnavailableCause?) {
            val otherRetry = st.watched.retry?.takeIf { it.seq != t.seq }
            // P7 (2a2-1): each load and source generation has its own budget and its own one waiting timer.
            val key = t.seq to t.generation
            val expectRetry = store == OwnedStoreId.Watched && cause != null && !oracleStale(store, t.seq, t.generation, t.issuedAt) &&
                timers.none { it == key } && TraktTokenClass.retryDelay(cause, retriesScheduled[key] ?: 0) != null
            noteFailure(store, t.seq, t.generation, t.issuedAt)
            val step = apply(PullsEvent.Failed(store, t, cause), store)
            if (t.seq != loaded && otherRetry != null && st.watched.retry != otherRetry) fail("[P7] a failure of load ${t.seq} changed load ${otherRetry.seq}'s retry")
            val scheduled = step.outputs.any { it is PullsOutput.ScheduleRetry }
            if (scheduled != expectRetry) fail("[P7] a failure of $key scheduled=$scheduled, its own budget says $expectRetry (retry ${st.watched.retry})")
        }

        fun endRunner(r: Runner) {
            val end = checkNotNull(r.end)
            runners.remove(r)
            val matched = st[r.store].job?.token == r.token
            if (!matched) c.hit("end unmatched")
            when (end) {
                PullEnd.NoTicket -> c.hit("end NoTicket")
                PullEnd.Threw -> c.hit("end Threw")
                PullEnd.Cancelled -> c.hit("end Cancelled")
                else -> Unit
            }
            ends[r.token] = when (end) {
                PullEnd.Succeeded -> PullJobEnd(checkNotNull(r.ticket), OwedPullJobOutcome.Succeeded)
                PullEnd.Obsolete -> PullJobEnd(checkNotNull(r.ticket), OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged))
                PullEnd.Failed -> PullJobEnd(checkNotNull(r.ticket), OwedPullJobOutcome.Failed)
                else -> null
            }
            if (end == PullEnd.Threw) noteFailure(r.store, r.seq, r.generation, r.token)
            val ticket = r.ticket?.takeIf { end == PullEnd.Succeeded || end == PullEnd.Obsolete || end == PullEnd.Failed }
            val mark = st[r.store].mark
            val failedAt = if (end == PullEnd.Failed) ticket?.issuedAt else r.token.takeIf { end == PullEnd.Threw }
            val keyCurrent = r.seq == loaded && (r.store == OwnedStoreId.Progress || r.generation == gen[r.store.ordinal])
            val laterMark = matched && failedAt != null && keyCurrent && mark?.seq == r.seq && mark.issuedAt >= failedAt
            if (laterMark) c.hit("later-mark rule (not required): $end")
            // P16: the ended attempt is its ticket, else its token (a lower bound on the attempt).
            val attempt = ticket?.issuedAt ?: r.token
            val debtBefore = st[r.store].debt
            val rewake = matched && st[r.store].job?.rewake == true
            val newer = matched && debtBefore != null && debtBefore.seq == r.seq && debtBefore.at > attempt
            val owedBefore = loaded != null && open && runnerOn[r.store.ordinal] && OwedPulls.owed(st[r.store], r.store, view(r.store)) != null
            val step = apply(PullsEvent.JobEnded(r.store, r.token, r.seq, r.generation, end, ticket), r.store)
            val launches = step.outputs.count { it is PullsOutput.Launch }
            val launched = launches > 0
            // Round 4 ruling on M3, the step's own oracle: a matched NoTicket end of a joined job re-requests (requestOwed
            // after the slot is cleared), so it launches exactly when the store is admitted and still owed.
            if (matched && end == PullEnd.NoTicket && rewake) {
                if (launched != owedBefore) fail("[rewake oracle] a joined NoTicket end of ${r.store} launched=$launched, owed and admitted=$owedBefore")
                if (owedBefore && !newer) c.hit("NoTicket end with rewake and no newer debt")
            }
            // P10 (second 4.23 addendum): no end loops; each job end launches at most one job.
            if (launches > 1) fail("[P10] a $end end launched $launches jobs")
            // P10(c): while the phase is not Open no end launches (the rule's requestOwed is not admitted).
            if (!open && launched) fail("[P10(c)] a $end end launched while the phase was not Open")
            if (end == PullEnd.NoTicket && launched) {
                c.hit("rewake re-request")
                // P10(a): an unmatched NoTicket end never launches; a matched one only for a rewake or a debt of its seq newer than its token.
                if (!matched) fail("[P10(a)] an unmatched NoTicket end launched")
                if (!rewake && !newer) fail("[P10(a)] a matched NoTicket end with no rewake and no newer debt of its seq launched")
            }
            // P10(b): a launch the newer-demand rule made (a matched end that does not re-request by itself) fires once per debt.
            val ruleKind = end == PullEnd.Failed || end == PullEnd.Cancelled || end == PullEnd.Threw || (end == PullEnd.NoTicket && !rewake)
            if (matched && launched && ruleKind && !laterMark && debtBefore != null && debtBefore.seq == r.seq) {
                if (!ruleFired.add(Triple(r.store, debtBefore.seq, debtBefore.at))) fail("[P10(b)] the newer-demand rule fired twice for ${r.store} debt $debtBefore")
                c.hit("newer-demand re-request: $end")
                if (end == PullEnd.NoTicket) c.hit("newer-demand re-request: NoTicket, ${r.store}")
            }
            // 3c-7: P10(b) also sees a Failed end that re-requests with no debt of its seq (its retry is a timer, never a launch).
            if (matched && launched && end == PullEnd.Failed && !rewake && (debtBefore == null || debtBefore.seq != r.seq)) {
                fail("[P10(b)] a Failed end launched with no debt of its seq (debt $debtBefore)")
            }
            val i = r.store.ordinal
            val d = st[r.store].debt
            val job = st[r.store].job
            val keyRuns = job != null && job.seq == loaded && (r.store == OwnedStoreId.Progress || job.generation == gen[i])
            if (matched && open && runnerOn[i] && loaded == r.seq && d != null && d.seq == loaded && d.at > attempt && !keyRuns) {
                fail("[P16] a matched $end end (attempt $attempt) left debt $d with no job of its key")
            }
        }

        fun synthetic() {
            if (!open) return
            val q = loaded ?: return
            if (synth.isEmpty() || rnd.nextInt(3) == 0) {
                val store = if (rnd.nextBoolean()) OwnedStoreId.Watched else OwnedStoreId.Progress
                val (next, issued) = st.draw()
                st = next
                val g = gen[store.ordinal].let { if (store == OwnedStoreId.Watched && rnd.nextInt(5) == 0) it - 1 else it }
                synth += store to PullTicketStamp(q, issued, g)
                return
            }
            val i = rnd.nextInt(synth.size)
            val (store, t) = synth[i]
            val job = st[store].job
            val inJob = job != null && job.seq == t.seq && (store == OwnedStoreId.Progress || job.generation == t.generation)
            // 4.24: a progress demand (SyncManager, the coordinator's automatic transition) applies or fails with no
            // owner job running, the reopen window included; a watched synthetic stays inside its key's job.
            if (!inJob && store == OwnedStoreId.Watched) return
            synth.removeAt(i)
            val apply = rnd.nextBoolean()
            // 4c-7: a left load's apply is dropped (its section is bound to the ticket's load and refused, so the
            // reducer never sees it); its failure is kept, as the reducer must refuse it.
            if (!inJob && apply && t.seq != q) return
            if (!inJob) c.hit(if (apply) "out-of-job progress apply, current load" else "out-of-job progress failure, ${if (t.seq == q) "current" else "left"} load")
            if (apply) applied(store, t) else failure(store, t, CAUSES[rnd.nextInt(CAUSES.size)].takeIf { store == OwnedStoreId.Watched })
        }

        fun watchedOnlyToProgress() {
            val p = OwnedStoreId.Progress
            val event = when (rnd.nextInt(3)) {
                0 -> PullsEvent.Refused(p, loaded ?: 0L, gen[p.ordinal])
                1 -> PullsEvent.RequestCaller(p, loaded ?: 0L, true, true)
                else -> PullsEvent.RetryFired(p, loaded ?: 0L, gen[p.ordinal])
            }
            val threw = try {
                OwedPulls.reduce(st, event, view(p))
                false
            } catch (_: IllegalStateException) {
                true
            }
            if (!threw) fail("[P11] a watched-only event addressed to progress did not throw in strict mode: $event")
        }

        fun toggleRunner() {
            val store = if (rnd.nextBoolean()) OwnedStoreId.Watched else OwnedStoreId.Progress
            val i = store.ordinal
            runnerOn[i] = !runnerOn[i]
            if (runnerOn[i] && open) requestOwed(store) // installing a runner starts the driver (WSO:171-185)
        }

        fun fireTimer() {
            if (timers.isEmpty()) return
            val (seq, g) = timers.removeAt(rnd.nextInt(timers.size))
            val w = OwnedStoreId.Watched
            val before = st.watched.retry
            val step = apply(PullsEvent.RetryFired(w, seq, g), w)
            if (seq == loaded && g == gen[w.ordinal]) return
            // P7 (2a2-1): a timer of an older load or source generation launches nothing and changes no other generation's retry.
            c.hit("retry of an older load or source fired")
            if (step.outputs.any { it is PullsOutput.Launch }) fail("[P7] a retry of ($seq, $g) launched under ($loaded, ${gen[w.ordinal]})")
            if (before != null && (before.seq != seq || before.generation != g) && st.watched.retry != before) fail("[P7] a retry of ($seq, $g) changed $before")
        }

        fun cancelWaiter() {
            if (waiters.isEmpty()) return
            waiters.removeAt(rnd.nextInt(waiters.size))
            c.hit("waiter cancelled")
        }

        // ------------------------------------------------------------------ the owner's side

        fun apply(event: PullsEvent, store: OwnedStoreId): PullsStep {
            val before = st
            val step = OwedPulls.reduce(st, event, view(store))
            st = step.state
            val debt = st.progress.debt
            if (event !is PullsEvent.Departed && debt != null && debt != before.progress.debt) fail("[P11] $event set progress's debt $debt")
            // P17 (4.24), on every application: an owed run's caller never raises a debt.
            if (event is PullsEvent.RequestCaller && event.owedRun && st.watched.debt != before.watched.debt) fail("[P17] an owed-run caller raised a debt ${st.watched.debt}")
            if (trace.size == 24) trace.removeFirst()
            trace.addLast("$step:$event open=$open loaded=$loaded gen=${gen[store.ordinal]} -> ${step.outputs}")
            val owedRequest = event is PullsEvent.RequestOwed || event is PullsEvent.RetryFired || event is PullsEvent.JobEnded
            for (out in step.outputs) when (out) {
                is PullsOutput.Launch -> launched(out, owedRequest)
                is PullsOutput.Join, PullsOutput.Served -> Unit
                is PullsOutput.Settle -> settle(out.token)
                is PullsOutput.ScheduleRetry -> scheduled(out.seq, out.generation)
            }
            for (s in OwnedStoreId.entries) st[s].job?.takeIf { it.rewake }?.let { rewoken += it.token }
            return step
        }

        fun launched(out: PullsOutput.Launch, owedRequest: Boolean) {
            if (!runnerOn[out.store.ordinal]) fail("[P14] a job launched for ${out.store} with no runner")
            if (owedRequest && !out.snapshot) fail("[P13] an owed request launched a delta")
            if (!out.snapshot) c.hit("delta launch")
            if (runners.any { it.store == out.store && it.seq == out.seq && it.generation == out.generation }) {
                fail("[P6] a second job of (${out.store}, ${out.seq}, ${out.generation})")
            }
            runners += Runner(out.store, out.token, out.seq, out.generation, out.snapshot)
            completions[out.token] = 0
        }

        fun settle(token: Long) {
            if (!settled.add(token)) fail("[P2] token $token settled twice")
            val n = (completions[token] ?: fail("[P1] settled an unknown token $token")) + 1
            completions[token] = n
            if (n > 1) fail("[P1] handle $token completed $n times")
            val end = ends[token]
            val done = waiters.filter { it.token == token }
            waiters.removeAll(done)
            for (w in done) {
                val actual = OwedPulls.callerResult(w.binding, end)
                val t = end?.ticket
                val expected = end?.outcome == OwedPullJobOutcome.Succeeded && t != null && t.seq == w.seq &&
                    t.generation == w.generation && t.issuedAt > w.demandAt
                if (actual != expected) fail("[P5] sense-${w.sense} caller told $actual, the oracle expects $expected (binding ${w.binding}, demand ${w.demandAt}, end $end)")
                when {
                    w.sense == 1 && actual -> c.hit("sense-1 join told refreshed")
                    w.sense == 1 && w.debtAtAdmission -> c.hit("sense-1 told not refreshed for a refusal debt")
                    w.sense == 2 && w.joined && !actual -> c.hit("sense-2 joined in the mark-to-end window, told not refreshed")
                    else -> Unit
                }
            }
        }

        fun scheduled(seq: Long, generation: Long) {
            val key = seq to generation
            val n = (retriesScheduled[key] ?: 0) + 1
            retriesScheduled[key] = n
            if (n > 2) fail("[P7] load and generation $key scheduled $n retries")
            if (n == 2) c.hit("load reached the retry cap")
            if (timers.any { it == key }) fail("[P7] a second timer for $key")
            timers += key
        }

        // ------------------------------------------------------------------ properties

        fun checkAlways() {
            for (s in OwnedStoreId.entries) {
                val v = view(s)
                val i = s.ordinal
                val owes = OwedPulls.owed(st[s], s, v) != null
                if (owes != oracleOwes(s)) fail("[P4] $s owed=$owes, the oracle says ${oracleOwes(s)} (state ${st[s]}, need ${need[i]}, loaded $loaded)")
                val failed = st[s].failed != null
                if (failed != (fail[i] != null)) fail("[P4] $s failed=${st[s].failed}, the oracle's unresolved failure is ${fail[i]}")
                if (loaded != null && fail[i] != null && OwedPulls.covered(st[s], s, v)) fail("[P8] $s covered with an unresolved failure (open=$open)")
                st[s].job?.let { job -> runners.firstOrNull { it.token == job.token }?.let { if (it.snapshot != job.snapshot) fail("[P13] a join changed a running job's flag") } }
                st[s].retry?.let { if (it.used > 2) fail("[P7] ${it.used} retries") }
            }
            val p = st.progress
            if (p.retry != null || p.mark?.generation != null || p.job?.generation != null) fail("[P11] progress carries a watched-only part: $p")
            // P15 (L2): while the phase is not Open and a load is in place, every store is owed.
            if (!open && loaded != null) for (s in OwnedStoreId.entries) {
                if (OwedPulls.owed(st[s], s, view(s)) == null) fail("[P15] $s not owed while closed with load $loaded (state ${st[s]})")
            }
            if (open && loaded != null && runners.isEmpty()) quiescent()
        }

        /** P3 at quiescence: what the oracle says is owed has a timer coming or an unresolved failure, and then the next reopen launches. */
        fun quiescent() {
            if (driverPending) return // the reopen's driver is still to come: P3 holds after it
            for (s in OwnedStoreId.entries) {
                if (!runnerOn[s.ordinal] || !oracleOwes(s)) continue
                val timer = s == OwnedStoreId.Watched && timers.any { it == loaded to gen[s.ordinal] }
                val failure = fail[s.ordinal] != null
                c.hit("P3 checked at quiescence")
                if (!timer && !failure) fail("[P3] $s owes a pull with no job, timer or failure (state ${st[s]})")
                if (!timer) {
                    val reopen = OwedPulls.reduce(st, PullsEvent.RequestOwed(s), view(s))
                    if (reopen.outputs.none { it is PullsOutput.Launch }) fail("[P3] $s owes a pull and the next reopen launches nothing")
                }
            }
        }

        /** The run's end: every runner and timer to its end (a pull succeeds where it can), bounded. */
        fun drain() {
            var guard = 0
            while (runners.isNotEmpty() || (timers.isNotEmpty() && loaded != null)) {
                if (++guard > 10_000) fail("[P1] the drain did not finish")
                val r = runners.firstOrNull()
                if (r == null) {
                    fireTimer()
                    continue
                }
                val t = r.ticket
                when {
                    r.end != null -> endRunner(r)
                    t == null && open && r.seq == loaded && (r.store == OwnedStoreId.Progress || r.generation == gen[r.store.ordinal]) -> {
                        val (next, issued) = st.draw()
                        st = next
                        r.ticket = PullTicketStamp(r.seq, issued, gen[r.store.ordinal])
                    }
                    t == null -> r.end = PullEnd.NoTicket
                    else -> applyRunner(r, t)
                }
            }
            timers.clear()
        }
    }

    companion object {
        const val SEEDS = 2_000
        const val STEPS = 300
        val CAUSES = listOf(TraktTokenUnavailableCause.Transient, TraktTokenUnavailableCause.Transient, TraktTokenUnavailableCause.NotOwned, null)
    }
}
