package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Spec 2.6, load step 4 and revision 8 section 1b (N2): rows R0-R6 over every combination of what the
 * install section reads, the profile list's account (`listAccount`) included. R0 comes first.
 */
class LoadReservationTest {

    private val acctA = AccountKey.Account("a")
    private val acctB = AccountKey.Account("b")
    private val slot = 2
    private val serial = 9L
    private val epoch = IdentityEpoch(4)

    private val contextPhases: List<IdentityPhase> = listOf(IdentityPhase.Applying(epoch), IdentityPhase.Closed(epoch))
    private val refIncarnations: List<Incarnation> = listOf(Incarnation.Server("a"), Incarnation.Guest)
    private val rowIncarnations: List<Incarnation?> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest, null)

    /** What the profile list is stamped for: unstamped, the context's own account, another account. */
    private val listAccounts: List<AccountKey?> = listOf(null, acctA, acctB)

    private data class Case(val reservation: Reservation, val now: InstallView)

    /** The independent oracle: rows R0-R6 as ordered `when` branches (R0 written out, not the production helper). */
    private fun oracle(c: Case): ReservationOutcome {
        val ctx = c.reservation.context
        val now = c.now
        val ctxListOfOther = ctx.listAccount != null && ctx.listAccount != ctx.account
        val nowListOfOther = now.listAccount != null && now.listAccount != ctx.account
        return when {
            ctxListOfOther || nowListOfOther -> ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount) // R0
            now.phase != ctx.phase -> ReservationOutcome.Abandon(AbandonReason.PhaseChanged) // R1
            now.account != ctx.account || now.authSerial != ctx.authSerial -> ReservationOutcome.Abandon(AbandonReason.AccountChanged) // R2
            now.activeSlot != ctx.slot -> ReservationOutcome.Abandon(AbandonReason.SlotChanged) // R3
            !now.rowListed -> ReservationOutcome.Abandon(AbandonReason.RowMissing) // R4
            now.rowIncarnation != c.reservation.ref.incarnation -> ReservationOutcome.Retry // R5
            else -> ReservationOutcome.Install // R6
        }
    }

    private fun forEachCase(block: (Case) -> Unit): Int {
        var count = 0
        for (ctxPhase in contextPhases) {
            // same value, another epoch of Applying, Closed (same epoch), Open
            val nowPhases = listOf(ctxPhase, IdentityPhase.Applying(IdentityEpoch(5)), IdentityPhase.Closed(IdentityEpoch(5)), IdentityPhase.Closed(epoch), IdentityPhase.Applying(epoch), IdentityPhase.Open).distinct()
            for (nowPhase in nowPhases) for (nowAccount in listOf(acctA, acctB)) for (nowSerial in listOf(serial, serial + 1))
                for (nowSlot in listOf(slot, slot + 1)) for (listed in listOf(true, false))
                    for (refInc in refIncarnations) for (rowInc in rowIncarnations)
                        for (ctxList in listAccounts) for (nowList in listAccounts) {
                            val ref = ProfileRef(acctA, slot, refInc)
                            val reservation = Reservation(ApplyContext(ctxPhase, acctA, serial, slot, ctxList), ref, 12L)
                            val now = InstallView(nowPhase, nowAccount, nowSerial, nowSlot, listed, rowInc, nowList)
                            block(Case(reservation, now))
                            count++
                        }
        }
        return count
    }

    @Test
    fun matchesTheSpecTableForEveryCombination() {
        val count = forEachCase { c ->
            assertEquals(oracle(c), LoadReservation.decide(c.reservation, c.now), "case $c")
        }
        assertEquals(2 * 5 * 2 * 2 * 2 * 2 * 2 * 4 * 3 * 3, count)
    }

    @Test
    fun installOnlyWhenEverythingMatches() {
        var installs = 0
        forEachCase { c ->
            if (LoadReservation.decide(c.reservation, c.now) == ReservationOutcome.Install) {
                installs++
                val ctx = c.reservation.context
                assertEquals(ctx.phase, c.now.phase)
                assertEquals(ctx.account, c.now.account)
                assertEquals(ctx.authSerial, c.now.authSerial)
                assertEquals(ctx.slot, c.now.activeSlot)
                assertEquals(true, c.now.rowListed)
                assertEquals(c.reservation.ref.incarnation, c.now.rowIncarnation)
                assertEquals(false, LoadReservation.listOfOtherAccount(ctx.listAccount, ctx.account), "R0 at reserve value, case $c")
                assertEquals(false, LoadReservation.listOfOtherAccount(c.now.listAccount, ctx.account), "R0 at install value, case $c")
            }
        }
        // 2 context phases x 2 ref incarnations x one matching row incarnation each, x the 2 x 2 list
        // values R0 lets through (null or the context's own account, on both the reserve and install side)
        assertEquals(2 * 2 * 2 * 2, installs)
    }

    @Test
    fun aBlankRowIncarnationNeverInstalls() {
        forEachCase { c ->
            if (c.now.rowIncarnation == null) {
                assertEquals(false, LoadReservation.decide(c.reservation, c.now) == ReservationOutcome.Install, "case $c")
            }
        }
    }

    @Test
    fun theRowIsOnlyConsultedAfterPhaseAccountAndSlotAgree() {
        // R5's Retry needs R1-R4 to have passed.
        forEachCase { c ->
            if (LoadReservation.decide(c.reservation, c.now) == ReservationOutcome.Retry) {
                val ctx = c.reservation.context
                assertEquals(ctx.phase, c.now.phase, "case $c")
                assertEquals(ctx.slot, c.now.activeSlot, "case $c")
                assertEquals(true, c.now.rowListed, "case $c")
            }
        }
    }

    // ------------------------------------------------------------------------ R0, named cases (T67)

    private fun reservation(listAccount: AccountKey?) =
        Reservation(ApplyContext(IdentityPhase.Applying(epoch), acctA, serial, slot, listAccount), ProfileRef(acctA, slot, Incarnation.Server("a")), 12L)

    private fun view(
        listAccount: AccountKey?,
        phase: IdentityPhase = IdentityPhase.Applying(epoch),
        rowIncarnation: Incarnation? = Incarnation.Server("a"),
    ) = InstallView(phase, acctA, serial, slot, rowListed = true, rowIncarnation = rowIncarnation, listAccount = listAccount)

    @Test
    fun listOfOtherAccountIsTrueOnlyForAStampedListOfAnotherAccount() {
        assertEquals(false, LoadReservation.listOfOtherAccount(null, acctA), "T67 R0: unstamped")
        assertEquals(false, LoadReservation.listOfOtherAccount(acctA, acctA), "T67 R0: same account")
        assertEquals(true, LoadReservation.listOfOtherAccount(acctB, acctA), "T67 R0: another account")
        assertEquals(true, LoadReservation.listOfOtherAccount(AccountKey.Guest("g"), acctA), "T67 R0: a guest's list under an account")
        assertEquals(true, LoadReservation.listOfOtherAccount(acctA, AccountKey.None), "T67 R0: a stamped list under None")
    }

    @Test
    fun r0AtReserveValueAbandonsAsListOfOtherAccount() {
        // The list was already another account's when the reserve section read it; nothing else changed.
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(listAccount = acctB), view(listAccount = acctB)),
            "T67 R0 at the reserve value",
        )
        // Even if the list has meanwhile come back to the work account, the reserve value stands.
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(listAccount = acctB), view(listAccount = acctA)),
            "T67 R0 at the reserve value, list restored by install",
        )
    }

    @Test
    fun r0AtInstallValueAbandonsWhenTheListChangedInBetween() {
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(listAccount = acctA), view(listAccount = acctB)),
            "T67 R0 at the install value (stamped for the account, then another)",
        )
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(listAccount = null), view(listAccount = acctB)),
            "T67 R0 at the install value (unstamped, then another account)",
        )
    }

    @Test
    fun anUnstampedListPassesThroughToR1ToR6() {
        assertEquals(ReservationOutcome.Install, LoadReservation.decide(reservation(null), view(null)), "T67: unstamped, R6")
        assertEquals(
            ReservationOutcome.Retry,
            LoadReservation.decide(reservation(null), view(null, rowIncarnation = Incarnation.Guest)),
            "T67: unstamped, R5",
        )
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.PhaseChanged),
            LoadReservation.decide(reservation(null), view(null, phase = IdentityPhase.Closed(epoch))),
            "T67: unstamped, R1",
        )
    }

    @Test
    fun aListStampedForTheSameAccountPassesThroughToR1ToR6() {
        assertEquals(ReservationOutcome.Install, LoadReservation.decide(reservation(acctA), view(acctA)), "T67: same account, R6")
        assertEquals(
            ReservationOutcome.Retry,
            LoadReservation.decide(reservation(acctA), view(acctA, rowIncarnation = null)),
            "T67: same account, R5",
        )
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.PhaseChanged),
            LoadReservation.decide(reservation(acctA), view(acctA, phase = IdentityPhase.Open)),
            "T67: same account, R1",
        )
    }

    @Test
    fun r0BeatsR1() {
        // The phase changed AND the list is another account's: R0 wins.
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(acctB), view(acctB, phase = IdentityPhase.Closed(epoch))),
            "T67 R0 beats R1 (reserve value)",
        )
        assertEquals(
            ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount),
            LoadReservation.decide(reservation(acctA), view(acctB, phase = IdentityPhase.Open)),
            "T67 R0 beats R1 (install value)",
        )
    }
}
