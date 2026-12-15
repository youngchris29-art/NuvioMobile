package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ListedRow
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Spec 2.4: rows A1-A7 as an oracle over every combination of the inputs, plus the derived invariants. */
class OwnerAdmissionTest {

    private val acctA = AccountKey.Account("a")
    private val acctB = AccountKey.Account("b")
    private val slot = 2
    private val loadSeq = 7L
    private val incarnations: List<Incarnation> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest)
    private val rowIncarnations: List<Incarnation?> = incarnations + listOf(null)

    private enum class LoadKind { Unloaded, Held, Loaded }

    private data class Case(
        val binding: Binding,
        val deferrable: Boolean,
        val load: LoadState,
        val scope: IdentityScope,
        val row: ListedRow?,
    )

    /** The independent oracle: rows A1-A7, ordered, first match wins. */
    private fun oracle(c: Case): AdmissionOutcome {
        fun dr(reason: AdmissionReason, change: AdmissionChange = AdmissionChange.None): AdmissionOutcome =
            AdmissionOutcome(
                if (c.deferrable) AdmissionVerdict.Defer(reason) else AdmissionVerdict.Refuse(reason),
                change,
            )
        val load = c.load
        val row = c.row
        return when {
            // A1
            load is LoadState.Unloaded || load is LoadState.Held -> dr(AdmissionReason.NotLoaded)
            load !is LoadState.Loaded -> fail("unreachable")
            // A2
            c.scope != IdentityScope(load.ref.account, load.ref.slot) -> dr(AdmissionReason.NotLoaded, AdmissionChange.RequestReload)
            // A3
            row == null || row.slot != load.ref.slot -> dr(AdmissionReason.NoActiveProfile)
            // A4
            row.incarnation != load.ref.incarnation -> dr(AdmissionReason.ProfileReplaced, AdmissionChange.MarkReplaced)
            // A5
            c.binding is Binding.Profile && c.binding.ref != load.ref -> dr(AdmissionReason.OtherProfile)
            // A6
            c.binding is Binding.Load && c.binding.seq != load.seq ->
                AdmissionOutcome(AdmissionVerdict.Refuse(AdmissionReason.StaleLoad), AdmissionChange.None)
            // A7
            else -> AdmissionOutcome(AdmissionVerdict.Admit, AdmissionChange.None)
        }
    }

    private fun forEachCase(block: (Case) -> Unit): Int {
        var count = 0
        for (loadedInc in incarnations) {
            val loadedRef = ProfileRef(acctA, slot, loadedInc)
            val otherRef = ProfileRef(acctB, slot, loadedInc)
            val bindings = listOf(
                Binding.Profile(loadedRef),
                Binding.Profile(otherRef),
                Binding.Load(loadSeq),
                Binding.Load(loadSeq + 1),
            )
            val loads = listOf(
                LoadState.Unloaded(loadSeq),
                LoadState.Held(acctA, slot, loadSeq),
                LoadState.Loaded(loadedRef, loadSeq),
            )
            val scopes = listOf(IdentityScope(acctA, slot), IdentityScope(acctA, slot + 1), IdentityScope(acctB, slot))
            val rows: List<ListedRow?> = buildList {
                add(null)
                rowIncarnations.forEach { add(ListedRow(slot + 1, it)) }
                rowIncarnations.forEach { add(ListedRow(slot, it)) }
            }
            for (binding in bindings) for (deferrable in listOf(true, false)) for (load in loads)
                for (scope in scopes) for (row in rows) {
                    block(Case(binding, deferrable, load, scope, row))
                    count++
                }
        }
        return count
    }

    private fun decide(c: Case): AdmissionOutcome =
        OwnerAdmission.decide(c.binding, c.deferrable, c.load, AdmissionView(c.scope, c.row))

    @Test
    fun matchesTheSpecTableForEveryCombination() {
        val count = forEachCase { c -> assertEquals(oracle(c), decide(c), "case $c") }
        // 3 incarnations x 4 bindings x 2 x 3 loads x 3 scopes x 9 rows
        assertEquals(3 * 4 * 2 * 3 * 3 * 9, count)
    }

    @Test
    fun admitImpliesTheBindingNamesTheCurrentLoadedProfile() {
        forEachCase { c ->
            val out = decide(c)
            if (out.verdict != AdmissionVerdict.Admit) return@forEachCase
            val load = c.load as? LoadState.Loaded ?: fail("Admit without a Loaded load: $c")
            when (val b = c.binding) {
                is Binding.Profile -> assertEquals(load.ref, b.ref, "case $c")
                is Binding.Load -> assertEquals(load.seq, b.seq, "case $c")
            }
            assertEquals(IdentityScope(load.ref.account, load.ref.slot), c.scope, "case $c")
            val row = c.row ?: fail("Admit without an active row: $c")
            assertEquals(load.ref.slot, row.slot, "case $c")
            assertEquals(load.ref.incarnation, row.incarnation, "case $c")
            assertEquals(AdmissionChange.None, out.change)
        }
    }

    @Test
    fun markReplacedOnlyWhenALoadedRefsIncarnationDiffersFromTheActiveRows() {
        var seen = 0
        forEachCase { c ->
            val out = decide(c)
            if (out.change != AdmissionChange.MarkReplaced) return@forEachCase
            seen++
            val load = c.load as? LoadState.Loaded ?: fail("MarkReplaced without a Loaded load: $c")
            val row = c.row ?: fail("MarkReplaced without an active row: $c")
            assertEquals(load.ref.slot, row.slot, "case $c")
            assertTrue(row.incarnation != load.ref.incarnation, "case $c")
            assertEquals(AdmissionReason.ProfileReplaced, (out.verdict as? AdmissionVerdict.Defer)?.reason ?: (out.verdict as AdmissionVerdict.Refuse).reason)
        }
        assertTrue(seen > 0)
    }

    @Test
    fun aBlankRowIncarnationAlwaysReplacesALoadedProfile() {
        val ref = ProfileRef(acctA, slot, Incarnation.Server("a"))
        val out = OwnerAdmission.decide(
            Binding.Profile(ref), true, LoadState.Loaded(ref, loadSeq),
            AdmissionView(IdentityScope(acctA, slot), ListedRow(slot, null)),
        )
        assertEquals(AdmissionOutcome(AdmissionVerdict.Defer(AdmissionReason.ProfileReplaced), AdmissionChange.MarkReplaced), out)
    }

    @Test
    fun staleLoadIsNeverDeferred() {
        var seen = 0
        forEachCase { c ->
            val verdict = decide(c).verdict
            val reason = when (verdict) {
                is AdmissionVerdict.Defer -> verdict.reason
                is AdmissionVerdict.Refuse -> verdict.reason
                AdmissionVerdict.Admit -> return@forEachCase
            }
            if (reason == AdmissionReason.StaleLoad) {
                seen++
                assertTrue(verdict is AdmissionVerdict.Refuse, "case $c")
            }
        }
        assertTrue(seen > 0)
    }

    @Test
    fun nonDeferrableNeverDefersAndDeferrableRefusesOnlyStaleLoad() {
        forEachCase { c ->
            val verdict = decide(c).verdict
            if (!c.deferrable) assertTrue(verdict !is AdmissionVerdict.Defer, "case $c")
            if (c.deferrable && verdict is AdmissionVerdict.Refuse) assertEquals(AdmissionReason.StaleLoad, verdict.reason, "case $c")
        }
    }
}
