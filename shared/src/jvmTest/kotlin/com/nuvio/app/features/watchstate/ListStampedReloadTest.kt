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
 */
class ListStampedReloadTest {
    private val h = OwnerHarness()
    private val accountB = AccountKey.Account("user-stamp-b")
    private val tokenB = AccountToken(accountB, 1)

    @AfterTest
    fun tearDown() {
        try {
            WatchStateOwner.beforeInstallForTest = {}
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

    /** The owner's private dedup key (jvmTest only, read reflectively; no production seam). */
    private fun reloadKey(): Any? =
        WatchStateOwner::class.java.getDeclaredField("reloadRequestedFor").apply { isAccessible = true }.get(WatchStateOwner)

    private fun assertNullKey(step: String) = assertNull(reloadKey(), "$step: StampedOther must find a null dedup key")

    private fun openUnder(account: AccountKey): BarrierState =
        BarrierState.initial(1).copy(scope = IdentityScope(account, 1), latestAccount = account, epoch = IdentityEpoch(1))

    private fun bList(token: AccountToken? = tokenB) = ProfileState(
        profiles = listOf(NuvioProfile(id = "srv-b", profileIndex = 1, name = "B1")),
        activeProfile = NuvioProfile(id = "srv-b", profileIndex = 1, name = "B1"),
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
        IdentityLocks.withCommit {
            h.profiles = bList()
            assertNullKey("after a replacement's reload (every install clears the key)")
            assertEquals(true, WatchStateOwner.onListStampedLocked(), "StampedOther holds the new load")
        }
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
        assertTrue(reloadKey() != null, "that request set the dedup key")
        h.setRows(listOf(h.row(1, "srv-a2")), 1, token = null)
        h.load()
        assertEquals(false, (h.loaded() as LoadState.Loaded).listStamped)
        IdentityLocks.withCommit {
            h.profiles = bList()
            assertNullKey("after an install under an unstamped list")
            assertEquals(true, WatchStateOwner.onListStampedLocked())
        }
        assertEquals(2, h.reloads.size, "StampedOther's reload is requested, not deduped")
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
