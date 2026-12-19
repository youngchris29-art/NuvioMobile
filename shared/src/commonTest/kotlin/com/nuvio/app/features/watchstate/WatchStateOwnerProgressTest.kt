package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.features.watchstate.rules.AdmissionReason
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.eventually
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Ownership spec section 5, O1a owner mechanics over a fake store (T2, T3, T14, T16, T26): the real
 * WatchStateOwner, load step and sections, the real OwnerPersistQueue, a fake owned store.
 */
class WatchStateOwnerProgressTest {
    private val h = OwnerHarness()
    private val store get() = h.store

    @AfterTest
    fun tearDown() = h.stop()

    // ---- T2 --------------------------------------------------------------------------------

    @Test
    fun t2_sectionsAreRefusedWhileApplyingAndWhileClosedAndNothingIsWritten() {
        h.start()
        val ref = h.load()
        WatchStateOwner.sectionCurrent("setup") { store.put(it, "a1") }
        val memoryBefore = store.memory
        val viewBefore = WatchStateOwner.view.value
        val writesBefore = store.memoryWrites

        for ((name, state) in listOf("applying" to h.applying(), "closed" to h.closed())) {
            h.setRuntime(state)
            var ran = 0
            val bound = WatchStateOwner.section(Binding.Profile(ref), "t2-$name") { txn -> ran++; store.put(txn, "x-$name"); store.persist(txn, "x-$name") }
            val current = WatchStateOwner.sectionCurrent("t2c-$name") { txn -> ran++; store.put(txn, "y-$name") }
            assertIs<SectionResult.PhaseRejected>(bound, "section while $name")
            assertIs<SectionResult.PhaseRejected>(current, "sectionCurrent while $name")
            assertEquals(0, ran, "the block must not run while $name")
            assertNull(WatchStateOwner.capture(), "capture while $name")
            assertNull(WatchStateOwner.pullTicket("t2-$name"), "a pull ticket while $name")
            assertEquals(memoryBefore, store.memory)
            assertEquals(writesBefore, store.memoryWrites)
            assertSame(viewBefore, WatchStateOwner.view.value, "nothing published while $name")
            assertTrue(store.queue.accountsWithWork().isEmpty(), "nothing queued to persist while $name")
        }

        // Control: the same calls run once the phase is Open again.
        h.setRuntime(h.open())
        var ran = 0
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.sectionCurrent("t2-open") { txn -> ran++; store.put(txn, "a2") })
        assertEquals(1, ran)
        assertEquals(listOf("a1", "a2"), store.memory)
    }

    // ---- T3 (progress, fake store) ---------------------------------------------------------

    @Test
    fun t3_aPullTicketOfAIsDroppedAfterAnApplyLoadsB() {
        h.start(rows = listOf(h.row(1, "srv-A"), h.row(2, "srv-B")))
        val refA = h.load(1)
        WatchStateOwner.sectionCurrent("a") { store.put(it, "a1") }
        val ticket = assertNotNull(WatchStateOwner.pullTicket("t3"))
        assertEquals(refA, ticket.ref)

        val refB = h.switchTo(2)
        WatchStateOwner.sectionCurrent("b") { store.put(it, "b1") }
        store.seedFile(2, refB, listOf("b1"))
        val memory = store.memory
        val view = WatchStateOwner.view.value
        val files = store.files
        var ran = 0

        // A snapshot (no cursor) and a delta page (with a cursor) of A's fetch return now.
        val snapshot = WatchStateOwner.pullApply(ticket, cursor = null, storedCursor = { 0L }, site = "t3-snapshot") { txn -> ran++; store.put(txn, "A-SNAPSHOT-ROW") }
        val delta = WatchStateOwner.pullApply(ticket, cursor = 5L, storedCursor = { 5L }, site = "t3-delta") { txn -> ran++; store.put(txn, "A-DELTA-ROW") }
        assertNull(snapshot)
        assertNull(delta)
        assertEquals(0, ran)
        assertEquals(memory, store.memory)
        assertSame(view, WatchStateOwner.view.value)
        assertEquals(refB, (view.ref))
        assertEquals(files.keys, store.files.keys)
        files.forEach { (slot, file) -> assertSame(file, store.files.getValue(slot)) }

        // Back to A (the same profile, a new load): the old ticket is still stale.
        h.switchTo(1)
        assertNull(WatchStateOwner.pullApply(ticket, null, { 0L }, "t3-back") { ran++ })
        assertEquals(0, ran)
    }

    @Test
    fun t3_aReplacementOfTheSameSlotDropsTheOldTicket() {
        h.start()
        h.load()
        val ticket = assertNotNull(WatchStateOwner.pullTicket("t3r"))
        h.relist(1, "srv-new")
        h.load()
        var ran = 0
        assertNull(WatchStateOwner.pullApply(ticket, null, { 0L }, "t3r") { ran++ })
        assertEquals(0, ran)
        assertEquals(emptyList(), store.memory)
    }

    @Test
    fun t3_aTicketOfTheCurrentLoadAppliesUnlessTheCursorMovedOrTheSourceChanged() {
        h.start()
        h.load()
        val ticket = assertNotNull(WatchStateOwner.pullTicket("t3c"))
        var ran = 0
        // The delta page started from cursor 5 and the stored cursor is still 5: applied.
        assertEquals(7, WatchStateOwner.pullApply(ticket, 5L, { 5L }, "ok") { ran++; 7 })
        assertEquals(1, ran)
        // The stored cursor moved on (another page landed): dropped, the pull stays owed.
        assertNull(WatchStateOwner.pullApply(ticket, 5L, { 9L }, "moved") { ran++; 8 })
        assertEquals(1, ran)
        // A source activation bumped the generation after the ticket: dropped.
        IdentityLocks.withCommit { IdentityLocks.inOwnerSection { WatchStateOwner.bumpSourceGenerationLocked("t3", OwnedStoreId.Progress) } }
        assertNull(WatchStateOwner.pullApply(ticket, null, { 0L }, "source") { ran++; 9 })
        assertEquals(1, ran)
    }

    // ---- T14 -------------------------------------------------------------------------------

    @Test
    fun t14_aPullAttemptedWhileNothingIsLoadedIsOwedAtTheLoadAndRunsOncePerLoad() = runBlocking {
        val runs = mutableListOf<Long>()
        val lock = SynchronizedObject()
        val parked = CompletableDeferred<Unit>()
        val parked2 = CompletableDeferred<Unit>()
        // Each run stays parked until the test lets it go: a finished run that did not mark the load
        // pulled leaves the pull owed, and the next ask would rightly start it again.
        val local = OwnerHarness(owedPull = { seq ->
            val n = synchronized(lock) { runs += seq; runs.size }
            (if (n <= 1) parked else parked2).await()
        })
        try {
            local.start(rows = listOf(local.row(1), local.row(2)))
            // Nothing is loaded: no ticket, nothing owed, nothing runs.
            assertNull(WatchStateOwner.pullTicket("t14-early"))
            assertFalse(WatchStateOwner.isPullOwed())
            WatchStateOwner.runOwedPullIfNeeded()

            local.load(1)
            val seq1 = (local.loaded() as LoadState.Loaded).seq
            assertTrue(WatchStateOwner.isPullOwed(), "the load owes its pull")
            WatchStateOwner.runOwedPullIfNeeded()
            eventually { synchronized(lock) { runs.size } >= 1 }
            WatchStateOwner.runOwedPullIfNeeded()
            WatchStateOwner.runOwedPullIfNeeded()
            assertEquals(listOf(seq1), synchronized(lock) { runs.toList() }, "once for the load, however often it is asked")

            // The pull lands (apply section marks it pulled): nothing is owed for this seq any more.
            val ticket = assertNotNull(WatchStateOwner.pullTicket("t14"))
            WatchStateOwner.pullApply(ticket, null, { 0L }, "t14") { WatchStateOwner.markPulledLocked(ticket) }
            assertFalse(WatchStateOwner.isPullOwed())
            parked.complete(Unit)
            WatchStateOwner.runOwedPullIfNeeded()

            // The next load (a new seq) owes its own pull, run exactly once more.
            local.switchTo(2)
            val seq2 = (local.loaded() as LoadState.Loaded).seq
            assertTrue(seq2 > seq1)
            assertTrue(WatchStateOwner.isPullOwed())
            WatchStateOwner.runOwedPullIfNeeded()
            eventually { synchronized(lock) { runs.size } >= 2 }
            WatchStateOwner.runOwedPullIfNeeded()
            assertEquals(listOf(seq1, seq2), synchronized(lock) { runs.toList() }, "the first seq never ran again")
        } finally {
            parked.complete(Unit)
            parked2.complete(Unit)
            local.stop()
        }
    }

    @Test
    fun t14_theOwedPullDoesNotRunWhileThePhaseIsNotOpen() = runBlocking {
        val runs = mutableListOf<Long>()
        val lock = SynchronizedObject()
        val local = OwnerHarness(owedPull = { seq -> synchronized(lock) { runs += seq } })
        try {
            local.start()
            // The load installs and the apply is still running: the phase stays Applying.
            local.loadInApply(restoreOpen = false)
            assertIs<LoadState.Loaded>(local.loaded())
            assertTrue(WatchStateOwner.isPullOwed())
            WatchStateOwner.runOwedPullIfNeeded()
            // No hook exposes the launch decision, so the negative is a short bounded wait.
            delay(150)
            assertEquals(emptyList(), synchronized(lock) { runs.toList() }, "no pull while Applying")

            local.setRuntime(local.closed())
            WatchStateOwner.runOwedPullIfNeeded()
            delay(150)
            assertEquals(emptyList(), synchronized(lock) { runs.toList() }, "no pull while Closed")

            // The return to Open runs it (the driver, and a direct ask).
            val seq = (local.loaded() as LoadState.Loaded).seq
            local.setRuntime(local.open())
            WatchStateOwner.runOwedPullIfNeeded()
            eventually { synchronized(lock) { runs.size } >= 1 }
            assertEquals(seq, synchronized(lock) { runs.first() })
        } finally {
            local.stop()
        }
    }

    // ---- T16 -------------------------------------------------------------------------------

    @Test
    fun t16_aRowChangeBetweenReserveAndInstallInstallsNothingHoldsAndRequestsAReload() {
        h.start()
        var replaced: com.nuvio.app.features.profiles.NuvioProfile? = null
        WatchStateOwner.beforeInstallForTest = { replaced = h.relist(1, "srv-changed") }
        h.loadInApply()

        val state = h.loaded()
        assertIs<LoadState.Held>(state)
        assertEquals(h.account, state.account)
        assertEquals(1, state.slot)
        assertEquals(h.seqBase + 1L, state.seq)
        assertTrue(store.installs.isEmpty(), "nothing was installed")
        assertEquals(emptyList(), store.memory)
        assertNull(WatchStateOwner.view.value.ref, "nothing is shown")
        assertEquals(0L, WatchStateOwner.installedSeq.value)
        assertTrue(store.queue.accountsWithWork().isEmpty())

        val request = h.reloads.single()
        assertEquals(SelectOrigin.IncarnationChanged, request.origin)
        assertEquals(1, request.slot)
        assertEquals(replaced, request.row)
        assertIs<SectionResult.Refused>(WatchStateOwner.sectionCurrent("t16") { })
    }

    @Test
    fun t16_aBlankIdAtInstallIsTheSameRetryAndAMissingRowIsAnAbandon() {
        h.start()
        WatchStateOwner.beforeInstallForTest = { h.relist(1, "") }
        h.loadInApply()
        assertIs<LoadState.Held>(h.loaded())
        assertTrue(store.installs.isEmpty())

        // A row that vanished is abandoned, not held, and asks for no reload.
        val other = OwnerHarness()
        try {
            other.start()
            WatchStateOwner.beforeInstallForTest = { other.setRows(emptyList(), 1) }
            other.loadInApply()
            assertEquals(LoadState.Unloaded(other.seqBase + 1L), other.loaded())
            assertTrue(other.store.installs.isEmpty())
            assertTrue(other.reloads.isEmpty())
        } finally {
            other.stop()
        }
    }

    // ---- T26 -------------------------------------------------------------------------------

    @Test
    fun t26_aSwitchFromAToBInstallsBoth() {
        h.start(rows = listOf(h.row(1, "srv-A"), h.row(2, "srv-B")))
        val refA = h.load(1)
        assertEquals(refA, (WatchStateOwner.view.value.ref))
        val refB = h.switchTo(2)
        val state = h.loaded()
        assertIs<LoadState.Loaded>(state)
        assertEquals(refB, state.ref)
        assertEquals(h.seqBase + 2L, state.seq)
        assertEquals(listOf(refA to h.seqBase + 1L, refB to h.seqBase + 2L), store.installs.map { it.ref to it.seq })
        assertEquals(h.seqBase + 2L, WatchStateOwner.installedSeq.value)
        assertEquals(refB, WatchStateOwner.view.value.ref)
        assertTrue(h.reloads.isEmpty())
    }

    @Test
    fun t26_anAccountWindowLoadInstalls() {
        h.start()
        h.loadInWindow(1)
        val state = h.loaded()
        assertIs<LoadState.Loaded>(state)
        assertEquals(h.seqBase + 1L, state.seq)
        assertEquals(1, store.installs.size)
        assertTrue(h.reloads.isEmpty())
    }

    @Test
    fun t26_aReplacementPublishedDuringTheLoadRetriesThenTheReloadInstalls() {
        h.start()
        WatchStateOwner.beforeInstallForTest = { h.relist(1, "srv-replacement") }
        h.loadInApply()
        assertIs<LoadState.Held>(h.loaded())
        val request = h.reloads.single()
        assertEquals(SelectOrigin.IncarnationChanged, request.origin)

        // The reload the owner asked for: the next apply loads the new row.
        WatchStateOwner.beforeInstallForTest = {}
        val ref = h.load(1)
        assertEquals(Incarnation.Server("srv-replacement"), ref.incarnation)
        assertEquals(1, h.reloads.size, "one reload request for the one replacement")
        assertEquals(h.seqBase + 2L, (h.loaded() as LoadState.Loaded).seq)
    }

    @Test
    fun t26_anApplyPreemptedAfterTheLoadRequestsAReloadAfterSettle() {
        h.start(rows = listOf(h.row(1, "srv-A"), h.row(2, "srv-B")))
        h.setRows(h.profiles.profiles, 1)
        // The load installs for slot 1 inside the apply ...
        h.loadInApply(1, restoreOpen = false)
        assertIs<LoadState.Loaded>(h.loaded())
        // ... but the apply is preempted and settles elsewhere (slot 2).
        h.setRows(h.profiles.profiles, 2)
        h.setRuntime(h.open(2))
        val ref = (h.loaded() as LoadState.Loaded).ref

        IdentityLocks.withCommit {
            val result = WatchStateOwner.section(Binding.Profile(ref), "t26") { error("must not run") }
            assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), result)
            assertTrue(h.reloads.isEmpty(), "the reload starts only after the outermost unlock")
        }
        val request = h.reloads.single()
        assertEquals(SelectOrigin.IncarnationChanged, request.origin)
        assertEquals(2, request.slot)
    }
}
