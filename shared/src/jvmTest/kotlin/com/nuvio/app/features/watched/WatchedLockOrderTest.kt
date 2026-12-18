package com.nuvio.app.features.watched

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b W5 tests only: the lock acquisitions on the test thread, from `IdentityLocks.lockTraceForTest`
 * (the outermost commit hold, each watched items lock, each persist queue's lock, each `OwnerGuard`
 * check), each with which locks the thread held then (`Thread.holdsLock`: atomicfu's lock is the JVM
 * monitor here).
 */
internal class LockTrace {
    data class Event(
        val name: String,
        val commitHold: Int,
        val commit: Boolean,
        val owner: Boolean,
        val progressItems: Boolean,
        val watchedItems: Boolean,
        val progressQueue: Boolean,
        val watchedQueue: Boolean,
    ) {
        /** A progress leaf: an owner guard checked under the progress store's items lock. */
        val progressLeaf: Boolean get() = name.startsWith("guard:") && progressItems
        val write: Boolean get() = progressLeaf || name == "watched.items"
    }

    val events = mutableListOf<Event>()
    private var commitHolds = 0

    fun <T> record(block: () -> T): T {
        val thread = Thread.currentThread()
        IdentityLocks.lockTraceForTest = { name ->
            if (Thread.currentThread() === thread) {
                if (name == "commit") commitHolds++ else events += snapshot(name)
            }
        }
        try {
            return block()
        } finally {
            IdentityLocks.lockTraceForTest = null
        }
    }

    private fun snapshot(name: String) = Event(
        name = name,
        commitHold = commitHolds,
        commit = Thread.holdsLock(IdentityLocks.commit),
        owner = IdentityLocks.ownerSectionDepth > 0,
        progressItems = Thread.holdsLock(progressItemsLock),
        watchedItems = Thread.holdsLock(watchedItemsLock),
        progressQueue = Thread.holdsLock(queueLock(WatchProgressRepository.ownedPersistQueue)),
        watchedQueue = Thread.holdsLock(queueLock(WatchedRepository.ownedWatchedQueue)),
    )

    /**
     * Spec 2.11: commit, then the owner marker, then one items lock as a leaf, then a queue's plain
     * lock. Every write and every queue request runs under the commit lock and the owner marker; a
     * watched items lock is never taken with the progress one held (never two items locks) or under
     * a queue's lock; a progress leaf never holds the watched items lock; a queue lock is never taken
     * under the other queue's.
     */
    fun assertLockOrder(label: String) {
        val traced = events.filter { it.write || it.name == "queue" }
        assertTrue(traced.any { it.name == "watched.items" }, "$label: no watched items lock was traced: $events")
        for (event in traced) {
            assertTrue(event.commit && event.owner, "$label: $event outside the commit lock and the owner marker")
            if (event.name == "watched.items") {
                assertTrue(!event.progressItems, "$label: two items locks at once: $event")
                assertTrue(!event.progressQueue && !event.watchedQueue, "$label: an items lock under a queue's lock: $event")
            }
            if (event.progressLeaf) assertTrue(!event.watchedItems, "$label: the progress leaf held the watched items lock: $event")
            if (event.name == "queue") assertTrue(!(event.progressQueue && event.watchedQueue), "$label: both queue locks at once: $event")
        }
    }

    /** Every write ran in one outermost commit hold: one section. */
    fun assertOneSection(label: String) {
        val holds = events.filter { it.write }.map { it.commitHold }.toSet()
        assertEquals(1, holds.size, "$label: the writes ran in ${holds.size} commit holds: $events")
    }

    private companion object {
        fun field(owner: Class<*>, name: String, of: Any?): Any =
            owner.getDeclaredField(name).apply { isAccessible = true }.get(of)

        val progressItemsLock: Any = field(WatchProgressRepository::class.java, "entriesLock", null)
        val watchedItemsLock: Any = field(
            WatchedItemsStore::class.java,
            "lock",
            field(WatchedRepository::class.java, "itemsStore", null),
        )

        fun queueLock(queue: Any): Any = field(queue.javaClass, "lock", queue)
    }
}

/**
 * O1b W5 B-T7 (spec 2.11): the order of lock acquisitions for the completion cascade, a bulk mark and
 * an unmark, recorded on the acting thread and asserted against the documented order. The cascade
 * also writes both stores in one section, its watched write after the progress leaf returned.
 */
class WatchedLockOrderTest {
    private class NoSends : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private lateinit var savedWatchedAdapter: WatchedSyncAdapter
    private lateinit var savedProgressAdapter: ProgressSyncAdapter
    private lateinit var ref: ProfileRef

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchedLockOrderTest")
        savedWatchedAdapter = WatchedRepository.syncAdapter
        savedProgressAdapter = WatchProgressRepository.syncAdapter
        WatchedRepository.syncAdapter = NoSends()
        WatchProgressRepository.syncAdapter = RecordingSyncAdapter()
        WatchedStorage.savePayload(1, "")
        ref = OwnerFixture.enter(slot = 1)
    }

    @AfterTest
    fun tearDown() {
        try {
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            WatchedStorage.savePayload(1, "")
        } finally {
            IdentityLocks.lockTraceForTest = null
            WatchedRepository.syncAdapter = savedWatchedAdapter
            WatchProgressRepository.syncAdapter = savedProgressAdapter
            PersistedSignInKeys.blank("WatchedLockOrderTest")
        }
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun watched(id: String): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == id }

    @Test
    fun theCascadeWritesBothStoresInOneSectionTheWatchedLeafAfterTheProgressLeaf() {
        val trace = LockTrace()
        trace.record {
            WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-cascade"), sweepSnapshot(1_200_000L), syncRemote = true)
        }

        assertTrue(watched("tt-cascade"), "the cascade did not mark the item")
        assertTrue(WatchStateOwner.view.value.progress.entries.any { it.videoId == "tt-cascade" }, "the progress row")
        trace.assertLockOrder("cascade")
        trace.assertOneSection("cascade")
        val lastProgressLeaf = trace.events.indexOfLast { it.progressLeaf }
        val firstWatched = trace.events.indexOfFirst { it.name == "watched.items" }
        assertTrue(lastProgressLeaf >= 0, "no progress leaf was traced: ${trace.events}")
        assertTrue(lastProgressLeaf < firstWatched, "the watched write ran before the progress leaf returned: ${trace.events}")
    }

    @Test
    fun aBulkMarkTakesTheLocksInTheDocumentedOrder() {
        val trace = LockTrace()
        trace.record { WatchedRepository.markWatched(listOf(item("tt-a"), item("tt-b"), item("tt-c")), ref) }

        assertTrue(listOf("tt-a", "tt-b", "tt-c").all(::watched))
        trace.assertLockOrder("bulk mark")
        trace.assertOneSection("bulk mark")
        assertTrue(trace.events.any { it.name == "queue" && it.watchedQueue }, "the mark's persist request was not traced: ${trace.events}")
    }

    @Test
    fun anUnmarkTakesTheLocksInTheDocumentedOrder() {
        WatchedRepository.markWatched(listOf(item("tt-a"), item("tt-b")), ref)
        val trace = LockTrace()
        trace.record { WatchedRepository.unmarkWatched(listOf(item("tt-a")), ref) }

        assertTrue(!watched("tt-a") && watched("tt-b"))
        trace.assertLockOrder("unmark")
        trace.assertOneSection("unmark")
    }
}
