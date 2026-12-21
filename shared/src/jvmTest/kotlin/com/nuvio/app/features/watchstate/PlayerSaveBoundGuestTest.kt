package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.identity.resetProfilesForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfilePushPayload
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.PlayerSaveKind
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.savePlayback
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O2 Stage A, section 9, the guest rows of `PlayerSaveBoundTest` (T-A12a, T-A12b), in their own class
 * because they need a guest owner (0.1): the runtime Open under a guest account, the profile list
 * published by the guest path (`ProfileRepository.pushProfiles` → `applyPayloadsLocally`, blank ids,
 * as HeldReloadRealBarrierRig.startGuest), the owner installed over the REAL progress and watched
 * stores and loaded through the real load step. Recording sync adapters count every request.
 *
 * T-A12b pins a known limit (A9, HT (i)) and is green at the tip by design. Ids are made up.
 */
class PlayerSaveBoundGuestTest {
    private class ProgressAdapter : ProgressSyncAdapter {
        val pushes = CopyOnWriteArrayList<Int>()
        val deletes = CopyOnWriteArrayList<Int>()
        override suspend fun pull(profileId: Int, sinceLastWatched: Long?, limit: Int?): List<ProgressSyncRecord> = emptyList()
        override suspend fun push(profileId: Int, entries: Collection<WatchProgressEntry>) { pushes += profileId }
        override suspend fun delete(profileId: Int, entries: Collection<WatchProgressEntry>) { deletes += profileId }
    }

    private class WatchedAdapter : WatchedSyncAdapter {
        val pushes = CopyOnWriteArrayList<Int>()
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) { pushes += profileId }
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val guest = AccountKey.Guest("guest-fake-tv")
    private val guestToken = AccountToken(guest, 1)
    private val progress = ProgressAdapter()
    private val watched = WatchedAdapter()
    private lateinit var originalProgress: ProgressSyncAdapter
    private lateinit var originalWatched: WatchedSyncAdapter
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()

    @Volatile
    private var activeSlot = 1

    private fun open(account: AccountKey, slot: Int): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(1),
    )

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank(NAME)
        resetOwnerJobsForTest()
        originalProgress = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = progress
        originalWatched = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = watched
        activeSlot = 1
        resetIdentityForTest(slot = 1, serial = 1, activeSlot = { activeSlot })
        resetOwnerJobsForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        WatchedRepository.ownedWatchedQueue.resetForTest()
        WatchedRepository.clearLocalState()
        for (slot in 1..2) {
            WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
            WatchedStorage.savePayload(slot, "")
        }
        resetProfilesForTest()
        WatchStateOwner.profileState = { ProfileRepository.state.value }
        WatchStateOwner.launchReload = { _, _ -> }
        WatchStateOwner.install(OwnerFixture.realStores) {}
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true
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
            Logger.setLogWriters(savedWriters)
            if (IdentityGate.barrierMode) WatchStateOwner.clear()
        } finally {
            IdentityGate.barrierMode = false
            try {
                resetOwnerJobsForTest()
            } finally {
                WatchProgressRepository.ownedPersistQueue.resetForTest()
                WatchedRepository.ownedWatchedQueue.resetForTest()
                WatchProgressRepository.syncAdapter = originalProgress
                WatchedRepository.syncAdapter = originalWatched
                WatchedRepository.clearLocalState()
                for (slot in 1..2) {
                    WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
                    WatchedStorage.savePayload(slot, "")
                }
                ProfileRepository.isGuestForTest = null
                ProfileRepository.localUserIdForTest = null
                resetProfilesForTest()
                resetIdentityForTest()
                PersistedSignInKeys.blank(NAME)
            }
        }
    }

    private companion object {
        const val NAME = "PlayerSaveBoundGuestTest"
        const val QUIET_MS = 400L
    }

    // ================================================================================ fixtures

    /** A guest account with [slots] published by the guest path, [first] active and loaded. */
    private fun enterGuest(vararg slots: Int, first: Int = slots.first()): ProfileRef {
        ProfileRepository.isGuestForTest = true
        ProfileRepository.localUserIdForTest = guest.guestId
        ProfileRepository.setStateForTest(ProfileState(isLoaded = true, hasEverSelectedProfile = true, listToken = guestToken), guest.guestId)
        IdentityRuntime.setForTest(open(guest, first))
        pushGuest(*slots.map { payload(it) }.toTypedArray())
        assertTrue(ProfileRepository.state.value.profiles.all { it.id == "" }, "fixture: guest rows have blank ids (PR:750)")
        return switchTo(guest, first)
    }

    private fun payload(slot: Int, name: String = "G$slot") = ProfilePushPayload(profileIndex = slot, name = name, avatarColorHex = "#1E88E5")

    /** The guest path's local publication (PR:265-268): applyPayloadsLocally and onListPublishedLocked in one commit. */
    private fun pushGuest(vararg payloads: ProfilePushPayload) = runBlocking { ProfileRepository.pushProfiles(payloads.toList(), guestToken) }

    /** A profile select of [slot] under [account]: the active-row write, then the owner's apply and load. */
    private fun switchTo(account: AccountKey, slot: Int): ProfileRef {
        activeSlot = slot
        IdentityLocks.withCommit { ProfileRepository.writeSelection(slot) }
        OwnerFixture.loadInApply(slot, open = open(account, slot))
        val loaded = WatchStateOwner.loadStateForTest()
        assertTrue(loaded is LoadState.Loaded && loaded.ref.slot == slot, "fixture: slot $slot is not loaded: $loaded")
        return (loaded as LoadState.Loaded).ref
    }

    private fun row(id: String): WatchProgressEntry? = WatchStateOwner.view.value.progress.entries.firstOrNull { it.videoId == id }
    private fun watchStateLines() = lines.filter { "[WatchState]" in it }

    private fun assertNoRequest(what: String) {
        Thread.sleep(QUIET_MS)
        assertTrue(progress.pushes.isEmpty() && progress.deletes.isEmpty(), "$what: a progress request was made: ${progress.pushes} ${progress.deletes}")
        assertTrue(watched.pushes.isEmpty(), "$what: a watched request was made: ${watched.pushes}")
    }

    // ===================================================================== T-A12a

    /** T-A12a: a guest owner's final (`AccountKey.Guest`): the local write, NO request to the sync adapters, `final local … reason=guest`. */
    @Test
    fun tA12a_aGuestFinalWritesLocallyAndMakesNoNuvioRequest() {
        val ref = enterGuest(1)
        assertEquals(ProfileRef(guest, 1, Incarnation.Guest), ref, "fixture: the guest ref")
        val owner = assertNotNull(PlaybackOwner.capture(), "fixture: the guest owner capture")

        // A completing final: the progress push and the cascade's watched push would both be candidates.
        WatchProgressRepository.savePlayback(owner, PlayerSaveKind.Final, sweepSession("tt-a12a"), sweepSnapshot(1_200_000L))

        assertNotNull(row("tt-a12a"), "the local write")
        assertNoRequest("guest final")
        assertEquals(1, lines.count { "[WatchState] final local" in it && "key=tt-a12a" in it && "slot=1" in it && "reason=guest" in it }, "the `final local … reason=guest` line: ${watchStateLines()}")
        assertTrue(lines.none { "guest-fake-tv" in it }, "a line carries the guest id")
    }

    /**
     * T-A12a with `AccountKey.None`: unreachable as a save. The owner refuses to load under no account
     * (N1, `[WatchState] load under no account refused`), so a signed-out TV has no owner, the capture is
     * refused and the player makes no save at all (T-A15's path). `FinalSaveDecision.sends(Final, None)`
     * is false in FinalSaveDecisionTest. Green at the tip: it pins N1 under the new capture.
     */
    @Test
    fun tA12a_signedOutHasNoOwnerSoThePlayerHasNothingToSave_N1() {
        val row = NuvioProfile(id = "", profileIndex = 1, name = "Local")
        ProfileRepository.setStateForTest(
            ProfileState(profiles = listOf(row), activeProfile = row, isLoaded = true, hasEverSelectedProfile = true, listToken = AccountToken(AccountKey.None, 1)),
            null,
        )
        IdentityRuntime.setForTest(open(AccountKey.None, 1))
        val load = runCatching { OwnerFixture.loadInApply(1, open = open(AccountKey.None, 1)) }

        assertTrue(load.isFailure || WatchStateOwner.loadStateForTest() !is LoadState.Loaded, "a signed-out load was admitted: ${WatchStateOwner.loadStateForTest()}")
        assertNull(PlaybackOwner.capture(), "a signed-out TV captured an owner")
        assertNoRequest("signed out")
    }

    // ===================================================================== T-A12b

    /**
     * T-A12b (pins the A9 limit, HT (i)): within one guest account, slot 1's row is removed and a new row created
     * through the real `applyPayloadsLocally` path while the first row's player is (theoretically) alive; then a
     * final for the first row's owner. The two rows share a ref, so the save is admitted into the new row, and
     * nothing is sent. If this starts failing, the limit changed: revisit A9 and HT.
     */
    @Test
    fun guestReplacementSharesTheRef_knownLimit_A9() {
        enterGuest(1, 2, first = 1)
        val owner = assertNotNull(PlaybackOwner.capture(), "fixture: the first guest row's owner")
        switchTo(guest, 2)
        pushGuest(payload(2))
        assertTrue(ProfileRepository.state.value.profiles.none { it.profileIndex == 1 }, "fixture: slot 1's row removed")
        pushGuest(payload(1, name = "G1-new"), payload(2))
        val recreated = assertNotNull(ProfileRepository.state.value.profiles.firstOrNull { it.profileIndex == 1 }, "fixture: a new row at slot 1")
        assertEquals("G1-new", recreated.name, "fixture: the new row")
        val newRef = switchTo(guest, 1)

        assertEquals(owner.ref, newRef, "the limit: the new guest row's ref equals the removed row's")
        WatchProgressRepository.savePlayback(owner, PlayerSaveKind.Final, sweepSession("tt-a12b"), sweepSnapshot(600_000L))

        assertEquals(600_000L, row("tt-a12b")?.lastPositionMs, "the limit: the first row's final is admitted into the new row")
        assertNoRequest("guest replacement")
        assertNull(lines.firstOrNull { "player save dropped" in it && "tt-a12b" in it }, "the limit: the save was not dropped")
    }
}
