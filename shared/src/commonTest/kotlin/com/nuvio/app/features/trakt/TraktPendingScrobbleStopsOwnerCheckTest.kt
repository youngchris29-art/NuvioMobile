package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.IdentityLocks
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * O1a r6 (finding 2, R2): [TraktPendingScrobbleStopQueue.clearProfile] with an ownership predicate.
 * False leaves the queue intact, true clears it, and the predicate is asked inside the clear's own
 * commit section (the queue mutex, then the commit lock).
 */
class TraktPendingScrobbleStopsOwnerCheckTest {
    private val storage = mutableMapOf<Int, String>()
    private val queue = TraktPendingScrobbleStopQueue(
        load = { storage[it] },
        save = { slot, payload -> storage[slot] = payload },
        clear = { storage.remove(it) },
        now = { 1_000_000_000L },
    )

    private fun stop(id: String, slot: Int) = TraktPendingScrobbleStop(
        id = id,
        profileId = slot,
        itemKey = "movie:$id",
        item = TraktPendingScrobbleItem(kind = "movie", title = "Film", imdb = "tt0111161"),
        progress = 40f,
        createdAtMs = 1_000_000_000L,
    )

    @Test
    fun aFalsePredicateLeavesTheQueueIntactAndReportsFalse() = runTest {
        queue.enqueue(stop("a", 1), TraktPendingScrobbleStopQueue.UNGATED)
        queue.enqueue(stop("b", 2), TraktPendingScrobbleStopQueue.UNGATED)

        val cleared = queue.clearProfile(1) { false }

        assertFalse(cleared)
        assertEquals(listOf("a"), queue.pending(1, TraktPendingScrobbleStopQueue.UNGATED).map { it.id })
        assertEquals(listOf("b"), queue.pending(2, TraktPendingScrobbleStopQueue.UNGATED).map { it.id })
        assertTrue(storage.containsKey(1), "slot 1 storage must be untouched")
    }

    @Test
    fun aTruePredicateClearsOnlyThatSlotAndReportsTrue() = runTest {
        queue.enqueue(stop("a", 1), TraktPendingScrobbleStopQueue.UNGATED)
        queue.enqueue(stop("b", 2), TraktPendingScrobbleStopQueue.UNGATED)

        val cleared = queue.clearProfile(1) { true }

        assertTrue(cleared)
        assertEquals(emptyList(), queue.pending(1, TraktPendingScrobbleStopQueue.UNGATED).map { it.id })
        assertFalse(storage.containsKey(1))
        assertEquals(listOf("b"), queue.pending(2, TraktPendingScrobbleStopQueue.UNGATED).map { it.id })
    }

    @Test
    fun thePredicateIsAskedWhileTheCommitLockIsHeldAndOnceBeforeTheClear() = runTest {
        queue.enqueue(stop("a", 1), TraktPendingScrobbleStopQueue.UNGATED)
        var depthInside = -1
        var stopsSeenInside = -1
        var asked = 0

        val cleared = queue.clearProfile(1) {
            asked++
            depthInside = IdentityLocks.commitDepth
            stopsSeenInside = if (storage.containsKey(1)) 1 else 0
            true
        }

        assertTrue(cleared)
        assertEquals(1, asked)
        assertTrue(depthInside > 0, "the predicate ran outside the commit section (depth $depthInside)")
        assertEquals(1, stopsSeenInside, "the predicate must run before the clear")
        assertEquals(0, IdentityLocks.commitDepth)
        assertFalse(storage.containsKey(1))
    }
}
