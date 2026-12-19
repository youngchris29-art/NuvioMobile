package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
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
 * O1b whole-stage W8 (P22, R-persist): Continue Watching › Remove in barrier mode acts only for the profile of the frame
 * its card was rendered from, on the load that profile has at the press. Its dismissal's memory change and its
 * progress clear land in one owner section bound to that load, or neither; the dismissal's file write runs only after the outermost commit unlock. A series with
 * E3 finished and E4 half watched: removing E4 clears E4 and dismisses the Up Next E3 would seed (key `show|1|3`).
 * The two schedules that need a thread parked between the plan and the section are in jvmTest
 * (`ContinueWatchingRemoveRaceTest`).
 */
class ContinueWatchingRemoveTest {
    private val e3 = sweepEntry("show:1:3", parentMetaId = "show", type = "series", season = 1, episode = 3).copy(isCompleted = true)
    private val e4 = sweepEntry("show:1:4", parentMetaId = "show", type = "series", season = 1, episode = 4)
    private val key = nextUpDismissKey("show", 1, 3)
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter: com.nuvio.app.features.watching.sync.ProgressSyncAdapter = WatchProgressRepository.syncAdapter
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

    /** No delete reaches the server: a launched one runs on the sync scope after the unlock, so it has time to arrive. */
    private fun assertNoDelete(what: String) {
        runBlocking { delay(200) }
        assertTrue(adapter.deletes.tryReceive().isFailure, what)
    }

    private fun assertCleared(what: String) {
        assertEquals(setOf("show:1:3"), viewIds(), "$what: E4's progress was not cleared")
        assertTrue(dismissed(), "$what: the Up Next E3 seeds was not dismissed")
        assertEquals(listOf("show:1:4"), runBlocking { awaitReceive(adapter.deletes) }.map { it.videoId }, "$what: the delete was not sent once")
        assertTrue(key in stored(), "$what: the dismissal was not written to the file")
    }

    @Test
    fun aRemoveForTheShownLoadClearsAndDismisses() {
        assertEquals(setOf("show:1:3", "show:1:4"), viewIds())
        ContinueWatchingNextUp.removeFromContinueWatching(e4, refA)
        assertCleared("a Remove for the shown load")
        assertFalse(WatchProgressRepository.uiState.value.entries.any { it.videoId == "show:1:4" }, "the published row still has E4")
    }

    @Test
    fun aRemoveHeldAcrossAnotherRefOnTheSlotIsRefusedAndChangesNothing() {
        // The slot reinstalls B (a recreated profile), with the same series in its progress.
        val rowB = OwnerFixture.row(1, "srv-fixture-B")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(rowB), activeProfile = rowB)
        val refB = checkNotNull(ProfileRef.of(OwnerFixture.account, rowB))
        OwnerFixture.writeFile(1, listOf(e3, e4), refB.toStoredStamp())
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertEquals(refB, WatchStateOwner.view.value.ref)
        assertEquals(setOf("show:1:3", "show:1:4"), viewIds(), "the precondition: B has E3 finished and E4 in progress")
        val file = stored()

        ContinueWatchingNextUp.removeFromContinueWatching(e4, refA)

        assertEquals(setOf("show:1:3", "show:1:4"), viewIds(), "B's progress changed")
        assertFalse(dismissed(), "B's dismissed keys changed")
        assertEquals(file, stored(), "B's preferences file changed")
        assertNoDelete("a delete was sent for B")
        // The control, in the same state: B's own Remove plans a dismissal and a clear and lands both, so the
        // refusal above is the ref's.
        ContinueWatchingNextUp.removeFromContinueWatching(e4, refB)
        assertCleared("B's own Remove")
    }

    @Test
    fun aRemoveWithNoRefIsRefusedAndChangesNothing() {
        val file = stored()
        ContinueWatchingNextUp.removeFromContinueWatching(e4, null)
        assertEquals(setOf("show:1:3", "show:1:4"), viewIds(), "a ref-less Remove cleared progress")
        assertFalse(dismissed(), "a ref-less Remove dismissed")
        assertEquals(file, stored(), "a ref-less Remove wrote the file")
        assertNoDelete("a ref-less Remove sent a delete")
    }

    @Test
    fun aRemoveForTheShownLoadPersistsTheDismissalAfterTheSection() {
        // Called inside an outer commit hold: the section's memory changes show at once, the file write waits for the
        // outermost unlock (R-persist: never under the commit lock).
        val file = stored()
        IdentityLocks.withCommit {
            ContinueWatchingNextUp.removeFromContinueWatching(e4, refA)
            assertTrue(IdentityLocks.commitDepth > 0)
            assertTrue(dismissed(), "the dismissal is not in memory inside the hold")
            assertEquals(file, stored(), "the dismissal was written to the file under the commit lock")
        }
        assertEquals(0, IdentityLocks.commitDepth)
        assertTrue(key in stored(), "the dismissal was not written after the outermost unlock")
        assertEquals(setOf("show:1:3"), viewIds())
    }

    @Test
    fun aBaseModeRemoveIsAsBefore() {
        // Base mode: no ref, today's lambdas (the dismissal persisted at once, then the unbound clear).
        val seqBefore = WatchStateOwner.loadedSeq()
        IdentityGate.barrierMode = false
        try {
            WatchProgressRepository.ensureLoaded()
            assertTrue(WatchProgressRepository.uiState.value.entries.any { it.videoId == "show:1:4" }, "base mode does not see E4")
            ContinueWatchingNextUp.removeFromContinueWatching(e4, null)
            assertTrue(dismissed(), "a base-mode Remove did not dismiss")
            assertTrue(key in stored(), "a base-mode Remove did not write the dismissal")
            assertFalse(WatchProgressRepository.uiState.value.entries.any { it.videoId == "show:1:4" }, "a base-mode Remove did not clear E4")
        } finally {
            IdentityGate.barrierMode = true
        }
        assertNotEquals(null, seqBefore)
    }
}
