package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.PullJobEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * O1b 4.22: the `OwedPulls` table (invariant). The owed and covered tables over every state class, the
 * caller's result as rows, named rows for the findings (F1b, F2, B2, B3, B4, C1, A and the caller
 * contract), and a sweep of every event over every state class, phase and store for the rules that hold
 * everywhere: a watched-only event addressed to progress throws in strict mode, progress never carries a
 * watched-only part, and a request outside `Open` or with no runner changes nothing.
 */
class OwedPullsTest {
    private val w = OwnedStoreId.Watched
    private val p = OwnedStoreId.Progress
    private val q = 7L
    private val g = 3L

    private fun view(open: Boolean = true, loaded: Long? = q, generation: Long = g, runner: Boolean = true, strict: Boolean = true) =
        PullView(loaded, generation, open, runner, strict)

    private fun ticket(issuedAt: Long, seq: Long = q, generation: Long = g) = PullTicketStamp(seq, issuedAt, generation)

    private fun stateOf(store: OwnedStoreId, s: StorePulls, counter: Long = 20) = OwedPullsState(counter = counter).with(store, s)

    // ------------------------------------------------------------------ the owed and covered tables

    private val marks = listOf(null, PullMark(q - 1, g, 1), PullMark(q, g, 5), PullMark(q, g - 1, 5))
    private val debts = listOf(null, PullDebt(q, 6), PullDebt(q - 1, 6))
    private val failures = listOf(null, PullFailure(q, 4), PullFailure(q - 1, 4))

    @Test
    fun owedFollowsItsTableForEveryStateClass() {
        for (store in OwnedStoreId.entries) for (loaded in listOf(null, q)) for (mark in marks) for (debt in debts) for (failed in failures) {
            if (store == p && debt != null) continue
            val progressMark = mark?.takeIf { store == w } ?: mark?.copy(generation = null)
            val s = StorePulls(mark = progressMark, debt = debt, failed = failed)
            val expected = when {
                loaded == null -> null
                progressMark == null || progressMark.seq != loaded -> loaded
                store == p -> null
                progressMark.generation != g -> loaded
                debt?.seq == loaded -> loaded
                failed?.seq == loaded -> loaded
                else -> null
            }
            assertEquals(expected, OwedPulls.owed(s, store, view(loaded = loaded)), "owed for $store loaded=$loaded $s")
        }
    }

    @Test
    fun coveredChecksTheFailureFirstInEveryPhase() {
        for (store in OwnedStoreId.entries) for (open in listOf(true, false)) for (loaded in listOf(null, q)) for (mark in listOf(null, PullMark(q, g.takeIf { store == w }, 5))) for (failed in failures) {
            val s = StorePulls(mark = mark, failed = failed)
            val v = view(open = open, loaded = loaded)
            val expected = if (loaded != null && failed?.seq == loaded) false else !open || loaded == null || OwedPulls.owed(s, store, v) != null
            assertEquals(expected, OwedPulls.covered(s, store, v), "covered for $store open=$open loaded=$loaded $s")
        }
    }

    @Test
    fun aFailureOfTheLoadedSeqIsNeverCoveredForEitherStore() {
        // C1: covered counts no failure, whatever the phase, the store or whether the store is owed.
        for (store in OwnedStoreId.entries) for (open in listOf(true, false)) {
            val s = StorePulls(mark = null, failed = PullFailure(q, 4))
            assertFalse(OwedPulls.covered(s, store, view(open = open)), "C1 $store open=$open")
        }
    }

    // ------------------------------------------------------------------ the caller's result

    @Test
    fun theCallersResultNeedsASucceededTicketOfItsBindingIssuedAfterIt() {
        val binding = CallerBinding(q, g, 10)
        val rows = listOf(
            PullJobEnd(ticket(11), OwedPullJobOutcome.Succeeded) to true,
            PullJobEnd(ticket(10), OwedPullJobOutcome.Succeeded) to false,
            PullJobEnd(ticket(9), OwedPullJobOutcome.Succeeded) to false,
            PullJobEnd(ticket(11, seq = q + 1), OwedPullJobOutcome.Succeeded) to false,
            PullJobEnd(ticket(11, generation = g + 1), OwedPullJobOutcome.Succeeded) to false,
            PullJobEnd(ticket(11), OwedPullJobOutcome.Failed) to false,
            PullJobEnd(ticket(11), OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged)) to false,
            null to false,
        )
        for ((end, expected) in rows) assertEquals(expected, OwedPulls.callerResult(binding, end), "callerResult for $end")
    }

    @Test
    fun aSenseOneCallerWithARefusalDebtTheJobPredatesIsToldNotRefreshed() {
        // The contract: the store owes the load's pull by a refusal debt (at 12); a running job's ticket (8) predates it.
        val running = PullJob(q, g, token = 3, snapshot = true)
        val s = StorePulls(mark = PullMark(q, g, 2), debt = PullDebt(q, 12), job = running)
        val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.RequestCaller(w, q, true, false), view())
        val join = step.outputs.single() as PullsOutput.Join
        assertEquals(CallerBinding(q, g, 12), join.binding, "a sense-1 caller's at is its demand's, and it raises no debt")
        assertEquals(s, step.state.watched, "a sense-1 join changes nothing")
        assertFalse(OwedPulls.callerResult(join.binding, PullJobEnd(ticket(8), OwedPullJobOutcome.Succeeded)))
        assertTrue(OwedPulls.callerResult(join.binding, PullJobEnd(ticket(13), OwedPullJobOutcome.Succeeded)))
    }

    @Test
    fun aSenseTwoCallerRaisesADebtAndLaunchesWithItsOwnFlag() {
        val s = StorePulls(mark = PullMark(q, g, 5))
        val step = OwedPulls.reduce(stateOf(w, s, counter = 20), PullsEvent.RequestCaller(w, q, true, false), view())
        assertEquals(PullDebt(q, 21), step.state.watched.debt)
        assertEquals(listOf(PullsOutput.Launch(w, 22, q, g, false), PullsOutput.Join(22, CallerBinding(q, g, 21))), step.outputs)
        // In the mark-to-end window: a job of the key runs and the store owes nothing; the joiner is told not refreshed by its ticket.
        val window = StorePulls(mark = PullMark(q, g, 9), job = PullJob(q, g, token = 4, snapshot = true))
        val joined = OwedPulls.reduce(stateOf(w, window), PullsEvent.RequestCaller(w, q, true, true), view())
        val join = joined.outputs.single() as PullsOutput.Join
        assertEquals(4, join.token)
        assertFalse(OwedPulls.callerResult(join.binding, PullJobEnd(ticket(9), OwedPullJobOutcome.Succeeded)))
    }

    // ------------------------------------------------------------------ named rows

    @Test
    fun aWatchedMarkOfALeftGenerationIsOwed() {
        // F2: a mark compared by seq alone would read this store as pulled after a source change.
        assertEquals(q, OwedPulls.owed(StorePulls(mark = PullMark(q, g - 1, 5)), w, view()))
        assertNull(OwedPulls.owed(StorePulls(mark = PullMark(q, g, 5)), w, view()))
    }

    @Test
    fun aFailedPullIsRecordedForEveryCauseAndAWatchedTransientSchedulesOneRetry() {
        // B4: a failure leaves the store owed and not covered, whether or not a retry comes.
        for (cause in listOf(TraktTokenUnavailableCause.Transient, TraktTokenUnavailableCause.NotOwned, null)) {
            val step = OwedPulls.reduce(stateOf(w, StorePulls(mark = PullMark(q, g, 5))), PullsEvent.Failed(w, ticket(8), cause), view())
            assertEquals(PullFailure(q, 8), step.state.watched.failed, "cause $cause")
            assertEquals(q, OwedPulls.owed(step.state.watched, w, view()))
            assertFalse(OwedPulls.covered(step.state.watched, w, view()))
            val scheduled = step.outputs.filterIsInstance<PullsOutput.ScheduleRetry>()
            assertEquals(if (cause == TraktTokenUnavailableCause.Transient) 1 else 0, scheduled.size, "cause $cause")
        }
        val progress = OwedPulls.reduce(stateOf(p, StorePulls()), PullsEvent.Failed(p, ticket(8), null), view())
        assertEquals(PullFailure(q, 8), progress.state.progress.failed)
        assertTrue(progress.outputs.isEmpty(), "progress has no retries")
    }

    @Test
    fun aStaleFailureIsRefusedAndChangesNoRetry() {
        // B3: a late failure of another load, of a left generation, or older than an applied mark records nothing.
        val retry = PullRetry(q, 1, true)
        val s = StorePulls(mark = PullMark(q, g, 9), retry = retry)
        for (t in listOf(ticket(12, seq = q - 1), ticket(12, generation = g - 1), ticket(9), ticket(8))) {
            val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.Failed(w, t, TraktTokenUnavailableCause.Transient), view())
            assertEquals(s, step.state.watched, "stale $t")
            assertTrue(step.outputs.isEmpty(), "stale $t")
        }
    }

    @Test
    fun aCallerOfAnotherLoadOrSourceOrOutsideOpenIsRefused() {
        // B2 and finding 3: the caller's seq is checked against the loaded seq in the same hold.
        val s = StorePulls(mark = PullMark(q - 1, g, 5))
        val start = stateOf(w, s)
        for ((event, v) in listOf(
            PullsEvent.RequestCaller(w, q - 1, true, true) to view(),
            PullsEvent.RequestCaller(w, q, false, true) to view(),
            PullsEvent.RequestCaller(w, q, true, true) to view(open = false),
            PullsEvent.RequestCaller(w, q, true, true) to view(runner = false),
            PullsEvent.RequestCaller(w, q, true, true) to view(loaded = null),
        )) {
            val step = OwedPulls.reduce(start, event, v)
            assertEquals(start, step.state, "refused $event $v")
            assertTrue(step.outputs.isEmpty(), "refused $event $v")
        }
    }

    /** Rule C: progress has no caller. A progress `Request(Caller)` throws in strict mode and changes nothing in lax mode. */
    @Test
    fun aProgressCallerRequestThrowsInStrictModeAndChangesNothingInLaxMode() {
        val start = stateOf(p, StorePulls())
        val request = PullsEvent.RequestCaller(p, q, true, true)
        assertFailsWith<IllegalStateException>("a progress caller was admitted in strict mode") { OwedPulls.reduce(start, request, view()) }
        val lax = OwedPulls.reduce(start, request, view(strict = false))
        assertEquals(start, lax.state, "a progress caller changed the state")
        assertTrue(lax.outputs.isEmpty(), "a progress caller had outputs: ${lax.outputs}")
    }

    @Test
    fun aMatchedEndClearsTheSlotBeforeItDecides() {
        // F1b: a debt raised while the job ran is pulled by a fresh job at its end.
        val job = PullJob(q, g, token = 3, snapshot = true)
        val s = StorePulls(mark = PullMark(q, g, 5), debt = PullDebt(q, 12), job = job)
        val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.JobEnded(w, 3, q, g, PullEnd.Succeeded), view())
        assertEquals(listOf(PullsOutput.Settle(3), PullsOutput.Launch(w, 21, q, g, true)), step.outputs)
        assertEquals(21, step.state.watched.job?.token)
    }

    /**
     * Step 1 ruling (M24): job 3 runs; a later-issued pull of its key applies (mark 9); a sense-2 caller raises a
     * debt and joins job 3. Returns that state, the store owing the debt with job 3 its only job.
     */
    private fun laterMarkThenJoinedDebt(): OwedPullsState {
        val job = PullJob(q, g, token = 3, snapshot = true)
        val state = OwedPulls.reduce(stateOf(w, StorePulls(mark = PullMark(q - 1, g, 1), job = job)), PullsEvent.Applied(w, ticket(9)), view()).state
        val joined = OwedPulls.reduce(state, PullsEvent.RequestCaller(w, q, true, false), view())
        assertEquals(3, (joined.outputs.single() as PullsOutput.Join).token)
        return joined.state
    }

    @Test
    fun aMatchedFailedEndRefusedByALaterMarkReRequests() {
        val state = laterMarkThenJoinedDebt()
        val failed = OwedPulls.reduce(state, PullsEvent.Failed(w, ticket(5), TraktTokenUnavailableCause.Transient), view())
        assertEquals(state, failed.state, "the failure is refused by the later mark")
        val ended = OwedPulls.reduce(failed.state, PullsEvent.JobEnded(w, 3, q, g, PullEnd.Failed, ticket(5)), view())
        assertTrue(ended.state.watched.job != null && ended.state.watched.job?.token != 3L, "the debt has a job after the end: ${ended.state.watched}")
        assertTrue(ended.outputs.any { it is PullsOutput.Launch })
    }

    @Test
    fun aMatchedThrownEndRefusedByALaterMarkReRequests() {
        // The same schedule ending Threw before its ticket: its failure is at its token (3), refused by mark 9.
        val ended = OwedPulls.reduce(laterMarkThenJoinedDebt(), PullsEvent.JobEnded(w, 3, q, g, PullEnd.Threw), view())
        assertNull(ended.state.watched.failed, "the throw's failure is refused by the later mark")
        assertTrue(ended.state.watched.job != null && ended.state.watched.job?.token != 3L, "the debt has a job after the end: ${ended.state.watched}")
    }

    @Test
    fun aRecordedFailureIssuesNothingAtItsEnd() {
        // The rule is only for a refused failure: a failure that was recorded goes through its own retry policy.
        val job = PullJob(q, g, token = 3, snapshot = true)
        val recorded = stateOf(w, StorePulls(mark = PullMark(q, g, 2), failed = PullFailure(q, 5), job = job))
        assertEquals(listOf<PullsOutput>(PullsOutput.Settle(3)), OwedPulls.reduce(recorded, PullsEvent.JobEnded(w, 3, q, g, PullEnd.Failed, ticket(5)), view()).outputs)
        val thrown = stateOf(w, StorePulls(mark = PullMark(q, g, 2), job = job.copy(token = 4)))
        val step = OwedPulls.reduce(thrown, PullsEvent.JobEnded(w, 4, q, g, PullEnd.Threw), view())
        assertEquals(listOf<PullsOutput>(PullsOutput.Settle(4)), step.outputs)
        assertEquals(PullFailure(q, 4), step.state.watched.failed)
        // A failure refused by a left generation is not the rule's: the store is owed by its generation.
        val left = stateOf(w, StorePulls(mark = PullMark(q, g, 9), job = job))
        assertEquals(listOf<PullsOutput>(PullsOutput.Settle(3)), OwedPulls.reduce(left, PullsEvent.JobEnded(w, 3, q, g, PullEnd.Failed, ticket(5, generation = g)), view(generation = g + 1)).outputs)
    }

    @Test
    fun aThrownJobRecordsAFailureAndClearsItsSlot() {
        // A: a throw is a failure (at its token), never a NoTicket; nothing is retried for it.
        val s = StorePulls(mark = PullMark(q - 1, g, 1), job = PullJob(q, g, token = 3, snapshot = true))
        val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.JobEnded(w, 3, q, g, PullEnd.Threw), view())
        assertNull(step.state.watched.job)
        assertEquals(PullFailure(q, 3), step.state.watched.failed)
        assertEquals(listOf<PullsOutput>(PullsOutput.Settle(3)), step.outputs)
        val noTicket = OwedPulls.reduce(stateOf(w, s), PullsEvent.JobEnded(w, 3, q, g, PullEnd.NoTicket), view())
        assertNull(noTicket.state.watched.failed)
    }

    @Test
    fun aNoTicketEndReRequestsOnlyAfterAnOwedJoin() {
        val job = PullJob(q, g, token = 3, snapshot = true)
        val s = StorePulls(mark = PullMark(q - 1, g, 1), job = job)
        val plain = OwedPulls.reduce(stateOf(w, s), PullsEvent.JobEnded(w, 3, q, g, PullEnd.NoTicket), view())
        assertEquals(listOf<PullsOutput>(PullsOutput.Settle(3)), plain.outputs)
        val rewoken = OwedPulls.reduce(stateOf(w, s.copy(job = job.copy(rewake = true))), PullsEvent.JobEnded(w, 3, q, g, PullEnd.NoTicket), view())
        assertEquals(listOf(PullsOutput.Settle(3), PullsOutput.Launch(w, 21, q, g, true)), rewoken.outputs)
    }

    @Test
    fun anUnmatchedEndSettlesItsOwnHandleAndLeavesTheSlot() {
        val newer = PullJob(q, g, token = 9, snapshot = true)
        val s = StorePulls(mark = PullMark(q - 1, g, 1), job = newer)
        for (end in PullEnd.entries) {
            val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.JobEnded(w, 3, q - 1, g, end), view())
            assertEquals(9, step.state.watched.job?.token, "unmatched $end leaves the newer job in the slot")
            assertEquals(PullsOutput.Settle(3), step.outputs.first(), "unmatched $end")
            assertEquals(1, step.outputs.count { it is PullsOutput.Settle }, "unmatched $end")
        }
    }

    @Test
    fun theRetryFiringJoinsARunningJobOfItsKey() {
        // F3: the retry is an owed request, so it never starts a second job of the key.
        val job = PullJob(q, g, token = 3, snapshot = true)
        val s = StorePulls(mark = PullMark(q, g, 1), failed = PullFailure(q, 2), job = job, retry = PullRetry(q, 1, true))
        val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.RetryFired(w, q), view())
        assertTrue(step.outputs.isEmpty())
        assertEquals(job.copy(rewake = true), step.state.watched.job)
        assertEquals(PullRetry(q, 1, false), step.state.watched.retry)
    }

    @Test
    fun anInstallKeepsTheMarkAndTheJobAndDropsTheLoadsFailureAndRetry() {
        val s = StorePulls(mark = PullMark(q, g, 5), debt = PullDebt(q, 6), failed = PullFailure(q, 4), job = PullJob(q, g, 3, true), retry = PullRetry(q, 1, false))
        val step = OwedPulls.reduce(stateOf(w, s), PullsEvent.Install(q + 1), view(loaded = q + 1))
        assertEquals(StorePulls(mark = s.mark, job = s.job), step.state.watched)
        assertEquals(q + 1, OwedPulls.owed(step.state.watched, w, view(loaded = q + 1)))
        val cleared = OwedPulls.reduce(stateOf(w, s, counter = 40), PullsEvent.Clear, view(loaded = null))
        assertEquals(OwedPullsState(counter = 40), cleared.state, "a clear resets every field but the counter")
    }

    @Test
    fun anOlderIssuedApplyKeepsTheNewerMark() {
        val s = StorePulls(mark = PullMark(q, g, 9), failed = PullFailure(q, 7))
        val older = OwedPulls.reduce(stateOf(w, s), PullsEvent.Applied(w, ticket(6)), view())
        assertEquals(s, older.state.watched, "an older apply moves nothing and clears nothing it predates")
        val newer = OwedPulls.reduce(stateOf(w, s), PullsEvent.Applied(w, ticket(10)), view())
        assertEquals(StorePulls(mark = PullMark(q, g, 10)), newer.state.watched)
        val left = OwedPulls.reduce(stateOf(w, s), PullsEvent.Applied(w, ticket(10, generation = g - 1)), view())
        assertEquals(s, left.state.watched, "a left generation's apply is stale")
    }

    // ------------------------------------------------------------------ every event over every state class

    private fun stateClasses(store: OwnedStoreId): List<StorePulls> {
        val gen = g.takeIf { store == w }
        val jobs = listOf(null, PullJob(q, gen, 3, true), PullJob(q - 1, gen, 3, true))
        return buildList {
            for (mark in listOf(null, PullMark(q, gen, 5), PullMark(q - 1, gen, 5))) for (failed in listOf(null, PullFailure(q, 4))) for (job in jobs) {
                add(StorePulls(mark = mark, failed = failed, job = job))
                if (store == w) add(StorePulls(mark = mark, debt = PullDebt(q, 6), failed = failed, job = job, retry = PullRetry(q, 1, false)))
            }
        }
    }

    private fun events(store: OwnedStoreId): List<PullsEvent> = listOf(
        PullsEvent.Install(q + 1), PullsEvent.Clear,
        PullsEvent.Applied(store, ticket(8)), PullsEvent.Applied(store, ticket(2)), PullsEvent.Applied(store, ticket(8, seq = q - 1)),
        PullsEvent.Refused(store, q, g), PullsEvent.Refused(store, q, g - 1),
        PullsEvent.Failed(store, ticket(8), TraktTokenUnavailableCause.Transient.takeIf { store == w }),
        PullsEvent.RetryFired(store, q), PullsEvent.RequestOwed(store),
        PullsEvent.RequestCaller(store, q, true, false), PullsEvent.RequestCaller(store, q, true, true),
    ) + PullEnd.entries.map { PullsEvent.JobEnded(store, 3, q, g.takeIf { store == w }, it) }

    private fun watchedOnly(e: PullsEvent) = e is PullsEvent.Refused || e is PullsEvent.RetryFired || e is PullsEvent.RequestCaller

    @Test
    fun everyEventOverEveryStateClassPhaseAndStoreKeepsTheTablesRules() {
        var rows = 0
        for (store in OwnedStoreId.entries) for (s in stateClasses(store)) for (open in listOf(true, false)) for (runner in listOf(true, false)) for (e in events(store)) {
            val start = stateOf(store, s)
            val v = view(open = open, runner = runner)
            rows++
            if (store == p && watchedOnly(e)) {
                assertFailsWith<IllegalStateException>("strict: $e for progress") { OwedPulls.reduce(start, e, v) }
                val lax = OwedPulls.reduce(start, e, v.copy(strict = false))
                assertEquals(start, lax.state, "non-strict: $e for progress changes nothing")
                continue
            }
            val step = OwedPulls.reduce(start, e, v)
            val after = step.state.progress
            if (after.debt != null || after.retry != null || after.mark?.generation != null || after.job?.generation != null) {
                fail("progress carries a watched-only part after $e: $after")
            }
            if ((!open || !runner) && (e is PullsEvent.RequestOwed || e is PullsEvent.RequestCaller || e is PullsEvent.RetryFired)) {
                assertTrue(step.outputs.none { it is PullsOutput.Launch || it is PullsOutput.Join }, "no launch or join outside Open or with no runner: $e")
                if (e !is PullsEvent.RetryFired) assertEquals(start, step.state, "a refused request changes nothing: $e open=$open runner=$runner")
            }
            val settles = step.outputs.filterIsInstance<PullsOutput.Settle>()
            assertEquals(if (e is PullsEvent.JobEnded) listOf(PullsOutput.Settle(3)) else emptyList(), settles, "only an end settles, its own token: $e")
            for (launch in step.outputs.filterIsInstance<PullsOutput.Launch>()) {
                assertEquals(launch.token, step.state[store].job?.token, "a launch is the slot's job: $e")
                assertTrue(launch.token > start.counter, "a launch draws a fresh token: $e")
            }
        }
        assertTrue(rows > 1_000, "rows $rows")
    }
}
