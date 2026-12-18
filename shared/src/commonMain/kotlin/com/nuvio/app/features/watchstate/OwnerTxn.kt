package com.nuvio.app.features.watchstate

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.toStoredStamp

/*
 * Ownership spec rev 7, sections 2.4, 2.11, 2.12: what an owner section's block receives, and the
 * run-time guard every owned mutation primitive calls.
 */

/**
 * The restricted transaction of one owner section (2.11). [ref] and [seq] name the loaded profile
 * the section was admitted for (null in base mode). A section may change only memory,
 * publications, persist requests and (O1c) outbox entries; anything else it starts goes through
 * [afterUnlock], which runs after the outermost commit section on this thread releases.
 */
class OwnerTxn internal constructor(val ref: ProfileRef?, val seq: Long) {
    private var baseQueue: MutableList<() -> Unit>? = null

    /** Work admitted by this section (a launch, a reload request): started after the outermost unlock. */
    fun afterUnlock(start: () -> Unit) {
        if (IdentityGate.barrierMode && IdentityLocks.commitDepth > 0) {
            IdentityLocks.afterCommitUnlock(start)
        } else {
            (baseQueue ?: mutableListOf<() -> Unit>().also { baseQueue = it }).add(start)
        }
    }

    /** Base mode: the section ran unlocked, so its after-unlock work runs when the block returns. */
    internal fun runBaseQueue() {
        val queue = baseQueue ?: return
        baseQueue = null
        queue.forEach { it() }
    }
}

/**
 * 2.12 (OW1): every mutation primitive of the owned stores calls [check]. In barrier mode the
 * thread must be inside an owner section (or the load and clear steps' install sections, which
 * carry the same marker); otherwise the write is logged and, under strict lock order (tests,
 * DEBUG), throws. Base mode (composeApp) never checks.
 */
object OwnerGuard {
    private val log = Logger.withTag("WatchState")

    fun check(site: String) {
        if (!IdentityGate.barrierMode) return
        IdentityLocks.lockTraceForTest?.invoke("guard:$site")
        if (IdentityLocks.ownerSectionDepth > 0 && IdentityLocks.commitDepth > 0) return
        log.e { "[WatchState] unowned write site=$site" }
        if (IdentityLocks.strictLockOrder) error("[WatchState] unowned write site=$site")
    }

    /** OW6 (D13): an enqueued payload carries its request owner's stamp; logged, and thrown under strict lock order. */
    fun checkStamp(site: String, stamp: StoredOwnerStamp?, owner: ProfileRef) {
        if (stamp == owner.toStoredStamp()) return
        log.e { "[WatchState] payload stamp is not its owner's site=$site slot=${owner.slot}" }
        if (IdentityLocks.strictLockOrder) error("[WatchState] payload stamp is not its owner's site=$site")
    }
}
