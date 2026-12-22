package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.WorkStamp

/*
 * O2 Stage B, B1a (docs/batch-open-reports-spec-o2.md 2.2 B2, 2.4.4 item 1): whether a viewing's
 * owner still holds. Not WatchStateOwner: it runs no `drainOwed` (E2). Fork-only.
 */
object OwnerGate {
    /**
     * Called inside a commit section (`IdentityLocks.withCommit`, reentrant): true while [owner]'s ref
     * is loaded, current and admitted (OA A1-A5 under CD's phase rules). Base mode: false, since the
     * capture is null there.
     */
    fun holds(owner: PlaybackOwner): Boolean = WatchStateOwner.capture() == owner.ref

    /** O2 B1b (2.6.3): the gate's stamp, taken in the section that sees [owner] hold; null otherwise. */
    fun stampIfHolds(owner: PlaybackOwner): OwnerWorkStamp? = IdentityLocks.withCommit {
        if (holds(owner)) IdentityGate.stamp()?.let { OwnerWorkStamp(it, owner) } else null
    }
}

/** O2 B1b: a stamp taken while its owner held ([OwnerGate.stampIfHolds]). No marker (2.6.1). */
data class OwnerWorkStamp(val stamp: WorkStamp, val owner: PlaybackOwner?)
