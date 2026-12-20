package com.nuvio.app.features.watchstate

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.FanOutFailed
import com.nuvio.app.core.identity.IdentityAccountHooks
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityProfileOps
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRejection
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.nuvio.app.core.identity.resetProfilesForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watchstate.rules.AdmissionReason
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1b2 W3 (D11), B-T12: a load installed under an unstamped list never stays `Loaded` once the list is
 * stamped for another account. The owner is the real one over the harness's fake stores; the list paths
 * are the real `ProfileRepository.stampListIfCurrent`, the publishing section's `onListPublishedLocked`
 * (pullProfiles, the guest push and the guest delete call it in their publishing commit), and the real
 * account hook (`IdentityAccountHooks.accountPublished`) inside the real `publishAuth` window.
 *
 * The coordinator's ruling on the dedup key (O1b2 W3): it stays (slot, incarnation), because StampedOther's reload
 * always finds the key null. Each stamp below asserts that, so a change that breaks it (an install that no longer
 * clears the key, a same-account stamp that no longer sets `listStamped`) fails here.
 *
 * O1b2 option D (decision DL): a held slot takes the landed publication exits under any account's list, its rows read
 * under the list's account; a stamp never decides it. The "option D" tests run every request the owner asked for
 * through the real `IdentityBarrier.selectProfile` ([runRequestsUnder]). The landed gaps (a PIN-only change and the
 * others) are pinned as landed and belong to the parked held-reload wave (BUG-304).
 *
 * Codex round 5 finding 3: in commonTest, so the owner's locks, the barrier's lane and the account hook run on the
 * Apple target too (the tvOS leg). The one JVM-only part is the reflective read of the owner's private dedup key
 * ([readReloadKey]); the five tests that check it (the stamp, the published list, the replacement, the install that
 * clears the key and the account hook) check it on the JVM and run the rest of their scenario on both.
 *
 * Codex round 6 finding 1: the reload count carries the key checks to Apple where it can. What each test proves:
 * - the install test alone proves an install clears the key: its first request (stamped, srv-a2) sets it, and B's row
 *   on the same slot and incarnation then has that very key, so an uncleared key suppresses B's reload and the count
 *   fails on both targets;
 * - the replacement test proves a request after an unstamped replacement is not deduped: the replacement carries no
 *   token, so it requests nothing and never sets the key (the test would pass if installs stopped clearing it);
 * - the stamp and the published-list tests make no request before their check (the harness starts with the owner
 *   reset, so the key is null by construction) and count exactly one request, for srv-b;
 * - the hook test makes no request before its check either, and asserts zero requests.
 */
class ListStampedReloadTest {
    private val h = OwnerHarness()
    private val accountB = AccountKey.Account("user-stamp-b")
    private val tokenB = AccountToken(accountB, 1)

    @AfterTest
    fun tearDown() {
        try {
            WatchStateOwner.beforeInstallForTest = {}
            savedOps?.let { IdentityBarrier.profileOps = it }
            IdentityAccountHooks.resetForTest()
            resetProfilesForTest()
        } finally {
            h.stop()
        }
    }

    /** Loaded under [h]'s account with the list carrying no token (an unstamped list). */
    private fun loadUnstamped(rowId: String = "srv-a"): ProfileRef {
        h.start(rows = listOf(h.row(1, rowId)))
        h.setRows(listOf(h.row(1, rowId)), 1, token = null)
        val ref = h.load()
        assertEquals(false, (h.loaded() as LoadState.Loaded).listStamped, "installed under an unstamped list")
        return ref
    }

    /** The owner's private dedup key, checked where the platform can read it ([readReloadKey]: the JVM only). */
    private fun assertNullKey(step: String) {
        val read = readReloadKey()
        if (read is ReloadKeyRead.Read) assertNull(read.key, "$step: StampedOther must find a null dedup key")
    }

    private fun openUnder(account: AccountKey): BarrierState =
        BarrierState.initial(1).copy(scope = IdentityScope(account, 1), latestAccount = account, epoch = IdentityEpoch(1))

    /**
     * B's list, slot 1 on [rowId]. A request's dedup key is the slot and the row's incarnation, never the account, so a B
     * row carrying an id an earlier request used has that request's key: a key left uncleared then suppresses B's reload,
     * which the reload count shows on every target (Codex round 6 finding 1).
     */
    private fun bList(token: AccountToken? = tokenB, rowId: String = "srv-b") = ProfileState(
        profiles = listOf(NuvioProfile(id = rowId, profileIndex = 1, name = "B1")),
        activeProfile = NuvioProfile(id = rowId, profileIndex = 1, name = "B1"),
        isLoaded = true,
        hasEverSelectedProfile = true,
        listToken = token,
    )

    private fun assertNeverLoadedUnderAnotherAccountsList(step: String) {
        val state = h.loaded()
        val listAccount = WatchStateOwner.profileState().listToken?.account
        if (state is LoadState.Loaded && listAccount != null) {
            assertEquals(listAccount, state.ref.account, "$step: Loaded under another account's list")
        }
    }

    // ================================================================================ before the install

    @Test
    fun aStampBeforeTheInstallAbandonsTheLoad() {
        h.start(rows = listOf(h.row(1, "srv-a")))
        h.setRows(listOf(h.row(1, "srv-a")), 1, token = null)
        WatchStateOwner.beforeInstallForTest = { h.profiles = bList() }
        h.loadInApply(1)
        assertTrue(h.loaded() !is LoadState.Loaded, "R0: another account's list abandons the install: ${h.loaded()}")
    }

    // ================================================================================ after the install

    @Test
    fun stampListIfCurrentForAnotherAccountHoldsAndRequestsAReload() {
        val refA = loadUnstamped()
        // The real repository path: its list is B's (loaded for B), stamped by B's settle callback.
        WatchStateOwner.profileState = { ProfileRepository.state.value }
        ProfileRepository.setStateForTest(bList(token = null), "user-stamp-b")
        h.setRuntime(openUnder(accountB))
        assertNullKey("stampListIfCurrent")
        ProfileRepository.stampListIfCurrent(tokenB)
        assertEquals(tokenB, ProfileRepository.state.value.listToken, "the stamp landed")
        assertEquals(LoadState.Held(refA.account, 1, (h.loaded() as LoadState.Held).seq), h.loaded())
        assertEquals(1, h.reloads.size, "a reload after the unlock")
        assertEquals("srv-b", h.reloads.single().row?.id)
        assertNeverLoadedUnderAnotherAccountsList("after the stamp")
    }

    @Test
    fun aPublishedListStampedForAnotherAccountHoldsBeforeTheEarlyReturn() {
        loadUnstamped()
        IdentityLocks.withCommit {
            h.profiles = bList()
            assertNullKey("a published list")
            WatchStateOwner.onListPublishedLocked()
            assertIs<LoadState.Held>(h.loaded(), "held inside the publishing section")
            assertEquals(SectionResult.Refused(AdmissionReason.NotLoaded), WatchStateOwner.sectionCurrent("inside") { h.store.put(it, "late") })
        }
        assertEquals(1, h.reloads.size)
    }

    @Test
    fun aSameAccountStampSetsTheFlagOnly() {
        val refA = loadUnstamped()
        val seq = h.loaded().seq
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(1, "srv-a")), 1, token = AccountToken(h.account, 1))
            WatchStateOwner.onListStampedLocked()
        }
        assertEquals(LoadState.Loaded(refA, seq, listStamped = true), h.loaded())
        assertTrue(h.reloads.isEmpty())
        // And another account's stamp after it no longer meets StampedOther (the load is stamped).
        IdentityLocks.withCommit {
            h.profiles = bList()
            assertEquals(false, WatchStateOwner.onListStampedLocked())
        }
    }

    @Test
    fun aReplacementAfterTheFlagWasSetLeavesNoStaleFlag() {
        h.start(rows = listOf(h.row(1, "srv-a")))
        h.load()
        assertEquals(true, (h.loaded() as LoadState.Loaded).listStamped, "installed under a stamped list")
        // The slot is replaced and reloaded under an unstamped list: the new load's flag is its own.
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(1, "srv-a2")), 1, token = null)
            WatchStateOwner.onListPublishedLocked()
        }
        assertIs<LoadState.Held>(h.loaded())
        h.load()
        assertEquals(false, (h.loaded() as LoadState.Loaded).listStamped, "no stale flag from the load before")
        assertTrue(h.reloads.isEmpty(), "the unstamped replacement requested nothing (no token), so it set no key: ${h.reloads}")
        IdentityLocks.withCommit {
            h.profiles = bList()
            assertNullKey("after an unstamped replacement and its install")
            assertEquals(true, WatchStateOwner.onListStampedLocked(), "StampedOther holds the new load")
        }
        assertEquals(listOf("srv-b"), h.reloads.map { it.row?.id }, "StampedOther's reload after an unstamped replacement is requested, not deduped")
    }

    /** The fact the null key rests on: an install clears a key an earlier (stamped) reload request set. */
    @Test
    fun anInstallUnderAnUnstampedListClearsAKeyAnEarlierReloadSet() {
        h.start(rows = listOf(h.row(1, "srv-a")))
        h.load()
        IdentityLocks.withCommit {
            h.setRows(listOf(h.row(1, "srv-a2")), 1, token = AccountToken(h.account, 1))
            WatchStateOwner.onListPublishedLocked()
        }
        assertEquals(1, h.reloads.size, "the stamped replacement requested its reload")
        (readReloadKey() as? ReloadKeyRead.Read)?.let { assertNotNull(it.key, "that request set the dedup key") }
        h.setRows(listOf(h.row(1, "srv-a2")), 1, token = null)
        h.load()
        assertEquals(false, (h.loaded() as LoadState.Loaded).listStamped)
        IdentityLocks.withCommit {
            // B's row has the earlier request's key (slot 1, srv-a2): only the install's clear lets this reload out.
            h.profiles = bList(rowId = "srv-a2")
            assertNullKey("after an install under an unstamped list")
            assertEquals(true, WatchStateOwner.onListStampedLocked())
        }
        assertEquals(listOf("srv-a2", "srv-a2"), h.reloads.map { it.row?.id }, "StampedOther's reload, on the earlier request's key, is requested, not deduped")
        assertEquals(tokenB, h.reloads.last().displayedUnder, "the second request is B's")
    }

    // ================================================================================ option D (decision DL)

    private val guest = AccountKey.Guest("guest-held")

    /** B's stamped list of [rows] (slot 1 active when listed). */
    private fun bRows(vararg rows: NuvioProfile, token: AccountToken = tokenB) = ProfileState(
        profiles = rows.toList(),
        activeProfile = rows.firstOrNull { it.profileIndex == 1 },
        isLoaded = true,
        hasEverSelectedProfile = true,
        listToken = token,
    )

    private fun b(id: String, slot: Int = 1, pin: Boolean = false) = NuvioProfile(id = id, profileIndex = slot, name = "B$slot", pinEnabled = pin)

    private fun publish(state: ProfileState) = IdentityLocks.withCommit {
        h.profiles = state
        WatchStateOwner.onListPublishedLocked()
    }

    private var savedOps: IdentityProfileOps? = null

    /**
     * The captured requests, in the order the owner asked for them, through the real `IdentityBarrier.selectProfile`
     * (admission against the current list and token, the apply, its load, the settle) under [account]'s Open state.
     * The barrier's profile ops read the harness's list; their fan-out is the owner's load.
     */
    private fun runRequestsUnder(account: AccountKey): List<TransitionResult> {
        wireBarrierUnder(account)
        return h.reloads.toList().map(::selectThroughBarrier)
    }

    private fun selectThroughBarrier(request: SelectRequest): TransitionResult =
        runBlocking { withTimeout(10_000) { IdentityBarrier.selectProfile(request) } }

    private fun wireBarrierUnder(account: AccountKey) {
        h.setRuntime(openUnder(account))
        savedOps = savedOps ?: IdentityBarrier.profileOps
        IdentityBarrier.profileOps = object : IdentityProfileOps {
            override fun listedRows() = WatchStateOwner.profileState().profiles
            override fun writeSelection(slot: Int) {}
            override fun fanOut(slot: Int) = WatchStateOwner.load()
            override fun applyActiveRemoved() {}
            override fun isListed(slot: Int) = WatchStateOwner.profileState().profiles.any { it.profileIndex == slot }
        }
    }

    /** A StampedOther hold whose slot B's list does not list yet: held, nothing to request. */
    private fun holdWithSlotUnlisted() {
        loadUnstamped()
        h.setRuntime(openUnder(accountB))
        publish(bRows(b("srv-b-2", slot = 2)))
        assertIs<LoadState.Held>(h.loaded(), "StampedOther holds the load")
        assertTrue(h.reloads.isEmpty(), "no row in slot 1 yet, no request: ${h.reloads}")
    }

    @Test
    fun aStampedOtherHoldLeavesOnAPublicationOfBsListAndInstallsAsB() {
        holdWithSlotUnlisted()
        publish(bRows(b("srv-b"), b("srv-b-2", slot = 2)))
        val request = h.reloads.single()
        assertEquals(SelectOrigin.IncarnationChanged, request.origin)
        assertEquals(tokenB, request.displayedUnder)
        assertEquals("srv-b", request.row?.id)
        publish(bRows(b("srv-b"), b("srv-b-2", slot = 2))) // the same list again: deduped
        assertEquals(1, h.reloads.size, "the same row is requested once")
        assertIs<TransitionResult.Done>(runRequestsUnder(accountB).single(), "admitted")
        val loaded = assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(ProfileRef(accountB, 1, Incarnation.Server("srv-b")), loaded.ref)
        assertEquals(1, h.reloads.size, "the install asked for nothing more")
    }

    @Test
    fun aStampedOtherHoldsRowReplacedWhileTheFirstRequestIsQueuedIsRequestedAgainAndThatOneInstalls() {
        loadUnstamped()
        publish(bRows(b("srv-b")))
        assertIs<LoadState.Held>(h.loaded())
        publish(bRows(b("srv-b2")))
        assertEquals(listOf("srv-b", "srv-b2"), h.reloads.map { it.row?.id })
        val results = runRequestsUnder(accountB)
        assertEquals(SelectRejection.RowChanged, assertIs<TransitionResult.Preempted>(results[0]).rejection, "srv-b was replaced")
        assertIs<TransitionResult.Done>(results[1], "srv-b2 is admitted")
        val loaded = assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(ProfileRef(accountB, 1, Incarnation.Server("srv-b2")), loaded.ref)
        assertEquals(2, h.reloads.size, "the rejection and the install asked for nothing more")
    }

    /** The rows are read under the list's account: a signed-in row with a blank id cannot load, so nothing is asked. */
    @Test
    fun aGuestHoldMeetingASignedInListRequestsNothingForABlankIdRow() {
        h.start(rows = listOf(NuvioProfile(id = "", profileIndex = 1, name = "G1")))
        h.setRows(listOf(NuvioProfile(id = "", profileIndex = 1, name = "G1")), 1, token = null)
        val openGuest = openUnder(guest)
        h.setRuntime(openGuest.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 91)))
        IdentityLocks.withApply { WatchStateOwner.load() }
        assertEquals(guest, assertIs<LoadState.Loaded>(h.loaded()).ref.account, "fixture: a guest load under an unstamped list")
        h.setRuntime(openUnder(accountB))
        publish(bRows(b("srv-b-2", slot = 2)))
        assertEquals(guest, assertIs<LoadState.Held>(h.loaded()).account, "StampedOther holds the guest load")
        publish(bRows(b(""), b("srv-b-2", slot = 2)))
        assertTrue(h.reloads.isEmpty(), "a blank-id signed-in row is not requested: ${h.reloads}")
        assertIs<LoadState.Held>(h.loaded())
    }

    /**
     * BUG-304 D1 (it was a landed gap, pinned as landed until this wave): the held request's key carries the PIN state,
     * so a PIN-only change of the requested row asks for the new row at once. The old row's request is rejected
     * (RowChanged) and the new one is admitted and loads B.
     */
    @Test
    fun aPinOnlyChangeOnAStampedOtherHoldRequestsTheNewRowWhichLoads() {
        loadUnstamped()
        publish(bRows(b("srv-b")))
        publish(bRows(b("srv-b", pin = true)))
        assertEquals(listOf(false, true), h.reloads.map { it.row?.pinEnabled }, "the PIN-only change requests the new row at once")
        val (old, new) = runRequestsUnder(accountB)
        assertEquals(SelectRejection.RowChanged, assertIs<TransitionResult.Preempted>(old).rejection, "the old row's request is rejected")
        assertIs<TransitionResult.Done>(new, "the new row's request is admitted")
        assertEquals(ProfileRef(accountB, 1, Incarnation.Server("srv-b")), assertIs<LoadState.Loaded>(h.loaded()).ref, "and it loaded B")
    }

    /**
     * The accepted cost, in its reachable form (Codex round 4): a StampedOther hold's reload is queued; before it is
     * admitted, another select of the same row (here the user's picker tap) loads B; the queued reload is then admitted
     * and loads the same profile again from its own stamped files (L2), never quarantined. A publication inside an
     * account window cannot reach the owner: pullProfiles, the guest push and the guest delete publish through
     * IdentityGate.commitAccount, which refuses while a window is open, and the window's hook only stamps (reload = false).
     */
    @Test
    fun aQueuedReloadAdmittedAfterAnotherSelectLoadedTheProfileLoadsItAgainFromItsOwnFiles() {
        loadUnstamped()
        val refB = ProfileRef(accountB, 1, Incarnation.Server("srv-b"))
        h.store.seedFile(1, refB, listOf("b-p1", "b-p2"))
        h.watched.seedFile(1, refB, listOf("b-w1"))
        val progressFile = h.store.files.getValue(1)
        val watchedFile = h.watched.files.getValue(1)
        val bList = bRows(b("srv-b"))
        publish(bList)
        assertIs<LoadState.Held>(h.loaded(), "StampedOther holds A's load")
        val queued = h.reloads.single()
        val tap = assertNotNull(bList.displayedRow(1)?.selectRequest(SelectOrigin.PickerTap), "fixture: B's row is selectable")

        wireBarrierUnder(accountB)
        assertIs<TransitionResult.Done>(selectThroughBarrier(tap), "the user's select is admitted first")
        val first = assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(refB, first.ref)
        assertIs<TransitionResult.Done>(selectThroughBarrier(queued), "the queued reload is admitted after it")
        val second = assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(refB, second.ref, "the same profile")
        assertTrue(second.seq > first.seq, "loaded again")

        assertEquals(listOf("b-p1", "b-p2"), h.store.memory, "the second install keeps B's progress rows")
        assertEquals(listOf("b-w1"), h.watched.memory, "and B's watched rows")
        assertSame(progressFile, h.store.files[1], "the progress file is unchanged")
        assertSame(watchedFile, h.watched.files[1], "the watched file is unchanged")
        assertEquals(refB.fileStamp(), h.store.files[1]?.stamp, "still stamped for B")
        assertEquals(refB.fileStamp(), h.watched.files[1]?.stamp, "still stamped for B")
        assertTrue(h.store.quarantineAttempts.isEmpty() && h.store.quarantined.isEmpty(), "progress never quarantined")
        assertTrue(h.watched.quarantineAttempts.isEmpty() && h.watched.quarantined.isEmpty(), "watched never quarantined")
        assertEquals(1, h.reloads.size, "neither install asked for anything more")
    }

    // ================================================================================ the account hook

    private var fanOuts = 0

    /** The real hook inside the real window: B's list is loaded and stamped by the hook; [fanOut] then runs. */
    private fun publishB(fanOut: (Int) -> List<String>) {
        IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
        IdentityAccountHooks.ensureLoaded = { h.profiles = bList(token = null) }
        IdentityAccountHooks.stampList = { token -> h.profiles = bList(token) }
        IdentityAccountHooks.resetAddons = {}
        IdentityAccountHooks.activeSlot = { 1 }
        IdentityAccountHooks.fanOut = { slot ->
            fanOuts++
            fanOut(slot)
        }
        IdentityImmediate.publishAuth(AuthState.Authenticated(accountB.userId, null, false)) {}
        IdentityImmediate.chainEnded()
    }

    @Test
    fun theHookHoldsTheOutgoingLoadFromTheStampToTheFanOutAndRequestsNoReload() {
        val refA = loadUnstamped()
        assertNullKey("the account hook")
        var heldAtFanOut: LoadState? = null
        var sectionAtFanOut: SectionResult<Unit>? = null
        publishB { _ ->
            heldAtFanOut = h.loaded()
            sectionAtFanOut = WatchStateOwner.section(Binding.Profile(refA), "interval") { h.store.put(it, "late") }
            WatchStateOwner.load()
            emptyList()
        }
        assertIs<LoadState.Held>(heldAtFanOut, "the outgoing load is held between the stamp and the fan-out")
        assertTrue(sectionAtFanOut !is SectionResult.Done<*>, "a section in the interval is refused: $sectionAtFanOut")
        assertTrue(h.store.memory.none { it == "late" })
        val loaded = assertIs<LoadState.Loaded>(h.loaded())
        assertEquals(accountB, loaded.ref.account, "the window's fan-out installed the incoming load")
        assertEquals(true, loaded.listStamped)
        assertEquals(1, fanOuts)
        assertTrue(h.reloads.isEmpty(), "the hook requests no reload, so no second fan-out can follow: ${h.reloads}")
        assertNeverLoadedUnderAnotherAccountsList("after the window")
    }

    @Test
    fun aFailedFanOutNeverLeavesTheOutgoingLoadLoadedUnderTheOtherAccountsList() {
        loadUnstamped()
        assertFailsWith<FanOutFailed> { publishB { _ -> listOf("watchProgress") } }
        IdentityImmediate.chainEnded()
        assertNeverLoadedUnderAnotherAccountsList("after the window's recovery")
        assertTrue(h.reloads.isEmpty())
        assertTrue(IdentityGate.barrierMode)
    }
}
