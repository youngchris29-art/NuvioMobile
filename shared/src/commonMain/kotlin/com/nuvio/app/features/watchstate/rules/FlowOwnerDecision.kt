package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey

/*
 * Spec 2.6.2 (O1a code round 6, decision BJ): may a step of a tracker sign-in flow still act for
 * the owner its admission captured? Pure. Admission and capture share one commit section, so a
 * null owner means the admission refused; every later write, send and side effect of the flow
 * asks this rule with the owner it carries, never re-reading the slot, generation or account.
 */

/** Whose sign-in: the slot, the store's generation (every load and wipe bumps it) and the account. */
data class FlowOwnerKey(val slot: Int, val generation: Long, val account: AccountKey)

enum class FlowOwnerDrop { Refused, OtherSlot, OtherAccount, NewSignIn }

sealed interface FlowOwnerVerdict {
    data object Act : FlowOwnerVerdict
    data class Drop(val why: FlowOwnerDrop) : FlowOwnerVerdict
}

object FlowOwnerDecision {
    /**
     * [spentTokenHeld] is non-null only for a token refresh, which is identified by the refresh
     * token it spent instead of the generation: Trakt rotates refresh tokens, so a same-slot reload
     * while the call is out must keep the rotated token. Order: refused, slot, account, then the
     * token or the generation.
     */
    fun decide(captured: FlowOwnerKey?, live: FlowOwnerKey, spentTokenHeld: Boolean? = null): FlowOwnerVerdict = when {
        captured == null -> FlowOwnerVerdict.Drop(FlowOwnerDrop.Refused)
        captured.slot != live.slot -> FlowOwnerVerdict.Drop(FlowOwnerDrop.OtherSlot)
        captured.account != live.account -> FlowOwnerVerdict.Drop(FlowOwnerDrop.OtherAccount)
        spentTokenHeld != null -> if (spentTokenHeld) FlowOwnerVerdict.Act else FlowOwnerVerdict.Drop(FlowOwnerDrop.NewSignIn)
        captured.generation != live.generation -> FlowOwnerVerdict.Drop(FlowOwnerDrop.NewSignIn)
        else -> FlowOwnerVerdict.Act
    }
}
