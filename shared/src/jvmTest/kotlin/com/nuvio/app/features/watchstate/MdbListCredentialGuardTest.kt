package com.nuvio.app.features.watchstate

import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec 2.6.2 (O1a round 5): MDBList's sign-in store, same rule as Trakt's. JVM-only because
 * [MdbListTracker] reads its platform persistence while initialising (the Keychain on Apple).
 * With the gate admitting everything, `ensureLoaded(2)` would swap the store to slot 2 and the
 * next request's token would be slot 2's.
 */
class MdbListCredentialGuardTest {
    private fun heldToken(): String? = MdbListTracker.store.authorization()?.tokens?.accessToken

    private fun assertStillSlotOne() {
        assertEquals(1, MdbListTracker.store.scope().profileId)
        assertEquals("access-1", heldToken())
    }

    /**
     * Seeded straight into persistence after entering barrier mode. The live store never moves to
     * slot 2: a job still running from an earlier test can select the active profile between a
     * `scope()` read and `authorize(scope)`, which then returns false (seen once in a package run).
     */
    @BeforeTest
    fun enter() {
        // O1b isolation (addendum 3, C2), before the first profile select: no owner job of an earlier
        // class still runs, and the requested source is the default (TRAKT).
        resetOwnerJobsForTest()
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings("MdbListCredentialGuardTest")
        PersistedSignInKeys.blank("MdbListCredentialGuardTest")
        OwnerFixture.enter(slot = 1)
        PlatformMdbListAuthPersistence.write(1, stored("access-1", "refresh-1"))
        PlatformMdbListAuthPersistence.write(2, stored("access-2", "refresh-2"))
        MdbListTracker.ensureLoaded(1)
        MdbListTracker.store.reloadCurrentProfile()
        assertStillSlotOne()
    }

    private fun stored(access: String, refresh: String): String =
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, refresh, Long.MAX_VALUE)))

    @AfterTest
    fun leave() {
        try {
            OwnerFixture.exit(slot = 1)
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            PersistedSignInKeys.blank("MdbListCredentialGuardTest")
        }
    }

    private fun applying() {
        IdentityRuntime.setForTest(
            IdentityRuntime.snapshot().copy(
                drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7),
            ),
        )
    }

    private fun recovery() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(recovery = RecoveryReason.FailedApply))
    }

    @Test
    fun openRefusesAnotherSlotAndTheNextRequestKeepsSlotOnesToken() {
        MdbListTracker.ensureLoaded(2)
        assertStillSlotOne()
        MdbListTracker.onProfileChanged(2, null)
        assertStillSlotOne()
    }

    @Test
    fun applyingWithoutContextRefusesEveryEntry() {
        applying()
        MdbListTracker.ensureLoaded(2)
        assertStillSlotOne()
        MdbListTracker.onProfileChanged(2, null)
        assertStillSlotOne()
    }

    @Test
    fun recoveryRefusesEveryEntry() {
        recovery()
        MdbListTracker.ensureLoaded(2)
        assertStillSlotOne()
        MdbListTracker.onProfileChanged(2, null)
        assertStillSlotOne()
    }

    @Test
    fun controlTheFanOutsOwnContextLoadsItsSlotWhileApplying() {
        applying()
        CredentialContext.during(2) { MdbListTracker.onProfileChanged(2, it) }
        assertEquals(2, MdbListTracker.store.scope().profileId)
        assertEquals("access-2", heldToken())
    }
}
