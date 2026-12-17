package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/*
 * Ownership spec rev 7, section 2.10 (tvOS owner only): file stamps and the quarantine of a file
 * stamped with another account or incarnation. Revision 8: a quarantine copies the live file to a
 * key never used before (`<key>.q-<stamp hash>-<epoch ms>[-n]`), reads the copy back and only then
 * removes the live file; it never writes over a copy. Copies go after 30 days (load step), past 16
 * indexed copies of a slot (oldest first), or with the store at the account erase. The store has no
 * listing, so an index key records each copy.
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

/** Spec r8, 2.10: one index entry per copy; fields of a migrated legacy entry stay unknown (null / "unknown"). */
@Serializable
internal data class QuarantineEntry(
    val slot: Int? = null,
    val stamp: String = "unknown",
    val forRef: String = "unknown",
    val rule: String = "unknown",
    val writtenAt: Long,
    val entries: Int? = null,
    val bytes: Int? = null,
)

internal object WatchProgressQuarantine {
    private val log = Logger.withTag("WatchState")
    private const val INDEX_KEY = "watch_progress_quarantine_index"
    internal const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    internal const val MAX_PER_SLOT = 16
    private val json = Json { ignoreUnknownKeys = true }

    /** Tests only: true makes the named step fail (copy, readBack, index, indexReadBack, evictRemove, evictIndex; beforeRemove is a seam only: its answer is ignored). */
    internal var faultForTest: (step: String) -> Boolean = { false }

    /** The stamp part of [slot]'s copy names; each copy adds `-<epoch ms>` and, on a collision, `-<n>`. */
    fun key(slot: Int, stamp: FileStamp): String {
        val identity = "${stamp.account.storageKey() ?: "none"}|${stamp.incarnation.storageForm()}"
        return "${watchProgressPayloadKey(slot)}.q-${identity.hashCode().toUInt().toString(16)}"
    }

    /**
     * L1/L3 (spec r8, 2.10): copies [slot]'s live file to a key never used before, reads it back, and
     * only then removes the live file. False when the copy failed or the live file changed after the
     * copy: the live file stays and the caller holds the slot. Runs in the load step, outside the commit lock.
     */
    fun quarantine(slot: Int, stamp: FileStamp, ref: ProfileRef, entries: Int?, nowEpochMs: Long): Boolean {
        val liveKey = watchProgressPayloadKey(slot)
        val raw = WatchProgressStorage.loadKey(liveKey) ?: return true
        val base = "${key(slot, stamp)}-$nowEpochMs"
        val copyKey = generateSequence(0) { it + 1 }.map { if (it == 0) base else "$base-$it" }
            .first { WatchProgressStorage.loadKey(it) == null }
        if (!write("copy", copyKey, raw) || readBack("readBack", copyKey) != raw) {
            WatchProgressStorage.removeKey(copyKey)
            log.e { "[WatchState] quarantine copy failed slot=$slot; the live file stays and the slot is held" }
            return false
        }
        val rule = if (stamp.account != ref.account) "L1" else "L3"
        val entry = QuarantineEntry(slot, stamp.kind(), ref.account.kind(), rule, nowEpochMs, entries, raw.encodeToByteArray().size)
        val index = loadIndex()
        val indexed = index?.plus(copyKey to entry)
        if (indexed == null || !saveIndexConfirmed(indexed)) {
            log.e { "[WatchState] quarantine copy of slot $slot is not indexed: an orphan, kept until the account erase" }
        } else {
            evictOldest(slot, indexed, copyKey, nowEpochMs)
        }
        // Re-read before removing: a write that landed since the copy keeps the live file and holds the
        // slot. Nothing excludes one after this re-read (best-effort, O1b's drain; triage r8 P2 #1).
        faultForTest("beforeRemove")
        if (WatchProgressStorage.loadKey(liveKey) != raw) {
            log.e { "[WatchState] slot $slot changed after its quarantine copy; the live file stays and the slot is held" }
            return false
        }
        WatchProgressStorage.removeKey(liveKey)
        log.i { "[WatchState] quarantined slot=$slot ($rule, stamp ${entry.stamp})" }
        return true
    }

    /**
     * Past [MAX_PER_SLOT] counted copies of [slot] (known slot only): the oldest other than [newKey]
     * go, one at a time, until the slot is back at the bound, after the new one is indexed; an entry
     * is dropped only once its file is gone, and the first failure stops (Codex r8 P3).
     */
    private fun evictOldest(slot: Int, index: Map<String, QuarantineEntry>, newKey: String, nowEpochMs: Long) {
        val counted = index.filter { it.value.slot == slot }
        if (counted.size <= MAX_PER_SLOT) return
        val (oldKey, old) = counted.entries.filter { it.key != newKey }.minBy { it.value.writtenAt }
        if (!faultForTest("evictRemove")) WatchProgressStorage.removeKey(oldKey)
        if (WatchProgressStorage.loadKey(oldKey) != null) {
            log.e { "[WatchState] quarantine bound: slot $slot's oldest copy could not be removed; it stays indexed" }
            return
        }
        log.e { "[WatchState] quarantine bound: slot $slot's oldest copy evicted (stamp ${old.stamp}, ${(nowEpochMs - old.writtenAt) / 86_400_000} d, ${old.entries} entries)" }
        val rest = index - oldKey
        if (!write("evictIndex", INDEX_KEY, json.encodeToString(rest))) {
            log.e { "[WatchState] quarantine bound: slot $slot's index save failed; eviction stops (a stale entry stays)" }
            return
        }
        evictOldest(slot, rest, newKey, nowEpochMs)
    }

    /** Deletes indexed copies older than 30 days; never runs on an unreadable index. */
    fun sweep(nowEpochMs: Long) {
        val index = loadIndex() ?: return
        val expired = index.filterValues { nowEpochMs - it.writtenAt > MAX_AGE_MS }.keys
        if (expired.isEmpty()) return
        expired.forEach(WatchProgressStorage::removeKey)
        saveIndex(index - expired)
        log.i { "[WatchState] quarantine sweep removed ${expired.size} file(s)" }
    }

    /** Absent: empty. Present: this format, or the tip's `Map<String, Long>` migrated; null when unreadable. */
    private fun loadIndex(): Map<String, QuarantineEntry>? {
        val raw = WatchProgressStorage.loadKey(INDEX_KEY) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, QuarantineEntry>>(raw) }.getOrNull()
            ?: runCatching { json.decodeFromString<Map<String, Long>>(raw).mapValues { QuarantineEntry(writtenAt = it.value) } }.getOrNull()
            ?: null.also { log.e { "[WatchState] quarantine index unreadable: not rewritten, no sweep or eviction" } }
    }

    private fun saveIndexConfirmed(index: Map<String, QuarantineEntry>): Boolean {
        val raw = json.encodeToString(index)
        return write("index", INDEX_KEY, raw) && readBack("indexReadBack", INDEX_KEY) == raw
    }

    private fun saveIndex(index: Map<String, QuarantineEntry>) {
        if (index.isEmpty()) WatchProgressStorage.removeKey(INDEX_KEY) else WatchProgressStorage.saveKey(INDEX_KEY, json.encodeToString(index))
    }

    private fun write(step: String, key: String, raw: String): Boolean = !faultForTest(step) && WatchProgressStorage.saveKey(key, raw)

    private fun readBack(step: String, key: String): String? = if (faultForTest(step)) null else WatchProgressStorage.loadKey(key)

    private fun FileStamp.kind(): String = "${account.kind()}/${if (incarnation is Incarnation.Server) "server" else "guest"}"

    private fun AccountKey.kind(): String = when (this) {
        AccountKey.None -> "none"
        is AccountKey.Guest -> "guest"
        is AccountKey.Account -> "account"
    }
}
