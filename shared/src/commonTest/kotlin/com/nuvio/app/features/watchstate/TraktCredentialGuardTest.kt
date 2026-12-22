@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.tracking.WatchProgressSource
import kotlinx.coroutines.test.runTest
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
 * Spec 2.6.2 (O1a round 5): in barrier mode Trakt's sign-in store loads a slot's credentials only
 * through [CredentialLoadGate]. With no context only the active slot loads, and only in Open; a
 * live [CredentialContext] loads for its own slot in any phase. Each refusal test would fail if the
 * gate admitted everything: the store would then hold slot 2's credentials and the next send would
 * carry slot 2's token.
 */
class TraktCredentialGuardTest {
    private val json = Json { encodeDefaults = true }

    private fun seed(slot: Int) {
        // Far-future expiry: authorizedHeaders must not try to refresh over the network.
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

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktCredentialGuardTest")
        seed(1)
        seed(2)
        OwnerFixture.enter(slot = 1)
        // Slot 1 is the active slot, in Open: the one load the rule admits.
        // Loaded as the fan-out's own step, which always re-reads storage: a job still running from an
        // earlier test may have loaded slot 1 before the seed, and a plain ensureLoaded would keep that.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }

    @AfterTest
    fun leave() {
        // The seeds are real NSUserDefaults on the tvOS simulator, which outlive the test process: a
        // seed left behind signs Trakt in for slot 1 in every later run, so every watch-progress test
        // then starts on the Trakt source (WatchProgressBarrierSweepTest 14 of 30, 2026-12-16). Blank
        // them whatever the steps before do.
        try {
            OwnerFixture.exit(slot = 1)
        } finally {
            PersistedSignInKeys.blank("TraktCredentialGuardTest")
        }
    }

    private fun applying() {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7)),
        )
    }

    private fun recovery() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(recovery = RecoveryReason.FailedApply))
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    /** What the next send carries: the credential the store holds right now. */
    private suspend fun assertStillSlotOne() {
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
        assertEquals("user-1", TraktAuthRepository.uiState.value.username)
        if (TraktAuthRepository.hasRequiredCredentials()) {
            val headers = TraktAuthRepository.credentialForCurrent().credential?.headers
            assertEquals("Bearer access-1", headers?.get("Authorization"))
        }
    }

    @Test
    fun openRefusesAnotherSlotAndTheNextSendKeepsSlotOne() = runTest {
        TraktAuthRepository.ensureLoaded(2)
        assertStillSlotOne()
        TraktAuthRepository.onProfileChanged(2)
        assertStillSlotOne()
    }

    @Test
    fun applyingWithoutContextRefusesEnsureLoadedAndOnProfileChanged() = runTest {
        applying()
        TraktAuthRepository.ensureLoaded(2)
        assertStillSlotOne()
        TraktAuthRepository.onProfileChanged(2)
        assertStillSlotOne()
    }

    @Test
    fun recoveryRefusesEnsureLoadedAndOnProfileChanged() = runTest {
        recovery()
        TraktAuthRepository.ensureLoaded(2)
        assertStillSlotOne()
        TraktAuthRepository.onProfileChanged(2)
        assertStillSlotOne()
    }

    @Test
    fun aContextThatEndedIsRefused() = runTest {
        var ended: CredentialContext? = null
        CredentialContext.during(2) { ended = it }
        TraktAuthRepository.onProfileChanged(2, ended)
        assertStillSlotOne()
    }

    @Test
    fun controlTheFanOutsOwnContextLoadsItsSlotWhileApplying() = runTest {
        applying()
        CredentialContext.during(2) { TraktAuthRepository.onProfileChanged(2, it) }
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        assertEquals("user-2", TraktAuthRepository.uiState.value.username)
        if (TraktAuthRepository.hasRequiredCredentials()) {
            assertEquals("Bearer access-2", TraktAuthRepository.credentialForSlot(2).credential?.headers?.get("Authorization"))
        }
    }

    @Test
    fun theAuthWindowRefusesAnUncontextedLoadEvenForTheActiveSlot() {
        // Close first: cleared in Open, a job still running from an earlier test may load the active
        // slot (admitted there) before the window closes (2 of 5 package runs, 2026-12-16).
        closedByAuthWindow()
        TraktAuthRepository.clearLocalState()
        TraktAuthRepository.onProfileChanged(1)
        TraktAuthRepository.ensureLoaded(1)
        assertNull(TraktAuthRepository.currentAccountSlug())
        assertFalse(TraktAuthRepository.isAuthenticated.value)
    }

    @Test
    fun noFlipAfterSignInTheAuthWindowFanOutLoadsTraktUnderItsOwnContext() {
        // A fresh store (nothing loaded), the auth window open: phase Closed. Closed before the clear,
        // as in the test above: cleared in Open, a job still running from an earlier class may load
        // the active slot (admitted there) first (tvOS full run, 2026-12-16).
        closedByAuthWindow()
        TraktAuthRepository.clearLocalState()
        assertFalse(TraktAuthRepository.isAuthenticated.value)

        // The account-published fan-out's traktAuth step: its own context, the slot it is publishing.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertTrue(TraktAuthRepository.isAuthenticated.value)
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())

        // Right after the window the requested source resolves to Trakt, not NUVIO_SYNC.
        assertEquals(
            WatchProgressSource.TRAKT,
            com.nuvio.app.features.tracking.effectiveWatchProgressSource(
                requestedSource = WatchProgressSource.TRAKT,
                isProviderAuthenticated = TrackingProviderRegistry::isAuthenticated,
            ),
        )
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = null))
        assertEquals(
            WatchProgressSource.TRAKT,
            com.nuvio.app.features.tracking.effectiveWatchProgressSource(
                requestedSource = WatchProgressSource.TRAKT,
                isProviderAuthenticated = TrackingProviderRegistry::isAuthenticated,
            ),
        )
        assertTrue(TrackingProviderId.TRAKT in TrackingProviderRegistry.connectedProviderIdsSnapshot())
    }
}
