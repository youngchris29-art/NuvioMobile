package com.nuvio.app.features.watchstate

import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.mdblist.cancelSafely
import com.nuvio.app.features.mdblist.connectChecked
import com.nuvio.app.features.mdblist.disconnectChecked
import com.nuvio.app.features.mdblist.refreshUserChecked
import com.nuvio.app.features.mdblist.resumePollingSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec 2.6.2 (O1a round 5), the action half for MDBList: a refused credential load refuses the
 * account action. The Swift-facing wrappers throw [CancellationException] (`connectChecked`,
 * `disconnectChecked`, `refreshUserChecked`) or answer false / null (`cancelSafely`,
 * `resumePollingSafely`), and nothing in the store or in either slot's persisted credentials moves.
 * JVM-only for the same reason as [MdbListCredentialGuardTest] (the platform persistence at init).
 */
class MdbListActionGuardTest {
    private class Seen(val scopeProfile: Int, val generation: Long, val token: String?, val slot1: String?, val slot2: String?)

    private fun seen() = Seen(
        scopeProfile = MdbListTracker.store.scope().profileId,
        generation = MdbListTracker.store.scope().generation,
        token = MdbListTracker.store.authorization()?.tokens?.accessToken,
        slot1 = PlatformMdbListAuthPersistence.read(1),
        slot2 = PlatformMdbListAuthPersistence.read(2),
    )

    private fun assertUnchanged(before: Seen, why: String) {
        val after = seen()
        assertEquals(before.scopeProfile, after.scopeProfile, "held slot moved: $why")
        assertEquals(before.generation, after.generation, "store generation moved: $why")
        assertEquals(before.token, after.token, "held token moved: $why")
        assertEquals(before.slot1, after.slot1, "slot 1 persisted credentials moved: $why")
        assertEquals(before.slot2, after.slot2, "slot 2 persisted credentials moved: $why")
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
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings("MdbListActionGuardTest")
        PersistedSignInKeys.blank("MdbListActionGuardTest")
        OwnerFixture.enter(slot = 1)
        PlatformMdbListAuthPersistence.write(1, stored("access-1", "refresh-1"))
        PlatformMdbListAuthPersistence.write(2, stored("access-2", "refresh-2"))
        MdbListTracker.ensureLoaded(1)
        MdbListTracker.store.reloadCurrentProfile()
        assertEquals(1, MdbListTracker.store.scope().profileId)
        assertEquals("access-1", MdbListTracker.store.authorization()?.tokens?.accessToken)
        assertNotNull(PlatformMdbListAuthPersistence.read(2))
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
            PersistedSignInKeys.blank("MdbListActionGuardTest")
        }
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    @Test
    fun closedRefusesConnectAndDisconnectAndNothingMoves() = runBlocking {
        closedByAuthWindow()
        val before = seen()

        assertFailsWith<CancellationException> { MdbListTracker.account.disconnectChecked() }
        assertFailsWith<CancellationException> { MdbListTracker.account.connectChecked() }

        assertUnchanged(before, "Closed disconnectChecked / connectChecked")
        assertEquals("access-1", MdbListTracker.store.authorization()?.tokens?.accessToken)
    }

    @Test
    fun closedRefusesCancelPollingAndRefreshUser() = runBlocking {
        closedByAuthWindow()
        val before = seen()

        assertFalse(MdbListTracker.account.cancelSafely())
        assertNull(MdbListTracker.account.resumePollingSafely())
        assertFailsWith<CancellationException> { MdbListTracker.refreshUserChecked() }

        assertUnchanged(before, "Closed cancelSafely / resumePollingSafely / refreshUserChecked")
    }

    @Test
    fun aRuntimeThatNamesAnotherActiveSlotRefusesTheActionsOfTheHeldSlot() = runBlocking {
        // The profile repository still says slot 1 while the identity runtime already made slot 2
        // active: the gate refuses slot 1's load (not the active slot), so the action does not run.
        IdentityRuntime.activeSlot = { 2 }
        val before = seen()

        assertFailsWith<CancellationException> { MdbListTracker.account.disconnectChecked() }
        assertFailsWith<CancellationException> { MdbListTracker.account.connectChecked() }

        assertUnchanged(before, "Open, runtime active slot 2, held slot 1")
    }

    @Test
    fun controlOpenDisconnectOfTheActiveSlotClearsItAndOnlyIt() = runBlocking {
        val before = seen()

        MdbListTracker.account.disconnectChecked()

        assertNull(MdbListTracker.store.authorization())
        assertNull(PlatformMdbListAuthPersistence.read(1)?.takeIf { it.contains("access-1") })
        assertEquals(before.slot2, PlatformMdbListAuthPersistence.read(2))
        assertEquals(1, MdbListTracker.store.scope().profileId)
    }

    @Test
    fun controlOpenCancelOfTheActiveSlotRuns() {
        assertTrue(MdbListTracker.account.cancelSafely())
    }
}
