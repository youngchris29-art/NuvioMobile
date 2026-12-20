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

    /** First match, top to bottom: section 3's T1 to T14 (T3b included). Every row that changes the state bumps [HeldRequest.gen]. */
    fun next(state: HeldRequest, event: HeldEvent, ticket: Long): Pair<HeldRequest, HeldAction> {
        val bumped = state.gen + 1
        fun request(k: ReloadKey, s: HeldRequest = state) = s.copy(asked = k, ticket = ticket, gen = bumped) to HeldAction.Request(k)
        val unchanged = state to HeldAction.None
        return when (event) {
            HeldEvent.Cleared -> HeldRequest(gen = bumped) to HeldAction.None // T1
            is HeldEvent.Ended -> when {
                event.ticket != state.ticket -> unchanged // T2
                !event.refused || !event.held -> state.copy(ticket = null, gen = bumped) to HeldAction.None // T3, T3b
                state.retriesLeft == 0 -> state.copy(ticket = null, gen = bumped) to HeldAction.None // T4
                else -> state.copy(ticket = null, retriesLeft = state.retriesLeft - 1, gen = bumped).let { // T5
                    it to HeldAction.Backoff(checkNotNull(state.asked), bumped, BACKOFF_MS[MAX_REFUSAL_RETRIES - state.retriesLeft])
                }
            }
            is HeldEvent.Rearm -> when {
                event.gen != state.gen || !event.held || state.ticket != null || state.asked != event.key ||
                    event.read != KeyRead.Key(event.key) -> unchanged // T6
                else -> request(event.key) // T7
            }
            is HeldEvent.SelfHeal -> when (val read = event.read) {
                KeyRead.Absent, KeyRead.Unstamped -> unchanged // T9
                is KeyRead.Key -> if (state.selfHealAsked == event.landed) unchanged else request(read.key, state.copy(selfHealAsked = event.landed)) // T11, T12
            }
            is HeldEvent.Changed, is HeldEvent.Ask, is HeldEvent.Retry -> {
                val read = when (event) { is HeldEvent.Changed -> event.read; is HeldEvent.Ask -> event.read; else -> (event as HeldEvent.Retry).read }
                when (read) {
                    // T8: always a decision (gen bumps, a pending backoff is cancelled); the row's return requests.
                    KeyRead.Absent -> state.copy(ticket = null, gen = bumped) to HeldAction.None
                    KeyRead.Unstamped -> unchanged // T9
                    is KeyRead.Key -> when {
                        event is HeldEvent.Retry -> request(read.key) // T10
                        state.ticket != null && state.asked == read.key -> unchanged // T13
                        else -> request(read.key) // T14
                    }
                }
            }
        }
    }
}
