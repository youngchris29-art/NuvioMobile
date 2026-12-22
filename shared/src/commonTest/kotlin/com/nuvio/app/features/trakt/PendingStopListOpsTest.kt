package com.nuvio.app.features.trakt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O2 B1a (docs/batch-open-reports-spec-o2.md 2.5.5, 2.6.5, 2.6.9): [PendingStopListOps] over its domain.
 * Stored entries vary by stamp (the owner's, another, none) × item (the same, another) × id (the key's,
 * another, a shared id) × age (expired, live) × attempts (below, one below, at the maximum) × count
 * (below the cap, at it). Stamps, ids and items are made up.
 */
class PendingStopListOpsTest {
    private val now = 10_000_000L
    private val maxAge = 1_000L
    private val ageFor: (Float) -> Long = { maxAge }
    private val stamps = listOf("stamp-a", "stamp-b", null)

    private fun stop(
        id: String,
        item: String = "movie:tt-x:0",
        createdAtMs: Long = now - 10,
        stamp: String? = "stamp-a",
        attempts: Int = 0,
        progress: Float = 40f,
    ) = TraktPendingScrobbleStop(
        id = id,
        profileId = 1,
        itemKey = item,
        item = TraktPendingScrobbleItem(kind = TraktPendingScrobbleItem.KIND_MOVIE, imdb = "tt-x"),
        progress = progress,
        createdAtMs = createdAtMs,
        attempts = attempts,
        ownerStamp = stamp,
    )

    private fun written(write: PendingStopWrite): List<TraktPendingScrobbleStop> = assertIs<PendingStopWrite.Write>(write).entries

    // ── enqueue: beta.30's supersession, prune and cap, across stamps (2.5.4 finding 3) ──

    @Test
    fun enqueueSupersedesTheSameItemWhateverItsStampAndPrunesTheExpired() {
        for (stamp in stamps) for (sameItem in listOf(true, false)) for (expired in listOf(true, false)) {
            val old = stop("old", item = if (sameItem) "movie:tt-x:0" else "movie:tt-y:0", createdAtMs = if (expired) now - maxAge - 1 else now - 10, stamp = stamp)
            val entry = stop("new", createdAtMs = now)
            val list = written(PendingStopListOps.enqueue(listOf(old), entry, now, 10, ageFor))
            val kept = !sameItem && !expired
            assertEquals(if (kept) listOf(old, entry) else listOf(entry), list, "stamp=$stamp sameItem=$sameItem expired=$expired")
        }
    }

    @Test
    fun enqueueKeepsTheNewestTenAndCanEvictAnotherStampsEntry() {
        val stored = (0 until 10).map { i -> stop("s$i", item = "movie:tt-$i:0", createdAtMs = now - 100 + i, stamp = if (i == 0) "stamp-b" else "stamp-a") }
        val entry = stop("new", item = "movie:tt-new:0", createdAtMs = now)
        val list = written(PendingStopListOps.enqueue(stored, entry, now, 10, ageFor))
        assertEquals(10, list.size)
        assertFalse(list.any { it.id == "s0" }, "the oldest entry, another stamp's, is evicted at the cap as at beta.30")
        assertEquals(entry, list.last())
        val below = written(PendingStopListOps.enqueue(stored.drop(1), entry, now, 10, ageFor))
        assertEquals(10, below.size, "below the cap nothing is evicted")
    }

    @Test
    fun enqueueRefusesAClashingIdAndWritesNothing() {
        for (stamp in stamps) for (sameItem in listOf(true, false)) {
            val stored = listOf(stop("dup", item = if (sameItem) "movie:tt-x:0" else "movie:tt-y:0", stamp = stamp))
            assertEquals(PendingStopWrite.NoWrite, PendingStopListOps.enqueue(stored, stop("dup", createdAtMs = now), now, 10, ageFor), "stamp=$stamp sameItem=$sameItem")
        }
    }

    // ── acknowledge (R4, I10): exactly the one entry with that key and stamp ──

    @Test
    fun acknowledgeRemovesOnlyTheEntryWithThatKeyAndStamp() {
        val answered = stop("id-1", stamp = "stamp-a")
        for (stamp in stamps) for (sameId in listOf(true, false)) for (sameItem in listOf(true, false)) for (sameTime in listOf(true, false)) {
            val other = stop(
                id = if (sameId) "id-1" else "id-2",
                item = if (sameItem) answered.itemKey else "movie:tt-y:0",
                createdAtMs = if (sameTime) answered.createdAtMs else answered.createdAtMs - 5,
                stamp = stamp,
            )
            if (sameId && sameItem && sameTime) continue // equal keys: covered below
            val list = written(PendingStopListOps.acknowledge(listOf(other, answered), answered.key, "stamp-a"))
            assertEquals(listOf(other), list, "stamp=$stamp sameId=$sameId sameItem=$sameItem sameTime=$sameTime")
        }
    }

    @Test
    fun acknowledgeWritesNothingWhenTheStampOrKeyDiffers() {
        val stored = listOf(stop("id-1", stamp = "stamp-a"))
        assertEquals(PendingStopWrite.NoWrite, PendingStopListOps.acknowledge(stored, stored[0].key, "stamp-b"))
        assertEquals(PendingStopWrite.NoWrite, PendingStopListOps.acknowledge(stored, stored[0].key, null))
        assertEquals(PendingStopWrite.NoWrite, PendingStopListOps.acknowledge(stored, stored[0].key.copy(itemKey = "movie:tt-y:0"), "stamp-a"))
        val legacy = listOf(stop("id-1", stamp = null))
        assertEquals(emptyList(), written(PendingStopListOps.acknowledge(legacy, legacy[0].key, null)), "a legacy entry is acknowledged by its null stamp")
    }

    /** T-B27's list half: two entries share an id and a stamp, for different items; the second is answered. */
    @Test
    fun sharedIdAndStampRemovesOnlyTheAnsweredItem() {
        val first = stop("shared", item = "movie:tt-first:0", createdAtMs = now - 50)
        val second = stop("shared", item = "movie:tt-second:0", createdAtMs = now - 40)
        assertEquals(listOf(first), written(PendingStopListOps.acknowledge(listOf(first, second), second.key, "stamp-a")))
    }

    @Test
    fun twoEntriesEqualInKeyAndStampLoseOnlyOne() {
        val a = stop("same", progress = 30f)
        val b = stop("same", progress = 31f)
        assertEquals(listOf(b), written(PendingStopListOps.acknowledge(listOf(a, b), a.key, "stamp-a")))
    }

    // ── remove: by key ──

    @Test
    fun removeTakesOnlyTheEntryWithThatKey() {
        val a = stop("shared", item = "movie:tt-a:0")
        val b = stop("shared", item = "movie:tt-b:0")
        assertEquals(listOf(a), written(PendingStopListOps.remove(listOf(a, b), b.key)))
        assertEquals(PendingStopWrite.NoWrite, PendingStopListOps.remove(listOf(a), b.key))
    }

    // ── failedAttempt ──

    @Test
    fun failedAttemptCountsBelowTheMaximumAndDropsAtIt() {
        val max = 5
        for ((attempts, keptExpected) in listOf(0 to true, max - 2 to true, max - 1 to false, max to false)) {
            val other = stop("shared", item = "movie:tt-y:0", attempts = 1)
            val entry = stop("shared", attempts = attempts)
            val answer = PendingStopListOps.failedAttempt(listOf(other, entry), entry.key, max)
            assertEquals(keptExpected, answer.kept, "attempts=$attempts")
            val list = written(answer.write)
            if (keptExpected) {
                assertEquals(listOf(other, entry.copy(attempts = attempts + 1)), list)
            } else {
                assertEquals(listOf(other), list)
            }
        }
        val absent = PendingStopListOps.failedAttempt(listOf(stop("a")), stop("b").key, max)
        assertEquals(PendingStopAttempt(PendingStopWrite.NoWrite, kept = false), absent)
    }

    // ── prune ──

    @Test
    fun pruneDropsOnlyEntriesPastTheirAgeLimit() {
        val live = stop("live", createdAtMs = now - maxAge)
        val expired = stop("expired", createdAtMs = now - maxAge - 1)
        assertEquals(listOf(live), PendingStopListOps.prune(listOf(expired, live), now, ageFor))
        val byProgress: (Float) -> Long = { progress -> if (progress >= 80f) 10L else 1_000L }
        val watched = stop("watched", createdAtMs = now - 11, progress = 90f)
        val paused = stop("paused", createdAtMs = now - 11, progress = 40f)
        assertEquals(listOf(paused), PendingStopListOps.prune(listOf(watched, paused), now, byProgress))
    }

    @Test
    fun keyIsIdItemAndCreationTime() {
        val entry = stop("id-k", item = "episode:tt-k:1:2", createdAtMs = 42)
        assertEquals(PendingStopKey("id-k", "episode:tt-k:1:2", 42), entry.key)
        assertTrue(entry.copy(attempts = 3).key == entry.key, "attempts is not part of the key")
    }
}
