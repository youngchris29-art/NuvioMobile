package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.features.watchstate.Incarnation

/*
 * BUG-304 (docs/batch-open-reports-spec-bug304.md, revision 4, section 3): when the owner asks for a select of a slot's
 * current row, and when it asks again after that request ends refused. Pure; run inside an owner section under the
 * commit lock.
 */

/**
 * An owner reload of a slot: the select SelectAdmission admits only while the list's token, the slot's row id and
 * its PIN state are those the request carried. [id] is the row's own id (blank for a guest row), never its incarnation.
 */
internal data class ReloadKey(val token: AccountToken, val slot: Int, val id: String, val pinEnabled: Boolean) {
    override fun toString() = "ReloadKey(slot=$slot)"
}

/** The slot's row as a reload would read it: no row (or none the account can load), an unstamped list, or a key. */
internal sealed interface KeyRead {
    data object Absent : KeyRead
    data object Unstamped : KeyRead
    data class Key(val key: ReloadKey) : KeyRead
}

/** The landed A2 dedup key: (slot, incarnation) of the settled scope's slot and its displayed row. */
internal typealias LandedKey = Pair<Int, Incarnation?>

internal data class HeldRequest(
    /** The newest request's key. */
    val asked: ReloadKey? = null,
    /** That request's ticket while it is in flight; null once it ended. */
    val ticket: Long? = null,
    /** Refusal re-requests left in this held episode. */
    val retriesLeft: Int = HeldReload.MAX_REFUSAL_RETRIES,
    /** Bumped by every decision that changes this state; never reset. */
    val gen: Long = 0,
    /** A2's landed dedup key, kept apart from [asked]. */
    val selfHealAsked: LandedKey? = null,
)

internal sealed interface HeldEvent {
    /** A publication, or a stamp that changed the list's token; the load is Held. */
    data class Changed(val read: KeyRead) : HeldEvent
    /** markReplaced (reload), or the row changed during the load; the load is Held. */
    data class Ask(val read: KeyRead) : HeldEvent
    /** A2; the load is Loaded. */
    data class SelfHeal(val read: KeyRead, val landed: LandedKey) : HeldEvent
    /** HoldExit.Retry. */
    data class Retry(val read: KeyRead) : HeldEvent
    /** A request ended; [held]: the load is Held when the end is reported. */
    data class Ended(val ticket: Long, val refused: Boolean, val held: Boolean) : HeldEvent
    /** The backoff made at [gen] fired. */
    data class Rearm(val key: ReloadKey, val gen: Long, val read: KeyRead, val held: Boolean) : HeldEvent
    /** A load installed, the account was cleared, or the owner was reset. */
    data object Cleared : HeldEvent
}

internal sealed interface HeldAction {
    data object None : HeldAction
    data class Request(val key: ReloadKey) : HeldAction
    /** Replaces any pending backoff. */
    data class Backoff(val key: ReloadKey, val gen: Long, val delayMs: Long) : HeldAction
}

internal object HeldReload {
    const val MAX_REFUSAL_RETRIES = 3
    val BACKOFF_MS = listOf(2_000L, 5_000L, 10_000L)

    /** BUG-304 step 1 stub: decides nothing until step 2. */
    fun next(state: HeldRequest, event: HeldEvent, ticket: Long): Pair<HeldRequest, HeldAction> = state to HeldAction.None
}
