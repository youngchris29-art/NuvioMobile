package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals

/** Spec 2.6, load step 4: rows R1-R6 over every combination of what the install section reads. */
class LoadReservationTest {

    private val acctA = AccountKey.Account("a")
    private val acctB = AccountKey.Account("b")
    private val slot = 2
    private val serial = 9L
    private val epoch = IdentityEpoch(4)

    private val contextPhases: List<IdentityPhase> = listOf(IdentityPhase.Applying(epoch), IdentityPhase.Closed(epoch))
    private val refIncarnations: List<Incarnation> = listOf(Incarnation.Server("a"), Incarnation.Guest)
    private val rowIncarnations: List<Incarnation?> = listOf(Incarnation.Server("a"), Incarnation.Server("b"), Incarnation.Guest, null)

    private data class Case(val reservation: Reservation, val now: InstallView)

    /** The independent oracle: rows R1-R6 as ordered `when` branches. */
    private fun oracle(c: Case): ReservationOutcome {
        val ctx = c.reservation.context
        val now = c.now
        return when {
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
                    for (refInc in refIncarnations) for (rowInc in rowIncarnations) {
                        val ref = ProfileRef(acctA, slot, refInc)
                        val reservation = Reservation(ApplyContext(ctxPhase, acctA, serial, slot), ref, 12L)
                        val now = InstallView(nowPhase, nowAccount, nowSerial, nowSlot, listed, rowInc)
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
        assertEquals(2 * 5 * 2 * 2 * 2 * 2 * 2 * 4, count)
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
            }
        }
        // 2 context phases x 2 ref incarnations x one matching row incarnation each
        assertEquals(2 * 2, installs)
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
}
