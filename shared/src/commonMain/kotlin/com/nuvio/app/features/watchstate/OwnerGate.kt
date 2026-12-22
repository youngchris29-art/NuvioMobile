package com.nuvio.app.features.watchstate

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
}
