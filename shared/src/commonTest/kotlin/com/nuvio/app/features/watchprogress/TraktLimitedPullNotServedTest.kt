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
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
    // The transport hooks run side by side.
    private val lock = SynchronizedObject()
    private val requests = mutableListOf<String>()
    private var now = 1_700_000_000_000L
    private val credential = TraktCredentialFixture.credential(accountSlug = "slug-a")
    private var remoteMovie = "tt100"
    private var historyStatus = 200
    private var historyHold: CompletableDeferred<Unit>? = null
    private val historyEntered = CompletableDeferred<Unit>()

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
            record(url)
            if (url.endsWith("/sync/playback/movies")) playback(remoteMovie) else "[]"
        }
        TraktProgressRepository.rawHook = { _, url, _, _ ->
            record(url)
            var status = 200
            if ("/sync/history/episodes" in url) {
                historyHold?.let { hold ->
                    historyEntered.complete(Unit)
                    hold.await()
                }
                status = historyStatus
            }
            RawHttpResponse(status = status, statusText = "", url = url, body = "[]", headers = emptyMap())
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

    private suspend fun pull(force: Boolean = false) =
        WatchProgressRepository.refreshForSource(1, WatchProgressSource.TRAKT, sourceChanged = false, force = force)

    private fun playback(imdb: String) =
        """[{"progress":50.0,"paused_at":"2023-11-14T00:00:00.000Z","id":1,"type":"movie",""" +
            """"movie":{"title":"$imdb","year":2020,"ids":{"trakt":1,"imdb":"$imdb"}}}]"""

    private fun shown() = TraktProgressRepository.uiState.value.entries.map { it.parentMetaId }
    private fun record(url: String) = synchronized(lock) { requests += url }
    private fun sent(): List<String> = synchronized(lock) { requests.toList() }
    private fun rounds() = sent().count { it.endsWith("/sync/playback/movies") }

    /**
     * A refresh let through before the 429 stands at its history page until [pull] has joined it, or,
     * when forced, has ended.
     */
    private suspend fun CoroutineScope.pullBesideAnAdmittedRefresh(
        force: Boolean = false,
        limited: Boolean = true,
        meanwhile: () -> Unit = {},
    ): Boolean {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.TRAKT))
        val hold = CompletableDeferred<Unit>()
        historyHold = hold
        val first = launch(Dispatchers.Default) { TraktProgressRepository.refreshNow() }
        historyEntered.await()
        if (limited) traktRequestLimits.record(credential, 429, emptyMap())
        meanwhile()
        val joined = CompletableDeferred<Unit>()
        TraktProgressRepository.joinedRefreshForTest = { joined.complete(Unit) }
        val pulled = async(Dispatchers.Default) { pull(force) }
        if (force) pulled.join() else joined.await()
        assertEquals(!force, joined.isCompleted, "joined the running refresh")
        hold.complete(Unit)
        return pulled.await().also { first.join() }
    }

    /** The owner's owed run is always forced: it ends the running refresh instead of joining it. */
    @Test
    fun aForcedPullNeverJoinsARefreshAdmittedBeforeTheLimit() = runTest {
        assertFalse(pullBesideAnAdmittedRefresh(force = true), "the pull itself is limited")
        assertEquals(1, rounds(), "only the first refresh asked")
        assertTrue(owed(), "nothing was served")
    }

    @Test
    fun aPullThatJoinsAnAdmittedRefreshIsServedWithItsCompleteData() = runTest {
        assertTrue(pullBesideAnAdmittedRefresh())
        assertEquals(1, rounds(), "joined: one round of requests")
        assertEquals(listOf("tt100"), shown())
        assertFalse(owed())
    }

    @Test
    fun aPullThatJoinsARefreshWithARefusedPageIsNotServed() = runTest {
        historyStatus = 429
        assertFalse(pullBesideAnAdmittedRefresh())
        assertEquals(1, rounds(), "joined: one round of requests")
        assertTrue(owed())
    }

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
        synchronized(lock) { requests.clear() }
        assertFalse(pull(), "a limited refresh is not a refresh")
        assertEquals(emptyList(), sent())
        assertTrue(owed(), "nothing was served")

        now += 300_000L
        assertTrue(pull(), "control: after the window the same pull is served")
        assertFalse(owed())
    }
}
