@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Spec 2.6.2 (O1a round 5), the live route: `WatchedRepository.refreshForSource` for a profile that
 * is not the active one calls `TrackingProviderRegistry.ensureLoaded(profileId)` before its
 * inactive-profile skip. That load must no longer swap Trakt's live sign-in to the other slot.
 */
class WatchedRefreshCredentialGuardTest {
    private val json = Json { encodeDefaults = true }

    private fun seed(slot: Int) {
        val state = TraktAuthState(
            accessToken = "access-$slot", refreshToken = "refresh-$slot", tokenType = "bearer",
            createdAt = 4_000_000_000L, expiresIn = 1_000_000_000, username = "user-$slot", userSlug = "slug-$slot",
        )
        TraktAuthStorage.savePayload(slot, json.encodeToString(state))
    }

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("WatchedRefreshCredentialGuardTest")
        seed(1)
        seed(2)
        OwnerFixture.enter(slot = 1)
        // Loaded as the fan-out's own step, which always re-reads storage: a job still running from an
        // earlier test may have loaded slot 1 before the seed, and a plain ensureLoaded would keep that.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }

    @AfterTest
    fun leave() {
        try {
            OwnerFixture.exit(slot = 1)
        } finally {
            PersistedSignInKeys.blank("WatchedRefreshCredentialGuardTest")
        }
    }

    @Test
    fun refreshForAnotherProfileSkipsAndTraktNeverHoldsTheOtherSlot() = runTest {
        // The no-argument reloads later in the refresh would heal a swap, so watch every publish:
        // slot 2's sign-in must never become the live one, even for an instant.
        val seen = mutableListOf<String?>()
        val watcher = launch(UnconfinedTestDispatcher(testScheduler)) {
            TraktAuthRepository.uiState.collect { seen += it.username }
        }
        // ProfileRepository.activeProfileId is its default (1), not 2: the inactive-profile skip.
        val ran = WatchedRepository.refreshForSource(profileId = 2, source = WatchProgressSource.TRAKT, forceSnapshot = false)
        watcher.cancel()
        assertFalse(ran)
        assertEquals(listOf<String?>("user-1"), seen.distinct(), "published usernames: $seen")
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }
}
