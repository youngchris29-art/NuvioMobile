@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktCredentialFixture
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktWatchedHttpEngine
import com.nuvio.app.features.trakt.TraktWatchedShowSnapshotRepository
import com.nuvio.app.features.trakt.traktRequestLimits
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A Trakt refresh held back by a rate limit is not a served pull: the pull reports false and the
 * load still owes it. The real provider over fake transport.
 */
class TraktLimitedPullNotServedTest {
    private val requests = mutableListOf<String>()
    private var now = 1_700_000_000_000L
    private val credential = TraktCredentialFixture.credential(accountSlug = "slug-a")

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("TraktLimitedPullNotServedTest")
        OwnerFixture.enter(entries = listOf(sweepEntry("tt-a")))
        ensureTrackingProvidersRegistered()
        WatchProgressRepository.providerAuthenticatedForTest = { true }
        WatchProgressRepository.metaFetcher = { _, _ -> null }
        TraktProgressRepository.resetSeamsForTest()
        TraktProgressRepository.resetStateForTest()
        traktRequestLimits.nowEpochMs = { now }
        TraktProgressRepository.headersProvider = { TraktCredentialFixture.answer(credential.headers) }
        TraktProgressRepository.authenticatedProvider = { true }
        TraktProgressRepository.addonMetaFetcher = { _, _ -> null }
        TraktProgressRepository.getHook = { url, _ ->
            requests += url
            "[]"
        }
        TraktProgressRepository.rawHook = { _, url, _, _ ->
            requests += url
            RawHttpResponse(status = 200, statusText = "", url = url, body = "[]", headers = emptyMap())
        }
        TraktWatchedShowSnapshotRepository.engineForTest = TraktWatchedHttpEngine { url, _, _ ->
            RawHttpResponse(status = 200, statusText = "", url = url, body = "[]", headers = emptyMap())
        }
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchProgressSourceCoordinator.clearLocalState()
            TraktProgressRepository.resetSeamsForTest()
            TraktProgressRepository.resetStateForTest()
        } finally {
            try {
                OwnerFixture.exit()
            } finally {
                PersistedSignInKeys.blank("TraktLimitedPullNotServedTest")
            }
        }
    }

    private suspend fun pull() =
        WatchProgressRepository.refreshForSource(1, WatchProgressSource.TRAKT, sourceChanged = false, force = false)

    private fun owed() = WatchStateOwner.isPullOwed(OwnedStoreId.Progress)

    @Test
    fun aLimitedRefreshIsNotAServedPull() = runTest {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.TRAKT))
        // A good refresh that marks nothing: the cache is loaded with no error, the pull still owed.
        TraktProgressRepository.refreshNow()
        assertTrue(TraktProgressRepository.uiState.value.hasLoadedRemoteProgress)
        assertTrue(owed(), "the load still owes its pull")

        traktRequestLimits.record(credential, 429, emptyMap())
        requests.clear()
        assertFalse(pull(), "a limited refresh is not a refresh")
        assertEquals(emptyList(), requests)
        assertTrue(owed(), "nothing was served")

        now += 300_000L
        assertTrue(pull(), "control: after the window the same pull is served")
        assertFalse(owed())
    }
}
