package com.nuvio.app.features.watchstate.rules

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 2.6, "Pulls" step 3: ordered Drop(StaleLoad), Drop(SourceChanged), Apply over every input combination. */
class PullApplyDecisionTest {

    private val admissions: List<AdmissionVerdict> = buildList {
        add(AdmissionVerdict.Admit)
        AdmissionReason.entries.forEach { add(AdmissionVerdict.Defer(it)); add(AdmissionVerdict.Refuse(it)) }
    }
    private val ticketLabels: List<String?> = listOf(null, "x")
    private val nowLabels: List<String?> = listOf(null, "x", "y")
    private val ticketCursor = 10L

    private data class Case(val ticket: PullTicketFacts, val view: PullApplyView)

    private fun oracle(c: Case): PullApplyOutcome = when {
        c.view.admission != AdmissionVerdict.Admit -> PullApplyOutcome.Drop(PullDropReason.StaleLoad)
        c.view.sourceGeneration != c.ticket.sourceGeneration || c.view.providerLabel != c.ticket.providerLabel ->
            PullApplyOutcome.Drop(PullDropReason.SourceChanged)
        else -> PullApplyOutcome.Apply(advanceCursor = c.view.storedCursor == c.ticket.cursor)
    }

    private fun forEachCase(block: (Case) -> Unit): Int {
        var n = 0
        for (admission in admissions) for (gen in listOf(4L, 5L)) for (tl in ticketLabels) for (nl in nowLabels)
            for (cursor in listOf(ticketCursor - 1, ticketCursor, ticketCursor + 1)) {
                val ticket = PullTicketFacts(seq = 3, sourceGeneration = 4, cursor = ticketCursor, providerLabel = tl)
                block(Case(ticket, PullApplyView(admission, gen, nl, cursor)))
                n++
            }
        return n
    }

    @Test
    fun matchesTheSpecForEveryCombination() {
        val n = forEachCase { c -> assertEquals(oracle(c), PullApplyDecision.decide(c.ticket, c.view), "case $c") }
        assertEquals(admissions.size * 2 * 2 * 3 * 3, n)
    }

    @Test
    fun applyOnlyWhenAdmittedAndTheSourceIsUnchanged() {
        forEachCase { c ->
            if (PullApplyDecision.decide(c.ticket, c.view) is PullApplyOutcome.Apply) {
                assertEquals(AdmissionVerdict.Admit, c.view.admission)
                assertEquals(c.ticket.sourceGeneration, c.view.sourceGeneration)
                assertEquals(c.ticket.providerLabel, c.view.providerLabel)
            }
        }
    }

    @Test
    fun theCursorAdvancesOnlyWhenTheStoredCursorStillEqualsTheTickets() {
        var advanced = 0
        var held = 0
        forEachCase { c ->
            val out = PullApplyDecision.decide(c.ticket, c.view)
            if (out is PullApplyOutcome.Apply) {
                assertEquals(c.view.storedCursor == c.ticket.cursor, out.advanceCursor, "case $c")
                if (out.advanceCursor) advanced++ else held++
            }
        }
        assertTrue(advanced > 0 && held > 0)
    }

    @Test
    fun aStaleLoadWinsOverASourceChange() {
        forEachCase { c ->
            if (c.view.admission != AdmissionVerdict.Admit) {
                assertEquals(PullApplyOutcome.Drop(PullDropReason.StaleLoad), PullApplyDecision.decide(c.ticket, c.view))
            }
        }
    }
}
