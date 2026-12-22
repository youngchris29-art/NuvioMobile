package com.nuvio.app.features.player.external

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.serialization.Serializable

/**
 * O2 B1b (2.6.12 items 1 to 3): the hand-off's owner, saved with the session so the return sends for
 * the profile that launched the player: the account's storage key (null for none), the slot, and the
 * row's server id (null for a guest row). Written only to this TV's session store; its text shows
 * the slot alone (O3a-log).
 */
@Serializable
data class ExternalOwnerRecord(
    val accountKey: String?,
    val slot: Int,
    val serverId: String?,
) {
    /** The owner back; null when the account key is present but does not parse. */
    fun toOwner(): PlaybackOwner? {
        val account = if (accountKey == null) AccountKey.None else AccountKey.parse(accountKey) ?: return null
        val incarnation = serverId?.let(Incarnation::Server) ?: Incarnation.Guest
        return PlaybackOwner(ProfileRef(account, slot, incarnation))
    }

    override fun toString(): String = "ExternalOwnerRecord(slot=$slot)"

    companion object {
        fun of(owner: PlaybackOwner): ExternalOwnerRecord = ExternalOwnerRecord(
            accountKey = owner.ref.account.storageKey(),
            slot = owner.ref.slot,
            serverId = (owner.ref.incarnation as? Incarnation.Server)?.id,
        )
    }
}
