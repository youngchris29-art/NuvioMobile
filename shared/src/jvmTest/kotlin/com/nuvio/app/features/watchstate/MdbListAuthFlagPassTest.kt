package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * BUG-306: `MdbListTracker`'s init collector pass ([MdbListTracker.onAuthStateEmitted]) writes the
 * `isAuthenticated` flag from the store's state at the time of the pass, never from the value it was
 * handed. A pass that handles an older emission after a synchronous writer (`ensureLoaded`, a profile
 * select) must not put the older flag back.
 *
 * Set-up and tear-down follow [MdbListFailedReadRetryTest]. Slot 1 holds credentials, slot 3 has none.
 * The store moves to slot 3 through the fan-out step under a refusing phase (the model class's route):
 * in barrier mode `ensureLoaded(3)` is refused while slot 1 is entered, and in Open a background
 * collector's no-arg `ensureLoaded()` (the tests' active profile is 1) would select slot 1 again.
 */
class MdbListAuthFlagPassTest {
    /** The Open state the fixture entered, put back after a refusing phase. */
    private lateinit var open: BarrierState
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun stored(access: String, refresh: String): String =
        json.encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, refresh, Long.MAX_VALUE)))

    private fun applying() {
        IdentityRuntime.setForTest(
            IdentityRuntime.snapshot().copy(
                drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7),
            ),
        )
    }

    /** Under Applying: the fan-out's MDBList step selects slot 3, which has no credentials. */
    private fun selectSlot3() {
        applying()
        CredentialContext.during(3) { MdbListTracker.onProfileChanged(3, it) }
        assertEquals(3, MdbListTracker.store.scope().profileId)
    }

    @BeforeTest
    fun enter() {
        resetOwnerJobsForTest()
        PersistedSignInKeys.blankTrackingSettings("MdbListAuthFlagPassTest")
        PersistedSignInKeys.blank("MdbListAuthFlagPassTest")
        OwnerFixture.enter(slot = 1)
        PlatformMdbListAuthPersistence.write(1, stored("access-1", "refresh-1"))
        MdbListTracker.ensureLoaded(1)
        MdbListTracker.store.reloadCurrentProfile()
        open = IdentityRuntime.snapshot()
    }

    @AfterTest
    fun leave() {
        try {
            IdentityRuntime.setForTest(open)
            OwnerFixture.exit(slot = 1)
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            PersistedSignInKeys.blank("MdbListAuthFlagPassTest")
        }
    }

    /** Polls up to 2 s for [expected], then waits 200 ms more so the collector's own passes finish. */
    private fun settle(expected: Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (MdbListTracker.isAuthenticated.value != expected && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(expected, MdbListTracker.isAuthenticated.value, "the flag never settled")
        Thread.sleep(200)
    }

    @Test
    fun staleSignedOutPassKeepsTheCurrentSignIn() {
        selectSlot3()
        val signedOut = MdbListTracker.store.state.value
        assertFalse(signedOut.isAuthenticated)

        IdentityRuntime.setForTest(open)
        MdbListTracker.ensureLoaded(1)
        settle(expected = true)

        MdbListTracker.onAuthStateEmitted(signedOut)
        assertTrue(MdbListTracker.isAuthenticated.value, "a stale signed-out pass put the older flag back")
    }

    @Test
    fun staleSignedInPassKeepsTheCurrentSignOut() {
        MdbListTracker.ensureLoaded(1)
        settle(expected = true)
        val signedIn = MdbListTracker.store.state.value
        assertTrue(signedIn.isAuthenticated)

        selectSlot3()
        settle(expected = false)

        MdbListTracker.onAuthStateEmitted(signedIn)
        assertFalse(MdbListTracker.isAuthenticated.value, "a stale signed-in pass put the older flag back")
    }

    /**
     * Review r1 (P3): the case above cannot tell the fix from the base, because a slot-1 state no longer
     * matches the active slot 3 either way. Here the stale signed-in state belongs to the same active slot,
     * signed out in memory under a refusing phase (no collector re-selects or re-reads meanwhile).
     */
    @Test
    fun staleSignedInPassKeepsASameSlotSignOut() {
        MdbListTracker.ensureLoaded(1)
        settle(expected = true)
        val signedIn = MdbListTracker.store.state.value
        assertTrue(signedIn.isAuthenticated)

        applying()
        MdbListTracker.clearLocalState()
        assertEquals(1, MdbListTracker.store.scope().profileId)
        settle(expected = false)

        MdbListTracker.onAuthStateEmitted(signedIn)
        assertFalse(MdbListTracker.isAuthenticated.value, "a stale same-slot signed-in pass put the older flag back")
    }
}
