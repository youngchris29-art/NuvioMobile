package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef

/*
 * Ownership spec rev 7, section 2.6, load step 4: install, abandon or retry a staged load. Pure.
 */

/**
 * The apply a load runs in, read in its reserve section: the phase value (`Applying(from)` or
 * `Closed(from)`), the account and auth serial of the snapshot, and the slot the apply wrote.
 */
data class ApplyContext(
    val phase: IdentityPhase,
    val account: AccountKey,
    val authSerial: Long,
    val slot: Int,
    /** Spec r8, N2: the account the profile list is stamped for (`ProfileState.listToken`); null when unstamped. */
    val listAccount: AccountKey? = null,
)

/** What the reserve section decided to load. */
data class Reservation(val context: ApplyContext, val ref: ProfileRef, val seq: Long)

/** What the install section reads. [rowIncarnation] is the incarnation of the row at the reserved slot; [rowListed] false when no row is there. */
data class InstallView(
    val phase: IdentityPhase,
    val account: AccountKey,
    val authSerial: Long,
    val activeSlot: Int,
    val rowListed: Boolean,
    val rowIncarnation: Incarnation?,
    val listAccount: AccountKey? = null,
)

enum class AbandonReason { ListOfOtherAccount, PhaseChanged, AccountChanged, SlotChanged, RowMissing }

sealed interface ReservationOutcome {
    /** Swap staging in, `Loaded(ref, seq)`. */
    data object Install : ReservationOutcome

    /** Discard staging; install `Unloaded(seq)`. */
    data class Abandon(val reason: AbandonReason) : ReservationOutcome

    /** The reserved row's id changed or became blank: install `Held(account, slot, seq)` and request a reload. */
    data object Retry : ReservationOutcome
}

object LoadReservation {
    /** N2 (spec r8): a list stamped for another account; an unstamped list (null) is not refused. */
    fun listOfOtherAccount(list: AccountKey?, account: AccountKey): Boolean = list != null && list != account

    /** Rows R0-R6 of 2.6, ordered. */
    fun decide(reservation: Reservation, now: InstallView): ReservationOutcome {
        val context = reservation.context
        // R0 (N2): the reserved row or the row at install belongs to a list of another account.
        if (listOfOtherAccount(context.listAccount, context.account) || listOfOtherAccount(now.listAccount, context.account)) {
            return ReservationOutcome.Abandon(AbandonReason.ListOfOtherAccount)
        }
        // R1: the phase value carries the epoch, so a later apply with its own Applying(from) differs.
        if (now.phase != context.phase) return ReservationOutcome.Abandon(AbandonReason.PhaseChanged)
        // R2
        if (now.account != context.account || now.authSerial != context.authSerial) {
            return ReservationOutcome.Abandon(AbandonReason.AccountChanged)
        }
        // R3
        if (now.activeSlot != context.slot) return ReservationOutcome.Abandon(AbandonReason.SlotChanged)
        // R4
        if (!now.rowListed) return ReservationOutcome.Abandon(AbandonReason.RowMissing)
        // R5
        if (now.rowIncarnation != reservation.ref.incarnation) return ReservationOutcome.Retry
        // R6
        return ReservationOutcome.Install
    }
}
