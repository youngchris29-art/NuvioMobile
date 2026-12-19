package com.nuvio.app.features.watchstate.rules

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * O1b spec rev 4, D4 "Observer debt" (B-T5, pure half): every event against every debt, plus the
 * named cases (refusal before, during and after the install, and before, during and after the covering pull).
 */
class ObserverDebtTest {

    private val applies: List<PullApplyOutcome> = listOf(
        PullApplyOutcome.Apply(advanceCursor = true),
        PullApplyOutcome.Apply(advanceCursor = false),
        PullApplyOutcome.Drop(PullDropReason.StaleLoad),
        PullApplyOutcome.Drop(PullDropReason.SourceChanged),
    )
    private val seqs = listOf(2L, 3L, 4L)
    private val counters = listOf(4L, 5L, 6L)

    private val debts: List<ObserverDebt?> = buildList {
        add(null)
        for (s in seqs) for (a in counters) add(ObserverDebt(s, a))
    }

    private val events: List<ObserverDebtEvent> = buildList {
        for (s in seqs) for (apply in applies) for (refused in listOf(false, true)) for (c in counters) {
            add(ObserverDebtEvent.Emission(s, apply, refused, c))
        }
        for (s in seqs) for (at in counters) add(ObserverDebtEvent.PullApplied(PullTicketStamp(s, at, 0)))
        for (s in seqs) add(ObserverDebtEvent.Installed(s))
    }

    /** The table as D4 writes it, independent of the production expression. */
    private fun oracle(event: ObserverDebtEvent, debt: ObserverDebt?): ObserverDebt? = when (event) {
        is ObserverDebtEvent.Emission -> when {
            event.apply is PullApplyOutcome.Drop -> debt
            !event.phaseRefused -> debt
            else -> ObserverDebt(seq = event.seq, at = event.counter)
        }
        is ObserverDebtEvent.PullApplied -> when {
            debt == null -> null
            event.ticket.seq != debt.seq -> debt
            event.ticket.issuedAt <= debt.at -> debt
            else -> null
        }
        is ObserverDebtEvent.Installed -> if (debt != null && debt.seq != event.seq) null else debt
    }

    @Test
    fun everyEventAgainstEveryDebtDecidesAsTheTable() {
        var n = 0
        for (debt in debts) for (event in events) {
            assertEquals(oracle(event, debt), ObserverDebt.decide(event, debt), "[O1b D4] decide($event, $debt)")
            n++
        }
        assertEquals((1 + 9) * (3 * 4 * 2 * 3 + 9 + 3), n)
    }

    @Test
    fun aStaleOrSourceChangedEmissionLeavesNoDebtWhateverThePhase() {
        for (debt in debts) for (s in seqs) for (refused in listOf(false, true)) {
            for (reason in PullDropReason.entries) {
                val event = ObserverDebtEvent.Emission(s, PullApplyOutcome.Drop(reason), refused, counter = 9)
                assertEquals(debt, ObserverDebt.decide(event, debt), "[O1b D4] a $reason emission (phaseRefused=$refused) changes nothing")
            }
        }
    }

    @Test
    fun aPhaseRefusalOfACurrentEmissionSetsTheDebtAtTheCounter() {
        for (debt in debts) for (advance in listOf(true, false)) {
            val event = ObserverDebtEvent.Emission(3, PullApplyOutcome.Apply(advance), phaseRefused = true, counter = 7)
            assertEquals(ObserverDebt(3, 7), ObserverDebt.decide(event, debt), "[O1b D4] refusal over $debt")
        }
    }

    @Test
    fun anAppliedEmissionKeepsTheDebtItFound() {
        for (debt in debts) {
            val event = ObserverDebtEvent.Emission(3, PullApplyOutcome.Apply(true), phaseRefused = false, counter = 7)
            assertEquals(debt, ObserverDebt.decide(event, debt), "[O1b D4] an applied emission is not a pull")
        }
    }

    @Test
    fun onlyATicketOfTheSameSeqIssuedAfterTheRefusalClears() {
        val debt = ObserverDebt(3, 5)
        assertNull(ObserverDebt.decide(ObserverDebtEvent.PullApplied(PullTicketStamp(3, 6, 0)), debt))
        assertEquals(debt, ObserverDebt.decide(ObserverDebtEvent.PullApplied(PullTicketStamp(3, 5, 0)), debt), "[O1b D4] equal counter is not after")
        assertEquals(debt, ObserverDebt.decide(ObserverDebtEvent.PullApplied(PullTicketStamp(3, 4, 0)), debt), "[O1b D4] earlier ticket")
        assertEquals(debt, ObserverDebt.decide(ObserverDebtEvent.PullApplied(PullTicketStamp(4, 9, 0)), debt), "[O1b D4] other seq")
        assertEquals(debt, ObserverDebt.decide(ObserverDebtEvent.PullApplied(PullTicketStamp(2, 9, 0)), debt), "[O1b D4] other seq")
    }

    // ---------------------------------------------------------------- named cases (B-T5)

    private var counter = 0L
    private fun next() = ++counter
    private fun refusal(seq: Long) = ObserverDebtEvent.Emission(seq, PullApplyOutcome.Apply(true), phaseRefused = true, counter = next())
    private fun ticket(seq: Long) = PullTicketStamp(seq, next(), 0)

    @Test
    fun refusalBeforeTheInstallIsMootUnderTheNewSeq() {
        var debt = ObserverDebt.decide(refusal(1), null)
        assertEquals(1L, debt?.seq)
        debt = ObserverDebt.decide(ObserverDebtEvent.Installed(2), debt)
        assertNull(debt, "[O1b D4] the new seq owes its own pull")
    }

    @Test
    fun refusalDuringTheInstallIsDroppedAsStaleOrMadeMoot() {
        // The load is no longer Loaded(1) while the install applies: PullApplyDecision drops it first.
        val stale = ObserverDebtEvent.Emission(1, PullApplyOutcome.Drop(PullDropReason.StaleLoad), phaseRefused = true, counter = next())
        assertNull(ObserverDebt.decide(stale, null), "[O1b D4] stale wins over phase")
        // Still Loaded(1) but the phase is Applying: a debt for seq 1, moot once seq 2 installs.
        var debt = ObserverDebt.decide(refusal(1), null)
        debt = ObserverDebt.decide(ObserverDebtEvent.Installed(2), debt)
        assertNull(debt)
    }

    @Test
    fun refusalAfterTheInstallSurvivesItAndIsCoveredByALaterTicket() {
        var debt = ObserverDebt.decide(ObserverDebtEvent.Installed(2), null)
        debt = ObserverDebt.decide(refusal(2), debt)
        assertEquals(2L, debt?.seq)
        debt = ObserverDebt.decide(ObserverDebtEvent.Installed(2), debt)
        assertEquals(2L, debt?.seq, "[O1b D4] an install of the same seq keeps it")
        debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(ticket(2)), debt)
        assertNull(debt)
    }

    @Test
    fun refusalBeforeTheCoveringPullIsCleared() {
        var debt = ObserverDebt.decide(refusal(3), null)
        val t = ticket(3)
        debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(t), debt)
        assertNull(debt)
    }

    @Test
    fun refusalDuringThePullIsNotClearedByThatPull() {
        val t = ticket(3)
        var debt = ObserverDebt.decide(refusal(3), null)
        debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(t), debt)
        assertEquals(3L, debt?.seq, "[O1b D4] a ticket issued before the refusal does not cover it")
        debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(ticket(3)), debt)
        assertNull(debt, "[O1b D4] the fresh ticket covers it")
    }

    @Test
    fun refusalAfterThePullStaysUntilALaterTicket() {
        var debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(ticket(3)), null)
        assertNull(debt)
        debt = ObserverDebt.decide(refusal(3), debt)
        assertEquals(3L, debt?.seq)
        val fresh = ticket(3)
        debt = ObserverDebt.decide(ObserverDebtEvent.PullApplied(fresh), debt)
        assertNull(debt)
    }
}
