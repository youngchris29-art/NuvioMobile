package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Ownership spec 2.15 (Codex O1a round 3 #1): which calls may use, replace or not touch the Up Next
 * resolver's state. Every expectation below is written out by hand, not recomputed.
 */
class NextUpBindingRuleTest {
    private val account = AccountKey.Account("a")

    /** Slot 1, one incarnation. */
    private val a = ProfileRef(account, 1, Incarnation.Server("a"))

    /** Slot 1 again, a newer incarnation of it. */
    private val a2 = ProfileRef(account, 1, Incarnation.Server("a2"))

    /** Another slot. */
    private val b = ProfileRef(account, 2, Incarnation.Server("a"))

    private val stateA5 = NextUpBinding(a, 5)

    private class Row(
        val name: String,
        val call: NextUpBinding,
        val admission: NextUpAdmission,
        val bound: NextUpBinding?,
    )

    private val withState: List<Row> = listOf(
        Row("A3", NextUpBinding(a, 3), NextUpAdmission.Proceed, NextUpBinding(a, 5)),
        Row("A5", NextUpBinding(a, 5), NextUpAdmission.Proceed, NextUpBinding(a, 5)),
        Row("A7", NextUpBinding(a, 7), NextUpAdmission.Proceed, NextUpBinding(a, 7)),
        Row("A2-3", NextUpBinding(a2, 3), NextUpAdmission.Refuse, NextUpBinding(a, 5)),
        Row("A2-5", NextUpBinding(a2, 5), NextUpAdmission.Refuse, NextUpBinding(a, 5)),
        Row("A2-7", NextUpBinding(a2, 7), NextUpAdmission.Rebuild, NextUpBinding(a2, 7)),
        Row("B3", NextUpBinding(b, 3), NextUpAdmission.Refuse, NextUpBinding(a, 5)),
        Row("B7", NextUpBinding(b, 7), NextUpAdmission.Rebuild, NextUpBinding(b, 7)),
    )

    /** With no state every call rebuilds and is what gets bound. */
    private val withoutState: List<Row> = withState.map { Row(it.name, it.call, NextUpAdmission.Rebuild, it.call) }

    @Test
    fun admitAndBoundForEveryCallAgainstABoundState() {
        for (row in withState) {
            assertEquals(row.admission, NextUpBindingRule.admit(stateA5, row.call), "admit ${row.name}")
            assertEquals(row.bound, NextUpBindingRule.bound(stateA5, row.call), "bound ${row.name}")
        }
    }

    @Test
    fun admitAndBoundForEveryCallAgainstNoState() {
        for (row in withoutState) {
            assertEquals(NextUpAdmission.Rebuild, NextUpBindingRule.admit(null, row.call), "admit ${row.name}")
            assertEquals(row.call, NextUpBindingRule.bound(null, row.call), "bound ${row.name}")
        }
    }

    @Test
    fun onlyARebuildDoesNotSurvive() {
        assertEquals(true, NextUpBindingRule.survives(NextUpAdmission.Proceed))
        assertEquals(true, NextUpBindingRule.survives(NextUpAdmission.Refuse))
        assertEquals(false, NextUpBindingRule.survives(NextUpAdmission.Rebuild))
    }

    @Test
    fun anInFlightWriteBackSurvivesExactlyWhenTheInterveningCallIsNotARebuild() {
        // Started under (A,5): hand-written survive verdict per intervening call.
        val expectedUnderA5 = mapOf(
            "A3" to true,
            "A5" to true,
            "A7" to true,
            "A2-3" to true,
            "A2-5" to true,
            "A2-7" to false,
            "B3" to true,
            "B7" to false,
        )
        for (row in withState) {
            val admission = NextUpBindingRule.admit(stateA5, row.call)
            assertEquals(expectedUnderA5.getValue(row.name), NextUpBindingRule.survives(admission), "started under A5, intervening ${row.name}")
        }
        // Started with no state: any intervening call rebuilds.
        for (row in withoutState) {
            val admission = NextUpBindingRule.admit(null, row.call)
            assertEquals(false, NextUpBindingRule.survives(admission), "started under null, intervening ${row.name}")
        }
    }

    @Test
    fun withNoStateOnlyACallNewerThanTheFloorRebuilds() {
        for (floor in listOf(Long.MIN_VALUE, 4L, 5L)) {
            for (seq in listOf(3L, 4L, 5L, 6L)) {
                for ((refName, ref) in listOf("A" to a, "B" to b)) {
                    val call = NextUpBinding(ref, seq)
                    val label = "floor=$floor call=$refName$seq"
                    val rebuilds = seq > floor
                    assertEquals(
                        if (rebuilds) NextUpAdmission.Rebuild else NextUpAdmission.Refuse,
                        NextUpBindingRule.admit(null, call, floor),
                        "admit $label",
                    )
                    assertEquals(if (rebuilds) call else null, NextUpBindingRule.bound(null, call, floor), "bound $label")
                }
            }
        }
    }

    @Test
    fun aBoundStateIgnoresTheFloor() {
        for (row in withState) {
            assertEquals(
                NextUpBindingRule.admit(stateA5, row.call),
                NextUpBindingRule.admit(stateA5, row.call, 9L),
                "admit ${row.name}",
            )
            assertEquals(
                NextUpBindingRule.bound(stateA5, row.call),
                NextUpBindingRule.bound(stateA5, row.call, 9L),
                "bound ${row.name}",
            )
        }
    }
}
