package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ListedRow
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spec 2.10, "A profile replaced while it is loaded": None / Replaced / SlotGone over every list shape. */
class ListChangeDecisionTest {

    private val acct = AccountKey.Account("a")
    private val slots = listOf(1, 2, 3)
    private val loadedSlot = 2
    private val incarnations: List<Incarnation> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest)
    private val rowIncs: List<Incarnation?> = incarnations + listOf(null)

    private fun loads(): List<LoadState> = buildList {
        add(LoadState.Unloaded(3))
        add(LoadState.Held(acct, loadedSlot, 3))
        for (inc in incarnations) add(LoadState.Loaded(ProfileRef(acct, loadedSlot, inc), 3))
    }

    /** Every list over slots 1..3: each slot absent or present with each incarnation or blank, in both orders. */
    private fun lists(): List<List<ListedRow>> {
        val perSlot: List<List<ListedRow?>> = slots.map { s -> listOf<ListedRow?>(null) + rowIncs.map { ListedRow(s, it) } }
        val out = mutableListOf<List<ListedRow>>()
        for (r1 in perSlot[0]) for (r2 in perSlot[1]) for (r3 in perSlot[2]) {
            val asc = listOfNotNull(r1, r2, r3)
            out += asc
            out += asc.reversed()
        }
        return out
    }

    private fun oracle(load: LoadState, list: List<ListedRow>): ListChange {
        if (load !is LoadState.Loaded) return ListChange.None
        val listed = list.filter { it.slot == load.ref.slot }
        return when {
            listed.isEmpty() -> ListChange.SlotGone
            listed.first().incarnation != load.ref.incarnation -> ListChange.Replaced
            else -> ListChange.None
        }
    }

    @Test
    fun matchesTheSpecForEveryLoadAndList() {
        var n = 0
        for (load in loads()) for (list in lists()) {
            assertEquals(oracle(load, list), ListChangeDecision.decide(load, list), "load=$load list=$list")
            n++
        }
        assertEquals(5 * 5 * 5 * 5 * 2, n)
    }

    @Test
    fun anythingButLoadedIsNeverChanged() {
        for (load in loads()) {
            if (load is LoadState.Loaded) continue
            for (list in lists()) assertEquals(ListChange.None, ListChangeDecision.decide(load, list))
        }
    }

    @Test
    fun theLoadedProfileIsKeptOnlyWhenItsSlotStillCarriesItsIncarnation() {
        for (load in loads().filterIsInstance<LoadState.Loaded>()) for (list in lists()) {
            val verdict = ListChangeDecision.decide(load, list)
            val row = list.firstOrNull { it.slot == load.ref.slot }
            when (verdict) {
                ListChange.None -> assertEquals(load.ref.incarnation, row?.incarnation, "load=$load list=$list").also { assertTrue(row != null) }
                ListChange.SlotGone -> assertEquals(null, row)
                ListChange.Replaced -> assertTrue(row != null && row.incarnation != load.ref.incarnation)
            }
        }
    }

    @Test
    fun aBlankIncarnationReplacesALoadedProfile() {
        val load = LoadState.Loaded(ProfileRef(acct, loadedSlot, Incarnation.Server("a")), 3)
        assertEquals(ListChange.Replaced, ListChangeDecision.decide(load, listOf(ListedRow(loadedSlot, null))))
    }
}
