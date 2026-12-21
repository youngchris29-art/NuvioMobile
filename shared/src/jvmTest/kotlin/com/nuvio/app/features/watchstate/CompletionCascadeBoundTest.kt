package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.PlayerSaveKind
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * O1b W5 B-T7 (D5, spec 2.7): barrier mode's completion cascade is a sibling leaf in the upsert's
 * owner section, after the progress leaf returned. There is no after-unlock hop any more, so no
 * identity change can land between the progress write and the watched write; the cascade never
 * loads (no store load, no `TrackingSettingsRepository.ensureLoaded()`), and with tracking settings
 * not loaded it makes the local mark and skips the remote push, logged.
 *
 * Production lines: WatchProgressRepository.kt upsert (the `loadedTxnLocked()` call into
 * `WatchingActions.onProgressEntryCompletedLocked`); WatchedRepository.kt `markFromCompletionLocked`
 * (the `isLoaded` check and its log line, the push handed to `txn.afterUnlock`).
 *
 * Spec B-T7, revision 4.13 (the last three groups below):
 *  1. atomicity (invariant): a completing upsert held at its progress leaf keeps a profile switch
 *     and an account wipe waiting; both writes land in one owner section (no unlock between the
 *     progress guard and the watched guard), so the switch leaves both with the outgoing profile and
 *     the wipe erases both;
 *  2. nothing loaded (invariant): Held, Unloaded and the wipe's clear step running; a completion
 *     writes neither store, changes neither file and loads nothing (a sentinel on disk never shows);
 *  3. (inverted by O2 Stage A) a late player completion after the next account opened in the same
 *     slot is refused: it is bound to the old account's owner.
 */
class CompletionCascadeBoundTest {
    private class RecordingAdapter : WatchedSyncAdapter {
        val pushed = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        @Volatile var firstPush = CompletableDeferred<Unit>()
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
            pushed += profileId to items.map { it.id }
            firstPush.complete(Unit)
        }
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val adapter = RecordingAdapter()
    private val progressAdapter = RecordingSyncAdapter()
    private lateinit var originalAdapter: WatchedSyncAdapter
    private lateinit var originalProgressAdapter: ProgressSyncAdapter
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()
    private lateinit var originalCleaner: AccountDataCleaner
    private val other: AccountKey = AccountKey.Account("user-other")

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("CompletionCascadeBoundTest")
        originalCleaner = AccountDataCleanerProvider.cleaner
        WatchProgressStorage.removeKey(watchProgressPayloadKey(2))
        originalProgressAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = progressAdapter
        OwnerFixture.enter(slot = 1)
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = adapter
        WatchedRepository.clearLocalState()
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        WatchedRepository.onProfileChanged(1)
        WatchedRepository.ensureLoaded()
        savedWriters = Logger.config.logWriterList
        lines.clear()
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if ("[WatchState]" in message) lines += message
            }
        })
        assertEquals(1, WatchedRepository.loadedProfileId)
    }

    @AfterTest
    fun leave() {
        try {
            IdentityLocks.lockTraceForTest = null
            WatchProgressRepository.ownedPersistQueue.onOutput = {}
            if (::originalCleaner.isInitialized) AccountDataCleanerProvider.cleaner = originalCleaner
            // A write a test left queued lands before the files are blanked below (best-effort).
            runCatching { awaitBothPersisted("CompletionCascadeBoundTest.leave") }
            WatchProgressStorage.removeKey(watchProgressPayloadKey(2))
            Logger.setLogWriters(savedWriters)
            WatchedRepository.syncAdapter = originalAdapter
            WatchedRepository.clearLocalState()
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchProgressRepository.syncAdapter = originalProgressAdapter
            PersistedSignInKeys.blank("CompletionCascadeBoundTest")
        }
    }

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = "Movie $id",
        lastPositionMs = 100L, durationMs = 100L, lastUpdatedEpochMs = 1_700_000_000_000L, isCompleted = true,
    )

    /** The player's completed save for [id] (position at the end): the upsert that runs the cascade. */
    private fun completeThroughTheUpsert(id: String, profileId: Int = 1, syncRemote: Boolean = true) =
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(id, profileId), sweepSnapshot(1_200_000L), syncRemote = syncRemote)

    private fun watchedInView(id: String): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == id }
    private fun progressInView(id: String): Boolean = WatchStateOwner.view.value.progress.entries.any { it.videoId == id }
    private fun persisted(slot: Int, id: String): Boolean = WatchedStorage.loadPayload(slot).orEmpty().contains(id)
    private fun persistedSoon(slot: Int, id: String): Boolean {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            if (persisted(slot, id)) return true
            Thread.sleep(10)
        }
        return false
    }
    private fun skipLines(): List<String> = lines.filter { "completion cascade push skipped" in it }

    @Test
    fun theCompletedUpsertWritesBothStoresAndPushesTheMarkForSlotOne() = runBlocking {
        completeThroughTheUpsert("tt-control")

        assertTrue(progressInView("tt-control"), "progress row")
        assertTrue(watchedInView("tt-control"), "watched mark")
        assertTrue(persistedSoon(1, "tt-control"))
        withTimeout(10_000) { adapter.firstPush.await() }
        assertEquals(listOf(1 to listOf("tt-control")), adapter.pushed.toList())
        assertEquals(emptyList(), skipLines())
    }

    @Test
    fun withoutSyncRemoteTheMarkLandsAndNothingIsPushed() {
        // Round 2 (2026-12-18): every job the completion launched on WR's account scope has ended (a
        // push is launched there after the section's outermost unlock), in place of a 200 ms sleep.
        joinWatchedLaunches("the local completion") { completeThroughTheUpsert("tt-local", syncRemote = false) }

        assertTrue(watchedInView("tt-local"))
        assertTrue(persistedSoon(1, "tt-local"))
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    @Test
    fun trackingSettingsNotLoadedMakesTheLocalMarkSkipsThePushAndNeverLoadsThem() {
        TrackingSettingsRepository.clearLocalState()
        assertFalse(TrackingSettingsRepository.isLoaded)

        val done = try {
            // Round 2: the cascade's launches on WR's account scope joined (in place of a 200 ms sleep below).
            joinWatchedLaunches("the cascade with tracking settings not loaded") {
                WatchStateOwner.sectionCurrent("test.cascade") { txn ->
                    WatchingActions.onProgressEntryCompletedLocked(movie("tt-unloaded"), syncRemote = true, txn = txn)
                }
            }.first.also { assertFalse(TrackingSettingsRepository.isLoaded, "the cascade loaded the tracking settings") }
        } finally {
            TrackingSettingsRepository.ensureLoaded() // later tests in this JVM read them
        }

        assertTrue(done is SectionResult.Done, done.toString())
        assertTrue(watchedInView("tt-unloaded"), "the local mark")
        assertTrue(persistedSoon(1, "tt-unloaded"))
        assertEquals(1, skipLines().size, lines.toString())
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    @Test
    fun aSaveForAProfileThatIsNoLongerLoadedWritesNeitherStore() {
        // The fan-out moved everything to slot 2 before the player's save for slot 1 arrived.
        IdentityRuntime.setForTest(open(slot = 2, epoch = 2))
        IdentityRuntime.activeSlot = { 2 }
        ownerLoad(2)

        // Round 2: the dropped save's launches on WR's account scope joined (in place of a 200 ms sleep below).
        joinWatchedLaunches("the dropped save") { completeThroughTheUpsert("tt-switch", profileId = 1) }

        assertFalse(progressInView("tt-switch"), "progress row")
        assertFalse(watchedInView("tt-switch"), "watched mark")
        // G12: neither store means both files, once both queues are idle.
        awaitBothPersisted("CompletionCascadeBoundTest.aSaveForAProfileThatIsNoLongerLoaded")
        for (slot in 1..2) {
            assertFalse(persisted(slot, "tt-switch"), "watched mark persisted for slot $slot")
            assertFalse(progressPersisted(slot, "tt-switch"), "progress row persisted for slot $slot: ${progressFile(slot)}")
        }
        assertTrue(lines.any { "save dropped" in it && "tt-switch" in it }, lines.toString())
        assertTrue(adapter.pushed.isEmpty(), adapter.pushed.toString())
    }

    private fun open(slot: Int, epoch: Long): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(OwnerFixture.account, slot),
        latestAccount = OwnerFixture.account,
        epoch = IdentityEpoch(epoch),
    )

    /** The owner's load of [slot] (both stores), applied from the runtime's current Open state. */
    private fun ownerLoad(slot: Int) {
        val rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows.first { it.profileIndex == slot })
        OwnerFixture.loadInApply(slot, transitionId = 2, open = IdentityRuntime.snapshot())
    }

    // ============================================================ B-T7 rev 4.13 (1): atomicity

    /**
     * Invariant. A completing upsert, held at its progress leaf (the `upsertLocalEntry` guard) with
     * the commit lock held, keeps a profile switch waiting; released, it writes both stores for slot 1
     * in that one section, then the switch loads slot 2. Slot 1's files hold both writes; slot 2's
     * view and files hold neither.
     */
    @Test
    fun atomicityASwitchWaitsForTheHeldCompletionAndBothWritesStayWithTheOutgoingProfile() {
        val id = "tt-atomic-switch"
        val upsert = heldUpsert(id)
        val switcher = Worker("switch") {
            IdentityRuntime.setForTest(open(slot = 2, epoch = 2))
            IdentityRuntime.activeSlot = { 2 }
            ownerLoad(2)
        }
        upsert.releaseAndJoinAfterTheOtherWaited(switcher)
        upsert.assertBothLeavesInOneSection()

        val loaded = WatchStateOwner.loadStateForTest()
        assertTrue(loaded is LoadState.Loaded && loaded.ref.slot == 2, "the switch did not load slot 2: $loaded")
        assertFalse(progressInView(id), "the incoming profile's view shows the progress row")
        assertFalse(watchedInView(id), "the incoming profile's view shows the watched mark")
        awaitBothPersisted("atomicity switch")
        assertTrue(progressPersisted(1, id), "slot 1's progress file lacks the row: ${progressFile(1)}")
        assertTrue(persisted(1, id), "slot 1's watched file lacks the mark: ${WatchedStorage.loadPayload(1)}")
        assertFalse(progressPersisted(2, id), "slot 2's progress file holds the row")
        assertFalse(persisted(2, id), "slot 2's watched file holds the mark")
    }

    /**
     * Invariant. The same held completion keeps an account wipe waiting (its window opens under the
     * commit lock); released, both writes land in one section and the wipe then erases both: slot 1's
     * files and the view hold neither, and the next account on slot 1 sees neither.
     */
    @Test
    fun atomicityAWipeWaitsForTheHeldCompletionAndErasesBothWrites() {
        val id = "tt-atomic-wipe"
        val upsert = heldUpsert(id)
        val wiper = Worker("wipe") {
            wipe {
                memoryClear()
                eraseAllFiles()
            }
        }
        upsert.releaseAndJoinAfterTheOtherWaited(wiper)
        upsert.assertBothLeavesInOneSection()

        assertFalse(IdentityGate.state.value.phase is IdentityPhase.Open, "the wipe's window did not stay open")
        assertFalse(isLoaded(), "the store is loaded after the wipe")
        assertFalse(progressInView(id), "the view shows the progress row after the wipe")
        assertFalse(watchedInView(id), "the view shows the watched mark after the wipe")
        awaitBothPersisted("atomicity wipe")
        for (slot in 1..2) {
            assertFalse(progressPersisted(slot, id), "slot $slot's progress file holds the row after the wipe: ${progressFile(slot)}")
            assertFalse(persisted(slot, id), "slot $slot's watched file holds the mark after the wipe")
        }

        openNextAccount()
        assertFalse(progressInView(id), "the next account sees the progress row")
        assertFalse(watchedInView(id), "the next account sees the watched mark")
        awaitBothPersisted("atomicity wipe, next account")
        assertFalse(progressPersisted(1, id), "the next account's progress file holds the row")
        assertFalse(persisted(1, id), "the next account's watched file holds the mark")
    }

    // ===================================================== B-T7 rev 4.13 (2): nothing loaded

    /**
     * Invariant. Held (the loaded row was replaced in a list publication: the owner holds the slot,
     * nothing is loaded). A sentinel sits in both of slot 1's files behind the owner's back; the
     * completion writes neither store, leaves both files byte-equal, stays Held, and never shows the
     * sentinel (it read no file into the view).
     */
    @Test
    fun nothingLoadedHeldACompletionWritesNeitherStoreAndReadsNoFile() {
        val sentinel = seedSentinelFiles()
        memoryClear()
        eraseAllFiles()
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(isLoaded(), "the reload of the empty slot did not load")
        WatchedStorage.savePayload(1, checkNotNull(sentinel.watched))
        WatchProgressStorage.saveKey(watchProgressPayloadKey(1), checkNotNull(sentinel.progress))
        val replaced = OwnerFixture.row(1, id = "srv-replaced-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced), activeProfile = replaced)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "not held: ${WatchStateOwner.loadStateForTest()}")
        val before = files(1)
        assertEquals(sentinel, before)

        joinWatchedLaunches("the completion while held") { completeThroughTheUpsert("tt-held") }

        assertCompletionWroteNothing("tt-held", before)
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "no longer held: ${WatchStateOwner.loadStateForTest()}")
    }

    /**
     * Invariant. Unloaded after the owner's clear step, the identity still Open (the gate admits; the
     * owner refuses on the load state). The sentinel is in both files; the completion writes neither,
     * both files stay byte-equal, nothing loads and the sentinel never shows.
     */
    @Test
    fun nothingLoadedUnloadedACompletionWritesNeitherStoreAndReadsNoFile() {
        val sentinel = seedSentinelFiles()
        memoryClear()
        assertTrue(IdentityGate.state.value.phase is IdentityPhase.Open, "the identity is not open")
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Unloaded, "not unloaded: ${WatchStateOwner.loadStateForTest()}")
        assertFalse(watchedInView(SENTINEL) || progressInView(SENTINEL), "the clear left the sentinel in the view")
        val before = files(1)
        assertEquals(sentinel, before)

        joinWatchedLaunches("the completion while unloaded") { completeThroughTheUpsert("tt-unloaded-store") }

        assertCompletionWroteNothing("tt-unloaded-store", before)
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Unloaded, "the store left Unloaded: ${WatchStateOwner.loadStateForTest()}")
    }

    /**
     * Invariant. The wipe's clear step running: the wipe thread is held inside
     * `WatchStateOwner.clear()` at its queue-close step (after its commit section emptied memory and
     * set Unloaded, before the file erase), and a completion runs on a third thread meanwhile. It
     * writes neither store, both files (still holding the sentinel) stay byte-equal, nothing loads.
     * The wipe's window is open here, so the section is phase-rejected before the owner's admission.
     */
    @Test
    fun nothingLoadedWhileTheWipesClearRunsACompletionWritesNeitherStoreAndReadsNoFile() {
        seedSentinelFiles()
        val gate = Gate("clear step")
        val wiperThread = AtomicReference<Thread?>()
        WatchProgressRepository.ownedPersistQueue.onOutput = {
            if (Thread.currentThread() === wiperThread.get() && gate.arrived.count > 0L) gate.hold()
        }
        val wiper = Worker("wipe-clear", start = false) {
            wipe {
                memoryClear()
                eraseAllFiles()
            }
        }
        wiperThread.set(wiper.thread)
        wiper.thread.start()
        try {
            assertTrue(gate.arrived.await(10, TimeUnit.SECONDS), "the wipe never reached its clear step's queue close")
            assertFalse(isLoaded(), "loaded inside the clear step")
            val before = files(1)
            assertTrue(before.progress.orEmpty().contains(SENTINEL) && before.watched.orEmpty().contains(SENTINEL), "the files lost the sentinel before the erase")

            // Test hygiene (2026-12-18): every launch the completion makes on WR's account scope has ended
            // before the absence checks below (and adapter.pushed at the end) are read.
            val completion = Worker("completion-during-clear") {
                joinWatchedLaunches("the completion during the clear step") { completeThroughTheUpsert("tt-during-clear") }
            }
            completion.join()

            assertFalse(progressInView("tt-during-clear"), "progress row in the view")
            assertFalse(watchedInView("tt-during-clear"), "watched mark in the view")
            assertFalse(progressInView(SENTINEL) || watchedInView(SENTINEL), "the sentinel showed in the view")
            awaitWatchedPersisted("nothing loaded, clear running")
            assertEquals(before, files(1), "a completion during the clear step changed a file")
            assertFalse(isLoaded(), "the completion loaded the store")
        } finally {
            gate.release.countDown()
            wiper.join()
            WatchProgressRepository.ownedPersistQueue.onOutput = {}
        }
        assertFalse(isLoaded(), "loaded after the wipe")
        awaitBothPersisted("nothing loaded, clear running (after)")
        assertFalse(progressPersisted(1, "tt-during-clear") || persisted(1, "tt-during-clear"), "the completion reached a file after the wipe")
        assertTrue(adapter.pushed.none { "tt-during-clear" in it.second }, adapter.pushed.toString())
    }

    // =========================================== B-T7 rev 4.13 (3): inverted by O2 Stage A (T-A4, L1)

    /**
     * Was a characterisation of the tip (O2 inverts): account A's player session for slot 1 outlives a
     * wipe; account B opens on slot 1; A's late completed save then landed in B's slot 1, both stores.
     * O2 Stage A captures the viewing's owner at the pick and binds the player's save to it
     * (`savePlayback`, A5), so A's late final is now refused: nothing in B's view or files, nothing sent
     * (PlayerSaveBoundTest T-A4 is the same row with the push and the log line). The unbound
     * `upsertPlaybackProgress` stays the external return's path and is not a player save.
     */
    @Test
    fun aLateCompletionOfThePreviousAccountsPlayerIsRefusedAfterTheNextOpenedTheSameSlot_O2() {
        val id = "tt-late-a"
        val sessionOfA = sweepSession(id, profileId = 1)
        completeThroughTheUpsert("tt-a-own", syncRemote = false)
        awaitBothPersisted("account A")
        val ownerOfA = assertNotNull(PlaybackOwner.capture(), "fixture: A's owner capture")

        wipe {
            memoryClear()
            eraseAllFiles()
        }
        openNextAccount()
        val loaded = WatchStateOwner.loadStateForTest()
        assertTrue(loaded is LoadState.Loaded && loaded.ref.account == other && loaded.ref.slot == 1, "B is not loaded on slot 1: $loaded")

        WatchProgressRepository.savePlayback(ownerOfA, PlayerSaveKind.Final, sessionOfA, sweepSnapshot(1_200_000L))

        assertFalse(progressInView(id), "A's late progress row is in B's view")
        assertFalse(watchedInView(id), "A's late watched mark is in B's view")
        awaitBothPersisted("account B")
        assertFalse(progressPersisted(1, id), "A's late progress row reached B's slot 1 file")
        assertFalse(persisted(1, id), "A's late watched mark reached B's slot 1 file")
        assertTrue(adapter.pushed.none { id in it.second }, "A's late mark was pushed: ${adapter.pushed}")
        assertFalse(progressPersisted(1, "tt-a-own") || persisted(1, "tt-a-own"), "A's own data survived the wipe")
    }

    // ====================================================================== helpers (rev 4.13)

    private companion object {
        const val SENTINEL = "tt-sentinel"
        /** The progress leaf's owner guard site in the upsert (`WatchProgressRepository.upsertLocalEntry`). */
        const val PROGRESS_GUARD = "guard:upsertLocalEntry"
        const val WATCHED_GUARD = "guard:watched.mark"
        const val WAIT_MS = 10_000L
    }

    private class Gate(val name: String) {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun hold() {
            arrived.countDown()
            check(release.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "$name: never released" }
        }
    }

    /** A body on its own thread; [join] fails the test on a timeout and rethrows what the body threw. */
    private class Worker(name: String, start: Boolean = true, body: () -> Unit) {
        val error = AtomicReference<Throwable?>()
        val thread = Thread({ try { body() } catch (t: Throwable) { error.set(t) } }, name)
        init { if (start) thread.start() }
        fun join() {
            thread.join(WAIT_MS)
            assertFalse(thread.isAlive, "${thread.name} did not finish in $WAIT_MS ms (deadlock?)")
            error.get()?.let { throw AssertionError("${thread.name} threw", it) }
        }
    }

    /** A completing upsert of [id] for slot 1 on its own thread, traced on that thread and held at its progress guard. */
    private inner class HeldUpsert(id: String) {
        val events = CopyOnWriteArrayList<String>()
        val gate = Gate("upsert")
        val worker = Worker("held-upsert", start = false) { completeThroughTheUpsert(id) }

        init {
            IdentityLocks.lockTraceForTest = { name ->
                if (Thread.currentThread() === worker.thread) {
                    events += name
                    if (name == PROGRESS_GUARD && gate.arrived.count > 0L) gate.hold()
                }
            }
            worker.thread.start()
            assertTrue(gate.arrived.await(WAIT_MS, TimeUnit.MILLISECONDS), "the upsert never reached its progress guard: $events")
        }

        /**
         * [other] started while this upsert is held: it is seen blocked on a monitor the held upsert's
         * thread owns (the commit lock; G8, 2026-12-18: a positive signal in place of a 300 ms sleep),
         * then both run to the end. It fails at once if [other] ends without having waited.
         */
        fun releaseAndJoinAfterTheOtherWaited(other: Worker) {
            try {
                val threads = ManagementFactory.getThreadMXBean()
                val until = System.currentTimeMillis() + WAIT_MS
                while (true) {
                    val info = threads.getThreadInfo(other.thread.id)
                    if (info != null && info.threadState == Thread.State.BLOCKED && info.lockOwnerId == worker.thread.id) break
                    assertTrue(other.thread.isAlive, "${other.thread.name} did not wait for the held upsert (error: ${other.error.get()})")
                    assertTrue(System.currentTimeMillis() < until, "${other.thread.name} was never blocked on the held upsert's lock in $WAIT_MS ms (state ${info?.threadState})")
                    Thread.sleep(5)
                }
                assertTrue(worker.thread.isAlive, "the upsert is not held")
            } finally {
                gate.release.countDown()
            }
            worker.join()
            other.join()
            IdentityLocks.lockTraceForTest = null
        }

        /** The watched guard after the progress guard, with no outermost commit acquisition between: one section. */
        fun assertBothLeavesInOneSection() {
            val trace = events.toList()
            val progress = trace.indexOf(PROGRESS_GUARD)
            val watched = trace.indexOf(WATCHED_GUARD)
            assertTrue(progress >= 0, "no progress guard on the upsert thread: $trace")
            assertTrue(watched > progress, "no watched guard after the progress guard: $trace")
            assertFalse("commit" in trace.subList(progress, watched), "the commit lock was released and retaken between the two leaves: $trace")
        }
    }

    private fun heldUpsert(id: String) = HeldUpsert(id)

    private data class Files(val progress: String?, val watched: String?)

    private fun files(slot: Int) = Files(progressFile(slot), WatchedStorage.loadPayload(slot))
    private fun progressFile(slot: Int): String? = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
    private fun progressPersisted(slot: Int, id: String): Boolean = progressFile(slot).orEmpty().contains(id)
    private fun isLoaded(): Boolean = WatchStateOwner.loadStateForTest() is LoadState.Loaded

    /** Both owned queues idle: the progress queue the same way [awaitWatchedPersisted] waits for the watched one. */
    private fun awaitBothPersisted(what: String) {
        awaitWatchedPersisted(what)
        val until = System.currentTimeMillis() + 5_000
        while (WatchProgressRepository.ownedPersistQueue.accountsWithWork().isNotEmpty()) {
            check(System.currentTimeMillis() < until) { "progress persist still queued after 5000 ms ($what)" }
            Thread.sleep(5)
        }
    }

    /** A completed [SENTINEL] through the loaded store, persisted to both of slot 1's files; returns them. */
    private fun seedSentinelFiles(): Files {
        completeThroughTheUpsert(SENTINEL, syncRemote = false)
        awaitBothPersisted("seed the sentinel")
        val seeded = files(1)
        assertTrue(seeded.progress.orEmpty().contains(SENTINEL), "seed: the progress file lacks the sentinel")
        assertTrue(seeded.watched.orEmpty().contains(SENTINEL), "seed: the watched file lacks the sentinel")
        return seeded
    }

    /** After a completion run in [joinWatchedLaunches] (round 2: the caller's join replaces a 100 ms sleep before the push check). */
    private fun assertCompletionWroteNothing(id: String, before: Files) {
        assertFalse(progressInView(id), "progress row in the view")
        assertFalse(watchedInView(id), "watched mark in the view")
        assertFalse(progressInView(SENTINEL) || watchedInView(SENTINEL), "the sentinel showed in the view: a file was read")
        awaitBothPersisted("nothing loaded: $id")
        assertEquals(before, files(1), "a file changed")
        assertFalse(isLoaded(), "the completion loaded the store")
        assertTrue(adapter.pushed.none { id in it.second }, adapter.pushed.toString())
    }

    /** The wipe's memory clear in barrier mode: the owner's clear step, then WR's scope rotation (the installer's order). */
    private fun memoryClear() {
        WatchStateOwner.clear()
        WatchedRepository.clearLocalState()
    }

    /** The wipe's file erase for both stores (the installer's step 2 erases the progress file through AccountDataStores). */
    private fun eraseAllFiles() {
        for (slot in 1..2) {
            WatchedStorage.savePayload(slot, "")
            WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
        }
    }

    /** The production wrapper with a cleaner running [body] (as CompletionCascadeWipeWindowTest does). */
    private fun wipe(body: () -> Unit) {
        AccountDataCleanerProvider.cleaner = AccountDataCleaner { body() }
        IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }
    }

    /** The next account opens through publishAuth and chainEnded, then its owner load of slot 1. */
    private fun openNextAccount() {
        IdentityRuntime.authSerial = { 2 }
        IdentityImmediate.publishAuth(AuthState.Authenticated("user-other", null, isAnonymous = false)) { }
        IdentityImmediate.chainEnded()
        val published = IdentityGate.state.value
        assertTrue(published.phase is IdentityPhase.Open, "the gate did not open for the next account: ${published.phase}")
        assertEquals(other, published.scope.account, "the gate opened on the wrong account")
        ownerLoad(other, 1)
    }

    /** [account]'s owner load of [slot] from the runtime's current Open state. */
    private fun ownerLoad(account: AccountKey, slot: Int) {
        val row = OwnerFixture.row(slot, id = "srv-next-$slot")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(row), activeProfile = row, listToken = AccountToken(account, 2))
        OwnerFixture.loadInApply(slot, transitionId = 3, open = IdentityRuntime.snapshot())
    }
}
