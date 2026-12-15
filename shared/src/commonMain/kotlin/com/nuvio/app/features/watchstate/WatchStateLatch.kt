package com.nuvio.app.features.watchstate

/*
 * Ownership spec rev 7, section 2.6.1 (Q11): the clear step waits for a persist write of the
 * closed account that is in flight. The account wipe is synchronous, so the wait blocks; it runs
 * only in the window body, never under the commit lock (2.11), and is bounded.
 */
internal expect class WatchStateLatch() {
    /** Releases every waiter, now and later. */
    fun open()

    /** Waits until [open] ran or [timeoutMs] passed; true when opened. */
    fun await(timeoutMs: Long): Boolean
}
