package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef

/*
 * Ownership spec rev 7, section 2.10: what a load does with the slot's file. Pure.
 */

/** The `owner` stamp a store file carries (an added JSON field). */
data class FileStamp(val account: AccountKey, val incarnation: Incarnation)

/** What the load step found at the slot: no file, a file without a stamp (written before O1a), or a stamped one. */
sealed interface FileFound {
    data object None : FileFound
    data object Unstamped : FileFound
    data class Stamped(val stamp: FileStamp) : FileFound
}

enum class LoadOutcome {
    /** L2: the file is this ref's. */
    Load,

    /** L4: written before this update; loaded and stamped at the next write (AF, X-AF). */
    Adopt,

    /** L1, L3: another account's or another incarnation's; renamed aside, never loaded again; start empty. */
    Quarantine,

    /** L5: nothing stored. */
    LoadEmpty,

    /** R-REC (spec r8): L1 or L3 under a recovery hook; the file stays live, the slot is held. */
    Hold,
}

object LoadDecision {
    /** Rows L1-L5 of 2.10, ordered. */
    fun decide(file: FileFound, ref: ProfileRef, underRecovery: Boolean = false): LoadOutcome = when (file) {
        FileFound.None -> LoadOutcome.LoadEmpty // L5
        FileFound.Unstamped -> LoadOutcome.Adopt // L4
        is FileFound.Stamped -> when {
            file.stamp.account != ref.account -> if (underRecovery) LoadOutcome.Hold else LoadOutcome.Quarantine // L1
            file.stamp.incarnation == ref.incarnation -> LoadOutcome.Load // L2
            else -> if (underRecovery) LoadOutcome.Hold else LoadOutcome.Quarantine // L3
        }
    }
}
