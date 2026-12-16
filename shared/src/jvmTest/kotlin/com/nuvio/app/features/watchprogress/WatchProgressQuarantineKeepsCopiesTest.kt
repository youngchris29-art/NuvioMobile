package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Waits on the spec's design note: quarantine keying changes with it (spec 2.10, one copy per stamp).
 *
 * Two live files carrying the same stamp, quarantined one after the other, must both stay recoverable.
 * Today the key is derived from the stamp alone, so the second overwrites the first (EXPECTED RED).
 */
class WatchProgressQuarantineKeepsCopiesTest {
    private val slot = 1
    private val indexKey = "watch_progress_quarantine_index" // WatchProgressQuarantine.INDEX_KEY (private)
    private val json = Json { ignoreUnknownKeys = true }
    private val stamp = FileStamp(AccountKey.Guest("guest-quarantine-copies"), Incarnation.Guest)

    private fun index(): Map<String, Long> =
        WatchProgressStorage.loadKey(indexKey)
            ?.let { raw -> runCatching { json.decodeFromString(MapSerializer(String.serializer(), Long.serializer()), raw) }.getOrNull() }
            .orEmpty()

    private fun clear() {
        index().keys.forEach(WatchProgressStorage::removeKey)
        WatchProgressStorage.removeKey(WatchProgressQuarantine.key(slot, stamp))
        WatchProgressStorage.removeKey(indexKey)
        WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
    }

    @BeforeTest fun setUp() = clear()
    @AfterTest fun tearDown() = clear()

    @Test
    fun twoQuarantinesOfTheSameStampKeepBothCopies() {
        val x = "ENTRIES-X-first-file"
        val y = "ENTRIES-Y-second-file"
        WatchProgressStorage.saveKey(watchProgressPayloadKey(slot), x)
        WatchProgressQuarantine.quarantine(slot, stamp, 1_000L)
        WatchProgressStorage.saveKey(watchProgressPayloadKey(slot), y)
        WatchProgressQuarantine.quarantine(slot, stamp, 2_000L)

        val keys = index().keys
        val stored = keys.mapNotNull(WatchProgressStorage::loadKey)
        assertTrue(WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)) == null, "the live file was not removed")
        assertEquals(2, keys.size, "the index lists ${keys.size} quarantine key(s) for two quarantined files of one stamp; stored copies=${stored.size}")
        assertTrue(x in stored, "the first file's entries (X) are no longer recoverable: the second quarantine overwrote them")
        assertTrue(y in stored, "the second file's entries (Y) are not recoverable")
    }
}
