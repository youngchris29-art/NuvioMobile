package com.nuvio.app.features.watchstate

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.eventually
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Ownership spec 2.6.1 (T15) and 2.11 (T23): the persist queue under a reload of the same slot, and
 * the calls that fail closed under a held commit section.
 */
class WatchStateOwnerPersistTest {
    private val h = OwnerHarness()
    private val extra = mutableListOf<OwnerHarness>()
    private val gateLock = SynchronizedObject()
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val startedTags = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        // Let any held write end first, so nothing waits on a latch.
        synchronized(gateLock) { gates.values.toList() }.forEach { it.complete(Unit) }
        extra.forEach { it.stop() }
        h.stop()
    }

    private fun gate(tag: String): CompletableDeferred<Unit> = synchronized(gateLock) { gates.getOrPut(tag) { CompletableDeferred() } }

    private fun started(): List<String> = synchronized(gateLock) { startedTags.toList() }

    /** Every write of the queue stops mid-write until its tag's gate is completed. */
    private fun holdWrites() {
        h.store.writeHook = { request ->
            synchronized(gateLock) { startedTags += request.payload.tag }
            gate(request.payload.tag).await()
            true
        }
    }

    private fun relaunch(rows: List<com.nuvio.app.features.profiles.NuvioProfile>): OwnerHarness {
        val next = OwnerHarness()
        next.store.copyFilesFrom(h.store)
        extra += next
        next.start(rows = rows)
        next.load()
        return next
    }

    // ---- T15 -------------------------------------------------------------------------------

    @Test
    fun t15_aWriteOfAHeldMidWriteIsNeverReadAsBsAndBsWriteWins() = runBlocking {
        h.start()
        holdWrites()
        val refA = h.load()
        WatchStateOwner.sectionCurrent("a1") { store(it, "a1", "A1") }
        eventually { "A1" in started() }
        WatchStateOwner.sectionCurrent("a2") { store(it, "a2", "A2") } // pending behind the write in flight
        assertTrue(h.store.files.isEmpty(), "A's write is mid-write: no file yet")

        // An apply loads B in the same slot (a new server id) and reads the file: nothing is there yet.
        val rowB = h.relist(1, "srv-B")
        val refB = h.load()
        assertEquals(refA.slot, refB.slot)
        assertEquals(emptyList(), h.store.memory, "B does not start from A's memory or rows")
        WatchStateOwner.sectionCurrent("b1") { store(it, "b1", "B1") } // replaces A's pending request

        gate("A1").complete(Unit)
        eventually { "B1" in started() }
        assertEquals(listOf("A1", "B1"), started(), "A's later pending change (A2) was never written: the stated loss")
        gate("B1").complete(Unit)
        eventually { h.store.queue.accountsWithWork().isEmpty() }

        val file = assertNotNull(h.store.files[1])
        assertEquals(refB.fileStamp(), file.stamp)
        assertEquals(listOf("b1"), file.rows, "B's write landed last and carries B's identity")

        // The relaunch: B's file loads as B's, nothing of A is quarantined or shown.
        val after = relaunch(listOf(rowB))
        assertEquals(listOf("b1"), after.store.memory)
        assertTrue(after.store.quarantined.isEmpty())
        assertNoInstallReadForeignRows(h.store, "srv-B", setOf("a1", "a2"))
        assertNoInstallReadForeignRows(after.store, "srv-B", setOf("a1", "a2"))
    }

    @Test
    fun t15_ifBWritesNothingTheLateFileCarriesAsStampAndIsQuarantinedForB() = runBlocking {
        h.start()
        holdWrites()
        val refA = h.load()
        WatchStateOwner.sectionCurrent("a1") { store(it, "a1", "A1") }
        eventually { "A1" in started() }
        WatchStateOwner.sectionCurrent("a2") { store(it, "a2", "A2") }

        val rowB = h.relist(1, "srv-B")
        h.load()
        gate("A1").complete(Unit)
        eventually { h.store.queue.accountsWithWork().isEmpty() }
        assertEquals(listOf("A1"), started(), "A's pending A2 is older than B's load: dropped as stale, never written")

        val file = assertNotNull(h.store.files[1])
        assertEquals(refA.fileStamp(), file.stamp, "the file carries the identity of the write that made it")
        assertEquals(listOf("a1"), file.rows)

        // Relaunch as B (nothing written since): A's file is quarantined, B starts empty.
        val asB = relaunch(listOf(rowB))
        assertEquals(listOf(1 to refA.fileStamp()), asB.store.quarantined)
        assertEquals(emptyList(), asB.store.memory)
        assertNoInstallReadForeignRows(asB.store, "srv-B", setOf("a1", "a2"))

        // Relaunch as A: the file is A's own, loaded without A2 (the stated loss, B1).
        val asA = relaunch(listOf(h.row(1, "srv-h-1")))
        assertEquals(listOf("a1"), asA.store.memory)
        assertTrue(asA.store.quarantined.isEmpty())
    }

    private fun store(txn: OwnerTxn, row: String, tag: String) {
        h.store.put(txn, row)
        h.store.persist(txn, tag)
    }

    private fun assertNoInstallReadForeignRows(store: FakeProgressStore, incarnationId: String, foreign: Set<String>) {
        store.installs.filter { it.ref.incarnation == Incarnation.Server(incarnationId) }.forEach { install ->
            assertTrue(install.rows.none { it in foreign }, "a load of $incarnationId read ${install.rows}")
        }
    }

    // ---- T23 -------------------------------------------------------------------------------

    @Test
    fun t23_failClosedCallsRefuseUnderAHeldSectionWithoutDeadlock() {
        h.start()
        h.load()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queue = OwnerPersistQueue<Int, String>("t23", scope) { true }
        try {
            var closedInSection: Boolean? = null
            var laneRan = false
            var laneFailure: Throwable? = null
            val result = WatchStateOwner.sectionCurrent("t23") {
                closedInSection = queue.close(h.account)
                laneFailure = runCatching {
                    runBlocking { withTimeout(5_000) { AuthRepository.withLaneSession { laneRan = true } } }
                }.exceptionOrNull()
            }
            assertIs<SectionResult.Done<Unit>>(result)
            assertEquals(false, closedInSection, "OwnerPersistQueue.close refuses under the commit lock")
            assertIs<IllegalStateException>(laneFailure, "AuthRepository.withLaneSession refuses under the commit lock")
            assertFalse(laneRan, "the lane block never ran")

            // The same under a plain commit hold (a passive publisher), and the refusal leaves the queue usable.
            IdentityLocks.withCommit {
                assertEquals(false, queue.close(h.account))
                assertFailsWith<IllegalStateException> {
                    runBlocking { withTimeout(5_000) { AuthRepository.withLaneSession { laneRan = true } } }
                }
            }
            assertFalse(laneRan)
            // Outside any hold the queue closes (nothing in flight: at once).
            assertTrue(queue.close(h.account))
        } finally {
            scope.cancel()
        }
    }
}
