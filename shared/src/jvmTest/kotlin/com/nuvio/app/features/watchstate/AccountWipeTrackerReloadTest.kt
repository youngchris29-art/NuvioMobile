@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S7 (test-only; the follow-up of the 12-22 read "Can the sign-out wipe reload the outgoing account's
 * Trakt token?", verdict COVERED, with no test that drives the wipe while the payload is still on disk).
 *
 * The account wipe clears the tracker stores' memory first and removes their persisted keys later
 * (TvOsProviderInstaller's order). In between, LibraryRepository's process-wide collector can run
 * `TrackingProviderRegistry.connectedLibraryProviders()`, whose `ensureLoaded` would read the outgoing
 * account's payload, still on disk, back into memory. This drives the production wrapper
 * [IdentityImmediate.accountWipe] (its window opens before the body) with a body in that order and the
 * reload in the gap, for Trakt and MDBList, and pins that both stay signed out while the keys are
 * still there, and after the keys are gone and the window has closed.
 *
 * Runs in the tracker-edge isolated suite (`jvmTestTrackerEdgeIsolated`, its own JVM): the selection
 * rule picks every jvmTest file that names FakeTraktHttps or B1bTrackerRig, and this mention is what
 * selects it, because the sign-ins here would otherwise wake LibraryRepository's observers for every
 * later class in the shared jvmTest JVM.
 */
class AccountWipeTrackerReloadTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun seedTrakt(slot: Int) {
        // Far-future expiry: nothing here may try a refresh over the network.
        val state = TraktAuthState(
            accessToken = "access-$slot",
            refreshToken = "refresh-$slot",
            tokenType = "bearer",
            createdAt = 4_000_000_000L,
            expiresIn = 1_000_000_000,
            username = "user-$slot",
            userSlug = "slug-$slot",
        )
        TraktAuthStorage.savePayload(slot, json.encodeToString(state))
    }

    private fun seedMdbList(slot: Int) {
        PlatformMdbListAuthPersistence.write(
            slot,
            json.encodeToString(MdbListStoredAuth(tokens = MdbListTokens("mdb-access-$slot", "mdb-refresh-$slot", Long.MAX_VALUE))),
        )
    }

    private fun mdbListToken(): String? = MdbListTracker.store.authorization()?.tokens?.accessToken

    private fun traktKeyOnDisk(): Boolean = !TraktAuthStorage.loadPayload(1).isNullOrBlank()
    private fun mdbListKeyOnDisk(): Boolean = !PlatformMdbListAuthPersistence.read(1).isNullOrBlank()

    private fun assertSignedOut(where: String) {
        assertFalse(TraktAuthRepository.isAuthenticated.value, "Trakt signed in $where")
        assertNull(TraktAuthRepository.currentAccountSlug(), "Trakt holds the outgoing account $where")
        assertFalse(MdbListTracker.isAuthenticated.value, "MDBList signed in $where")
        assertNull(mdbListToken(), "MDBList holds the outgoing token $where")
    }

    @BeforeTest
    fun enter() {
        resetOwnerJobsForTest()
        PersistedSignInKeys.blankTrackingSettings("AccountWipeTrackerReloadTest")
        PersistedSignInKeys.blank("AccountWipeTrackerReloadTest")
        OwnerFixture.enter(slot = 1)
        ensureTrackingProvidersRegistered()
        seedTrakt(1)
        seedMdbList(1)
        // Loaded as the fan-out's own steps, with the slot's context: they always re-read storage.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        CredentialContext.during(1) { MdbListTracker.onProfileChanged(1, it) }
        MdbListTracker.store.reloadCurrentProfile()
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug(), "set-up: Trakt did not load slot 1")
        assertEquals("mdb-access-1", mdbListToken(), "set-up: MDBList did not load slot 1")
    }

    @AfterTest
    fun leave() {
        try {
            TraktAuthRepository.clearLocalState()
            MdbListTracker.clearLocalState()
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
        } finally {
            try {
                OwnerFixture.exit(slot = 1)
            } finally {
                PersistedSignInKeys.blank("AccountWipeTrackerReloadTest")
                PersistedSignInKeys.blankTrackingSettings("AccountWipeTrackerReloadTest")
            }
        }
    }

    @Test
    fun aReloadBetweenTheMemoryClearAndTheKeySweepLeavesBothTrackersSignedOut() {
        var bodyRan = false
        var library: List<Any> = emptyList()
        IdentityImmediate.accountWipe {
            assertNull(IdentityGate.stamp(), "the wipe body ran with the gate open")
            // Step 1, memory: the registry's in-memory clear.
            TraktAuthRepository.clearLocalState()
            MdbListTracker.clearLocalState()

            // The gap: the payloads are still on disk, and the Library collector's read runs now.
            assertTrue(traktKeyOnDisk(), "the Trakt key must still be on disk in the gap")
            assertTrue(mdbListKeyOnDisk(), "the MDBList key must still be on disk in the gap")
            library = TrackingProviderRegistry.connectedLibraryProviders()
            TraktAuthRepository.ensureLoaded(1)
            MdbListTracker.ensureLoaded(1)
            assertSignedOut("after a reload in the wipe's gap")
            assertTrue(traktKeyOnDisk() && mdbListKeyOnDisk(), "the reload is the case under test only while the keys are there")

            // Step 2, disk: the key sweep.
            TraktAuthStorage.savePayload(1, "")
            PlatformMdbListAuthPersistence.write(1, null)
            bodyRan = true
        }
        assertTrue(bodyRan, "the wipe body did not run")
        assertTrue(library.isEmpty(), "connectedLibraryProviders() reported a connected tracker during the wipe: $library")
        assertFalse(IdentityGate.state.value.phase is IdentityPhase.Open, "the window must still be open after the wipe")
        assertSignedOut("after the wipe")

        // The window closes; a load now reads the swept keys.
        IdentityImmediate.chainEnded()
        TraktAuthRepository.ensureLoaded(1)
        MdbListTracker.ensureLoaded(1)
        assertTrue(TrackingProviderRegistry.connectedLibraryProviders().isEmpty(), "a tracker reads as connected after the window closed")
        assertSignedOut("after the window closed")
    }
}
