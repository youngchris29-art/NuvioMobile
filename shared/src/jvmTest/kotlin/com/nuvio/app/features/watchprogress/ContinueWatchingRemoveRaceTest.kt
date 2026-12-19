package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * O1b whole-stage W8 (P22): the schedules between a Remove's plan (one read of the owner's view, the engine run with
 * recording lambdas) and its one section. There is no production seam there; IdentityLocks' test trace runs a step
 * when the section takes the commit lock, before its admission. A thread cannot hold the lock across the plan
 * instead: the plan's input loads take the commit lock themselves (the credential load gate). jvmTest because it
 * reads the thread's stack. The series is ContinueWatchingRemoveTest's: E3 finished, E4 in progress.
 */
class ContinueWatchingRemoveRaceTest {
    private val e3 = sweepEntry("show:1:3", parentMetaId = "show", type = "series", season = 1, episode = 3).copy(isCompleted = true)
    private val e4 = sweepEntry("show:1:4", parentMetaId = "show", type = "series", season = 1, episode = 4)
    private val key = nextUpDismissKey("show", 1, 3)
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private lateinit var refA: ProfileRef

    @BeforeTest
    fun setUp() {
        resetPreferences()
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        refA = OwnerFixture.enter(slot = 1, entries = listOf(e3, e4))
        ContinueWatchingNextUp.engine.reset()
        ContinueWatchingNextUp.engine.reset()
    }

    @AfterTest
    fun tearDown() {
        try {
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchProgressRepository.syncAdapter = originalAdapter
            resetPreferences()
        }
    }

    private fun resetPreferences() {
        ContinueWatchingPreferencesStorage.savePayload("{}")
        ContinueWatchingPreferencesRepository.clearLocalState()
        ContinueWatchingPreferencesRepository.ensureLoaded()
    }

    private fun viewIds() = WatchStateOwner.view.value.progress.entries.map { it.videoId }.toSet()
    private fun dismissed() = key in ContinueWatchingPreferencesRepository.uiState.value.dismissedNextUpKeys
    private fun stored() = ContinueWatchingPreferencesStorage.loadPayload().orEmpty()

    /**
     * A Remove of E4 with [ref]; [atSection] runs when the Remove's own section takes the commit lock (the outermost
     * acquisition made from inside `WatchStateOwner.section`, on this thread): after its plan, before its admission.
     * The hook is IdentityLocks' test trace; the stack check keeps the input loads' own commit holds out.
     */
    private fun removeWithAHoldAtTheSection(ref: ProfileRef, atSection: () -> Unit) {
        val me = Thread.currentThread()
        var fired = 0
        var failure: Throwable? = null
        IdentityLocks.lockTraceForTest = { name ->
            if (name == "commit" && fired == 0 && Thread.currentThread() === me &&
                me.stackTrace.any { it.className.endsWith(".WatchStateOwner") && it.methodName == "section" }
            ) {
                fired++
                // The trace runs outside withCommit's depth bookkeeping: a throw here would leak the depth.
                try { atSection() } catch (t: Throwable) { failure = t }
            }
        }
        try {
            ContinueWatchingNextUp.removeFromContinueWatching(e4, ref)
        } finally {
            IdentityLocks.lockTraceForTest = null
        }
        failure?.let { throw it }
        assertEquals(1, fired, "the hold did not run at the Remove's section")
    }

    private fun assertUnchanged(file: String, what: String) {
        assertEquals(setOf("show:1:3", "show:1:4"), viewIds(), "$what: the progress was cleared")
        assertFalse(dismissed(), "$what: the dismissal landed in memory")
        assertEquals(file, stored(), "$what: the preferences file was written")
        runBlocking { delay(200) }
        assertTrue(adapter.deletes.tryReceive().isFailure, "$what: a delete was sent")
    }

    private fun assertLanded(what: String) {
        assertEquals(setOf("show:1:3"), viewIds(), "$what: E4's progress was not cleared")
        assertTrue(dismissed(), "$what: the dismissal did not land")
        assertEquals(listOf("show:1:4"), runBlocking { awaitReceive(adapter.deletes) }.map { it.videoId }, "$what: the delete was not sent once")
        assertTrue(key in stored(), "$what: the dismissal was not written after the unlock")
    }

    @Test
    fun aSameRefReinstallBetweenPlanAndAdmissionIsRefusedAndDismissesNothing() {
        val file = stored()
        val q1 = WatchStateOwner.loadedSeq()
        removeWithAHoldAtTheSection(refA) {
            // A2: the same profile reloaded (a new load seq) after the Remove's plan was made on q1.
            // In production another thread reloads while the Remove holds no lock; on this one thread the load runs
            // inside the section's commit hold, so the test-only lock-order check is off for it (no second thread, no
            // deadlock).
            OwnerFixture.applying()
            val strict = IdentityLocks.strictLockOrder
            IdentityLocks.strictLockOrder = false
            try {
                IdentityLocks.withApply { WatchStateOwner.load() }
            } finally {
                IdentityLocks.strictLockOrder = strict
                OwnerFixture.reopen()
            }
        }
        assertNotEquals(q1, WatchStateOwner.loadedSeq(), "the slot did not reload inside the hold")
        assertEquals(refA, WatchStateOwner.view.value.ref)
        assertUnchanged(file, "a Remove planned on another load of the same profile")
        // The control: a Remove planned on the new load lands both halves.
        ContinueWatchingNextUp.removeFromContinueWatching(e4, refA)
        assertLanded("a Remove planned on the current load")
    }

    @Test
    fun aRefusedRemoveLandsNeitherHalf() {
        val file = stored()
        // The hold closes the phase: the section, taken after planning, is refused.
        removeWithAHoldAtTheSection(refA) { OwnerFixture.applying() }
        try {
            assertUnchanged(file, "a Remove whose section was refused after planning")
        } finally {
            OwnerFixture.reopen()
        }
        // An admitted one, in the same state, changes both halves.
        removeWithAHoldAtTheSection(refA) {}
        assertLanded("an admitted Remove")
    }
}
