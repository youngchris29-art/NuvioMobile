@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.simkl.SimklAuthState
import com.nuvio.app.features.simkl.SimklAuthStorage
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1a round 5 regression guard: deleting a NON-active profile slot (2) clears that slot's stored
 * Trakt, Simkl and MDBList sign-ins, in barrier mode as in base mode, and leaves the active slot 1's
 * stored sign-ins and in-memory Trakt sign-in alone. Entry point called:
 * [ProfileRepository.removeDeletedProfileTrackerData] (internal, what the delete path calls; it
 * forces provider registration, then `TrackingProviderRegistry.removeStoredProfiles(listOf(slot))`).
 */
class ProfileDeleteStoredSignInTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun traktPayload(slot: Int) = json.encodeToString(
        TraktAuthState(
            accessToken = "access-$slot", refreshToken = "refresh-$slot", tokenType = "bearer",
            createdAt = 4_000_000_000L, expiresIn = 1_000_000_000, username = "user-$slot", userSlug = "slug-$slot",
        ),
    )

    private fun simklPayload(slot: Int) = json.encodeToString(
        SimklAuthState(accessToken = "simkl-$slot", tokenType = "bearer", connectedAtEpochMs = 1L),
    )

    private fun mdbPayload(slot: Int) = json.encodeToString(
        MdbListStoredAuth(tokens = MdbListTokens("mdb-access-$slot", "mdb-refresh-$slot", Long.MAX_VALUE)),
    )

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("ProfileDeleteStoredSignInTest")
        for (slot in 1..2) {
            TraktAuthStorage.savePayload(slot, traktPayload(slot))
            SimklAuthStorage.savePayload(slot, simklPayload(slot))
            PlatformMdbListAuthPersistence.write(slot, mdbPayload(slot))
        }
        OwnerFixture.enter(slot = 1)
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }

    @AfterTest
    fun leave() {
        try {
            OwnerFixture.exit(slot = 1)
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
        } finally {
            PersistedSignInKeys.blank("ProfileDeleteStoredSignInTest")
        }
    }

    private fun deleteSlotTwoAndAssert() {
        ProfileRepository.removeDeletedProfileTrackerData(2)

        assertTrue(TraktAuthStorage.loadPayload(2).isNullOrBlank(), "slot 2 Trakt cleared")
        assertTrue(SimklAuthStorage.loadPayload(2).isNullOrBlank(), "slot 2 Simkl cleared")
        assertNull(PlatformMdbListAuthPersistence.read(2), "slot 2 MDBList cleared")

        assertEquals(traktPayload(1), TraktAuthStorage.loadPayload(1), "slot 1 Trakt untouched")
        assertEquals(simklPayload(1), SimklAuthStorage.loadPayload(1), "slot 1 Simkl untouched")
        assertEquals(mdbPayload(1), PlatformMdbListAuthPersistence.read(1), "slot 1 MDBList untouched")
        assertNotNull(PlatformMdbListAuthPersistence.read(1))

        assertTrue(TraktAuthRepository.isAuthenticated.value, "slot 1 still signed in to Trakt")
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }

    @Test
    fun barrierModeDeleteOfANonActiveSlotClearsItsStoredSignIns() {
        assertTrue(IdentityGate.barrierMode)
        deleteSlotTwoAndAssert()
    }

    @Test
    fun baseModeDeleteOfANonActiveSlotClearsItsStoredSignIns() {
        IdentityGate.barrierMode = false
        assertFalse(IdentityGate.barrierMode)
        deleteSlotTwoAndAssert()
    }
}
