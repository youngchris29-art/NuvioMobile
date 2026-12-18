package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.storage.jvmSharedPreferences
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B-T3 (O1b D2): the watched store's [PayloadQuarantine] instance. Its copies and index live in the
 * watched store (own index key, own keys), never in the progress store's; phase A copies and
 * confirms and removes nothing; phase B removes the live file only when it is unchanged.
 */
class WatchedQuarantineTest {
    private val indexKey = "watched_quarantine_index"
    private val json = Json { ignoreUnknownKeys = true }
    private val stampA = FileStamp(AccountKey.Account("wq-account-a"), Incarnation.Server("wq-srv-a"))
    private val refB = ProfileRef(AccountKey.Account("wq-account-b"), 1, Incarnation.Server("wq-srv-b"))

    private fun erase() {
        jvmSharedPreferences(AccountDataStores.all.first { it.name == "WatchedStorage" }.androidPreferences!!).edit().clear().apply()
        jvmSharedPreferences(AccountDataStores.all.first { it.name == "WatchProgressStorage" }.androidPreferences!!).edit().clear().apply()
    }

    @BeforeTest fun setUp() {
        WatchedQuarantine.faultForTest = { false }
        erase()
    }

    @AfterTest fun tearDown() {
        WatchedQuarantine.faultForTest = { false }
        erase()
    }

    private fun live(slot: Int) = WatchedStorage.loadKey(watchedPayloadKey(slot))
    private fun saveLive(slot: Int, raw: String) = assertTrue(WatchedStorage.saveKey(watchedPayloadKey(slot), raw))
    private fun index(): Map<String, QuarantineEntry> =
        WatchedStorage.loadKey(indexKey)?.let { json.decodeFromString<Map<String, QuarantineEntry>>(it) }.orEmpty()

    @Test
    fun aCopyLivesInTheWatchedStoreWithItsOwnIndex() {
        saveLive(1, "WATCHED-A")
        assertTrue(WatchedQuarantine.quarantine(1, stampA, refB, 4, 1_000))
        val copyKey = WatchedQuarantine.key(1, stampA) + "-1000"
        assertTrue(copyKey.startsWith("watched_payload_1.q-"))
        assertNull(live(1))
        assertEquals("WATCHED-A", WatchedStorage.loadKey(copyKey))
        assertEquals(setOf(copyKey), index().keys)
        assertEquals("L1", index().getValue(copyKey).rule)
        assertNull(WatchProgressStorage.loadKey(copyKey), "nothing lands in the progress store")
        assertNull(WatchProgressStorage.loadKey(indexKey), "the progress store has no watched index")
        assertNull(WatchProgressStorage.loadKey("watch_progress_quarantine_index"), "and the progress index is untouched")
    }

    @Test
    fun phaseAWithoutPhaseB_leavesTheLiveFile() {
        saveLive(1, "WATCHED-A")
        val copy = assertNotNull(WatchedQuarantine.copyAndConfirm(1, stampA, refB, 4, 1_000))
        assertEquals("WATCHED-A", live(1))
        assertEquals("WATCHED-A", WatchedStorage.loadKey(WatchedQuarantine.key(1, stampA) + "-1000"))
        assertEquals(1, index().size)
        assertTrue(WatchedQuarantine.removeIfUnchanged(copy))
        assertNull(live(1))
    }

    @Test
    fun phaseBWithAChangedLiveFile_removesNothing() {
        saveLive(1, "WATCHED-A")
        val copy = assertNotNull(WatchedQuarantine.copyAndConfirm(1, stampA, refB, 4, 1_000))
        saveLive(1, "WATCHED-A-AND-A-NEW-WRITE")
        assertFalse(WatchedQuarantine.removeIfUnchanged(copy))
        assertEquals("WATCHED-A-AND-A-NEW-WRITE", live(1))
    }

    @Test
    fun anAbsentLiveFile_isNothingToQuarantine() {
        val copy = assertNotNull(WatchedQuarantine.copyAndConfirm(1, stampA, refB, null, 1_000))
        assertNull(copy.raw)
        assertTrue(WatchedQuarantine.removeIfUnchanged(copy))
        assertTrue(index().isEmpty())
    }

    @Test
    fun aFailedCopy_leavesTheLiveFileAndReturnsNull() {
        saveLive(1, "WATCHED-A")
        WatchedQuarantine.faultForTest = { it == "readBack" }
        assertNull(WatchedQuarantine.copyAndConfirm(1, stampA, refB, 4, 1_000))
        assertEquals("WATCHED-A", live(1))
        assertTrue(index().isEmpty())
    }

    @Test
    fun theBoundAndTheSweepApplyToTheWatchedIndex() {
        repeat(WatchedQuarantine.MAX_PER_SLOT + 2) { i ->
            saveLive(1, "WATCHED-$i")
            assertTrue(WatchedQuarantine.quarantine(1, stampA, refB, 1, 1_000L + i))
        }
        assertEquals(WatchedQuarantine.MAX_PER_SLOT, index().size)
        assertNull(WatchedStorage.loadKey(WatchedQuarantine.key(1, stampA) + "-1000"), "the oldest copy is gone")
        WatchedQuarantine.sweep(1_000L + WatchedQuarantine.MAX_AGE_MS + 5)
        assertTrue(index().size < WatchedQuarantine.MAX_PER_SLOT)
        assertNull(WatchedStorage.loadKey(WatchedQuarantine.key(1, stampA) + "-1002"), "a swept copy is removed from the watched store")
        assertTrue(WatchedStorage.loadKey(WatchedQuarantine.key(1, stampA) + "-1017") != null, "a copy inside 30 days stays")
    }

    @Test
    fun aLegacyShapedIndexIsNotMigratedForTheWatchedStore() {
        WatchedStorage.saveKey(indexKey, """{"old":100}""")
        saveLive(1, "WATCHED-A")
        assertTrue(WatchedQuarantine.quarantine(1, stampA, refB, 1, 2_000))
        assertEquals("""{"old":100}""", WatchedStorage.loadKey(indexKey), "an unreadable index is not rewritten")
        assertNull(live(1))
    }
}
