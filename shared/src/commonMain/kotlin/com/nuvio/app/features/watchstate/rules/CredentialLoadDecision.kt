package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey

/** The identity phase as the tracker credential rule sees it (spec 2.6.2, O1a code round 5). */
enum class CredentialPhase { Open, Applying, Closed, Recovery }

/** The fan-out context a load carries: none, the barrier's live one (for its slot), or an ended one. */
sealed interface CredentialContextInput {
    data object None : CredentialContextInput
    data class Current(val account: AccountKey, val slot: Int) : CredentialContextInput
    data object Stale : CredentialContextInput
}

enum class CredentialRefusal { Closed, Applying, Recovery, OtherProfile, OtherAccount, StaleContext }

sealed interface CredentialLoad {
    data object Load : CredentialLoad
    data object Keep : CredentialLoad
    data class Refuse(val why: CredentialRefusal) : CredentialLoad
}

/**
 * Spec 2.6.2 (O1a code round 5): whether a tracker sign-in store (Trakt, MDBList) may make
 * [asked]'s credentials the live ones. Only the fan-out's own credential steps, carrying the
 * barrier's live context, load for that context's account and slot, whatever the phase; every other load
 * loads only the active slot, and only in Open (Keep when the store already holds it).
 * Simkl applies the same slot rows in `simklPublication` (rows 1 and 2); a test pins the match.
 * Base mode never asks.
 */
object CredentialLoadDecision {
    fun decide(
        asked: Int,
        active: Int,
        account: AccountKey,
        phase: CredentialPhase,
        context: CredentialContextInput,
        loaded: Boolean,
    ): CredentialLoad =
        when (context) {
            CredentialContextInput.Stale -> CredentialLoad.Refuse(CredentialRefusal.StaleContext)
            is CredentialContextInput.Current -> when {
                context.account != account -> CredentialLoad.Refuse(CredentialRefusal.OtherAccount)
                asked != context.slot -> CredentialLoad.Refuse(CredentialRefusal.OtherProfile)
                else -> CredentialLoad.Load
            }
            CredentialContextInput.None -> when (phase) {
                CredentialPhase.Closed -> CredentialLoad.Refuse(CredentialRefusal.Closed)
                CredentialPhase.Applying -> CredentialLoad.Refuse(CredentialRefusal.Applying)
                CredentialPhase.Recovery -> CredentialLoad.Refuse(CredentialRefusal.Recovery)
                CredentialPhase.Open -> when {
                    asked != active -> CredentialLoad.Refuse(CredentialRefusal.OtherProfile)
                    loaded -> CredentialLoad.Keep
                    else -> CredentialLoad.Load
                }
            }
        }
}
