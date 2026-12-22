package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.profiles.NuvioProfile
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/*
 * Ownership spec (docs/batch-open-reports-spec-ownership.md, revision 7), section 2.2: whose data a
 * piece of work is bound to. Fork-only.
 */

/** The server identity of a profile row: its server id, or `Guest` for a profile with no server id. */
sealed interface Incarnation {
    /** `NuvioProfile.id` of a signed-in row: new on delete-and-recreate, unchanged by a rename. */
    data class Server(val id: String) : Incarnation { override fun toString() = "srv" } // O3a-log I3

    /**
     * A guest account's profile (blank ids, `ProfileRepository:740`), and a signed-out state's
     * (inventory reading 1). Any guest row of a slot matches any other (decision AJ, X-AJ).
     */
    data object Guest : Incarnation { override fun toString() = "guest" }

    companion object {
        /**
         * The incarnation of [row] under [account]; null for a signed-in row with a blank id, which
         * has no incarnation: the owner holds and no ref is ever made for it (2.2, 2.10, AM).
         */
        fun of(account: AccountKey, row: NuvioProfile): Incarnation? = when (account) {
            is AccountKey.Account -> row.id.takeIf { it.isNotBlank() }?.let(::Server)
            is AccountKey.Guest, AccountKey.None -> Guest
        }
    }
}

/** A profile: account, slot and server identity (2.2). */
data class ProfileRef(val account: AccountKey, val slot: Int, val incarnation: Incarnation) {
    override fun toString(): String = "ProfileRef($account, slot=$slot, $incarnation)"

    /**
     * O2 B1a (2.2 B3): the Trakt queue's owner stamp: the account's storage key, the slot, and the
     * server id or `guest`. Written only to this TV's queue file; never logged.
     */
    fun queueStamp(): String {
        val server = when (incarnation) {
            is Incarnation.Server -> incarnation.id
            Incarnation.Guest -> "guest"
        }
        return "${account.storageKey() ?: "none"}|$slot|$server"
    }

    companion object {
        /** The ref of [row] under [account], or null when the row has no incarnation (2.10, Held). */
        fun of(account: AccountKey, row: NuvioProfile): ProfileRef? =
            Incarnation.of(account, row)?.let { ProfileRef(account, row.profileIndex, it) }
    }
}

/** What a profile list shows at one slot: the slot and its incarnation (null: signed in, blank id). */
data class ListedRow(val slot: Int, val incarnation: Incarnation?) {
    companion object {
        fun of(account: AccountKey, row: NuvioProfile): ListedRow = ListedRow(row.profileIndex, Incarnation.of(account, row))
    }
}

/** Why a load is Held (spec r8): a list event, R-REC, or a quarantine that left the live file (2.10). */
enum class HoldCause { List, Recovery, QuarantineLeftLive }

/**
 * The owner's load (2.2). `seq` grows at every load and every clear; work bound to `Load(seq)` is
 * admitted only while the load is `Loaded(_, seq)`.
 */
sealed interface LoadState {
    val seq: Long

    data class Unloaded(override val seq: Long) : LoadState

    /**
     * Writes refused (A1) (2.10). A signed-in row with no server id, R-REC, or a quarantine that left the
     * live file (the load step): nothing loaded or shown. A profile replaced while loaded (the list hook):
     * the old memory and view stay under the old ref until the reload, and screens hide them (2.15, I2).
     * Spec r8: [cause] is set where the Held is installed; [retries] counts this episode's
     * quarantine retries (HoldExit), so any other install ends the episode.
     */
    data class Held(
        val account: AccountKey,
        val slot: Int,
        override val seq: Long,
        val cause: HoldCause = HoldCause.List,
        val retries: Int = 0,
    ) : LoadState

    /** [listStamped] (O1b2 D11): the list the install revalidated was stamped; set at install, and by a same-account stamp. */
    data class Loaded(val ref: ProfileRef, override val seq: Long, val listStamped: Boolean = false) : LoadState
}

/** What a piece of work is bound to (2.3). */
// Swift: `SwiftUI.Binding` would be ambiguous in every file importing both modules.
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "OwnerBinding")
sealed interface Binding {
    /** A user action, a player save, the completion cascade: right in any later load of the same profile. */
    data class Profile(val ref: ProfileRef) : Binding

    /** A pull, an observer, an activation, metadata resolution, the CW enrichment: right only in its own load. */
    data class Load(val seq: Long) : Binding
}
