package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountKey

/*
 * O2 Stage A, A2 and A5 (docs/batch-open-reports-spec-o2.md revision 5). Fork-only.
 *
 * STEP 1 STUB (tests first): `FinalSaveDecision.sends` returns a constant so FinalSaveDecisionTest and
 * PlayerSaveBoundTest compile and fail by assertion. Step 2 writes the rule.
 */

/** What a player save is, as Swift's `SaveKindRule` classified it (A2). Only a `Final` can send. */
enum class PlayerSaveKind { Periodic, Cover, Handoff, Replaced, Final }

/** A5: whether an admitted player save sends its progress (and its completion's watched mark) to Nuvio. */
object FinalSaveDecision {
    /** True only for [PlayerSaveKind.Final] with an [AccountKey.Account] owner; a guest or no account never sends (0.1 (a)). */
    fun sends(kind: PlayerSaveKind, account: AccountKey): Boolean = false // STEP 1 STUB
}
