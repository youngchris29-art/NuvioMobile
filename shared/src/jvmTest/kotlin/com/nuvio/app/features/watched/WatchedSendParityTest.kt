package com.nuvio.app.features.watched

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitWatchedPersisted
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * O1b B-T14 (spec D3, revision 4.4, decision CH): every send keeps the tip's capture, taken in the
 * mutation's section after its memory change and persist request, and is launched once after the
 * outermost unlock on the scope it captured. Each send site runs in base mode (the tip's code) and
 * in barrier mode under the owner fixture against a recording Nuvio Sync adapter: the recorded calls
 * are equal; the capture comes after the memory change and the persist request; the commit lock is
 * not held when the adapter runs; a wipe between capture and launch runs nothing; a refused section
 * sends nothing; the acknowledging write runs only in a section of the captured ref. The last tests
 * answer the persist-order question (under the queue a send can start before its file write lands).
 */
class WatchedSendParityTest {
    private data class Call(val op: String, val profileId: Int, val ids: List<String>)

    private inner class RecordingAdapter : WatchedSyncAdapter {
        val calls = CopyOnWriteArrayList<Call>()
        val commitDepths = CopyOnWriteArrayList<Int>()
        val problems = CopyOnWriteArrayList<String>()
        @Volatile var gate: CompletableDeferred<Unit>? = null
        @Volatile var entered = CompletableDeferred<Unit>()
        /** The job the first recorded call ran on (the send's launch on WR's account scope). */
        @Volatile var pushJob: Job? = null

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()

        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = record("push", profileId, items, expectPresent = true)

        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = record("delete", profileId, items, expectPresent = false)

        private suspend fun record(op: String, profileId: Int, items: Collection<WatchedItem>, expectPresent: Boolean) {
            commitDepths += IdentityLocks.commitDepth
            // The capture came after the memory change and after the persist request of the same mutation.
            for (item in items) {
                if (heldNow(item.id) != expectPresent) problems += "$op ${item.id}: memory change not before the capture"
                if (!persistRequestedFor(item.id, expectPresent)) problems += "$op ${item.id}: persist request not before the capture"
            }
            events += "send:$op"
            calls += Call(op, profileId, items.map { it.id })
            if (pushJob == null) pushJob = currentCoroutineContext()[Job]
            entered.complete(Unit)
            gate?.await()
        }
    }

    private val adapter = RecordingAdapter()
    private lateinit var originalAdapter: WatchedSyncAdapter
    private val events = CopyOnWriteArrayList<String>()
    private val persisted = CopyOnWriteArrayList<StoredWatchedPayload>()
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()
    private val key = watchedPayloadKey(1)
    private val indexKey = "watched_quarantine_index"

    /** O1b W5 (D5): the frame's ref every barrier-mode action carries (the fixture's). */
    private var ref: ProfileRef? = null

    /** The fixture's enter resets the queue, dropping its onOutput hook (G5), so the hook is attached again after it. */
    private fun enterBarrier(): ProfileRef = OwnerFixture.enter(slot = 1).also { ref = it; recordQueue() }

    private fun recordQueue() {
        WatchedRepository.ownedWatchedQueue.onOutput = { output ->
            // Write: picked at once; NoPick: queued behind a write in flight. Either means the request was made.
            if (output is PersistOutput.Write) persisted += output.write.request.payload
            if (output is PersistOutput.Write || output == PersistOutput.NoPick) events += "persist"
        }
    }

    // The action entry points as each mode's caller makes them: with the frame's ref in barrier mode.
    private fun mark(item: WatchedItem) =
        if (IdentityGate.barrierMode) WatchedRepository.markWatched(item, checkNotNull(ref)) else WatchedRepository.markWatched(item)

    private fun unmark(item: WatchedItem) =
        if (IdentityGate.barrierMode) WatchedRepository.unmarkWatched(item, checkNotNull(ref)) else WatchedRepository.unmarkWatched(item)

    /** The completion cascade: barrier mode's leaf in the upsert's section (here a section of its own). */
    private fun cascade(item: WatchedItem) {
        if (IdentityGate.barrierMode) {
            WatchStateOwner.sectionCurrent("test.cascade") { txn -> WatchedRepository.markFromCompletionLocked(txn, item, syncRemote = true) }
        } else {
            WatchedRepository.markWatchedFromPlaybackCompletion(item, syncRemote = true)
        }
    }

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("WatchedSendParityTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = adapter
        IdentityGate.barrierMode = false
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        recordQueue()
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if ("[WatchState]" in message) lines += message
            }
        })
    }

    @AfterTest
    fun leave() {
        try {
            if (savedWriters.isNotEmpty()) Logger.setLogWriters(savedWriters)
            adapter.gate?.complete(Unit)
            WatchedRepository.ownedWatchedQueue.onOutput = {}
            WatchedRepository.syncAdapter = originalAdapter
            // G4: unconditional; exit skips the owner's clear when barrier mode is already off.
            OwnerFixture.exit(slot = 1)
            IdentityGate.barrierMode = false
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            PersistedSignInKeys.blank("WatchedSendParityTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(key)
        WatchedStorage.removeKey(watchedPayloadKey(ProfileRepository.activeProfileId))
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** The rows a mutation published: the owner's view in barrier mode, the legacy flow in base mode. */
    private fun heldNow(id: String): Boolean =
        if (IdentityGate.barrierMode) WatchStateOwner.view.value.watched.items.any { it.id == id }
        else WatchedRepository.uiState.value.items.any { it.id == id }

    /**
     * Barrier mode: the mutation (marked in [events]) made its persist request on the queue before this
     * send. Base mode: the tip's synchronous save landed with the change.
     */
    private fun persistRequestedFor(id: String, present: Boolean): Boolean =
        if (IdentityGate.barrierMode) "persist" in events.drop(events.lastIndexOf("mutation") + 1)
        else WatchedStorage.loadPayload(WatchedRepository.loadedProfileId).orEmpty().contains("\"$id\"") == present

    private fun awaitCalls(count: Int) {
        val until = System.currentTimeMillis() + 5_000
        while (adapter.calls.size < count && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(adapter.calls.size >= count, "expected $count calls, saw ${adapter.calls}")
    }

    private fun acknowledged(): Boolean {
        val raw = WatchedStorage.loadPayload(WatchedRepository.loadedProfileId)?.takeIf { it.isNotBlank() } ?: return false
        return Json { ignoreUnknownKeys = true }.decodeFromString<StoredWatchedPayload>(raw).lastSuccessfulPushEpochMs > 0L
    }

    private fun awaitAcknowledged() {
        val until = System.currentTimeMillis() + 5_000
        while (!acknowledged() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(acknowledged(), "the acknowledging write did not land")
    }

    /** The four send sites of the rev 4.4 table, in one order, in the current mode; returns the recorded calls. */
    private fun runSendSites(): List<Call> {
        // Site 1: markWatched (pushMarksToServer), then its acknowledging write (recordSuccessfulPush).
        events += "mutation"
        mark(item("tt-a"))
        awaitCalls(1)
        awaitAcknowledged()
        // Site 2: the completion cascade (push = marksPush, push?.invoke()).
        events += "mutation"
        cascade(item("tt-b"))
        awaitCalls(2)
        // Site 3: an unmark that removed items (pushDeleteToServer(removedItems)).
        events += "mutation"
        unmark(item("tt-a"))
        awaitCalls(3)
        // Site 4: a provider source with no local match (pushDeleteToServer(items)); its only
        // destinations are connected tracker providers, none here, so the Nuvio adapter sees nothing.
        // G8: every job the site launched on WR's account scope has ended before the calls are read.
        joinWatchedLaunches("site 4 (provider source, no local match)") {
            WatchedRepository.activateSource(WatchProgressSource.SIMKL)
            unmark(item("tt-c"))
            WatchedRepository.activateSource(WatchProgressSource.NUVIO_SYNC)
        }
        return adapter.calls.toList()
    }

    private fun expected(slot: Int) = listOf(
        Call("push", slot, listOf("tt-a")),
        Call("push", slot, listOf("tt-b")),
        Call("delete", slot, listOf("tt-a")),
    )

    @Test
    fun baseModeRunsTheTipsSends() {
        WatchedRepository.ensureLoaded()
        val calls = runSendSites()
        assertEquals(expected(WatchedRepository.loadedProfileId), calls)
        assertEquals(emptyList(), adapter.problems.toList())
        assertTrue(adapter.commitDepths.all { it == 0 }, "${adapter.commitDepths}")
    }

    @Test
    fun barrierModeRecordsTheSameCallsCapturedAfterTheChangeAndLaunchedUnlocked() {
        enterBarrier()
        val calls = runSendSites()
        assertEquals(expected(1), calls, "B-T14: barrier mode's sends differ from the tip's")
        assertEquals(emptyList(), adapter.problems.toList(), "B-T14: capture point")
        assertTrue(adapter.commitDepths.all { it == 0 }, "B-T14: the commit lock was held when the adapter ran: ${adapter.commitDepths}")
        // Each send's persist request came first.
        val sends = events.withIndex().filter { it.value.startsWith("send:") }
        sends.forEach { (index, _) -> assertTrue(events.take(index).contains("persist"), "B-T14: a send before any persist request: $events") }
    }

    @Test
    fun aWipeBetweenTheCaptureAndTheLaunchRunsNothingAndTheLaunchNeverReReadsTheScope() {
        enterBarrier()
        // Nested in an outer commit section, the launch waits for the outermost unlock; the wipe's
        // scope rotation runs in between and cancels the captured scope.
        // G8: the launches on the wiped scope and on the one rebuilt after it are joined before the check.
        joinWatchedLaunches("the mark captured before a wipe") {
            IdentityLocks.withCommit {
                mark(item("tt-wiped"))
                WatchedRepository.clearLocalState()
            }
        }
        joinWatchedLaunches("the unmark captured before a wipe") {
            IdentityLocks.withCommit {
                unmark(item("tt-wiped"))
                WatchedRepository.clearLocalState()
            }
        }
        assertTrue(adapter.calls.isEmpty(), "B-T14: a send captured before the wipe ran (on the rebuilt scope?): ${adapter.calls}")

        // Control: a send captured after the rotation runs on the new scope.
        mark(item("tt-after"))
        awaitCalls(1)
        assertEquals(listOf(Call("push", 1, listOf("tt-after"))), adapter.calls.toList())
    }

    @Test
    fun aRefusedSectionSendsNothing() {
        enterBarrier()
        WatchStateOwner.clear()
        // G8: every job the refused actions launched on WR's account scope has ended before the check.
        joinWatchedLaunches("the refused sections") {
            mark(item("tt-refused"))
            unmark(item("tt-refused"))
            cascade(item("tt-refused"))
            // O1b W5 (D5): without the frame's ref a barrier-mode action is refused as well.
            WatchedRepository.markWatched(item("tt-refused"))
            WatchedRepository.unmarkWatched(item("tt-refused"))
        }
        assertTrue(adapter.calls.isEmpty(), "B-T14: a refused section sent: ${adapter.calls}")
    }

    @Test
    fun theAcknowledgingWriteRunsOnlyInASectionOfTheCapturedRef() = runBlocking {
        val first = enterBarrier()
        adapter.gate = CompletableDeferred()
        mark(item("tt-ack"))
        withTimeout(5_000) { adapter.entered.await() }
        // G8: the push's own job, which runs the acknowledging write after the push returns.
        val push = checkNotNull(adapter.pushJob) { "the push ran on no job" }

        // The profile is replaced (another incarnation of slot 1) while the push is in flight.
        val replaced = OwnerFixture.row(1, id = "srv-replaced")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced), activeProfile = replaced)
        OwnerFixture.loadInApply(1, transitionId = 2)
        val second = assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest()).ref
        assertNotEquals(first, second)
        // The reload's own requests were made in loadInApply (outputs are reported in the call); let them land.
        awaitWatchedPersisted("WatchedSendParityTest: the reload's writes")
        persisted.clear()
        lines.clear()

        adapter.gate?.complete(Unit)
        // G8: the push's job ended, so its acknowledging write's section has run (or been refused).
        withTimeout(5_000) { push.join() }
        assertTrue(
            lines.any { it.startsWith("[WatchState] section watched.acknowledgePush: Refused(") },
            "B-T14: the acknowledging write under another ref was not refused: $lines",
        )
        assertTrue(persisted.isEmpty(), "B-T14: the acknowledging write reached the queue under another ref")
        awaitWatchedPersisted("WatchedSendParityTest.theAcknowledgingWriteRunsOnlyInASectionOfTheCapturedRef")
        assertFalse(acknowledged(), "B-T14: the acknowledgement landed in the replaced profile's file")
    }

    /**
     * Persist order (4.4): the process dies after a mark's send started and before its write landed.
     * The next load reads the old file (without the mark); the next snapshot pull merges the server's
     * rows, which carry the mark, so the mark is restored. Nuvio Sync: `acknowledgeDirtyByPresence`
     * false; a provider source: true. Pure merge, as `pullSnapshotFromAdapter` calls it.
     */
    @Test
    fun aMarkLostToACrashBeforeItsWriteIsRestoredByTheNextSnapshotPull() {
        val marked = item("tt-crash")
        val key = watchedItemKey("movie", "tt-crash")
        for (provider in listOf(false, true)) {
            val merged = mergeWatchedSnapshot(serverItems = listOf(marked), localItems = emptyList(), dirtyKeys = emptySet(), acknowledgeDirtyByPresence = provider)
            assertTrue(key in merged.items, "provider=$provider: the mark was not restored")
        }
    }

    /**
     * The delete counterpart: the old file still holds the item. Not dirty (its mark was acknowledged),
     * the next snapshot pull drops it again. Still dirty in the old file (its mark never acknowledged),
     * the merge keeps it: the item comes back, for both source kinds. At the tip that order cannot
     * happen (the file write lands before the launch); under the queue it can.
     */
    @Test
    fun aDeleteLostToACrashBeforeItsWriteIsRemovedAgainUnlessTheItemWasStillDirty() {
        val stale = item("tt-deleted")
        val key = watchedItemKey("movie", "tt-deleted")
        for (provider in listOf(false, true)) {
            val clean = mergeWatchedSnapshot(serverItems = emptyList(), localItems = listOf(stale), dirtyKeys = emptySet(), acknowledgeDirtyByPresence = provider)
            assertFalse(key in clean.items, "provider=$provider: an acknowledged item survived the server's delete")
            val dirty = mergeWatchedSnapshot(serverItems = emptyList(), localItems = listOf(stale), dirtyKeys = setOf(key), acknowledgeDirtyByPresence = provider)
            assertTrue(key in dirty.items, "provider=$provider: the documented resurrection of a still-dirty item changed")
        }
    }
}
