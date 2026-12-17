package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.storage.jvmSharedPreferences
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T66 (ownership spec r8, 2.10 "Quarantine" and the publish-window note, section 4): a quarantine
 * copies the live file to a key never used before, reads the copy back, indexes it and only then
 * removes the live file. Runs against the real [WatchProgressStorage] and the real
 * [WatchProgressQuarantine]; `faultForTest` makes one step fail at a time.
 */
class WatchProgressQuarantineKeepsCopiesTest {
    private val indexKey = "watch_progress_quarantine_index" // WatchProgressQuarantine.INDEX_KEY (private)
    private val json = Json { ignoreUnknownKeys = true }

    private val stampA = FileStamp(AccountKey.Account("t66-account-a"), Incarnation.Server("t66-srv-a"))
    private val refB = ProfileRef(AccountKey.Account("t66-account-b"), 1, Incarnation.Server("t66-srv-b"))

    private fun prefs() = jvmSharedPreferences(
        AccountDataStores.all.first { it.name == "WatchProgressStorage" }.androidPreferences!!,
    )

    /** The JVM stand-in for the account erase: the Android cleaner clears the whole preferences file. */
    private fun accountErase() {
        prefs().edit().clear().apply()
    }

    @BeforeTest fun setUp() {
        WatchProgressQuarantine.faultForTest = { false }
        accountErase()
    }

    @AfterTest fun tearDown() {
        WatchProgressQuarantine.faultForTest = { false }
        accountErase()
    }

    private fun fail(tag: String, text: String) = "[T66 $tag] $text"

    private fun liveKey(slot: Int) = watchProgressPayloadKey(slot)
    private fun live(slot: Int) = WatchProgressStorage.loadKey(liveKey(slot))
    private fun saveLive(slot: Int, raw: String) = assertTrue(WatchProgressStorage.saveKey(liveKey(slot), raw), "test setup: saving the live file")

    private fun copyKey(slot: Int, stamp: FileStamp, now: Long, n: Int = 0) =
        WatchProgressQuarantine.key(slot, stamp) + "-$now" + if (n == 0) "" else "-$n"

    private fun rawIndex(): String? = WatchProgressStorage.loadKey(indexKey)
    private fun index(): Map<String, QuarantineEntry> =
        rawIndex()?.let { json.decodeFromString<Map<String, QuarantineEntry>>(it) }.orEmpty()

    private fun fault(step: String) {
        WatchProgressQuarantine.faultForTest = { it == step }
    }

    private fun quarantine(
        slot: Int,
        raw: String,
        now: Long,
        stamp: FileStamp = stampA,
        ref: ProfileRef = refB.copy(slot = slot),
        entries: Int? = 3,
    ): Boolean {
        saveLive(slot, raw)
        return WatchProgressQuarantine.quarantine(slot, stamp, ref, entries, now)
    }

    private fun seedLegacy(vararg legacy: Triple<String, String, Long>) {
        legacy.forEach { (key, raw, _) -> assertTrue(WatchProgressStorage.saveKey(key, raw)) }
        val map = legacy.associate { it.first to it.third }
        assertTrue(WatchProgressStorage.saveKey(indexKey, json.encodeToString(MapSerializer(String.serializer(), Long.serializer()), map)))
    }

    // ---------------------------------------------------------------------------------------- a

    @Test
    fun a_twoQuarantinesOfTheSameStampKeepBothCopiesUnderDistinctKeys() {
        val raws = listOf("ENTRIES-X-first-file", "ENTRIES-Y-second-file", "ENTRIES-Z-same-ms", "ENTRIES-W-same-ms-again")
        val nows = listOf(1_000L, 2_000L, 2_000L, 2_000L)
        val expected = listOf(copyKey(1, stampA, 1_000), copyKey(1, stampA, 2_000), copyKey(1, stampA, 2_000, 1), copyKey(1, stampA, 2_000, 2))
        raws.indices.forEach { i ->
            assertTrue(quarantine(1, raws[i], nows[i]), fail("a", "quarantine #$i returned false"))
            assertNull(live(1), fail("a", "the live file was not removed after quarantine #$i"))
        }
        assertEquals(4, expected.toSet().size, fail("a", "test setup: expected keys must be distinct"))
        expected.forEachIndexed { i, key ->
            assertEquals(raws[i], WatchProgressStorage.loadKey(key), fail("a", "copy #$i is not on disk under $key with its original bytes (overwritten?)"))
        }
        assertEquals(expected.toSet(), index().keys, fail("a", "the index must list exactly the four copies"))
    }

    // ---------------------------------------------------------------------------------------- b

    private fun copyFailureLeavesTheLiveFile(step: String) {
        val firstRaw = "FIRST-GOOD-COPY"
        assertTrue(quarantine(1, firstRaw, 1_000), fail("b/$step", "setup quarantine failed"))
        val indexBefore = rawIndex()
        assertNotNull(indexBefore)
        val raw = "SECOND-FILE-BYTES"
        saveLive(1, raw)
        fault(step)
        val result = WatchProgressQuarantine.quarantine(1, stampA, refB, 3, 2_000)
        assertFalse(result, fail("b/$step", "a failed copy must return false"))
        assertEquals(raw, live(1), fail("b/$step", "the live file must stay byte-identical"))
        assertEquals(indexBefore, rawIndex(), fail("b/$step", "no new index entry: the index must be byte-identical"))
        val newKey = copyKey(1, stampA, 2_000)
        assertFalse(newKey in index().keys, fail("b/$step", "the failed copy must not be indexed"))
        // "copy": the copy never reached the disk. "readBack": the copy was written but unconfirmed, so it is removed again
        // (best-effort): no unindexed bad copy is left under this base or any collision suffix of it.
        assertNull(WatchProgressStorage.loadKey(newKey), fail("b/$step", "no copy may be left on disk after a failed copy ($step)"))
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 2_000, 1)), fail("b/$step", "no suffixed copy may be left on disk after a failed copy ($step)"))
        assertEquals(firstRaw, WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("b/$step", "the earlier copy is untouched"))
    }

    @Test fun b_copySaveFailureReturnsFalseAndLeavesTheLiveFile() = copyFailureLeavesTheLiveFile("copy")

    @Test fun b_readBackMismatchReturnsFalseAndLeavesTheLiveFile() = copyFailureLeavesTheLiveFile("readBack")

    @Test
    fun b_noLiveFileIsATrivialSuccessThatWritesNothing() {
        assertTrue(WatchProgressQuarantine.quarantine(1, stampA, refB, null, 1_000), fail("b", "an absent live file returns true"))
        assertNull(rawIndex(), fail("b", "nothing is indexed for an absent live file"))
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("b", "nothing is copied for an absent live file"))
    }

    // ---------------------------------------------------------------------------------------- c

    private fun indexFailureKeepsAnOrphanThatTheEraseRemoves(step: String) {
        val raw = "ORPHAN-FILE-BYTES"
        saveLive(1, raw)
        fault(step)
        val result = WatchProgressQuarantine.quarantine(1, stampA, refB, 3, 1_000)
        assertTrue(result, fail("c/$step", "an index failure still returns true: the copy is safe"))
        assertEquals(raw, WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("c/$step", "the copy must be on disk"))
        assertNull(live(1), fail("c/$step", "the live file must be removed"))
        // "index": the write never happened, so the copy is an orphan outside the index. "indexReadBack":
        // the write happened and only the confirmation failed, so the on-disk index may list it.
        if (step == "index") assertNull(rawIndex(), fail("c/$step", "the failed index save left no index"))
        WatchProgressQuarantine.faultForTest = { false }

        accountErase()
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("c/$step", "the account erase left the orphan copy"))
        assertNull(rawIndex(), fail("c/$step", "the account erase left the index key"))
        assertNull(live(1), fail("c/$step", "the account erase left the live file"))
    }

    @Test fun c_indexSaveFailureKeepsAnOrphanCopyThatTheAccountEraseRemoves() = indexFailureKeepsAnOrphanThatTheEraseRemoves("index")

    @Test fun c_indexReadBackMismatchKeepsTheCopyAndTheAccountEraseRemovesIt() = indexFailureKeepsAnOrphanThatTheEraseRemoves("indexReadBack")

    // ---------------------------------------------------------------------------------------- d

    private val legacyKey = "watch_progress_payload_1.q-legacyhash-100"

    /** Legacy entry (tip format), two slot-2 copies, then 16 slot-1 copies written at 1001..1016. */
    private fun buildSixteen() {
        accountErase()
        seedLegacy(Triple(legacyKey, "LEGACY-BYTES", 100L))
        assertTrue(quarantine(2, "s2-a", 500))
        assertTrue(quarantine(2, "s2-b", 501))
        (1..16).forEach { i -> assertTrue(quarantine(1, "s1-$i", 1_000L + i), fail("d", "setup copy $i")) }
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d", "setup: 16 slot-1 entries"))
        assertEquals(19, index().size, fail("d", "setup: 16 + 2 + legacy"))
    }

    private val oldestKey get() = copyKey(1, stampA, 1_001)
    private val newKey get() = copyKey(1, stampA, 2_000)

    private fun assertOthersUntouched(tag: String) {
        (2..16).forEach { i ->
            assertEquals("s1-$i", WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000L + i)), fail(tag, "slot-1 copy $i must be kept"))
            assertTrue(copyKey(1, stampA, 1_000L + i) in index().keys, fail(tag, "slot-1 index entry $i must be kept"))
        }
        assertEquals("s2-a", WatchProgressStorage.loadKey(copyKey(2, stampA, 500)), fail(tag, "slot-2 copy a must be kept"))
        assertEquals("s2-b", WatchProgressStorage.loadKey(copyKey(2, stampA, 501)), fail(tag, "slot-2 copy b must be kept"))
        assertEquals("LEGACY-BYTES", WatchProgressStorage.loadKey(legacyKey), fail(tag, "the legacy copy must be kept"))
        assertTrue(legacyKey in index().keys, fail(tag, "the legacy entry must be kept"))
    }

    @Test
    fun d_theSeventeenthCopyOfASlotEvictsOnlyThatSlotsOldest() {
        buildSixteen()
        assertTrue(quarantine(1, "s1-17", 2_000), fail("d", "the 17th quarantine returned false"))
        assertNull(WatchProgressStorage.loadKey(oldestKey), fail("d", "the oldest slot-1 copy's file must be removed"))
        assertFalse(oldestKey in index().keys, fail("d", "the oldest slot-1 entry must be dropped"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(newKey), fail("d", "the new copy must be kept"))
        assertTrue(newKey in index().keys, fail("d", "the new copy must be indexed"))
        assertOthersUntouched("d")
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d", "16 slot-1 entries remain"))
        assertEquals(19, index().size, fail("d", "index size after the eviction"))
        assertNull(live(1), fail("d", "the live file must be removed"))
    }

    private fun seventeenthWithFault(step: String): Boolean {
        buildSixteen()
        saveLive(1, "s1-17")
        fault(step)
        return WatchProgressQuarantine.quarantine(1, stampA, refB, 17, 2_000)
    }

    private fun assertNothingEvicted(tag: String) {
        assertEquals("s1-1", WatchProgressStorage.loadKey(oldestKey), fail(tag, "the oldest copy's file must still exist"))
        assertTrue(oldestKey in index().keys, fail(tag, "the oldest entry must still be indexed"))
        assertOthersUntouched(tag)
    }

    @Test
    fun d_copyFaultOnTheSeventeenthEvictsNothingAndKeepsTheLiveFile() {
        val before = run { buildSixteen(); rawIndex() }
        saveLive(1, "s1-17")
        fault("copy")
        assertFalse(WatchProgressQuarantine.quarantine(1, stampA, refB, 17, 2_000), fail("d/copy", "must return false"))
        assertEquals("s1-17", live(1), fail("d/copy", "the live file stays"))
        assertEquals(before, rawIndex(), fail("d/copy", "the index is untouched"))
        assertNull(WatchProgressStorage.loadKey(newKey), fail("d/copy", "no copy written"))
        assertNothingEvicted("d/copy")
    }

    @Test
    fun d_readBackFaultOnTheSeventeenthEvictsNothingAndKeepsTheLiveFile() {
        val before = run { buildSixteen(); rawIndex() }
        saveLive(1, "s1-17")
        fault("readBack")
        assertFalse(WatchProgressQuarantine.quarantine(1, stampA, refB, 17, 2_000), fail("d/readBack", "must return false"))
        assertEquals("s1-17", live(1), fail("d/readBack", "the live file stays"))
        assertEquals(before, rawIndex(), fail("d/readBack", "the index is untouched"))
        assertFalse(newKey in index().keys, fail("d/readBack", "the unconfirmed copy is not indexed"))
        assertNull(WatchProgressStorage.loadKey(newKey), fail("d/readBack", "the unconfirmed copy is removed again, no unindexed bad copy is left"))
        assertNothingEvicted("d/readBack")
    }

    @Test
    fun d_indexFaultOnTheSeventeenthEvictsNothingAndLeavesAnOrphan() {
        assertTrue(seventeenthWithFault("index"), fail("d/index", "must return true"))
        assertNull(live(1), fail("d/index", "the live file is removed"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(newKey), fail("d/index", "the new copy is an orphan on disk"))
        assertFalse(newKey in index().keys, fail("d/index", "the orphan is not indexed"))
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d/index", "the 16 old entries are intact"))
        assertNothingEvicted("d/index")
    }

    @Test
    fun d_indexReadBackFaultOnTheSeventeenthEvictsNothing() {
        assertTrue(seventeenthWithFault("indexReadBack"), fail("d/indexReadBack", "must return true"))
        assertNull(live(1), fail("d/indexReadBack", "the live file is removed"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(newKey), fail("d/indexReadBack", "the new copy is on disk"))
        assertNothingEvicted("d/indexReadBack")
    }

    @Test
    fun d_evictRemoveFaultKeepsTheOldestFileAndItsIndexEntryNoOrphan() {
        // P3 #5: an eviction drops the index entry only once the file is confirmed gone.
        assertTrue(seventeenthWithFault("evictRemove"), fail("d/evictRemove", "must return true: the new copy is safe"))
        assertNull(live(1), fail("d/evictRemove", "the live file is removed"))
        assertEquals("s1-1", WatchProgressStorage.loadKey(oldestKey), fail("d/evictRemove", "the oldest copy's file stays (the remove was skipped)"))
        assertTrue(oldestKey in index().keys, fail("d/evictRemove", "its index entry stays: a file still on disk is never left unindexed (orphan)"))
        assertTrue(newKey in index().keys, fail("d/evictRemove", "the new copy is indexed"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(newKey), fail("d/evictRemove", "the new copy is on disk"))
        (2..16).forEach { i -> assertEquals("s1-$i", WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000L + i)), fail("d/evictRemove", "copy $i kept")) }
        assertEquals("LEGACY-BYTES", WatchProgressStorage.loadKey(legacyKey), fail("d/evictRemove", "legacy kept"))
    }

    @Test
    fun d_evictIndexFaultLeavesAStaleEntryThatTheNextEvictionDropsWithoutError() {
        assertTrue(seventeenthWithFault("evictIndex"), fail("d/evictIndex", "must return true"))
        assertNull(WatchProgressStorage.loadKey(oldestKey), fail("d/evictIndex", "the oldest file is gone"))
        assertTrue(oldestKey in index().keys, fail("d/evictIndex", "its index entry stays (stale)"))
        WatchProgressQuarantine.faultForTest = { false }
        // The next eviction picks the stale entry (smallest writtenAt); removing an absent file is not an error.
        assertTrue(quarantine(1, "s1-18", 2_001), fail("d/evictIndex", "the next quarantine must succeed"))
        assertFalse(oldestKey in index().keys, fail("d/evictIndex", "the next eviction drops the stale entry"))
        assertEquals("s1-18", WatchProgressStorage.loadKey(copyKey(1, stampA, 2_001)), fail("d/evictIndex", "the new copy is kept"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(newKey), fail("d/evictIndex", "the previous new copy is kept"))
    }

    @Test
    fun d_evictIndexFaultStaleEntryIsDroppedByTheNextSweepWithoutError() {
        assertTrue(seventeenthWithFault("evictIndex"), fail("d/evictIndex+sweep", "must return true"))
        WatchProgressQuarantine.faultForTest = { false }
        WatchProgressQuarantine.sweep(1_001L + WatchProgressQuarantine.MAX_AGE_MS + 1)
        assertFalse(oldestKey in index().keys, fail("d/evictIndex+sweep", "the sweep drops the stale entry"))
        assertTrue(copyKey(1, stampA, 1_002) in index().keys, fail("d/evictIndex+sweep", "a copy written one ms later is not yet expired"))
    }

    /**
     * P2 #1: a write landing between the copy and the re-read. The "beforeRemove" seam writes a newer payload to the live key;
     * the quarantine re-reads the live key, sees different bytes, keeps the live file and returns false.
     *
     * This proves only the window up to the re-read. A write that lands after the re-read and before the removal is the
     * best-effort remainder (O1b); no test claims that window is closed.
     */
    @Test
    fun d_aWriteLandingBeforeTheReReadKeepsTheLiveFileAndTheCopy() {
        val older = "OLDER-BYTES-COPIED"
        val newer = "NEWER-BYTES-LANDED-LATE"
        saveLive(1, older)
        WatchProgressQuarantine.faultForTest = { step ->
            if (step == "beforeRemove") WatchProgressStorage.saveKey(liveKey(1), newer)
            false
        }
        val result = WatchProgressQuarantine.quarantine(1, stampA, refB, 3, 1_000)
        assertFalse(result, fail("d/beforeRemove", "a write between the copy and the removal must return false (the owner holds the slot)"))
        assertEquals(newer, live(1), fail("d/beforeRemove", "the live file must hold the NEWER bytes, never be removed"))
        assertEquals(older, WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("d/beforeRemove", "the copy with the older bytes stays on disk"))
        assertTrue(copyKey(1, stampA, 1_000) in index().keys, fail("d/beforeRemove", "the copy stays indexed"))
    }

    /** P2 #2: a clock that moved back must not make the copy just written the eviction candidate. */
    @Test
    fun d_aBackwardsClockNeverEvictsTheCopyJustWritten() {
        accountErase()
        (0 until 16).forEach { i -> assertTrue(quarantine(1, "s1-$i", 10_000L + i * 1_000L), fail("d/backwards", "setup copy $i")) }
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d/backwards", "setup: 16 slot-1 entries"))
        val earliest = copyKey(1, stampA, 5_000)
        assertTrue(quarantine(1, "s1-new", 5_000), fail("d/backwards", "the 17th quarantine at an earlier clock returned false"))
        assertEquals("s1-new", WatchProgressStorage.loadKey(earliest), fail("d/backwards", "the new copy's file was evicted by a backwards clock"))
        assertTrue(earliest in index().keys, fail("d/backwards", "the new copy's index entry was evicted by a backwards clock"))
        val oldestOther = copyKey(1, stampA, 10_000)
        assertNull(WatchProgressStorage.loadKey(oldestOther), fail("d/backwards", "the oldest OTHER copy's file must be evicted"))
        assertFalse(oldestOther in index().keys, fail("d/backwards", "the oldest OTHER copy's entry must be dropped"))
        (1 until 16).forEach { i -> assertEquals("s1-$i", WatchProgressStorage.loadKey(copyKey(1, stampA, 10_000L + i * 1_000L)), fail("d/backwards", "copy $i must be kept")) }
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d/backwards", "16 slot-1 entries remain"))
        assertNull(live(1), fail("d/backwards", "the live file is removed, and only after the eviction"))
    }

    /** P2 #2, tie: the new copy's writtenAt equals the minimum; the other copy at that minimum goes, the new one stays. */
    @Test
    fun d_aTieWithTheOldestNeverEvictsTheCopyJustWritten() {
        accountErase()
        (0 until 16).forEach { i -> assertTrue(quarantine(1, "s1-$i", 10_000L + i * 1_000L), fail("d/tie", "setup copy $i")) }
        val tied = copyKey(1, stampA, 10_000, 1) // 10_000 is taken, so the new copy gets the -1 suffix
        assertTrue(quarantine(1, "s1-new", 10_000), fail("d/tie", "the 17th quarantine returned false"))
        assertEquals("s1-new", WatchProgressStorage.loadKey(tied), fail("d/tie", "the tied new copy's file was evicted"))
        assertTrue(tied in index().keys, fail("d/tie", "the tied new copy's entry was evicted"))
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 10_000)), fail("d/tie", "the other copy at the minimum must be evicted"))
        assertFalse(copyKey(1, stampA, 10_000) in index().keys, fail("d/tie", "the other copy's entry at the minimum must be dropped"))
        assertEquals(16, index().values.count { it.slot == 1 }, fail("d/tie", "16 slot-1 entries remain"))
        assertNull(live(1), fail("d/tie", "the live file is removed"))
    }

    /**
     * Codex r8 P3: a transient eviction failure must not leave the slot over the bound forever. The next quarantine
     * evicts every counted copy past MAX_PER_SLOT (oldest first, never the new one), not just one.
     */
    @Test
    fun k_theBoundRecoversAfterATransientEvictionFailure() {
        accountErase()
        (0 until 16).forEach { i -> assertTrue(quarantine(1, "s1-$i", 10_000L + i * 1_000L), fail("k/recover", "setup copy $i returned false")) }
        assertEquals(16, index().values.count { it.slot == 1 }, fail("k/recover", "setup: 16 slot-1 entries"))

        val oldest = copyKey(1, stampA, 10_000)
        val secondOldest = copyKey(1, stampA, 11_000)
        val seventeenth = copyKey(1, stampA, 40_000)
        val eighteenth = copyKey(1, stampA, 41_000)

        // The 17th quarantine: the eviction's file removal fails, so the oldest copy and its entry stay.
        fault("evictRemove")
        assertTrue(quarantine(1, "s1-17", 40_000), fail("k/recover", "the 17th quarantine must return true: the new copy is safe"))
        assertEquals(17, index().values.count { it.slot == 1 }, fail("k/recover", "a failed removal keeps its entry: 17 slot-1 entries"))
        assertEquals("s1-0", WatchProgressStorage.loadKey(oldest), fail("k/recover", "the oldest copy's file must still be on disk after the failed removal"))
        assertTrue(oldest in index().keys, fail("k/recover", "the oldest entry must still be indexed after the failed removal"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(seventeenth), fail("k/recover", "the 17th copy must be on disk"))

        // The fault clears; the 18th quarantine brings the slot back to the bound.
        WatchProgressQuarantine.faultForTest = { false }
        assertTrue(quarantine(1, "s1-18", 41_000), fail("k/recover", "the 18th quarantine must return true"))
        assertEquals(16, index().values.count { it.slot == 1 }, fail("k/recover", "the slot must be back to exactly 16 entries"))
        assertNull(WatchProgressStorage.loadKey(oldest), fail("k/recover", "the oldest copy's file must be evicted"))
        assertFalse(oldest in index().keys, fail("k/recover", "the oldest entry must be dropped"))
        assertNull(WatchProgressStorage.loadKey(secondOldest), fail("k/recover", "the second-oldest copy's file must be evicted"))
        assertFalse(secondOldest in index().keys, fail("k/recover", "the second-oldest entry must be dropped"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(seventeenth), fail("k/recover", "the 17th copy's file must be kept"))
        assertTrue(seventeenth in index().keys, fail("k/recover", "the 17th copy's entry must be kept"))
        assertEquals("s1-18", WatchProgressStorage.loadKey(eighteenth), fail("k/recover", "the 18th copy's file must be kept"))
        assertTrue(eighteenth in index().keys, fail("k/recover", "the 18th copy's entry must be kept"))
        assertNull(live(1), fail("k/recover", "the live file is removed"))
    }

    /**
     * Codex r8 P3 addition: an index save that fails after a confirmed removal stops the eviction loop. The oldest copy's file is
     * gone (step 3 ran) and its stale entry stays; the second-oldest copy is neither removed nor un-indexed. The "evictIndex"
     * fault goes through the same write() as a real saveKey failure.
     */
    @Test
    fun k_anIndexSaveFailureStopsTheEvictionLoop() {
        accountErase()
        (0 until 16).forEach { i -> assertTrue(quarantine(1, "s1-$i", 10_000L + i * 1_000L), fail("k/index-stop", "setup copy $i returned false")) }
        val oldest = copyKey(1, stampA, 10_000)
        val secondOldest = copyKey(1, stampA, 11_000)
        val seventeenth = copyKey(1, stampA, 40_000)
        val eighteenth = copyKey(1, stampA, 41_000)

        // 17 counted entries: the 17th quarantine's eviction removal fails, so the oldest stays.
        fault("evictRemove")
        assertTrue(quarantine(1, "s1-17", 40_000), fail("k/index-stop", "the 17th quarantine must return true"))
        assertEquals(17, index().values.count { it.slot == 1 }, fail("k/index-stop", "setup: 17 slot-1 entries"))

        // The 18th: removal works, the index save after it fails, so the loop must stop after one eviction.
        fault("evictIndex")
        assertTrue(quarantine(1, "s1-18", 41_000), fail("k/index-stop", "the 18th quarantine must return true: the new copy is safe"))

        assertNull(WatchProgressStorage.loadKey(oldest), fail("k/index-stop", "the oldest copy's file must be removed (step 3 ran)"))
        assertEquals("s1-1", WatchProgressStorage.loadKey(secondOldest), fail("k/index-stop", "the second-oldest copy's file must still be on disk: the loop stopped at the index failure"))
        assertTrue(secondOldest in index().keys, fail("k/index-stop", "the second-oldest entry must still be indexed"))
        assertEquals("s1-17", WatchProgressStorage.loadKey(seventeenth), fail("k/index-stop", "the 17th copy is kept"))
        assertEquals("s1-18", WatchProgressStorage.loadKey(eighteenth), fail("k/index-stop", "the 18th copy must be on disk"))
        assertNull(live(1), fail("k/index-stop", "the live file is removed"))
    }

    // ---------------------------------------------------------------------------------------- e

    @Test
    fun e_anUnreadableIndexIsNeverRewrittenSweptOrEvictedFrom() {
        val garbage = "{not json"
        assertTrue(WatchProgressStorage.saveKey(indexKey, garbage))
        assertTrue(quarantine(1, "FILE-UNDER-GARBAGE-INDEX", 1_000), fail("e", "the quarantine still returns true: the copy is safe"))
        assertEquals("FILE-UNDER-GARBAGE-INDEX", WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("e", "the copy is written (an orphan)"))
        assertNull(live(1), fail("e", "the live file is removed"))
        assertEquals(garbage, rawIndex(), fail("e", "the index stays byte-identical"))
        WatchProgressQuarantine.sweep(1_000L + 40L * 24 * 60 * 60 * 1000)
        assertEquals("FILE-UNDER-GARBAGE-INDEX", WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("e", "a sweep 40 days later removes nothing"))
        assertEquals(garbage, rawIndex(), fail("e", "the sweep leaves the index byte-identical"))
    }

    // ---------------------------------------------------------------------------------------- f

    @Test
    fun f_theTipsIndexFormatIsMigratedAndTheNewEntryIsComplete() {
        val oldKey = "watch_progress_payload_1.q-deadbeef-100"
        seedLegacy(Triple(oldKey, "OLD-COPY", 100L))
        assertTrue(quarantine(1, "NEW-FILE", 5_000, entries = 7), fail("f", "quarantine returned false"))
        val index = index() // decoding as Map<String, QuarantineEntry> must work
        assertEquals(QuarantineEntry(slot = null, stamp = "unknown", forRef = "unknown", rule = "unknown", writtenAt = 100L, entries = null, bytes = null), index[oldKey], fail("f", "the legacy entry must be migrated with unknown fields and its writtenAt"))
        assertEquals(
            QuarantineEntry(slot = 1, stamp = "account/server", forRef = "account", rule = "L1", writtenAt = 5_000L, entries = 7, bytes = "NEW-FILE".length),
            index[copyKey(1, stampA, 5_000)],
            fail("f", "the new entry must be complete"),
        )
        assertEquals(2, index.size, fail("f", "exactly the legacy and the new entry"))
        assertEquals("OLD-COPY", WatchProgressStorage.loadKey(oldKey), fail("f", "the legacy copy is untouched"))
    }

    // ---------------------------------------------------------------------------------------- g

    @Test
    fun g_aLegacyEntryIsNeverEvictedAndNeverCounted() {
        val oldKey = "watch_progress_payload_1.q-deadbeef-1"
        seedLegacy(Triple(oldKey, "OLD-COPY", 1L)) // the oldest writtenAt of all
        (1..17).forEach { i -> assertTrue(quarantine(1, "s1-$i", 1_000L + i), fail("g", "copy $i")) }
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 1_001)), fail("g", "exactly the oldest slot-1 copy is gone"))
        assertFalse(copyKey(1, stampA, 1_001) in index().keys, fail("g", "its entry is gone"))
        (2..17).forEach { i -> assertEquals("s1-$i", WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000L + i)), fail("g", "slot-1 copy $i kept")) }
        assertEquals("OLD-COPY", WatchProgressStorage.loadKey(oldKey), fail("g", "the legacy copy is kept"))
        assertTrue(oldKey in index().keys, fail("g", "the legacy entry is kept"))
        assertEquals(17, index().size, fail("g", "16 slot-1 entries plus the legacy one"))
    }

    // ---------------------------------------------------------------------------------------- h

    @Test
    fun h_sweepRemovesExactlyTheExpiredIndexedCopiesAndLegacyOnes() {
        val max = WatchProgressQuarantine.MAX_AGE_MS
        val now = 100L * 24 * 60 * 60 * 1000
        val legacyOld = "watch_progress_payload_1.q-aaaa-1"
        val legacyYoung = "watch_progress_payload_1.q-bbbb-2"
        seedLegacy(Triple(legacyOld, "L-OLD", now - max - 5), Triple(legacyYoung, "L-YOUNG", now - 5))
        assertTrue(quarantine(1, "N-OLD", now - max - 1), fail("h", "setup old"))
        assertTrue(quarantine(1, "N-EDGE", now - max), fail("h", "setup edge"))
        assertTrue(quarantine(2, "N-YOUNG", now - 1_000), fail("h", "setup young"))
        val orphan = "watch_progress_payload_1.q-cccc-orphan"
        assertTrue(WatchProgressStorage.saveKey(orphan, "ORPHAN")) // not indexed: the sweep cannot know it

        WatchProgressQuarantine.sweep(now)

        assertNull(WatchProgressStorage.loadKey(legacyOld), fail("h", "the expired legacy copy is removed"))
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, now - max - 1)), fail("h", "the expired copy is removed"))
        assertEquals("L-YOUNG", WatchProgressStorage.loadKey(legacyYoung), fail("h", "the young legacy copy stays"))
        assertEquals("N-EDGE", WatchProgressStorage.loadKey(copyKey(1, stampA, now - max)), fail("h", "a copy exactly 30 days old is not older than 30 days"))
        assertEquals("N-YOUNG", WatchProgressStorage.loadKey(copyKey(2, stampA, now - 1_000)), fail("h", "the young copy stays"))
        assertEquals("ORPHAN", WatchProgressStorage.loadKey(orphan), fail("h", "an unindexed key is not the sweep's to remove"))
        assertEquals(
            setOf(legacyYoung, copyKey(1, stampA, now - max), copyKey(2, stampA, now - 1_000)),
            index().keys,
            fail("h", "the index lists exactly the survivors"),
        )
    }

    @Test
    fun h_sweepOfEveryEntryRemovesTheIndexKey() {
        val now = 100L * 24 * 60 * 60 * 1000
        assertTrue(quarantine(1, "ONLY", 1_000))
        assertNotNull(rawIndex())
        WatchProgressQuarantine.sweep(now)
        assertNull(WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("h", "the copy is removed"))
        assertNull(rawIndex(), fail("h", "an empty index removes the index key"))
    }

    // ---------------------------------------------------------------------------------------- i

    @Test
    fun i_theRuleIsL1ForAnotherAccountAndL3ForAnotherIncarnationOfTheSame() {
        val sameAccountOldIncarnation = FileStamp(AccountKey.Account("t66-account-a"), Incarnation.Server("t66-srv-old"))
        val refSameAccount = ProfileRef(AccountKey.Account("t66-account-a"), 1, Incarnation.Server("t66-srv-new"))
        assertTrue(quarantine(1, "L3-FILE", 1_000, stamp = sameAccountOldIncarnation, ref = refSameAccount), fail("i", "L3 quarantine"))
        assertTrue(quarantine(1, "L1-FILE", 2_000, stamp = stampA, ref = refB), fail("i", "L1 quarantine"))
        val guestStamp = FileStamp(AccountKey.Guest("t66-guest"), Incarnation.Guest)
        val guestRef = ProfileRef(AccountKey.Guest("t66-other-guest"), 1, Incarnation.Guest)
        assertTrue(quarantine(1, "GUEST-FILE", 3_000, stamp = guestStamp, ref = guestRef), fail("i", "guest quarantine"))

        val l3 = assertNotNull(index()[copyKey(1, sameAccountOldIncarnation, 1_000)], fail("i", "L3 entry missing"))
        assertEquals("L3", l3.rule, fail("i", "same account, another incarnation is L3"))
        assertEquals("account/server", l3.stamp, fail("i", "L3 stamp kind"))
        assertEquals("account", l3.forRef, fail("i", "L3 forRef kind"))
        val l1 = assertNotNull(index()[copyKey(1, stampA, 2_000)], fail("i", "L1 entry missing"))
        assertEquals("L1", l1.rule, fail("i", "another account is L1"))
        assertEquals("account", l1.forRef, fail("i", "L1 forRef kind"))
        val guest = assertNotNull(index()[copyKey(1, guestStamp, 3_000)], fail("i", "guest entry missing"))
        assertEquals("L1", guest.rule, fail("i", "another guest account is L1"))
        assertEquals("guest/guest", guest.stamp, fail("i", "guest stamp kind"))
        assertEquals("guest", guest.forRef, fail("i", "guest forRef kind"))
    }

    // ---------------------------------------------------------------------------------------- j

    /** P3 #8: `bytes` in the index is the UTF-8 byte count, not the char count. */
    @Test
    fun j_theIndexedBytesAreTheUtf8ByteCountForMultiByteCharacters() {
        val raw = "{\"title\":\"caf\u00e9 \uD83C\uDFAC\"}"
        assertNotEquals(raw.length, raw.encodeToByteArray().size, "test setup: the payload must contain multi-byte characters")
        assertTrue(quarantine(1, raw, 1_000), fail("j", "quarantine returned false"))
        assertEquals(raw, WatchProgressStorage.loadKey(copyKey(1, stampA, 1_000)), fail("j", "the copy holds the original text"))
        assertEquals(raw.encodeToByteArray().size, index()[copyKey(1, stampA, 1_000)]?.bytes, fail("j", "bytes must be the UTF-8 byte count, not raw.length (${raw.length})"))
    }
}
