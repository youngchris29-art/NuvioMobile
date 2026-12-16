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
    /**
     * [floor] (round 4 #3): the newest load the state served before the last reset. With no state, a
     * call from that load or an older one is late (its profile's inputs may already be reloaded for
     * the next) and is refused; only a newer load rebuilds.
     */
    fun admit(state: NextUpBinding?, call: NextUpBinding, floor: Long = Long.MIN_VALUE): NextUpAdmission = when {
        state == null -> if (call.seq > floor) NextUpAdmission.Rebuild else NextUpAdmission.Refuse
        call.ref == state.ref -> NextUpAdmission.Proceed
        call.seq > state.seq -> NextUpAdmission.Rebuild
        else -> NextUpAdmission.Refuse
    }

    /** The state a call leaves bound (null for Refuse: unchanged). */
    fun bound(state: NextUpBinding?, call: NextUpBinding, floor: Long = Long.MIN_VALUE): NextUpBinding? = when (admit(state, call, floor)) {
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
