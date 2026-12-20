package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.TransitionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Codex r8 P2 (spec r8, 2.10): a quarantine that left the live file holds the slot with
 * `HoldCause.QuarantineLeftLive`, and the owner asks for ONE reload per episode (`HoldExit`). The
 * retry is the ordinary IncarnationChanged select requested through the `launchReload` seam; the
 * tests run the load again themselves, the way the harness runs a reload, and never run the barrier.
 *
 * Deferral (case d): the request goes through `afterCommitUnlock`. [OwnerHarness.loadInWindow] cannot
 * be wrapped in an outer commit hold (apply inside commit is a lock-order error), so the test records
 * the thread's lock depths and the load state INSIDE the `launchReload` call instead: the request must
 * arrive with commitDepth 0 (after the outermost commit unlock), applyDepth > 0 (the window is still
 * open) and the Held state already installed.
 */
class WatchStateOwnerHoldRetryTest {
    private val h = OwnerHarness()
    private val store get() = h.store

    @AfterTest
    fun tearDown() = h.stop()

    /** Starts the harness, loads A at slot 1, stores A's file, and relists the slot as B: the next load meets A's file (L3, quarantine). */
    private fun startWithStaleFile(): ProfileRef {
        h.start()
        val refA = h.load()
        store.seedFile(1, refA, listOf("a-1"))
        h.relist(1, "srv-b")
        return refA
    }

    private fun held(tag: String): LoadState.Held {
        val state = h.loaded()
        assertIs<LoadState.Held>(state, "[Codex r8 P2 $tag] expected a Held slot, got $state")
        return state
    }

    private fun assertLeftLive(tag: String, retries: Int): LoadState.Held {
        val state = held(tag)
        assertEquals(HoldCause.QuarantineLeftLive, state.cause, "[Codex r8 P2 $tag] cause")
        assertEquals(retries, state.retries, "[Codex r8 P2 $tag] retries")
        assertEquals(h.account, state.account, "[Codex r8 P2 $tag] account")
        assertEquals(1, state.slot, "[Codex r8 P2 $tag] slot")
        return state
    }

    /** A load under the recovery hook (R-REC): phase Closed, hookRecovery set, the real load step. */
    private fun loadUnderRecovery(slot: Int = 1) {
        val settled = h.open(slot)
        IdentityRuntime.setForTest(h.closed(slot).copy(hookRecovery = true))
        try {
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            IdentityRuntime.setForTest(settled)
        }
    }

    @Test
    fun a_aCopyFailureRetriesOnceAndTheRetryLoadsAndAdmitsTheFirstSave() {
        startWithStaleFile()
        store.quarantineFails = true
        h.loadInApply(1)

        assertLeftLive("a hold", retries = 0)
        val request = h.reloads.singleOrNull()
        assertNotNull(request, "[Codex r8 P2 a] exactly one reload request after the hold, got ${h.reloads.size}")
        assertEquals(SelectOrigin.IncarnationChanged, request.origin, "[Codex r8 P2 a] the retry is an ordinary IncarnationChanged select")
        assertEquals("srv-b", request.row?.id, "[Codex r8 P2 a] it selects the slot's displayed row")
        assertNotNull(store.files[1], "[Codex r8 P2 a] the live file stays while the copy fails")

        // The copy works now; the owner's request runs the load again.
        store.quarantineFails = false
        h.loadInApply(1)

        val loaded = h.loaded()
        assertIs<LoadState.Loaded>(loaded, "[Codex r8 P2 a] the retry load installs Loaded, got $loaded")
        assertEquals(1, h.reloads.size, "[Codex r8 P2 a] a successful retry asks for no further reload")
        assertEquals(2, store.quarantineAttempts.size, "[Codex r8 P2 a] one failed attempt and one successful attempt")
        assertEquals(1, store.quarantined.size, "[Codex r8 P2 a] the second attempt moved the file")
        val result = WatchStateOwner.sectionCurrent("first-save") { store.put(it, "b-1") }
        assertIs<SectionResult.Done<*>>(result, "[Codex r8 P2 a] the first save after the retry is admitted, got $result")
        assertTrue(store.memory.contains("b-1"), "[Codex r8 P2 a] the save reached memory")
    }

    @Test
    fun b_aLastingFailureGetsExactlyOneRetryThenStaysHeldWithoutAnotherRequest() {
        startWithStaleFile()
        store.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("b first hold", retries = 0)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 b] one request after the first hold")

        h.loadInApply(1) // the retry; the copy fails again
        val second = assertLeftLive("b retry hold", retries = 1)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 b] the exhausted hold asks for no second request")
        assertEquals(2, store.quarantineAttempts.size, "[Codex r8 P2 b] the quarantine was tried twice, no more")
        assertNotNull(store.files[1], "[Codex r8 P2 b] the live file stays")
        assertEquals(
            SectionResult.Refused(com.nuvio.app.features.watchstate.rules.AdmissionReason.NotLoaded),
            WatchStateOwner.sectionCurrent("late") { store.put(it, "late") },
            "[Codex r8 P2 b] an exhausted hold still refuses sections (seq ${second.seq})",
        )
    }

    /**
     * O1b2, batch row 15, real-seam test (b): the hold's one retry is the real `IdentityBarrier.selectProfile` on the
     * lane, whose scope is replaced by a virtual clock (`replaceLaneScopeForTest`). An auth window stays open past the
     * barrier's drain deadline, so the retry is refused without running the load: the slot stays held (its retry not
     * consumed, no second request), and the existing list exit still requests a reload.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun b3_aRetryRefusedAtTheBarriersDrainDeadlineLeavesTheSlotHeldWithItsListExit() {
        val lane = TestScope()
        IdentityBarrier.replaceLaneScopeForTest(lane)
        try {
            val results = mutableListOf<TransitionResult>()
            var requests = 0
            startWithStaleFile()
            WatchStateOwner.launchReload = { request, _ -> requests++; lane.launch { results += IdentityBarrier.selectProfile(request) } }
            store.quarantineFails = true
            h.loadInApply(1)
            assertLeftLive("b3 hold", retries = 0)
            assertEquals(1, requests, "[b3] the one retry was requested")

            h.setRuntime(h.closed(1)) // an auth window opens and stays open
            lane.runCurrent()
            assertTrue(results.isEmpty(), "[b3] the retry waits for the window")
            lane.advanceTimeBy(IdentityBarrier.drainDeadlineMs + 1)
            lane.runCurrent()
            val result = results.single()
            assertTrue(result !is TransitionResult.Done, "[b3] the retry is refused at the drain deadline: $result")
            assertEquals(1, store.quarantineAttempts.size, "[b3] the refused retry never ran the load")
            assertLeftLive("b3 after the refusal", retries = 0)

            h.setRuntime(h.open(1))
            IdentityLocks.withCommit {
                h.relist(1, "srv-c")
                WatchStateOwner.onListPublishedLocked()
            }
            assertEquals(2, requests, "[b3] the list exit still requests the reload")
        } finally {
            IdentityBarrier.replaceLaneScopeForTest(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        }
    }

    @Test
    fun b2_anExhaustedHoldStillLeavesThroughTheExistingListExit() {
        startWithStaleFile()
        store.quarantineFails = true
        h.loadInApply(1)
        h.loadInApply(1)
        assertLeftLive("b2 exhausted", retries = 1)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 b2] no request while exhausted")

        // A new row id is a new dedup key, so this exit would ask again even without the Exhausted branch's
        // dedup clear; h covers that clear on the same row.
        h.relist(1, "srv-c")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(2, h.reloads.size, "[Codex r8 P2 b2] the held slot's list exit still requests its reload")
        assertEquals("srv-c", h.reloads.last().row?.id, "[Codex r8 P2 b2] for the new row")
    }

    @Test
    fun c_theRecoveryHoldIsHeldRecoveryAndRequestsNoReload() {
        h.start()
        // A live file another account owns, found while the recovery hook runs: left in place (R-REC).
        store.setFile(1, FakeFile(FileStamp(AccountKey.Account("user-other"), Incarnation.Server("srv-x")), listOf("t-1"), "foreign"))
        loadUnderRecovery(1)

        val state = held("c")
        assertEquals(HoldCause.Recovery, state.cause, "[Codex r8 P2 c] the R-REC hold has cause Recovery")
        assertEquals(0, state.retries, "[Codex r8 P2 c] Recovery holds carry retries 0")
        assertTrue(h.reloads.isEmpty(), "[Codex r8 P2 c] the recovery hold requests no reload, got ${h.reloads.size}")
        assertTrue(store.quarantineAttempts.isEmpty(), "[Codex r8 P2 c] nothing was quarantined under recovery")
        assertNotNull(store.files[1], "[Codex r8 P2 c] the foreign file stays in place")
    }

    @Test
    fun d_theRetryIsRequestedAfterTheCommitUnlockWhileTheWindowIsStillOpen() {
        startWithStaleFile()
        store.quarantineFails = true
        class Seen(val request: SelectRequest, val commitDepth: Int, val applyDepth: Int, val state: LoadState)
        val lock = SynchronizedObject()
        val seen = mutableListOf<Seen>()
        WatchStateOwner.launchReload = { request, _ ->
            val s = Seen(request, IdentityLocks.commitDepth, IdentityLocks.applyDepth, h.loaded())
            synchronized(lock) { seen += s }
        }

        h.loadInWindow(1)

        val all = synchronized(lock) { seen.toList() }
        assertEquals(1, all.size, "[Codex r8 P2 d] one request from the window's load, got ${all.size}")
        val one = all.single()
        assertEquals(0, one.commitDepth, "[Codex r8 P2 d] the request is issued after the outermost commit unlock (afterCommitUnlock)")
        assertTrue(one.applyDepth > 0, "[Codex r8 P2 d] the account window (apply lock) is still open when the request is issued")
        val state = one.state
        assertIs<LoadState.Held>(state, "[Codex r8 P2 d] the Held state is installed before the request, got $state")
        assertEquals(HoldCause.QuarantineLeftLive, state.cause, "[Codex r8 P2 d] the installed hold is QuarantineLeftLive")
        assertEquals(SelectOrigin.IncarnationChanged, one.request.origin, "[Codex r8 P2 d] an ordinary select")
    }

    @Test
    fun e1_aReserveTimeListHoldNeverRetries() {
        // A signed-in row with no server id: reserve-time hold (AM), cause List.
        h.start(rows = listOf(h.row(1, id = "")))
        h.loadInApply(1)
        val reserve = held("e reserve")
        assertEquals(HoldCause.List, reserve.cause, "[Codex r8 P2 e] a reserve-time hold is a list hold")
        assertEquals(0, reserve.retries, "[Codex r8 P2 e] list holds carry retries 0")
        assertTrue(h.reloads.isEmpty(), "[Codex r8 P2 e] no retry from a reserve-time list hold")
        h.loadInApply(1)
        assertTrue(h.reloads.isEmpty(), "[Codex r8 P2 e] loading again does not start a retry either")
    }

    @Test
    fun e2_slotGoneNeverRetries() {
        // The slot leaves the list under a loaded owner: SlotGone, cause List, no request.
        h.start(rows = listOf(h.row(1), h.row(2)))
        h.load(1)
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(2)), 2)
            WatchStateOwner.onListPublishedLocked()
        }
        val gone = held("e slot gone")
        assertEquals(HoldCause.List, gone.cause, "[Codex r8 P2 e] SlotGone is a list hold")
        assertEquals(0, gone.retries, "[Codex r8 P2 e] SlotGone carries retries 0")
        assertTrue(h.reloads.isEmpty(), "[Codex r8 P2 e] SlotGone requests no reload, got ${h.reloads.size}")
    }

    @Test
    fun e3_markReplacedIsAListHoldWithOnlyItsOwnRequest() {
        // A replaced profile: cause List; the one request is the list path's own, not a hold retry.
        h.start()
        h.load()
        h.relist(1, "srv-replaced")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        val replaced = held("e replaced")
        assertEquals(HoldCause.List, replaced.cause, "[Codex r8 P2 e] markReplaced is a list hold")
        assertEquals(0, replaced.retries, "[Codex r8 P2 e] markReplaced carries retries 0")
        assertEquals(1, h.reloads.size, "[Codex r8 P2 e] only the list path's own request, no retry on top")
    }

    @Test
    fun f_twoSeparateEpisodesEachGetOneRetry() {
        startWithStaleFile()
        store.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("f episode 1", retries = 0)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 f] episode 1: one request")

        store.quarantineFails = false
        h.loadInApply(1)
        val first = h.loaded()
        assertIs<LoadState.Loaded>(first, "[Codex r8 P2 f] episode 1 ends with a Loaded install, got $first")

        // Episode 2: the slot is replaced again and the new stale file's quarantine copy fails.
        store.seedFile(1, first.ref, listOf("b-1"))
        h.relist(1, "srv-c")
        store.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("f episode 2", retries = 0)
        assertEquals(2, h.reloads.size, "[Codex r8 P2 f] episode 2 gets its own one request (the count restarted after the Loaded install)")
        assertEquals("srv-c", h.reloads.last().row?.id, "[Codex r8 P2 f] for the new row")

        h.loadInApply(1) // episode 2's retry fails as well
        assertLeftLive("f episode 2 retry", retries = 1)
        assertEquals(2, h.reloads.size, "[Codex r8 P2 f] episode 2 is exhausted after its one retry")
    }

    @Test
    fun g_aRetryGetsPastTheDedupOfTheReloadThatLedToTheHold() {
        h.start()
        val refA = h.load()
        store.seedFile(1, refA, listOf("a-1"))
        // The list hook replaces the slot: markReplaced holds (List) and requests the reload for (slot, srv-b).
        h.relist(1, "srv-b")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(1, h.reloads.size, "[Codex r8 P2 g] markReplaced requested the reload that leads to the hold")
        assertEquals("srv-b", h.reloads.single().row?.id, "[Codex r8 P2 g] for the new row")

        store.quarantineFails = true
        h.loadInApply(1) // that reload's load: the copy fails
        assertLeftLive("g hold", retries = 0)
        assertEquals(2, h.reloads.size, "[Codex r8 P2 g] the retry is a second request, not deduped against the reload that led to the hold")
        assertEquals("srv-b", h.reloads.last().row?.id, "[Codex r8 P2 g] for the same row")
        assertEquals(SelectOrigin.IncarnationChanged, h.reloads.last().origin, "[Codex r8 P2 g] an ordinary select")
    }

    @Test
    fun h_anExhaustedHoldLeavesThroughTheSameRowsListExit() {
        startWithStaleFile()
        store.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("h first hold", retries = 0)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 h] one retry request")

        h.loadInApply(1) // the retry, same row srv-b, the copy still fails
        // BUG-304: the retry's select ran that load and returns Done (O2); the recording seam reports its end as the default does.
        WatchStateOwner.reportReloadEnded(h.reloadTickets.single(), refused = false)
        assertLeftLive("h exhausted", retries = 1)
        assertEquals(1, h.reloads.size, "[Codex r8 P2 h] exhausted: no new request")

        // The same list again: ListChange.None on a Held whose row has an id ("held slot gained an id").
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(2, h.reloads.size, "[Codex r8 P2 h] exactly one new request from the list exit; exhaustion cleared the dedup for the unchanged row")
        assertEquals("srv-b", h.reloads.last().row?.id, "[Codex r8 P2 h] for the same row")
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertEquals(2, h.reloads.size, "[Codex r8 P2 h] a repeated publish of the same list is deduped again")
    }
}
