package com.nuvio.app.features.trakt

/*
 * O2 Stage B, B2 (docs/batch-open-reports-spec-o2.md 2.4.5, 2.5.5; I8): whose a queued stop is, for an owned
 * replay. Pure and exhaustively tested (`PendingStopOwnerRuleTest`). Fork-only.
 */

/** An entry's stamp against the drain owner's (`ProfileRef.queueStamp`). */
enum class PendingStopOwnership { Same, Other, Legacy }

object PendingStopOwnerRule {
    /** [entryStamp] null is an entry written before stamps (HD = A: dropped). Two guest rows of one account match (B10). */
    fun decide(entryStamp: String?, ownerStamp: String): PendingStopOwnership = when (entryStamp) {
        null -> PendingStopOwnership.Legacy
        ownerStamp -> PendingStopOwnership.Same
        else -> PendingStopOwnership.Other
    }
}
