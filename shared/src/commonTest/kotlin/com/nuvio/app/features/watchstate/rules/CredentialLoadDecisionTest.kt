package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.simkl.SimklDropReason
import com.nuvio.app.features.simkl.SimklFlowInput
import com.nuvio.app.features.simkl.SimklPublication
import com.nuvio.app.features.simkl.simklPublication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 2.6.2 (O1a code round 5): the tracker credential load rule, exhaustive, plus its agreement with Simkl's publication rows 1 and 2. */
class CredentialLoadDecisionTest {
    private val a = AccountKey.Account("a")
    private val b = AccountKey.Account("b")
    private val accounts = listOf(a, b)
    private val slots = listOf(1, 2)
    private val contexts: List<CredentialContextInput> = listOf(
        CredentialContextInput.None,
        CredentialContextInput.Stale,
        CredentialContextInput.Current(a, 1),
        CredentialContextInput.Current(a, 2),
        CredentialContextInput.Current(b, 1),
    )

    /**
     * An independent expectation, written as a table of (condition, answer) lines read top to bottom
     * (first match wins), not as a copy of the production `when`.
     */
    private fun expected(
        asked: Int,
        active: Int,
        account: AccountKey,
        phase: CredentialPhase,
        context: CredentialContextInput,
        loaded: Boolean,
    ): CredentialLoad {
        val rows: List<Pair<Boolean, CredentialLoad>> = listOf(
            (context == CredentialContextInput.Stale) to CredentialLoad.Refuse(CredentialRefusal.StaleContext),
            (context is CredentialContextInput.Current && context.account != account) to CredentialLoad.Refuse(CredentialRefusal.OtherAccount),
            (context is CredentialContextInput.Current && context.slot != asked) to CredentialLoad.Refuse(CredentialRefusal.OtherProfile),
            (context is CredentialContextInput.Current) to CredentialLoad.Load,
            (phase == CredentialPhase.Closed) to CredentialLoad.Refuse(CredentialRefusal.Closed),
            (phase == CredentialPhase.Applying) to CredentialLoad.Refuse(CredentialRefusal.Applying),
            (phase == CredentialPhase.Recovery) to CredentialLoad.Refuse(CredentialRefusal.Recovery),
            (asked != active) to CredentialLoad.Refuse(CredentialRefusal.OtherProfile),
            loaded to CredentialLoad.Keep,
            true to CredentialLoad.Load,
        )
        return rows.first { it.first }.second
    }

    @Test
    fun exhaustiveAgainstTheTable() {
        var cases = 0
        for (asked in slots) for (active in slots) for (account in accounts)
            for (phase in CredentialPhase.entries) for (context in contexts) for (loaded in listOf(true, false)) {
                val got = CredentialLoadDecision.decide(asked, active, account, phase, context, loaded)
                assertEquals(
                    expected(asked, active, account, phase, context, loaded), got,
                    "asked=$asked active=$active account=$account phase=$phase context=$context loaded=$loaded",
                )
                cases++
            }
        assertEquals(2 * 2 * 2 * 4 * 5 * 2, cases)
    }

    @Test
    fun fanOutStepInClosedWithItsOwnContextLoads() {
        assertEquals(
            CredentialLoad.Load,
            CredentialLoadDecision.decide(1, 2, a, CredentialPhase.Closed, CredentialContextInput.Current(a, 1), loaded = false),
        )
    }

    @Test
    fun callerWithoutAContextInClosedIsRefused() {
        for (asked in slots) for (active in slots) for (loaded in listOf(true, false)) {
            assertEquals(
                CredentialLoad.Refuse(CredentialRefusal.Closed),
                CredentialLoadDecision.decide(asked, active, a, CredentialPhase.Closed, CredentialContextInput.None, loaded),
            )
        }
    }

    @Test
    fun staleContextIsRefusedInEveryPhase() {
        for (phase in CredentialPhase.entries) {
            assertEquals(
                CredentialLoad.Refuse(CredentialRefusal.StaleContext),
                CredentialLoadDecision.decide(1, 1, a, phase, CredentialContextInput.Stale, loaded = false),
            )
        }
    }

    @Test
    fun oldAccountContextWithTheSameSlotIsRefusedWhileTheNewAccountApplies() {
        assertEquals(
            CredentialLoad.Refuse(CredentialRefusal.OtherAccount),
            CredentialLoadDecision.decide(1, 1, b, CredentialPhase.Applying, CredentialContextInput.Current(a, 1), loaded = false),
        )
    }

    /**
     * Mapping to `simklPublication` (rows 1 and 2, with a flow that never reaches rows 3 and 4):
     *  - Simkl gateSlot null (a window or recovery hold, the gate is not live)  <=>  no context, a non-Open phase (Closed here);
     *  - Simkl gateSlot = s (live view slot s)  <=>  no context, phase Open, active = s, nothing loaded.
     * Both must admit or refuse together, and agree on OtherProfile.
     */
    @Test
    fun agreesWithSimklPublicationRowsOneAndTwo() {
        for (asked in slots) for (live in listOf<Int?>(null, 1, 2)) {
            val simkl = simklPublication(effectProfile = asked, gateSlot = live, flow = SimklFlowInput.NoFlow)
            val ours = if (live == null) {
                CredentialLoadDecision.decide(asked, active = asked, account = a, phase = CredentialPhase.Closed, context = CredentialContextInput.None, loaded = false)
            } else {
                CredentialLoadDecision.decide(asked, active = live, account = a, phase = CredentialPhase.Open, context = CredentialContextInput.None, loaded = false)
            }
            val label = "asked=$asked live=$live"
            assertEquals(simkl is SimklPublication.Apply, ours == CredentialLoad.Load, label)
            val simklOther = simkl == SimklPublication.Drop(SimklDropReason.OtherProfile)
            assertEquals(simklOther, ours == CredentialLoad.Refuse(CredentialRefusal.OtherProfile), label)
            val simklClosed = simkl == SimklPublication.Drop(SimklDropReason.Closed)
            assertEquals(simklClosed, ours == CredentialLoad.Refuse(CredentialRefusal.Closed), label)
            assertTrue(simkl is SimklPublication.Apply || simkl is SimklPublication.Drop)
        }
    }
}
