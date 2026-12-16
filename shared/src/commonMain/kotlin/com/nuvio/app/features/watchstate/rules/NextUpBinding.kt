package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.features.watchstate.ProfileRef

/**
 * Ownership spec 2.15 (Codex O1a round 3 #1): the profile and load the Up Next resolver's own state
 * (results cache, dismiss keys, seed cache, recent Trakt marks) was built for. It comes from the
 * frame's [com.nuvio.app.features.watchstate.WatchView] (`ref`, `seq`), never from the slot alone.
 */
data class NextUpBinding(val ref: ProfileRef, val seq: Long)

enum class NextUpAdmission {
    /** Same profile: use the state as it is (a newer load of it keeps its marks). */
    Proceed,

    /** Another profile on a newer load: drop the state and bind it to the call. */
    Rebuild,

    /** Another profile on an older load: a late call; answered empty, the state untouched. */
    Refuse,
}

/** Pure, exhaustively tested: which calls may use, replace or not touch the resolver's state. */
object NextUpBindingRule {
    fun admit(state: NextUpBinding?, call: NextUpBinding): NextUpAdmission = when {
        state == null -> NextUpAdmission.Rebuild
        call.ref == state.ref -> NextUpAdmission.Proceed
        call.seq > state.seq -> NextUpAdmission.Rebuild
        else -> NextUpAdmission.Refuse
    }

    /** The state a call leaves bound (null for Refuse: unchanged). */
    fun bound(state: NextUpBinding?, call: NextUpBinding): NextUpBinding? = when (admit(state, call)) {
        NextUpAdmission.Proceed -> NextUpBinding(call.ref, maxOf(call.seq, state!!.seq))
        NextUpAdmission.Rebuild -> call
        NextUpAdmission.Refuse -> state
    }

    /**
     * A resolve or mark in flight writes back only if nothing in between rebuilt the state: a
     * Rebuild (or the fan-out reset) bumps the engine's generation, which every write-back checks.
     */
    fun survives(intervening: NextUpAdmission): Boolean = intervening != NextUpAdmission.Rebuild
}
