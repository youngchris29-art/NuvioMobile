package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.ListedRow
import com.nuvio.app.features.watchstate.LoadState

/*
 * Ownership spec rev 7, section 2.4: may an owner section run, and what does it change? Pure. The
 * section has already passed CommitDecision (R3 refused Closed, Applying and Recovery), so the
 * token scope here is the settled scope of an Open or Draining identity.
 */

enum class AdmissionReason { NotLoaded, NoActiveProfile, ProfileReplaced, OtherProfile, StaleLoad }

sealed interface AdmissionVerdict {
    data object Admit : AdmissionVerdict
    data class Defer(val reason: AdmissionReason) : AdmissionVerdict
    data class Refuse(val reason: AdmissionReason) : AdmissionVerdict
}

enum class AdmissionChange {
    None,

    /** The loaded profile was replaced: `load = Held(account, slot, seq)` and a reload is requested (2.10). */
    MarkReplaced,

    /** An apply settled elsewhere: a reload is requested after the outermost unlock. */
    RequestReload,
}

data class AdmissionOutcome(val verdict: AdmissionVerdict, val change: AdmissionChange)

/** What the section reads under the commit lock: the settled token's scope and the published active row. */
data class AdmissionView(val tokenScope: IdentityScope, val activeRow: ListedRow?)

object OwnerAdmission {
    /** Rows A1-A7 of 2.4, ordered, first match wins. "D/R" is Defer if [deferrable], else Refuse. */
    fun decide(binding: Binding, deferrable: Boolean, load: LoadState, view: AdmissionView): AdmissionOutcome {
        fun dr(reason: AdmissionReason, change: AdmissionChange = AdmissionChange.None) = AdmissionOutcome(
            if (deferrable) AdmissionVerdict.Defer(reason) else AdmissionVerdict.Refuse(reason),
            change,
        )
        // A1
        if (load !is LoadState.Loaded) return dr(AdmissionReason.NotLoaded)
        val ref = load.ref
        // A2
        if (view.tokenScope.account != ref.account || view.tokenScope.slot != ref.slot) {
            return dr(AdmissionReason.NotLoaded, AdmissionChange.RequestReload)
        }
        // A3
        val active = view.activeRow
        if (active == null || active.slot != ref.slot) return dr(AdmissionReason.NoActiveProfile)
        // A4: a blank id (no incarnation) differs from any loaded incarnation.
        if (active.incarnation != ref.incarnation) return dr(AdmissionReason.ProfileReplaced, AdmissionChange.MarkReplaced)
        return when (binding) {
            // A5
            is Binding.Profile -> if (binding.ref != ref) dr(AdmissionReason.OtherProfile) else admit()
            // A6: never deferrable.
            is Binding.Load -> if (binding.seq != load.seq) {
                AdmissionOutcome(AdmissionVerdict.Refuse(AdmissionReason.StaleLoad), AdmissionChange.None)
            } else {
                admit()
            }
        }
    }

    // A7
    private fun admit() = AdmissionOutcome(AdmissionVerdict.Admit, AdmissionChange.None)
}
