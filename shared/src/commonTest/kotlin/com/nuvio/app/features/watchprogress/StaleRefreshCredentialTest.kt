package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.OwnerFixture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 5 finding 1: a stale refresh for slot 2 while slot 1 is loaded and
 * active must not load slot 2's tracker credentials (a per-slot `ensureLoaded(profileId)` swaps the
 * live credentials under the active profile's sends). The fake Trakt records every slot it is asked to
 * load; barrier mode refresh must ask for none.
 */
class StaleRefreshCredentialTest {
    private class RecordingTraktAuth : TrackingAuthProvider {
        val flag = MutableStateFlow(false)
        val slotsLoaded = mutableListOf<Int>()
        var activeLoads = 0
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = flag
        override fun ensureLoaded() { activeLoads++ }
        override fun ensureLoaded(profileId: Int) { slotsLoaded += profileId }
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    private var originalAuth: TrackingAuthProvider? = null
    private var entered = false

    @AfterTest
    fun tearDown() {
        try {
            originalAuth?.let { TrackingProviderRegistry.register(it) }
            originalAuth = null
        } finally {
            if (entered) OwnerFixture.exit()
            entered = false
            IdentityGate.barrierMode = false
        }
    }

    @Test
    fun `a stale refresh for another slot does not load that slot's tracker credentials`() = runTest {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        val fake = RecordingTraktAuth()
        TrackingProviderRegistry.register(fake)
        OwnerFixture.enter(slot = 1)
        entered = true

        val refreshed = WatchProgressRepository.refreshForSource(
            profileId = 2,
            source = WatchProgressSource.TRAKT,
            sourceChanged = false,
            force = false,
        )

        assertFalse(refreshed, "slot 2 is not the loaded profile")
        assertFalse(2 in fake.slotsLoaded, "slot 2's credentials were loaded: ${fake.slotsLoaded}")
        assertTrue(fake.slotsLoaded.isEmpty(), "no per-slot credential load at all: ${fake.slotsLoaded}")
        assertTrue(fake.activeLoads > 0, "the active profile's credentials are still loaded")
        assertEquals(emptyList(), fake.slotsLoaded)
    }
}
