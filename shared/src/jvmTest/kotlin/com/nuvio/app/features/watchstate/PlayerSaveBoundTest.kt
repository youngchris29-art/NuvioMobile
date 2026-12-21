package com.nuvio.app.features.watchstate

import com.nuvio.app.features.watchprogress.WatchProgressCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.mergeWatchedSnapshot
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.PlayerSaveKind
import com.nuvio.app.features.watchprogress.ProviderOwnerRig
import com.nuvio.app.features.watchprogress.WatchProgressClock
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O2 Stage A, section 9 (docs/batch-open-reports-spec-o2.md revision 5): `PlayerSaveBoundTest`, T-A1 to
 * T-A15 for a signed-in owner. The guest rows (T-A12a, T-A12b) are in [PlayerSaveBoundGuestTest] below:
 * they need a guest fixture, not this signed-in one.
 *
 * The real WatchProgressRepository and WatchedRepository stores under the real owner in barrier mode
 * ([ProviderOwnerRig]: slots 1 and 2, both stamped, slot 1 loaded), with recording sync adapters (no
 * network). Every save goes through `WatchProgressRepository.savePlayback(owner, kind, session, snapshot)`.
 *
 * Written first against stubs doing exactly what the tip did (step 1), so each test's tip-true assertions
 * come first and the Stage A assertions after them.
 *
 * Real time: T-A11 and T-A14 wait out the 5 s retry window (no clock seam, as ScrobbleRetryOwnershipRealTimeTest).
 * Ids, accounts and rows are made up.
 */
class PlayerSaveBoundTest {
    /** Every progress push, with its slot; [failFirst] makes the first one throw (the tip's one retry follows). */
    private class ProgressAdapter : ProgressSyncAdapter {
        class Push(val profileId: Int, val entries: List<WatchProgressEntry>)
        val pushes = CopyOnWriteArrayList<Push>()
        val deletes = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        @Volatile var failFirst = false
        /** With [holdPushes], each push waits on its own gate in [held] (released by the test, in any order). */
        @Volatile var holdPushes = false
        val held = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        override suspend fun pull(profileId: Int, sinceLastWatched: Long?, limit: Int?): List<ProgressSyncRecord> = emptyList()
        override suspend fun push(profileId: Int, entries: Collection<WatchProgressEntry>) {
            pushes += Push(profileId, entries.toList())
            if (failFirst && pushes.size == 1) throw IllegalStateException("fake progress push failure")
            if (holdPushes) CompletableDeferred<Unit>().also { held += it }.await()
        }
        override suspend fun delete(profileId: Int, entries: Collection<WatchProgressEntry>) {
            deletes += profileId to entries.map { it.videoId }
        }
    }

    /** Every Nuvio watched push, with its slot; [failFirst] makes the first one throw. */
    private class WatchedAdapter : WatchedSyncAdapter {
        val pushed = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        @Volatile var failFirst = false
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
            pushed += profileId to items.map { it.id }
            if (failFirst && pushed.size == 1) throw IllegalStateException("fake watched push failure")
        }
        val deleted = CopyOnWriteArrayList<Pair<Int, List<String>>>()
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) {
            deleted += profileId to items.map { it.id }
        }
    }

    private val progress = ProgressAdapter()
    private val watched = WatchedAdapter()
    private val rig = ProviderOwnerRig()
    private lateinit var originalWatchedAdapter: WatchedSyncAdapter
    private lateinit var originalCleaner: AccountDataCleaner
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()
    private val other: AccountKey = AccountKey.Account("user-fake-other")

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank(NAME)
        originalCleaner = AccountDataCleanerProvider.cleaner
        rig.enter(progress)
        originalWatchedAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = watched
        // As CompletionCascadeBoundTest: the watched store starts empty for both slots, loaded for slot 1.
        WatchedRepository.clearLocalState()
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        WatchedRepository.onProfileChanged(1)
        WatchedRepository.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        savedWriters = Logger.config.logWriterList
        lines.clear()
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                lines += message
            }
        })
    }

    @AfterTest
    fun leave() {
        try {
            AccountDataCleanerProvider.cleaner = originalCleaner
            runCatching { awaitBothPersisted("$NAME.leave") }
            Logger.setLogWriters(savedWriters)
            WatchedRepository.syncAdapter = originalWatchedAdapter
            WatchedRepository.clearLocalState()
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            rig.exit()
        } finally {
            WatchProgressClock.pinnedForTest = null
            ProfileRepository.writeSelection(1)
            PersistedSignInKeys.blank(NAME)
        }
    }

    // ================================================================================ helpers

    private companion object {
        const val NAME = "PlayerSaveBoundTest"
        /** sweepSnapshot's duration: a save at this position completes the title. */
        const val END_MS = 1_200_000L
        /** How long a test waits for a send that must not come (a bounded negative wait). */
        const val QUIET_MS = 400L
        const val WAIT_MS = 4_000L
        const val RETRY_WINDOW_MS = 5_000L
        const val MARGIN_MS = 1_500L
    }

    private fun owner(): PlaybackOwner = assertNotNull(PlaybackOwner.capture(), "the fixture's owner capture was refused")

    private fun save(owner: PlaybackOwner, kind: PlayerSaveKind, id: String, positionMs: Long, sessionSlot: Int = owner.ref.slot) =
        WatchProgressRepository.savePlayback(owner, kind, sweepSession(id, profileId = sessionSlot), sweepSnapshot(positionMs))

    private fun row(id: String): WatchProgressEntry? = WatchStateOwner.view.value.progress.entries.firstOrNull { it.videoId == id }
    private fun watchedInView(id: String): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == id }
    private fun progressFile(slot: Int): String = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)).orEmpty()
    private fun loadedSlot(): Int? = (WatchStateOwner.loadStateForTest() as? LoadState.Loaded)?.ref?.slot

    private fun progressPushesOf(id: String) = progress.pushes.filter { push -> push.entries.any { it.videoId == id } }
    private fun watchedPushesOf(id: String) = watched.pushed.filter { id in it.second }
    private fun linesWith(vararg parts: String) = lines.filter { line -> parts.all { it in line } }

    private fun eventually(timeoutMs: Long = WAIT_MS, condition: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun quiet() = Thread.sleep(QUIET_MS)

    /** The switch to [slot]: the owner's load and ProfileRepository's active slot, as the fan-out moves them. */
    private fun switchTo(slot: Int) {
        rig.loadOwner(slot)
        IdentityLocks.withCommit { ProfileRepository.writeSelection(slot) }
        assertEquals(slot, loadedSlot(), "fixture: the switch did not load slot $slot")
    }

    private fun awaitBothPersisted(what: String) {
        awaitWatchedPersisted(what)
        val until = System.currentTimeMillis() + 5_000
        while (WatchProgressRepository.ownedPersistQueue.accountsWithWork().isNotEmpty()) {
            check(System.currentTimeMillis() < until) { "progress persist still queued after 5000 ms ($what)" }
            Thread.sleep(5)
        }
    }

    /** A dropped save's line (A5): fixed words, the kind, the content id, the slot and a reason. */
    private fun assertDroppedLine(kind: String, id: String, slot: Int) {
        val dropped = lines.filter { "[WatchState] player save dropped" in it && "slot=$slot" in it }
        assertTrue(dropped.any { "kind=$kind" in it.lowercase() && "reason=" in it }, "the A5 dropped line for $id (kind=$kind slot=$slot): ${watchStateLines()}")
    }

    private fun watchStateLines() = lines.filter { "[WatchState]" in it }

    /** No line carries the fixture account's id (O3a-log's rule). */
    private fun assertNoAccountIdLogged() {
        val leaking = lines.filter { "user-fixture" in it || "user-fake-other" in it }
        assertTrue(leaking.isEmpty(), "a log line carries an account id: $leaking")
    }

    // ============================================================= T-A1, T-A2: the kinds

    /** T-A1: a signed-in final for the current owner: the local write, one push for the owner's slot, `final queued`. */
    @Test
    fun tA1_aSignedInFinalWritesLocallyAndQueuesOnePushForTheOwnersSlot() {
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a1", 600_000L)

        assertEquals(600_000L, row("tt-a1")?.lastPositionMs, "the local write")
        awaitBothPersisted("T-A1")
        assertTrue("tt-a1" in progressFile(1), "slot 1's file holds the save")
        assertTrue(eventually { progressPushesOf("tt-a1").isNotEmpty() }, "the final's push (A5: syncRemote for a signed-in final)")
        quiet()
        assertEquals(listOf(1), progressPushesOf("tt-a1").map { it.profileId }, "exactly one push, for the owner's slot")
        assertEquals(1, linesWith("[WatchState] final queued", "slot=1").size, "the `final queued` line: ${watchStateLines()}")
        assertNoAccountIdLogged()
    }

    /** T-A2: periodic, cover, handoff and replaced: the local write, no push, no `final queued`. */
    @Test
    fun tA2_periodicCoverHandoffAndReplacedWriteLocallyAndNeverPush() {
        val owner = owner()
        val kinds = listOf(PlayerSaveKind.Periodic, PlayerSaveKind.Cover, PlayerSaveKind.Handoff, PlayerSaveKind.Replaced)
        kinds.forEachIndexed { i, kind ->
            val position = 100_000L + i * 60_000L
            save(owner, kind, "tt-a2", position)
            assertEquals(position, row("tt-a2")?.lastPositionMs, "$kind: the local write")
        }
        quiet()
        assertTrue(progress.pushes.isEmpty(), "no push for a non-final kind: ${progress.pushes.map { it.profileId }}")
        assertTrue(linesWith("final queued").isEmpty(), "no `final queued` line")
    }

    /** A5: the session's slot comes from the owner, never from the session the caller built. */
    @Test
    fun theSessionSlotComesFromTheOwnerNotTheSession_A5() {
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-slot", 600_000L, sessionSlot = 2)

        assertEquals(600_000L, row("tt-slot")?.lastPositionMs, "written into the owner's slot 1 although the session said 2")
        assertTrue(eventually { progressPushesOf("tt-slot").isNotEmpty() }, "the push")
        assertEquals(listOf(1), progressPushesOf("tt-slot").map { it.profileId }, "pushed for the owner's slot")
    }

    // ========================================================= T-A3 to T-A7: refusals

    /** T-A3: a same-account switch, then a final (the session built for the now-current slot): nothing written or pushed, logged. */
    @Test
    fun tA3_aFinalAfterASameAccountSwitchIsDroppedAndLogged() {
        val owner = owner()
        switchTo(2)

        save(owner, PlayerSaveKind.Final, "tt-a3", 600_000L, sessionSlot = 2)

        quiet()
        assertTrue(progress.pushes.isEmpty(), "nothing pushed")
        awaitBothPersisted("T-A3")
        assertNull(row("tt-a3"), "slot 2's view holds the old owner's save")
        assertFalse("tt-a3" in progressFile(2), "slot 2's file holds the old owner's save")
        assertFalse("tt-a3" in progressFile(1), "slot 1's file changed after the switch")
        assertDroppedLine("final", "tt-a3", slot = 1)
    }

    /** T-A4: L1 inverted. A's player outlives a wipe; B opens slot 1; A's late final is refused (the characterisation in CompletionCascadeBoundTest inverts). */
    @Test
    fun tA4_aLateFinalOfTheOldAccountAfterTheNextOpenedTheSameSlotIsRefused_L1() {
        val ownerOfA = owner()
        wipe()
        openNextAccount()
        val loaded = WatchStateOwner.loadStateForTest()
        assertTrue(loaded is LoadState.Loaded && loaded.ref.account == other && loaded.ref.slot == 1, "fixture: B is not loaded on slot 1: $loaded")

        save(ownerOfA, PlayerSaveKind.Final, "tt-a4", END_MS)

        quiet()
        assertNull(row("tt-a4"), "A's late progress row is in B's view")
        assertFalse(watchedInView("tt-a4"), "A's late watched mark is in B's view")
        awaitBothPersisted("T-A4")
        assertFalse("tt-a4" in progressFile(1), "A's late row reached B's slot 1 file")
        assertFalse(WatchedStorage.loadPayload(1).orEmpty().contains("tt-a4"), "A's late mark reached B's slot 1 file")
        assertTrue(progress.pushes.isEmpty() && watched.pushed.isEmpty(), "nothing pushed")
        assertDroppedLine("final", "tt-a4", slot = 1)
        assertNoAccountIdLogged()
    }

    /** T-A5: L3. This TV pulls a list with slot 1's signed-in row replaced and reloads it; the old owner's final is refused. */
    @Test
    fun tA5_aFinalForAReplacedSignedInRowIsRefused_L3() {
        val owner = owner()
        val replaced = OwnerFixture.row(1, id = "srv-fake-replaced-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced, OwnerFixture.row(2)), activeProfile = replaced)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        awaitBothPersisted("T-A5 publication")
        WatchProgressStorage.removeKey(watchProgressPayloadKey(1))
        OwnerFixture.loadInApply(1, transitionId = 2)
        val loaded = WatchStateOwner.loadStateForTest()
        assertTrue(loaded is LoadState.Loaded && loaded.ref.incarnation == Incarnation.Server("srv-fake-replaced-1"), "fixture: the replacement is not loaded: $loaded")

        save(owner, PlayerSaveKind.Final, "tt-a5", 600_000L)

        quiet()
        assertTrue(progress.pushes.isEmpty(), "nothing pushed")
        awaitBothPersisted("T-A5")
        assertNull(row("tt-a5"), "the old row's save is in the replacement's view")
        assertFalse("tt-a5" in progressFile(1), "the old row's save reached the replacement's file")
        assertDroppedLine("final", "tt-a5", slot = 1)
    }

    /** T-A6: Held (the loaded row replaced in a list publication): refused. */
    @Test
    fun tA6_aFinalWhileHeldIsRefused() {
        val owner = owner()
        val replaced = OwnerFixture.row(1, id = "srv-fake-held-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced, OwnerFixture.row(2)), activeProfile = replaced)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "fixture: not held: ${WatchStateOwner.loadStateForTest()}")
        val fileBefore = progressFile(1)

        save(owner, PlayerSaveKind.Final, "tt-a6", 600_000L)

        quiet()
        assertTrue(progress.pushes.isEmpty(), "nothing pushed")
        awaitBothPersisted("T-A6")
        assertEquals(fileBefore, progressFile(1), "slot 1's file changed while held")
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "no longer held")
        assertDroppedLine("final", "tt-a6", slot = 1)
    }

    /** T-A7: `Applying` (a profile apply's window) and `Closed` (an account window): dropped, logged. */
    @Test
    fun tA7_aFinalWhileApplyingOrClosedIsDroppedAndLogged() {
        val owner = owner()

        OwnerFixture.applying()
        try {
            save(owner, PlayerSaveKind.Final, "tt-a7-applying", 600_000L)
        } finally {
            OwnerFixture.reopen()
        }
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(open.copy(window = TransitionKind.AccountPublished, windowsOpened = open.windowsOpened + 1))
        try {
            save(owner, PlayerSaveKind.Final, "tt-a7-closed", 600_000L)
        } finally {
            IdentityRuntime.setForTest(open)
        }

        quiet()
        assertTrue(progress.pushes.isEmpty(), "nothing pushed")
        awaitBothPersisted("T-A7")
        for (id in listOf("tt-a7-applying", "tt-a7-closed")) {
            assertNull(row(id), "$id was written")
            assertFalse(id in progressFile(1), "$id reached the file")
        }
        assertDroppedLine("final", "tt-a7-applying", slot = 1)
        assertDroppedLine("final", "tt-a7-closed", slot = 1)
    }

    // ================================================== T-A8: the watched mark, per source

    /** T-A8a: a completing final with no tracking provider (Nuvio): the mark plus one watched push for the ref. */
    @Test
    fun tA8a_aCompletingFinalWithNuvioAsTheSourceMarksAndPushesTheMarkOnce() {
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a8a", END_MS)

        assertTrue(watchedInView("tt-a8a"), "the cascade's mark")
        assertTrue(eventually { watchedPushesOf("tt-a8a").isNotEmpty() && progressPushesOf("tt-a8a").isNotEmpty() }, "the watched push and the progress push")
        quiet()
        assertEquals(listOf(1), watchedPushesOf("tt-a8a").map { it.first }, "one watched push, for the owner's slot")
        assertEquals(listOf(1), progressPushesOf("tt-a8a").map { it.profileId }, "one progress push, for the owner's slot")
        assertTrue(linesWith("final completed").isEmpty(), "no `final completed … watched=` line when the mark goes to Nuvio")
    }

    /** T-A8b (Simkl): the mark in Simkl's local copy, no Nuvio watched push, no tracker mirror, the position push, `watched=source`. */
    @Test
    fun tA8b_simklAsTheSourceKeepsTheMarkLocalAndPushesOnlyThePosition() {
        assertTrue(rig.activate(WatchProgressSource.SIMKL), "fixture: Simkl as the progress source")
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchedRepository.activateSourceFor(seq, WatchProgressSource.SIMKL), "fixture: Simkl as the watched source")
        val owner = owner()

        joinWatchedLaunches("T-A8b simkl") { save(owner, PlayerSaveKind.Final, "tt-a8b-simkl", END_MS) }

        assertTrue(watchedInView("tt-a8b-simkl"), "the mark in Simkl's local copy")
        quiet()
        assertTrue(watched.pushed.isEmpty(), "no Nuvio watched push with Simkl as the source: ${watched.pushed}")
        assertTrue(eventually { progressPushesOf("tt-a8b-simkl").isNotEmpty() }, "the position push")
        assertEquals(1, linesWith("[WatchState] final completed", "slot=1", "watched=source").size, "the `watched=source` line: ${watchStateLines()}")
    }

    /** T-A8b (Trakt): no cascade (Trakt owns completed history); the position push; `watched=provider`. */
    @Test
    fun tA8b_traktAsTheSourcePushesThePositionAndNoMark() = providerOwnsTheMark(WatchProgressSource.TRAKT, "tt-a8b-trakt")

    /** T-A8b (MDBList): as Trakt. */
    @Test
    fun tA8b_mdbListAsTheSourcePushesThePositionAndNoMark() = providerOwnsTheMark(WatchProgressSource.MDBLIST, "tt-a8b-mdb")

    private fun providerOwnsTheMark(source: WatchProgressSource, id: String) {
        assertTrue(rig.activate(source), "fixture: $source as the progress source")
        val owner = owner()

        joinWatchedLaunches("T-A8b $source") { save(owner, PlayerSaveKind.Final, id, END_MS) }

        quiet()
        assertFalse(watchedInView(id), "$source owns completed history: no cascade mark")
        assertTrue(watched.pushed.isEmpty(), "no watched push: ${watched.pushed}")
        assertTrue(eventually { progressPushesOf(id).isNotEmpty() }, "the position push")
        assertEquals(1, linesWith("[WatchState] final completed", "slot=1", "watched=provider").size, "the `watched=provider` line: ${watchStateLines()}")
    }

    /**
     * T-A8c: tracking settings not loaded: the mark local, no watched push, the cascade's skip line. Reached
     * only from inside an owner section (WPR.ensureLoaded loads the settings outside one: WPR:740-748, inferred
     * unreachable from a player's top-level save), so the save runs nested in one here.
     */
    @Test
    fun tA8c_trackingSettingsNotLoadedMarksLocallyAndSkipsTheWatchedPush() {
        val owner = owner()
        // The owner's inputs loaded at top level first (a nested save loads none): without this the test
        // depended on an earlier test having left slot 1's inputs loaded.
        WatchProgressRepository.ensureLoaded()
        TrackingSettingsRepository.clearLocalState()
        assertFalse(TrackingSettingsRepository.isLoaded)
        try {
            joinWatchedLaunches("T-A8c") {
                WatchStateOwner.sectionCurrent("test.unloadedSettings") { save(owner, PlayerSaveKind.Final, "tt-a8c", END_MS) }
            }
        } finally {
            TrackingSettingsRepository.ensureLoaded()
        }

        assertTrue(watchedInView("tt-a8c"), "the local mark")
        quiet()
        assertTrue(watched.pushed.isEmpty(), "no watched push: ${watched.pushed}")
        assertEquals(1, linesWith("completion cascade push skipped", "key=tt-a8c").size, "the skip line (a final sends, so the cascade reaches its settings check): ${watchStateLines()}")
    }

    // =================================================== T-A9, T-A13: the late-live undo

    /** T-A9: the undo bound to the owner: it restores the baseline into the owner's slot, and never into another profile. */
    @Test
    fun tA9_theUndoRestoresTheOwnersBaselineAndNeverWritesIntoAnotherProfile() {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-a9"), sweepSnapshot(300_000L), syncRemote = false)
        val owner = owner()
        val baseline = WatchProgressRepository.localEntriesForVideo(owner, "tt-a9")
        assertEquals(listOf(300_000L), baseline?.map { it.lastPositionMs }, "the baseline read for the owner")

        save(owner, PlayerSaveKind.Periodic, "tt-a9", 600_000L)
        assertEquals(600_000L, row("tt-a9")?.lastPositionMs)
        WatchProgressRepository.restoreLocalEntriesForVideo(owner, "tt-a9", baseline)
        assertEquals(300_000L, row("tt-a9")?.lastPositionMs, "the undo put the owner's baseline back")

        // The same session saves again, then the profile switches before the undo: refused, nothing written.
        save(owner, PlayerSaveKind.Periodic, "tt-a9", 650_000L)
        switchTo(2)
        WatchProgressRepository.restoreLocalEntriesForVideo(owner, "tt-a9", baseline)
        awaitBothPersisted("T-A9")
        assertNull(row("tt-a9"), "the undo wrote the owner's baseline into slot 2's view")
        assertFalse("tt-a9" in progressFile(2), "the undo reached slot 2's file")
    }

    /**
     * T-A13: the baseline. A switch away, a refused save and a refused baseline read, a switch back, then a
     * late-live undo: no restore, `live undo skipped … reason=baseline`, the original profile's entry unchanged.
     */
    @Test
    fun tA13_aRefusedBaselineReadLeavesNoBaselineAndTheUndoDoesNothing() {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-a13"), sweepSnapshot(300_000L), syncRemote = false)
        val owner = owner()
        switchTo(2)
        // Slot 2 has its own entry for the same video: an unbound read would take it as the baseline.
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-a13", profileId = 2), sweepSnapshot(900_000L), syncRemote = false)
        assertEquals(900_000L, row("tt-a13")?.lastPositionMs, "fixture: slot 2's own entry")

        save(owner, PlayerSaveKind.Periodic, "tt-a13", 600_000L)
        val baseline = WatchProgressRepository.localEntriesForVideo(owner, "tt-a13")
        switchTo(1)
        assertEquals(300_000L, row("tt-a13")?.lastPositionMs, "fixture: slot 1's entry before the undo")
        WatchProgressRepository.restoreLocalEntriesForVideo(owner, "tt-a13", baseline)

        assertEquals(300_000L, row("tt-a13")?.lastPositionMs, "the original profile's entry changed")
        assertNull(baseline, "a refused baseline read returned another profile's entries: ${baseline?.map { it.lastPositionMs }}")
        assertEquals(1, linesWith("[WatchState] live undo skipped", "slot=1", "reason=baseline").size, "the skip line: ${watchStateLines()}")
        assertDroppedLine("periodic", "tt-a13", slot = 1)
    }

    // ============================================================ T-A10, T-A11: delivery

    /**
     * T-A10 (Codex code r2, P2 4; R-C): a player final never takes the 5 s remote dedup. Two finals at different
     * positions both push, and so does an identical third: each final's local write has its own push, whose
     * acknowledgement clears the dirty mark. A rare double push is the accepted HX case.
     */
    @Test
    fun tA10_everyPlayerFinalPushesAnIdenticalOneIncluded() {
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a10", 600_000L)
        assertTrue(eventually { progressPushesOf("tt-a10").size == 1 }, "the first final's push")
        save(owner, PlayerSaveKind.Final, "tt-a10", 700_000L)
        assertTrue(eventually { progressPushesOf("tt-a10").size == 2 }, "the second final's push")
        save(owner, PlayerSaveKind.Final, "tt-a10", 700_000L)
        assertTrue(eventually { progressPushesOf("tt-a10").size == 3 }, "the identical final is pushed too: no dedup for a player final")
        quiet()
        assertEquals(listOf(600_000L, 700_000L, 700_000L), progressPushesOf("tt-a10").map { it.entries.single().lastPositionMs })
        assertEquals(3, linesWith("[WatchState] final queued", "slot=1").size, "`final queued` for each push: ${watchStateLines()}")
    }

    /**
     * T-A10b (Codex code r1 P2 2, r2 P2 4): a completed final, a replay's periodic save at a partial position, then a
     * second completed final inside the old 5 s window. The second final is written and pushed (no dedup), so the row
     * is completed again and its dirty mark has a push to clear it.
     */
    @Test
    fun tA10b_aSecondCompletedFinalOverAnInterveningPeriodicSaveWritesAndPushes() {
        val owner = owner()
        joinWatchedLaunches("T-A10b first") { save(owner, PlayerSaveKind.Final, "tt-a10b", END_MS) }
        assertTrue(eventually { progressPushesOf("tt-a10b").size == 1 }, "the first final's push")
        save(owner, PlayerSaveKind.Periodic, "tt-a10b", 300_000L)
        assertEquals(300_000L, row("tt-a10b")?.lastPositionMs, "fixture: the replay's periodic save is local")
        joinWatchedLaunches("T-A10b second") { save(owner, PlayerSaveKind.Final, "tt-a10b", END_MS) }
        assertTrue(eventually { progressPushesOf("tt-a10b").size == 2 }, "the second completed final is pushed")
        quiet()
        val local = assertNotNull(row("tt-a10b"), "the local row")
        assertTrue(local.isCompleted, "completed again")
        assertEquals(END_MS, local.lastPositionMs, "not left at the replay's partial position")
        assertTrue(watchedInView("tt-a10b"), "the local mark")
        assertEquals(2, linesWith("[WatchState] final queued", "slot=1").size, "`final queued` for each pushed final: ${watchStateLines()}")
        assertTrue(linesWith("final deduplicated").isEmpty(), "the deduplicated path is gone")
    }

    /**
     * R-C (Codex code r2, P2 4): two identical finals, both pushed, acknowledged in [secondFirst] order or the other.
     * While a push is unacknowledged the key is dirty; once both settle, nothing is left dirty, so the snapshot pull's
     * own merge (`mergeWatchProgressEntriesPreservingUnsynced`, the code a pull runs) honours a delete made on another
     * device: a server snapshot without the row drops it. The merge is called directly because this fixture's
     * refresh does not reach the sync adapter.
     */
    private fun remoteDeleteIsHonouredAfterTwoIdenticalFinals(id: String, secondFirst: Boolean) {
        val owner = owner()
        progress.holdPushes = true
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        assertTrue(eventually { progress.held.size == 2 }, "both finals' pushes are in flight")
        assertTrue(eventually { storedPayload().dirtyProgressKeys.isNotEmpty() }, "fixture: dirty while the pushes are unacknowledged")
        assertTrue(survivesARemoteDelete(id), "fixture: an unsynced row survives a snapshot without it")
        val order = if (secondFirst) listOf(1, 0) else listOf(0, 1)
        for (index in order) {
            progress.held[index].complete(Unit)
            quiet()
        }
        progress.holdPushes = false
        assertTrue(eventually { storedPayload().dirtyProgressKeys.isEmpty() }, "nothing left dirty (secondFirst=$secondFirst): ${storedPayload().dirtyProgressKeys.size} keys")
        assertNotNull(row(id), "fixture: the row is still local")
        assertFalse(survivesARemoteDelete(id), "the remote delete is honoured (secondFirst=$secondFirst)")
    }

    private fun storedPayload() = WatchProgressCodec.decodePayload(progressFile(1))

    /** The pull's merge against a server snapshot that no longer has the row. */
    private fun survivesARemoteDelete(id: String): Boolean {
        val stored = storedPayload()
        val merged = WatchProgressRepository.mergeWatchProgressEntriesPreservingUnsynced(
            serverEntries = emptyList(),
            localEntries = stored.entries,
            dirtyProgressKeys = stored.dirtyProgressKeys,
        )
        return merged.values.any { it.videoId == id }
    }

    @Test
    fun rC_aRemoteDeleteIsHonouredAfterTwoIdenticalFinalsAcknowledgedInOrder() =
        remoteDeleteIsHonouredAfterTwoIdenticalFinals("tt-rc-in-order", secondFirst = false)

    @Test
    fun rC_aRemoteDeleteIsHonouredAfterTwoIdenticalFinalsAcknowledgedSecondFirst() =
        remoteDeleteIsHonouredAfterTwoIdenticalFinals("tt-rc-second-first", secondFirst = true)

    private val watchedJson = Json { ignoreUnknownKeys = true }
    private fun storedWatched(): StoredWatchedPayload =
        watchedJson.decodeFromString(WatchedStorage.loadPayload(1).orEmpty().ifBlank { "{}" })
    private fun watchedDirty(id: String) = watchedItemKey("movie", id) in storedWatched().dirtyWatchedKeys

    /**
     * R-C, the remote unwatch (end-final spec rev 2.1, section 6): a completing final with Nuvio as the source pushes
     * the watched mark; its acknowledgement (WR's `recordSuccessfulPushLocked`) clears the mark's dirty key, so the
     * watched snapshot pull's merge against a server without the mark (another device unwatched the title) drops it.
     * The route (spec section 6): `forceSnapshotRefreshFromServer(1)` was tried first and does not reach this
     * fixture's adapter (barrier mode tickets the pull), so the pull's public pure merge, `mergeWatchedSnapshot`, runs
     * on the stored payload, as the progress `rC_` tests call theirs. Replaces a by-hand row.
     */
    @Test
    fun rC_aRemoteUnwatchIsHonouredAfterACompletionFinalsWatchedPushSettles() {
        val owner = owner()
        joinWatchedLaunches("R-C unwatch final") { save(owner, PlayerSaveKind.Final, "tt-rc-unwatch", END_MS) }
        assertTrue(eventually { watchedPushesOf("tt-rc-unwatch").size == 1 }, "the completion's watched push")
        assertTrue(watchedInView("tt-rc-unwatch"), "fixture: the completion's local mark")
        awaitBothPersisted("R-C unwatch push")
        assertTrue(eventually { WatchedStorage.loadPayload(1).orEmpty().contains("tt-rc-unwatch") && !watchedDirty("tt-rc-unwatch") },
                   "the push's acknowledgement cleared the dirty key: ${WatchedStorage.loadPayload(1)}")
        val stored = storedWatched()
        assertTrue(stored.items.any { it.id == "tt-rc-unwatch" }, "fixture: the mark is stored")
        val merged = mergeWatchedSnapshot(serverItems = emptyList(), localItems = stored.items, dirtyKeys = stored.dirtyWatchedKeys)
        assertTrue(merged.items.values.none { it.id == "tt-rc-unwatch" }, "the remote unwatch is honoured: the mark is dropped")
        assertTrue(watchedItemKey("movie", "tt-rc-unwatch") !in merged.dirtyKeys, "nothing left dirty for it")
        // The other side: had the acknowledgement not cleared it, the same merge would keep the mark.
        val unacknowledged = mergeWatchedSnapshot(serverItems = emptyList(), localItems = stored.items,
                                                  dirtyKeys = stored.dirtyWatchedKeys + watchedItemKey("movie", "tt-rc-unwatch"))
        assertTrue(unacknowledged.items.values.any { it.id == "tt-rc-unwatch" }, "fixture: a dirty mark survives the merge")
        assertTrue(watched.deleted.none { "tt-rc-unwatch" in it.second }, "nothing deleted on the server by this TV")
    }

    /**
     * C5's stored outcome (end-final spec rev 2.1, section 6): Native's exit after a seek to the end writes the
     * refreshed RAW position (100 ms before the end, as the Swift trail shows); the repository stores and pushes it
     * completed at the duration (`normalizedCompletion`), and marks the title watched.
     */
    @Test
    fun c5_aNearEndFinalIsStoredCompletedAtTheDuration() {
        val owner = owner()
        joinWatchedLaunches("C5") { save(owner, PlayerSaveKind.Final, "tt-c5", END_MS - 100) }
        assertTrue(eventually { progressPushesOf("tt-c5").size == 1 }, "the final's push")
        val local = assertNotNull(row("tt-c5"), "the local row")
        assertTrue(local.isCompleted, "stored completed")
        assertEquals(END_MS, local.lastPositionMs, "stored at the duration, not the raw position")
        assertEquals(END_MS, progressPushesOf("tt-c5").single().entries.single().lastPositionMs, "pushed at the duration")
        assertTrue(watchedInView("tt-c5"), "the completion's local mark")
    }

    // ============================================ Codex code r3, P2 2 and P2 3 (PlayerSaveWrite)

    /** A whole second near now, as Apple's `time(null) * 1000` reads; the JVM clock is pinned to it (the seam). */
    private fun pinTheClock(atMs: Long = System.currentTimeMillis() / 1_000 * 1_000): Long =
        atMs.also { WatchProgressClock.pinnedForTest = it }

    private fun stampOf(id: String): Long = assertNotNull(row(id), "the local row of $id").lastUpdatedEpochMs
    private fun progressDirty() = storedPayload().dirtyProgressKeys

    /**
     * P2 2: two DIFFERENT finals under one clock reading (Apple's clock has whole seconds), their pushes held and
     * acknowledged in [secondAckedFirst] order or the other. The second is stamped one past the first, so the first's
     * acknowledgement does not clear the dirty mark of the row it no longer describes, the stamps the adapter sees are
     * strictly increasing (the server's `last_watched` order), and once both settle nothing is left dirty.
     *
     * Code r4: with [storedOffsetMs], the row is first stored, pushed and acknowledged (clean, as a synced row) at that
     * offset from the reading's second, then the two finals run under the reading. At +999 (a millisecond-clock
     * device's stamp at the second's last millisecond) the first final's bump crosses into the next second, and the
     * second is still stamped one past it.
     */
    private fun twoDifferentFinalsInOneClockSecond(id: String, firstMs: Long, secondMs: Long, secondAckedFirst: Boolean,
                                                   storedOffsetMs: Long? = null) {
        val owner = owner()
        val pin = pinTheClock()
        val seeded = storedOffsetMs?.let { offset ->
            pinTheClock(pin + offset)
            save(owner, PlayerSaveKind.Final, id, 300_000L)
            assertTrue(eventually { progressPushesOf(id).size == 1 }, "fixture: the stored row's push")
            assertTrue(eventually { progressDirty().isEmpty() }, "fixture: the stored row is acknowledged")
            assertEquals(pin + offset, stampOf(id), "fixture: the stored row's stamp")
            pinTheClock(pin)
            1
        } ?: 0
        val first = storedOffsetMs?.let { pin + it + 1 } ?: pin
        progress.holdPushes = true
        joinWatchedLaunches("$id first") { save(owner, PlayerSaveKind.Final, id, firstMs) }
        assertTrue(eventually { progress.held.size == 1 }, "the first final's push is in flight")
        joinWatchedLaunches("$id second") { save(owner, PlayerSaveKind.Final, id, secondMs) }
        assertTrue(eventually { progress.held.size == 2 }, "the second final's push is in flight")
        val pushed = progressPushesOf(id).drop(seeded).map { it.entries.single() }
        assertEquals(listOf(firstMs, secondMs), pushed.map { it.lastPositionMs }, "both finals pushed, in save order")
        assertEquals(listOf(first, first + 1), pushed.map { it.lastUpdatedEpochMs }, "strictly increasing stamps under one reading")
        assertEquals(first + 1, stampOf(id), "the later row is stored with the later stamp")
        if (secondAckedFirst) {
            progress.held[1].complete(Unit)
            quiet()
            progress.held[0].complete(Unit)
        } else {
            progress.held[0].complete(Unit)
            quiet()
            awaitBothPersisted("$id first acknowledged")
            assertTrue(progressDirty().isNotEmpty(), "the earlier push's acknowledgement cleared the later row's dirty mark")
            assertTrue(survivesARemoteDelete(id), "the later row, still unsent, survives a snapshot without it")
            progress.held[1].complete(Unit)
        }
        progress.holdPushes = false
        assertTrue(eventually { progressDirty().isEmpty() }, "nothing left dirty (secondAckedFirst=$secondAckedFirst): ${progressDirty().size} keys")
        assertEquals(secondMs, row(id)?.lastPositionMs, "the later final is the stored row")
        assertFalse(survivesARemoteDelete(id), "a remote delete is honoured once both settle")
    }

    @Test
    fun r3_twoDifferentFinalsInOneSecond_partialThenCompleted_acknowledgedInOrder() =
        twoDifferentFinalsInOneClockSecond("tt-r3-pc-in-order", 600_000L, END_MS, secondAckedFirst = false)

    @Test
    fun r3_twoDifferentFinalsInOneSecond_partialThenCompleted_acknowledgedSecondFirst() =
        twoDifferentFinalsInOneClockSecond("tt-r3-pc-second-first", 600_000L, END_MS, secondAckedFirst = true)

    @Test
    fun r3_twoDifferentFinalsInOneSecond_completedThenPartial_acknowledgedInOrder() =
        twoDifferentFinalsInOneClockSecond("tt-r3-cp-in-order", END_MS, 600_000L, secondAckedFirst = false)

    @Test
    fun r3_twoDifferentFinalsInOneSecond_completedThenPartial_acknowledgedSecondFirst() =
        twoDifferentFinalsInOneClockSecond("tt-r3-cp-second-first", END_MS, 600_000L, secondAckedFirst = true)

    // Code r4 (P2): the stored row at the last millisecond of the reading's second.

    @Test
    fun r4_twoFinalsAfterAStampAtTheSecondsLastMillisecond_partialThenCompleted_acknowledgedInOrder() =
        twoDifferentFinalsInOneClockSecond("tt-r4-pc-in-order", 600_000L, END_MS, secondAckedFirst = false, storedOffsetMs = 999)

    @Test
    fun r4_twoFinalsAfterAStampAtTheSecondsLastMillisecond_partialThenCompleted_acknowledgedSecondFirst() =
        twoDifferentFinalsInOneClockSecond("tt-r4-pc-second-first", 600_000L, END_MS, secondAckedFirst = true, storedOffsetMs = 999)

    @Test
    fun r4_twoFinalsAfterAStampAtTheSecondsLastMillisecond_completedThenPartial_acknowledgedInOrder() =
        twoDifferentFinalsInOneClockSecond("tt-r4-cp-in-order", END_MS, 600_000L, secondAckedFirst = false, storedOffsetMs = 999)

    @Test
    fun r4_twoFinalsAfterAStampAtTheSecondsLastMillisecond_completedThenPartial_acknowledgedSecondFirst() =
        twoDifferentFinalsInOneClockSecond("tt-r4-cp-second-first", END_MS, 600_000L, secondAckedFirst = true, storedOffsetMs = 999)

    /**
     * Code r4, the deliberate policy change: a stored row stamped an hour ahead of this clock (another device's clock).
     * A final, then a periodic at a changed position, are each stamped one past the row they replace (at the base they
     * took the reading, which the server refuses as older); the final is pushed with that stamp, the periodic is dirty.
     */
    @Test
    fun r4_aFarAheadStoredStampIsPassedByOneOnThePlayerPath() {
        val id = "tt-r4-far-ahead"
        val owner = owner()
        val pin = pinTheClock()
        val ahead = pin + 3_600_000L
        pinTheClock(ahead)
        save(owner, PlayerSaveKind.Final, id, 300_000L)
        assertTrue(eventually { progressPushesOf(id).size == 1 }, "fixture: the stored row's push")
        assertTrue(eventually { progressDirty().isEmpty() }, "fixture: the stored row is acknowledged")
        assertEquals(ahead, stampOf(id), "fixture: the stored row is an hour ahead")
        pinTheClock(pin)
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        assertTrue(eventually { progressPushesOf(id).size == 2 }, "the final is pushed")
        assertEquals(ahead + 1, progressPushesOf(id)[1].entries.single().lastUpdatedEpochMs, "the final is pushed one past the stored row")
        assertEquals(ahead + 1, stampOf(id), "the final is stored one past the stored row")
        assertTrue(eventually { progressDirty().isEmpty() }, "the final's acknowledgement cleared its key")
        save(owner, PlayerSaveKind.Periodic, id, 650_000L)
        assertEquals(650_000L, row(id)?.lastPositionMs, "the periodic's local write")
        assertEquals(ahead + 2, stampOf(id), "the periodic is stamped one past the final")
        assertTrue(eventually { progressDirty().isNotEmpty() }, "the periodic is dirty")
        quiet()
        assertEquals(2, progressPushesOf(id).size, "a periodic sends nothing")
    }

    /**
     * P2 3: a completing final, acknowledged (progress and watched mark clean), then paused ticks at the same outcome
     * (one at a raw 100 ms before the end, which normalizes to the stored completion) a few seconds later. They write
     * nothing: the stamp is untouched, nothing is dirty, so a remote delete and a remote unwatch are honoured.
     */
    @Test
    fun r3_anUnchangedPeriodicAfterAnAcknowledgedCompletionLeavesNothingDirty() {
        val id = "tt-r3-tick-after-ack"
        val owner = owner()
        val pin = pinTheClock()
        joinWatchedLaunches("r3 final") { save(owner, PlayerSaveKind.Final, id, END_MS) }
        assertTrue(eventually { progressPushesOf(id).size == 1 && watchedPushesOf(id).size == 1 }, "the final's two pushes")
        awaitBothPersisted("r3 final acknowledged")
        assertTrue(eventually { progressDirty().isEmpty() && WatchedStorage.loadPayload(1).orEmpty().contains(id) && !watchedDirty(id) },
                   "fixture: both acknowledgements cleared their dirty keys")
        assertEquals(pin, stampOf(id))

        pinTheClock(pin + 3_000)
        joinWatchedLaunches("r3 ticks") {
            save(owner, PlayerSaveKind.Periodic, id, END_MS - 100)
            save(owner, PlayerSaveKind.Periodic, id, END_MS)
        }
        quiet()
        awaitBothPersisted("r3 ticks")
        assertEquals(pin, stampOf(id), "an unchanged periodic left the stamp alone")
        assertEquals(END_MS, row(id)?.lastPositionMs)
        assertTrue(progressDirty().isEmpty(), "an unchanged periodic re-dirtied the acknowledged progress")
        assertFalse(watchedDirty(id), "an unchanged periodic re-dirtied the acknowledged watched mark")
        assertFalse(survivesARemoteDelete(id), "the remote delete is honoured")
        val stored = storedWatched()
        val merged = mergeWatchedSnapshot(serverItems = emptyList(), localItems = stored.items, dirtyKeys = stored.dirtyWatchedKeys)
        assertTrue(merged.items.values.none { it.id == id }, "the remote unwatch is honoured")
        assertEquals(1, progressPushesOf(id).size, "the ticks pushed nothing")
        assertEquals(1, watchedPushesOf(id).size, "the ticks sent no watched push")
    }

    /** P2 3: a final pushed but not yet acknowledged, an unchanged periodic a second later, then the acknowledgement: clean. */
    @Test
    fun r3_anUnchangedPeriodicBeforeTheAcknowledgementLetsItClearTheKey() {
        val id = "tt-r3-tick-before-ack"
        val owner = owner()
        val pin = pinTheClock()
        progress.holdPushes = true
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        assertTrue(eventually { progress.held.size == 1 }, "the final's push is in flight")
        pinTheClock(pin + 1_000)
        save(owner, PlayerSaveKind.Periodic, id, 600_000L)
        assertEquals(pin, stampOf(id), "the unchanged periodic left the pushed stamp")
        progress.held[0].complete(Unit)
        progress.holdPushes = false
        assertTrue(eventually { progressDirty().isEmpty() }, "the acknowledgement cleared the key: ${progressDirty().size} keys")
        assertFalse(survivesARemoteDelete(id), "the remote delete is honoured")
    }

    /** A periodic at a changed position still writes, stamps and dirties as at the base (and sends nothing). */
    @Test
    fun r3_aChangedPeriodicStillWritesAndDirties() {
        val id = "tt-r3-changed"
        val owner = owner()
        val pin = pinTheClock()
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        assertTrue(eventually { progressPushesOf(id).size == 1 }, "the final's push")
        assertTrue(eventually { progressDirty().isEmpty() }, "fixture: acknowledged")
        pinTheClock(pin + 3_000)
        save(owner, PlayerSaveKind.Periodic, id, 650_000L)
        assertEquals(650_000L, row(id)?.lastPositionMs, "the local write")
        assertEquals(pin + 3_000, stampOf(id), "stamped at the reading")
        assertTrue(eventually { progressDirty().isNotEmpty() }, "dirty, as at the base")
        assertTrue(survivesARemoteDelete(id), "an unsent change survives a snapshot without it, as at the base")
        quiet()
        assertEquals(1, progressPushesOf(id).size, "a periodic sends nothing")
    }

    /** A hand-off at an unchanged position still writes (only a periodic skips), stamped one past the final in its second. */
    @Test
    fun r3_aHandoffAtAnUnchangedPositionStillWrites() {
        val id = "tt-r3-handoff"
        val owner = owner()
        val pin = pinTheClock()
        save(owner, PlayerSaveKind.Final, id, 600_000L)
        assertTrue(eventually { progressPushesOf(id).size == 1 }, "the final's push")
        assertTrue(eventually { progressDirty().isEmpty() }, "fixture: acknowledged")
        save(owner, PlayerSaveKind.Handoff, id, 600_000L)
        assertEquals(pin + 1, stampOf(id), "written, one past the final's stamp in the same second")
        assertTrue(eventually { progressDirty().isNotEmpty() }, "the hand-off's write is dirty")
        quiet()
        assertEquals(1, progressPushesOf(id).size, "a hand-off sends nothing")
    }

    /**
     * HX (accepted limit, coordinator 12-20): a same-video stream swap ends the old engine with its own final, so one
     * viewing pushes two finals and the later position wins. Pinned: a completed final followed by the new engine's
     * partial final for the same video does not un-watch it (no watched delete, the local mark stays, no progress delete).
     */
    @Test
    fun hx_aCompletedFinalThenTheSwappedEnginesPartialFinalKeepsTheTitleWatched() {
        val owner = owner()
        joinWatchedLaunches("HX completed") { save(owner, PlayerSaveKind.Final, "tt-hx", END_MS) }
        assertTrue(eventually { progressPushesOf("tt-hx").size == 1 }, "the completed final's push")
        assertTrue(eventually { watchedInView("tt-hx") }, "fixture: the completion's local mark")
        joinWatchedLaunches("HX partial") { save(owner, PlayerSaveKind.Final, "tt-hx", 300_000L) }
        assertTrue(eventually { progressPushesOf("tt-hx").size == 2 }, "the swapped engine's final is pushed too (the accepted extra push)")
        quiet()
        assertEquals(300_000L, progressPushesOf("tt-hx").last().entries.single().lastPositionMs, "the later position wins")
        assertTrue(watchedInView("tt-hx"), "the title stays watched locally")
        assertTrue(watched.deleted.none { "tt-hx" in it.second }, "no watched delete: ${watched.deleted}")
        assertTrue(progress.deletes.none { "tt-hx" in it.second }, "no progress delete: ${progress.deletes}")
    }

    /** Codex code r1, P2 3: no line this wave adds carries a content id (fixed words, enums, slots and counts only). */
    @Test
    fun theWavesLogLinesCarryNoContentId() {
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-logpin", 600_000L)
        save(owner, PlayerSaveKind.Final, "tt-logpin", 600_000L)
        save(owner, PlayerSaveKind.Final, "tt-logpin", END_MS)
        quiet()
        val added = listOf("final local", "final queued", "final completed", "player save dropped", "live undo skipped", "final push ok", "final push failed")
        val mine = lines.filter { line -> added.any { it in line } }
        assertTrue(mine.isNotEmpty(), "fixture: the wave's lines were logged: ${watchStateLines()}")
        assertTrue(mine.none { "tt-logpin" in it || "key=" in it }, "a content id in a new line: $mine")
    }

    /** T-A11 (real time): a failed progress push is tried once more after the window; its outcome lines (A8). */
    @Test
    fun realTime_tA11_aFailedFinalPushIsRetriedOnce() {
        progress.failFirst = true
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a11", 600_000L)
        assertTrue(eventually { progressPushesOf("tt-a11").size == 1 }, "the first push")
        assertTrue(eventually(RETRY_WINDOW_MS + MARGIN_MS) { progressPushesOf("tt-a11").size == 2 }, "the one retry")
        quiet()
        assertEquals(listOf(1, 1), progressPushesOf("tt-a11").map { it.profileId }, "one push and one retry, both for the owner's slot")
        assertEquals(1, linesWith("[WatchState] final push failed", "slot=1").size, "A8's failure line: ${watchStateLines()}")
        assertEquals(1, linesWith("[WatchState] final push ok", "slot=1").size, "A8's success line (the retry): ${watchStateLines()}")
    }

    /** T-A11 (real time): a switch inside the 5 s drops the retry. */
    @Test
    fun realTime_tA11_aSwitchInsideTheWindowDropsTheRetry() {
        progress.failFirst = true
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a11-switch", 600_000L)
        assertTrue(eventually { progressPushesOf("tt-a11-switch").size == 1 }, "the first push")
        switchTo(2)
        Thread.sleep(RETRY_WINDOW_MS + MARGIN_MS)
        assertEquals(1, progressPushesOf("tt-a11-switch").size, "no retry after the switch")
    }

    /** T-A11 (real time): a removal of the key inside the 5 s skips the retry (no resurrection). */
    @Test
    fun realTime_tA11_aRemovalInsideTheWindowSkipsTheRetry() {
        progress.failFirst = true
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a11-removed", 600_000L)
        assertTrue(eventually { progressPushesOf("tt-a11-removed").size == 1 }, "the first push")
        WatchProgressRepository.clearProgress("tt-a11-removed")
        Thread.sleep(RETRY_WINDOW_MS + MARGIN_MS)
        assertEquals(1, progressPushesOf("tt-a11-removed").size, "no retry of a removed key")
    }

    /**
     * T-A14 (real time): a Nuvio-source completing final whose watched push fails once while the progress push
     * succeeds: the watched push is not sent again, the mark stays local and dirty, the failure is logged (HS).
     */
    @Test
    fun realTime_tA14_aFailedWatchedPushIsNotRetriedAndTheMarkStaysDirty() {
        watched.failFirst = true
        val owner = owner()
        save(owner, PlayerSaveKind.Final, "tt-a14", END_MS)

        assertTrue(watchedInView("tt-a14"), "the mark")
        assertTrue(eventually { watchedPushesOf("tt-a14").size == 1 && progressPushesOf("tt-a14").size == 1 }, "the watched push (fails) and the progress push (succeeds)")
        Thread.sleep(RETRY_WINDOW_MS + MARGIN_MS)
        assertEquals(1, watchedPushesOf("tt-a14").size, "the failed watched push was sent again")
        assertEquals(1, progressPushesOf("tt-a14").size, "the progress push succeeded once")
        assertTrue(watchedInView("tt-a14"), "the mark stays on this TV")
        awaitBothPersisted("T-A14")
        val file = WatchedStorage.loadPayload(1).orEmpty()
        val dirty = Regex("\"dirtyWatchedKeys\"\\s*:\\s*\\[([^\\]]*)]").find(file)?.groupValues?.get(1).orEmpty()
        assertTrue(watchedItemKey("movie", "tt-a14") in dirty, "the mark stays dirty in slot 1's file: $file")
        assertTrue(lines.any { "Failed to push watched items" in it }, "the failure line")
    }

    // ===================================================================== T-A15

    /**
     * T-A15 (Kotlin half): an unowned viewing. The capture is refused while Held, in `Applying` and with
     * nothing loaded, so the player has no owner and makes no save (its tracker calls stay as at the tip: the
     * NuvioTVTests twin on PPR's real dispatch).
     */
    @Test
    fun tA15_theOwnerCaptureIsRefusedWhileHeldApplyingOrUnloaded() {
        OwnerFixture.applying()
        try {
            assertNull(PlaybackOwner.capture(), "captured in Applying")
        } finally {
            OwnerFixture.reopen()
        }
        assertNotNull(PlaybackOwner.capture(), "fixture: Open and loaded captures")

        val replaced = OwnerFixture.row(1, id = "srv-fake-a15")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced, OwnerFixture.row(2)), activeProfile = replaced)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "fixture: not held")
        assertNull(PlaybackOwner.capture(), "captured while Held")

        WatchStateOwner.clear()
        assertNull(PlaybackOwner.capture(), "captured with nothing loaded")
    }

    // ========================================================== the wipe (as CompletionCascadeBoundTest)

    private fun wipe() {
        AccountDataCleanerProvider.cleaner = AccountDataCleaner {
            WatchStateOwner.clear()
            WatchedRepository.clearLocalState()
            for (slot in 1..2) {
                WatchedStorage.savePayload(slot, "")
                WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
            }
        }
        IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }
    }

    private fun openNextAccount() {
        IdentityRuntime.authSerial = { 2 }
        IdentityImmediate.publishAuth(AuthState.Authenticated("user-fake-other", null, isAnonymous = false)) { }
        IdentityImmediate.chainEnded()
        val published = IdentityGate.state.value
        assertTrue(published.phase is IdentityPhase.Open, "fixture: the gate did not open for the next account: ${published.phase}")
        assertEquals(other, published.scope.account, "fixture: the gate opened on the wrong account")
        val row = OwnerFixture.row(1, id = "srv-fake-next-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(row), activeProfile = row, listToken = AccountToken(other, 2))
        OwnerFixture.loadInApply(1, transitionId = 3, open = IdentityRuntime.snapshot())
    }
}
