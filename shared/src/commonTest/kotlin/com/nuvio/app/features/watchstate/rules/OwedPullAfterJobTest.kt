package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityPhase
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * O1b spec rev 4, D4 "When an owed-pull job ends" (round 3 #2; B-T5, pure half): every outcome,
 * debt and phase; the named table (success, obsolete, failed, each with and without uncovered debt,
 * phase Open or not); repeated failures schedule nothing; the older-pull race schedules one more pull.
 */
class OwedPullAfterJobTest {

    private val epoch = IdentityEpoch(4)
    private val phases: List<IdentityPhase> = listOf(
        IdentityPhase.Open,
        IdentityPhase.Draining(epoch),
        IdentityPhase.Closed(epoch),
        IdentityPhase.Applying(epoch),
        IdentityPhase.Recovery(epoch),
    )
    private val outcomes: List<OwedPullJobOutcome> = listOf(
        OwedPullJobOutcome.Succeeded,
        OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad),
        OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged),
        OwedPullJobOutcome.Failed,
    )
    private val ticket = PullTicketStamp(seq = 3, issuedAt = 5, generation = 0)
    private val loadSeqs: List<Long?> = listOf(null, 3L, 4L)
    private val lastPulled = listOf(-1L, 3L, 4L)
    private val observerDebts: List<ObserverDebt?> = buildList {
        add(null)
        for (s in listOf(2L, 3L, 4L)) for (at in listOf(4L, 5L, 6L)) add(ObserverDebt(s, at))
    }

    /** D4 as written, independent of the production expression. */
    private fun oracle(o: OwedPullJobOutcome, debt: OwedPullDebt, phase: IdentityPhase): OwedPullAfterJobAction {
        val notFailed = o is OwedPullJobOutcome.Succeeded || o is OwedPullJobOutcome.Obsolete
        if (!notFailed || debt.loadSeq == null) return OwedPullAfterJobAction.None
        val od = debt.observerDebt
        val uncoveredObserver = od != null && od.seq == debt.loadSeq && od.at > ticket.issuedAt
        val newerGap = debt.loadSeq > ticket.seq && debt.lastPulledSeq != debt.loadSeq
        return when {
            !uncoveredObserver && !newerGap -> OwedPullAfterJobAction.None
            phase == IdentityPhase.Open -> OwedPullAfterJobAction.IssueNow
            else -> OwedPullAfterJobAction.IssueAtNextOpen
        }
    }

    private fun forEachCase(block: (OwedPullJobOutcome, OwedPullDebt, IdentityPhase) -> Unit): Int {
        var n = 0
        for (o in outcomes) for (ls in loadSeqs) for (lp in lastPulled) for (od in observerDebts) for (p in phases) {
            block(o, OwedPullDebt(ls, lp, od), p)
            n++
        }
        return n
    }

    @Test
    fun everyCombinationDecidesAsTheTable() {
        val n = forEachCase { o, d, p ->
            assertEquals(oracle(o, d, p), OwedPullAfterJob.decide(o, ticket, d, p), "[O1b D4] decide($o, $d, $p)")
        }
        assertEquals(4 * 3 * 3 * 10 * 5, n)
    }

    @Test
    fun aFailedJobNeverSchedulesAtJobEnd() {
        forEachCase { o, d, p ->
            if (o == OwedPullJobOutcome.Failed) {
                assertEquals(OwedPullAfterJobAction.None, OwedPullAfterJob.decide(o, ticket, d, p), "[O1b round 3 #2] $d $p")
            }
        }
    }

    @Test
    fun aFreshTicketIsIssuedNowOnlyWhenThePhaseIsOpen() {
        forEachCase { o, d, p ->
            if (OwedPullAfterJob.decide(o, ticket, d, p) == OwedPullAfterJobAction.IssueNow) {
                assertEquals(IdentityPhase.Open, p)
            }
        }
    }

    // ---------------------------------------------------------------- named table (B-T5)

    private val uncovered = OwedPullDebt(loadSeq = 3, lastPulledSeq = 3, observerDebt = ObserverDebt(3, at = 6))
    private val coveredOld = OwedPullDebt(loadSeq = 3, lastPulledSeq = 3, observerDebt = ObserverDebt(3, at = 4))
    private val none = OwedPullDebt(loadSeq = 3, lastPulledSeq = 3, observerDebt = null)
    private val newerGap = OwedPullDebt(loadSeq = 4, lastPulledSeq = 3, observerDebt = null)
    private val newerPulled = OwedPullDebt(loadSeq = 4, lastPulledSeq = 4, observerDebt = null)

    @Test
    fun theNamedTable() {
        val closed = IdentityPhase.Closed(epoch)
        data class Row(val o: OwedPullJobOutcome, val d: OwedPullDebt, val p: IdentityPhase, val want: OwedPullAfterJobAction)
        val stale = OwedPullJobOutcome.Obsolete(PullDropReason.StaleLoad)
        val source = OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged)
        val rows = buildList {
            for (o in listOf(OwedPullJobOutcome.Succeeded, stale, source)) {
                add(Row(o, uncovered, IdentityPhase.Open, OwedPullAfterJobAction.IssueNow))
                add(Row(o, uncovered, closed, OwedPullAfterJobAction.IssueAtNextOpen))
                add(Row(o, newerGap, IdentityPhase.Open, OwedPullAfterJobAction.IssueNow))
                add(Row(o, newerGap, closed, OwedPullAfterJobAction.IssueAtNextOpen))
                add(Row(o, none, IdentityPhase.Open, OwedPullAfterJobAction.None))
                add(Row(o, none, closed, OwedPullAfterJobAction.None))
                add(Row(o, coveredOld, IdentityPhase.Open, OwedPullAfterJobAction.None))
                add(Row(o, newerPulled, IdentityPhase.Open, OwedPullAfterJobAction.None))
            }
            for (d in listOf(uncovered, newerGap, none, coveredOld)) for (p in listOf(IdentityPhase.Open, closed)) {
                add(Row(OwedPullJobOutcome.Failed, d, p, OwedPullAfterJobAction.None))
            }
        }
        for (r in rows) assertEquals(r.want, OwedPullAfterJob.decide(r.o, ticket, r.d, r.p), "[O1b D4] $r")
    }

    @Test
    fun repeatedFailuresNeverLoop() {
        var counter = 10L
        var scheduled = 0
        repeat(100) {
            val t = PullTicketStamp(seq = 3, issuedAt = ++counter, generation = 0)
            val debt = OwedPullDebt(loadSeq = 3, lastPulledSeq = 2, observerDebt = ObserverDebt(3, at = ++counter))
            if (OwedPullAfterJob.decide(OwedPullJobOutcome.Failed, t, debt, IdentityPhase.Open) != OwedPullAfterJobAction.None) scheduled++
        }
        assertEquals(0, scheduled, "[O1b round 3 #2] a failed job schedules nothing at job end")
    }

    @Test
    fun anOlderPullEndingAfterARefusalSchedulesExactlyOneMorePull() {
        var counter = 0L
        // The return to Open: the driver issues ticket A for seq 3; the phase then refuses an emission.
        val a = PullTicketStamp(3, ++counter, 0)
        var od = ObserverDebt.decide(
            ObserverDebtEvent.Emission(3, PullApplyOutcome.Apply(true), phaseRefused = true, counter = ++counter), null,
        )
        // A applies and ends: the refusal came after it, so the debt stands and one fresh ticket is issued.
        od = ObserverDebt.decide(ObserverDebtEvent.PullApplied(a), od)
        assertEquals(
            OwedPullAfterJobAction.IssueNow,
            OwedPullAfterJob.decide(OwedPullJobOutcome.Succeeded, a, OwedPullDebt(3, 3, od), IdentityPhase.Open),
        )
        // The fresh ticket B covers it; B's end schedules nothing more.
        val b = PullTicketStamp(3, ++counter, 0)
        od = ObserverDebt.decide(ObserverDebtEvent.PullApplied(b), od)
        assertEquals(null, od)
        assertEquals(
            OwedPullAfterJobAction.None,
            OwedPullAfterJob.decide(OwedPullJobOutcome.Succeeded, b, OwedPullDebt(3, 3, od), IdentityPhase.Open),
        )
    }

    @Test
    fun notLoadedSchedulesNothingTheInstallRunsTheDriver() {
        for (o in outcomes) for (p in phases) {
            val d = OwedPullDebt(loadSeq = null, lastPulledSeq = -1, observerDebt = ObserverDebt(3, 9))
            assertEquals(OwedPullAfterJobAction.None, OwedPullAfterJob.decide(o, ticket, d, p), "[O1b D4] $o $p")
        }
    }
}
