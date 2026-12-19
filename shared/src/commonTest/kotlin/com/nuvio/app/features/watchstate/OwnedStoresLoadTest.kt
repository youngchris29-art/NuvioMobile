package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.watchstate.rules.PersistDropReason
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * O1b B-T1 (spec D1): the owner's two stores, driven through the REAL load step, sections and
 * queues over two fakes. Both stores install in one section under one txn or neither does; the
 * quarantine runs phase A (copy and confirm) for every L1/L3 store before any phase B (re-read and
 * remove), and a failure in either holds the slot as ONE HoldExit episode; the retry decides each
 * store from disk; a section may write one store; a read or stage failure in either installs
 * `Unloaded` for both; hold, unload and clear cover both, and the clear closes both queues for every
 * account either has work for.
 */
class OwnedStoresLoadTest {
    private val h = OwnerHarness()
    private val progress get() = h.store
    private val watched get() = h.watched

    @AfterTest
    fun tearDown() = h.stop()

    /** Loads A at slot 1, seeds both stores with A's files and relists the slot as B: the next load meets A's files in both (L3). */
    private fun startWithStaleFiles(): ProfileRef {
        h.start()
        val refA = h.load()
        progress.seedFile(1, refA, listOf("p-a"))
        watched.seedFile(1, refA, listOf("w-a"))
        h.relist(1, "srv-b")
        progress.steps.clear()
        return refA
    }

    private fun assertLeftLive(tag: String, retries: Int) {
        val state = h.loaded()
        assertIs<LoadState.Held>(state, "[B-T1 $tag] expected Held, got $state")
        assertEquals(HoldCause.QuarantineLeftLive, state.cause, "[B-T1 $tag] cause")
        assertEquals(retries, state.retries, "[B-T1 $tag] one HoldExit episode for the slot")
        assertNull(WatchStateOwner.view.value.ref, "[B-T1 $tag] a hold shows nothing")
        assertTrue(WatchStateOwner.view.value.watched.items.isEmpty(), "[B-T1 $tag] no watched rows while held")
    }

    private fun rows(view: WatchView) = view.progress.entries.map { it.videoId } to view.watched.items.map { it.id }

    @Test
    fun bothStoresInstallInOneSectionUnderOneTxn() {
        h.start()
        progress.seedFile(1, null, listOf("p-1"))
        watched.seedFile(1, null, listOf("w-1"))
        val ref = h.load()

        assertEquals(listOf("install:progress", "install:watched"), progress.steps.all, "[B-T1] both staged parts install, nothing quarantined (L4)")
        val txn = progress.installTxns.single()
        assertSame(txn, watched.installTxns.single(), "[B-T1] both installs ran under the one txn of one commit section")
        assertEquals(ref, txn.ref)
        val view = WatchStateOwner.view.value
        assertEquals(ref, view.ref)
        assertEquals(txn.seq, view.seq)
        assertEquals(listOf("p-1") to listOf("w-1"), rows(view), "[B-T1] one view carries both parts")
    }

    @Test
    fun aStageOrReadFailureInEitherStoreInstallsUnloadedForBoth() {
        val failures = listOf<Pair<String, (Boolean) -> Unit>>(
            "progress stage" to { on -> progress.failStage = on },
            "watched stage" to { on -> watched.failStage = on },
            "progress read" to { on -> progress.failRead = on },
            "watched read" to { on -> watched.failRead = on },
        )
        h.start()
        progress.seedFile(1, null, listOf("p-1"))
        watched.seedFile(1, null, listOf("w-1"))
        for ((name, fail) in failures) {
            h.load()
            val clears = progress.clears to watched.clears
            val installs = progress.installs.size to watched.installs.size
            fail(true)
            assertFails("[B-T1 $name] the must-succeed step rethrows") { h.loadInApply(1) }
            fail(false)
            val state = h.loaded()
            assertIs<LoadState.Unloaded>(state, "[B-T1 $name] Unloaded for both, got $state")
            assertEquals(installs, progress.installs.size to watched.installs.size, "[B-T1 $name] neither store installed")
            assertEquals(clears.first + 1, progress.clears, "[B-T1 $name] progress memory cleared")
            assertEquals(clears.second + 1, watched.clears, "[B-T1 $name] watched memory cleared")
            val view = WatchStateOwner.view.value
            assertNull(view.ref, "[B-T1 $name] no ref")
            assertEquals(emptyList<String>() to emptyList(), rows(view), "[B-T1 $name] an empty view, both parts")
        }
    }

    @Test
    fun phaseARunsForEveryStoreBeforeAnyPhaseB() {
        startWithStaleFiles()
        h.loadInApply(1)

        assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(
            listOf("A:progress", "A:watched", "B:progress", "B:watched", "install:progress", "install:watched"),
            progress.steps.all,
            "[B-T1] copies first, removals only after every copy is confirmed",
        )
        assertEquals(1, progress.quarantined.size)
        assertEquals(1, watched.quarantined.size)
        assertNull(progress.files[1], "[B-T1] progress file moved aside")
        assertNull(watched.files[1], "[B-T1] watched file moved aside")
        assertEquals(emptyList<String>() to emptyList(), rows(WatchStateOwner.view.value), "[B-T1] both start empty (L3)")
    }

    @Test
    fun progressCopiedThenWatchedCopyFailsRemovesNothingAndHolds() {
        startWithStaleFiles()
        watched.quarantineFails = true
        h.loadInApply(1)

        assertLeftLive("watched copy fails", retries = 0)
        assertEquals(listOf("A:progress", "A:watched"), progress.steps.all, "[B-T1] no phase B after a failed copy")
        assertNotNull(progress.files[1], "[B-T1] the progress file stays although its copy was confirmed")
        assertNotNull(watched.files[1], "[B-T1] the watched file stays")
        assertEquals(1, h.reloads.size, "[B-T1] one retry requested for the slot")
    }

    @Test
    fun progressQuarantinedThenWatchedHoldsAndTheRetryDecidesEachStoreFromDisk() {
        startWithStaleFiles()
        watched.changedAfterCopy = true
        h.loadInApply(1)

        assertLeftLive("watched changed in phase B", retries = 0)
        assertEquals(listOf("A:progress", "A:watched", "B:progress", "B:watched"), progress.steps.all)
        assertNull(progress.files[1], "[B-T1] progress was removed before watched held")
        assertNotNull(watched.files[1], "[B-T1] the changed watched file stays live")
        assertEquals(1, h.reloads.size)

        // The retry: progress has no file now (L5, nothing to quarantine); watched is quarantined again.
        watched.changedAfterCopy = false
        progress.steps.clear()
        h.loadInApply(1)
        assertIs<LoadState.Loaded>(h.loaded(), "[B-T1] the retry installs")
        assertEquals(listOf("A:watched", "B:watched", "install:progress", "install:watched"), progress.steps.all, "[B-T1] each store decided from disk")
        assertEquals(1, progress.quarantineAttempts.size, "[B-T1] progress is not quarantined twice")
        assertEquals(2, watched.quarantineAttempts.size)
        assertEquals(emptyList<String>() to emptyList(), rows(WatchStateOwner.view.value))
        assertEquals(1, h.reloads.size, "[B-T1] a successful retry asks for nothing more")
    }

    @Test
    fun theReverseOrderHoldsTooAndRemovesNothingMore() {
        startWithStaleFiles()
        progress.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("progress copy fails", retries = 0)
        assertEquals(listOf("A:progress"), progress.steps.all, "[B-T1] the watched copy is not even made")
        assertNotNull(progress.files[1])
        assertNotNull(watched.files[1])

        // Watched copied, progress changed in phase B: watched's phase B never runs.
        progress.quarantineFails = false
        progress.changedAfterCopy = true
        progress.steps.clear()
        h.loadInApply(1)
        assertLeftLive("progress changed in phase B", retries = 1)
        assertEquals(listOf("A:progress", "A:watched", "B:progress"), progress.steps.all, "[B-T1] nothing more removed")
        assertNotNull(progress.files[1])
        assertNotNull(watched.files[1], "[B-T1] the watched file stays although its copy was confirmed")
        assertEquals(1, h.reloads.size, "[B-T1] the second hold is the same episode: exhausted, no second request")
    }

    @Test
    fun repeatedHoldsAcrossTheTwoStoresAreOneEpisode() {
        startWithStaleFiles()
        progress.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("first hold (progress)", retries = 0)
        assertEquals(1, h.reloads.size)

        progress.quarantineFails = false
        watched.quarantineFails = true
        h.loadInApply(1)
        assertLeftLive("second hold (watched)", retries = 1)
        assertEquals(1, h.reloads.size, "[B-T1] exhausted after one retry, whichever store held")
        assertTrue(progress.quarantined.isEmpty() && watched.quarantined.isEmpty(), "[B-T1] nothing removed in either hold")
    }

    @Test
    fun aSectionMayWriteOnlyOneStore() {
        h.start()
        progress.seedFile(1, null, listOf("p-1"))
        watched.seedFile(1, null, listOf("w-1"))
        h.load()
        val before = WatchStateOwner.view.value

        assertIs<SectionResult.Done<*>>(WatchStateOwner.sectionCurrent("watched-only") { watched.put(it, "w-2") })
        val afterWatched = WatchStateOwner.view.value
        assertSame(before.progress, afterWatched.progress, "[B-T1] a watched-only section keeps the progress part")
        assertEquals(listOf("w-1", "w-2"), afterWatched.watched.items.map { it.id })
        assertEquals(before.ref to before.seq, afterWatched.ref to afterWatched.seq, "[B-T1] under the same load")

        assertIs<SectionResult.Done<*>>(WatchStateOwner.sectionCurrent("progress-only") { progress.put(it, "p-2") })
        val afterProgress = WatchStateOwner.view.value
        assertSame(afterWatched.watched, afterProgress.watched, "[B-T1] a progress-only section keeps the watched part")
        assertEquals(listOf("p-1", "p-2"), afterProgress.progress.entries.map { it.videoId })
    }

    @Test
    fun holdAndUnloadCoverBothStores() {
        h.start()
        watched.seedFile(1, null, listOf("w-1"))
        h.load()
        val clears = progress.clears to watched.clears

        WatchStateOwner.unloadUnless(AccountKey.Account("user-shown"))
        assertIs<LoadState.Unloaded>(h.loaded())
        assertEquals(clears.first + 1 to clears.second + 1, progress.clears to watched.clears, "[B-T1] unload clears both")
        assertTrue(WatchStateOwner.view.value.watched.items.isEmpty())

        // R-REC: a load under the recovery hook meets another account's file in one store and holds both.
        watched.seedFile(1, ProfileRef(AccountKey.Account("user-x"), 1, Incarnation.Server("srv-x")), listOf("x"))
        val settled = h.open(1)
        IdentityRuntime.setForTest(h.closed(1).copy(hookRecovery = true))
        try {
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            IdentityRuntime.setForTest(settled)
        }
        val held = h.loaded()
        assertIs<LoadState.Held>(held)
        assertEquals(HoldCause.Recovery, held.cause)
        assertEquals(clears.first + 2 to clears.second + 2, progress.clears to watched.clears, "[B-T1] a hold clears both")
        assertTrue(watched.quarantineAttempts.isEmpty(), "[B-T1] nothing quarantined under recovery")
    }

    @Test
    fun theClearStepClosesBothQueuesForEveryAccountEitherHasWorkFor() = runBlocking {
        h.start()
        h.load()
        val seq = h.loaded().seq
        val other = AccountKey.Account("user-other")
        val gate = CompletableDeferred<Unit>()
        watched.writeHook = { gate.await(); true }
        // A watched write of another account held in flight: only the watched queue has work for it. It
        // goes to slot 2, which no load owns: slot 1's owner drops another ref's request at Q2 (D13).
        watched.queue.enqueue(PersistRequest(2, other, seq, FakeFile(null, listOf("o"), "other"), owner = ProfileRef(other, 2, Incarnation.Server("other"))))
        assertEquals(setOf(other), watched.queue.accountsWithWork())
        assertTrue(progress.queue.accountsWithWork().isEmpty())
        val clears = progress.clears to watched.clears

        // G11 (2026-12-18): the gate opens once the clear step's close is waiting for the held write
        // (its WaitFor output), not after a fixed delay; a clear that never waits for it fails here.
        val closeWaits = CompletableDeferred<Unit>()
        watched.queue.onOutput = { if (it is PersistOutput.WaitFor) closeWaits.complete(Unit) }
        val clear = launch(Dispatchers.Default) { WatchStateOwner.clear() }
        try {
            withTimeout(5_000) { closeWaits.await() }
        } finally {
            gate.complete(Unit)
        }
        clear.join()
        watched.queue.onOutput = {}

        assertIs<LoadState.Unloaded>(h.loaded())
        assertEquals(clears.first + 1 to clears.second + 1, progress.clears to watched.clears, "[B-T1] the clear empties both")
        val lock = SynchronizedObject()
        val dropped = mutableListOf<String>()
        progress.queue.onOutput = { if (it is PersistOutput.Dropped && it.reason == PersistDropReason.Closed) synchronized(lock) { dropped += "progress:${it.request.account}" } }
        watched.queue.onOutput = { if (it is PersistOutput.Dropped && it.reason == PersistDropReason.Closed) synchronized(lock) { dropped += "watched:${it.request.account}" } }
        for (account in listOf(h.account, other)) {
            progress.queue.enqueue(PersistRequest(1, account, seq, FakeFile(null, emptyList(), "late"), owner = ProfileRef(account, 1, Incarnation.Server("late"))))
            watched.queue.enqueue(PersistRequest(1, account, seq, FakeFile(null, emptyList(), "late"), owner = ProfileRef(account, 1, Incarnation.Server("late"))))
        }
        assertEquals(
            setOf("progress:${h.account}", "watched:${h.account}", "progress:$other", "watched:$other"),
            synchronized(lock) { dropped.toSet() },
            "[B-T1] both queues closed for the loaded account and for the account only the watched queue had work for",
        )
    }
}
