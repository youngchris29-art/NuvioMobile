package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * Ownership spec rev 7, section 2.10 (tvOS owner only): file stamps and the quarantine of a file
 * stamped with another account or incarnation. Quarantine copies the live file aside under
 * `<key>.q-<hash of the stamp>` (one per stamp, a newer one replaces an older), removes the live
 * file and never loads it again. Quarantined files are deleted after 30 days by the load step and,
 * with the rest of the store, by the account erase. The store has no listing, so an index key
 * records each quarantined key and when it was written.
 */

private const val INCARNATION_SERVER_PREFIX = "server:"
private const val INCARNATION_GUEST = "guest"

/** The stamp a write of [this] load carries. */
internal fun ProfileRef.toStoredStamp(): StoredOwnerStamp = StoredOwnerStamp(
    account = account.storageKey() ?: "none",
    incarnation = incarnation.storageForm(),
)

/** A stamp read back; an unreadable account or incarnation never equals a ref, so it is quarantined. */
internal fun StoredOwnerStamp.toFileStamp(): FileStamp = FileStamp(
    account = AccountKey.parse(account) ?: AccountKey.None,
    incarnation = when {
        incarnation == INCARNATION_GUEST -> Incarnation.Guest
        incarnation.startsWith(INCARNATION_SERVER_PREFIX) -> Incarnation.Server(incarnation.removePrefix(INCARNATION_SERVER_PREFIX))
        else -> Incarnation.Server("?$incarnation")
    },
)

private fun Incarnation.storageForm(): String = when (this) {
    is Incarnation.Server -> INCARNATION_SERVER_PREFIX + id
    Incarnation.Guest -> INCARNATION_GUEST
}

internal object WatchProgressQuarantine {
    private val log = Logger.withTag("WatchState")
    private const val INDEX_KEY = "watch_progress_quarantine_index"
    internal const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    private val json = Json { ignoreUnknownKeys = true }

    /** The quarantine key of [slot]'s file stamped [stamp]. */
    fun key(slot: Int, stamp: FileStamp): String {
        val identity = "${stamp.account.storageKey() ?: "none"}|${stamp.incarnation.storageForm()}"
        return "${watchProgressPayloadKey(slot)}.q-${identity.hashCode().toUInt().toString(16)}"
    }

    /** L1/L3: [slot]'s live file (stamped [stamp]) moved aside. Runs in the load step, outside the commit lock. */
    fun quarantine(slot: Int, stamp: FileStamp, nowEpochMs: Long) {
        val liveKey = watchProgressPayloadKey(slot)
        val raw = WatchProgressStorage.loadKey(liveKey) ?: return
        val quarantineKey = key(slot, stamp)
        if (!WatchProgressStorage.saveKey(quarantineKey, raw)) {
            // Not copied: the live file is still removed, so it is never loaded under another identity (I1).
            log.e { "[WatchState] quarantine copy failed slot=$slot key=$quarantineKey; the file is removed" }
        }
        saveIndex(loadIndex() + (quarantineKey to nowEpochMs))
        WatchProgressStorage.removeKey(liveKey)
        log.i { "[WatchState] quarantined slot=$slot as $quarantineKey" }
    }

    /** Deletes quarantined files older than 30 days. */
    fun sweep(nowEpochMs: Long) {
        val index = loadIndex()
        if (index.isEmpty()) return
        val expired = index.filterValues { writtenAt -> nowEpochMs - writtenAt > MAX_AGE_MS }.keys
        if (expired.isEmpty()) return
        expired.forEach(WatchProgressStorage::removeKey)
        saveIndex(index - expired)
        log.i { "[WatchState] quarantine sweep removed ${expired.size} file(s)" }
    }

    private fun loadIndex(): Map<String, Long> =
        WatchProgressStorage.loadKey(INDEX_KEY)
            ?.let { raw -> runCatching { json.decodeFromString<Map<String, Long>>(raw) }.getOrNull() }
            .orEmpty()

    private fun saveIndex(index: Map<String, Long>) {
        if (index.isEmpty()) {
            WatchProgressStorage.removeKey(INDEX_KEY)
        } else {
            WatchProgressStorage.saveKey(INDEX_KEY, json.encodeToString(index))
        }
    }
}
