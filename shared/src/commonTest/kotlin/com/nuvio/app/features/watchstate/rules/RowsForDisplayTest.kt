package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec 2.15: the rows a screen may show. Production also compares a non-null list account
 * (stricter than the spec, deliberate): the oracle keeps that row.
 */
class RowsForDisplayTest {

    private val acctA = AccountKey.Account("a")
    private val acctB = AccountKey.Account("b")
    private val guest = AccountKey.Guest("g")
    private val slot = 2

    private val viewRefs: List<ProfileRef?> = listOf(
        null,
        ProfileRef(acctA, slot, Incarnation.Server("a")),
        ProfileRef(guest, slot, Incarnation.Guest),
    )
    private val displayAccounts: List<AccountKey?> = listOf(null, acctA, acctB, guest)
    private val displayIncarnations: List<Incarnation?> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest, null)

    private fun displayedList(): List<DisplayedIdentity?> = buildList {
        add(null)
        for (s in listOf(slot, slot + 1)) for (inc in displayIncarnations) for (acct in displayAccounts) add(DisplayedIdentity(acct, s, inc))
    }

    private fun oracle(baseMode: Boolean, viewRef: ProfileRef?, displayed: DisplayedIdentity?): RowsVerdict = when {
        baseMode -> RowsVerdict.Show
        viewRef == null || displayed == null -> RowsVerdict.Empty
        displayed.slot != viewRef.slot -> RowsVerdict.Empty
        displayed.incarnation == null || displayed.incarnation != viewRef.incarnation -> RowsVerdict.Empty
        displayed.account != null && displayed.account != viewRef.account -> RowsVerdict.Empty
        else -> RowsVerdict.Show
    }

    private fun forEachCase(block: (Boolean, ProfileRef?, DisplayedIdentity?) -> Unit): Int {
        var n = 0
        for (base in listOf(true, false)) for (ref in viewRefs) for (d in displayedList()) {
            block(base, ref, d)
            n++
        }
        return n
    }

    @Test
    fun matchesTheSpecForEveryCombination() {
        val n = forEachCase { base, ref, d ->
            assertEquals(oracle(base, ref, d), RowsForDisplay.decide(base, ref, d), "base=$base ref=$ref displayed=$d")
        }
        assertEquals(2 * 3 * (1 + 2 * 4 * 4), n)
    }

    @Test
    fun baseModeAlwaysShows() {
        forEachCase { base, ref, d -> if (base) assertEquals(RowsVerdict.Show, RowsForDisplay.decide(base, ref, d)) }
    }

    @Test
    fun barrierModeShowsOnlyTheSameSlotAndIncarnation() {
        var shows = 0
        forEachCase { base, ref, d ->
            if (!base && RowsForDisplay.decide(base, ref, d) == RowsVerdict.Show) {
                shows++
                assertEquals(ref!!.slot, d!!.slot)
                assertEquals(ref.incarnation, d.incarnation)
                assertTrue(d.account == null || d.account == ref.account)
            }
        }
        assertTrue(shows > 0)
    }

    @Test
    fun aBlankDisplayedIncarnationNeverShowsInBarrierMode() {
        forEachCase { base, ref, d ->
            if (!base && d != null && d.incarnation == null) assertEquals(RowsVerdict.Empty, RowsForDisplay.decide(base, ref, d))
        }
    }

    @Test
    fun anyGuestRowOfTheSlotMatchesAnyOtherGuestRow() {
        val ref = ProfileRef(guest, slot, Incarnation.Guest)
        assertEquals(RowsVerdict.Show, RowsForDisplay.decide(false, ref, DisplayedIdentity(guest, slot, Incarnation.Guest)))
        assertEquals(RowsVerdict.Show, RowsForDisplay.decide(false, ref, DisplayedIdentity(null, slot, Incarnation.Guest)))
    }

    @Test
    fun aListAccountNamingAnotherAccountIsEmptyEvenWhenSlotAndIncarnationMatch() {
        val ref = ProfileRef(acctA, slot, Incarnation.Server("a"))
        assertEquals(RowsVerdict.Empty, RowsForDisplay.decide(false, ref, DisplayedIdentity(acctB, slot, Incarnation.Server("a"))))
    }
}
