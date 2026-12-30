@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceTraktPlayback
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
 * After Trakt answers 420 or 429, the progress repository sends no activity check and no refresh for
 * that sign-in until the window ends. Every transport seam is a fake that records what was asked.
 */
class TraktProgressRateLimitTest {
    private val repo = TraktProgressRepository
    private val lock = SynchronizedObject()
    private val requests = mutableListOf<String>()
    private var now = 1_700_000_000_000L
    private var activityStatus = 200
    private var historyStatus = 200
    private var credential: TraktCredential = TraktCredentialFixture.credential(accountSlug = "slug-a")
    private var activityHold: CompletableDeferred<Unit>? = null
    private val activityEntered = CompletableDeferred<Unit>()
    private var historyHold: CompletableDeferred<Unit>? = null
    private val historyEntered = CompletableDeferred<Unit>()
    private var signedIn = false

    private fun sent(): List<String> = synchronized(lock) { requests.toList() }
    private fun forget() = synchronized(lock) { requests.clear() }
    private fun record(url: String) = synchronized(lock) { requests += url }

    private fun response(url: String, status: Int, body: String) = RawHttpResponse(
        status = status,
        statusText = "",
        url = url,
        body = body,
        headers = if (status == 429) mapOf("Retry-After" to "120") else emptyMap(),
    )

    private suspend fun activityAnswer(): Int {
        val status = activityStatus
        activityHold?.let { hold ->
            activityEntered.complete(Unit)
            hold.await()
        }
        return status
    }

    private fun installTransport() {
        TraktWatchedShowSnapshotRepository.engineForTest = TraktWatchedHttpEngine { url, _, _ ->
            record(url)
            response(url, 200, "[]")
        }
        repo.getHook = { url, _ ->
            record(url)
            if (url.endsWith("/sync/last_activities")) {
                val status = activityAnswer()
                check(status == 200) { "HTTP $status" }
                "{}"
            } else {
                "[]"
            }
        }
        repo.rawHook = { _, url, _, _ ->
            record(url)
            when {
                url.endsWith("/sync/last_activities") -> {
                    val status = activityAnswer()
                    response(url, status, if (status == 200) "{}" else "")
                }
                "/sync/history/episodes" in url -> {
                    val status = historyStatus
                    historyHold?.let { hold ->
                        historyEntered.complete(Unit)
                        hold.await()
                    }
                    response(url, status, if (status == 200) "[]" else "")
                }
                else -> response(url, 404, "")
            }
        }
        repo.addonMetaFetcher = { _, _ -> null }
    }

    private fun installFakes() {
        installTransport()
        repo.headersProvider = { TraktCurrentCredential(TraktTokenClass.Token, credential, refused = false) }
        repo.authenticatedProvider = { true }
    }

    private fun fresh() {
        resetIdentityForTest()
        IdentityGate.barrierMode = true
        repo.resetSeamsForTest()
        repo.resetStateForTest()
        forget()
        traktRequestLimits.nowEpochMs = { now }
    }

    @BeforeTest
    fun setUp() = fresh()

    @AfterTest
    fun tearDown() {
        try {
            if (signedIn) {
                TraktAuthRepository.clearLocalState()
                OwnerFixture.exit()
                PersistedSignInKeys.blank("TraktProgressRateLimitTest")
            }
        } finally {
            fresh()
            traktRequestLimits.clearForTest()
            IdentityGate.barrierMode = false
        }
    }

    private fun blocking(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(20_000L) { block() } }
    }

    private suspend fun tick() = repo.refreshIfActivityChanged(repo.currentRequestId())

    private fun movie(id: String) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = id,
        parentMetaType = "movie",
        videoId = id,
        title = id,
        lastPositionMs = 10L,
        durationMs = 100L,
        lastUpdatedEpochMs = 1_000L,
        source = WatchProgressSourceTraktPlayback,
    )

    /** A loaded cache with one row, then a 429 on the activity check. */
    private suspend fun loadedThenLimited() {
        repo.refreshNow()
        assertTrue(repo.uiState.value.hasLoadedRemoteProgress, "control: the first refresh loads")
        repo.seedRemoteForTest(listOf(movie("tt1")))
        activityStatus = 429
        tick()
        activityStatus = 200
        forget()
    }

    private fun assertFailedStateWithRows() {
        assertNotNull(repo.uiState.value.errorMessage, "a limited refresh reads as failed")
        assertEquals(listOf("tt1"), repo.uiState.value.entries.map { it.parentMetaId }, "the rows stay")
    }

    @Test
    fun afterAnActivity429ThePollSendsNothing() = blocking {
        installFakes()
        loadedThenLimited()
        tick()
        assertEquals(emptyList(), sent())
    }

    @Test
    fun afterAnActivity429ARefreshSendsNothingAndReportsFailure() = blocking {
        installFakes()
        loadedThenLimited()
        repo.refreshNow()
        assertEquals(emptyList(), sent())
        assertFailedStateWithRows()
    }

    @Test
    fun afterAnActivity429AnInvalidatingRefreshSendsNothing() = blocking {
        installFakes()
        loadedThenLimited()
        repo.invalidateAndRefresh()
        assertEquals(emptyList(), sent())
        assertFailedStateWithRows()
    }

    @Test
    fun afterAnActivity429AnAsyncRefreshSendsNothing() = blocking {
        installFakes()
        loadedThenLimited()
        repo.refreshAsync()
        withContext(Dispatchers.Default) {
            while (sent().isEmpty() && repo.uiState.value.errorMessage == null) delay(5)
        }
        assertEquals(emptyList(), sent())
        assertFailedStateWithRows()
    }

    @Test
    fun theFirstPollAfterTheWindowRefreshesAgain() = blocking {
        installFakes()
        loadedThenLimited()
        repo.refreshNow()
        now += 120_000L
        tick()
        assertTrue(sent().any { it.endsWith("/sync/playback/movies") }, "sent: ${sent()}")
        assertNull(repo.uiState.value.errorMessage)
    }

    private suspend fun assertOneRequestThenEmptyUntilTheWindowEnds() {
        assertEquals(listOf("https://api.trakt.tv/sync/last_activities"), sent(), "the 429 is the only request")
        assertFalse(repo.uiState.value.hasLoadedRemoteProgress)
        assertNotNull(repo.uiState.value.errorMessage)
        now += 120_000L
        activityStatus = 200
        forget()
        tick()
        assertTrue(repo.uiState.value.hasLoadedRemoteProgress, "the first tick after the window loads: ${sent()}")
    }

    @Test
    fun aLimitedLaunchLoadsOnTheFirstTickAfterTheWindow() = blocking {
        installFakes()
        activityStatus = 429
        tick()
        assertOneRequestThenEmptyUntilTheWindowEnds()
    }

    @Test
    fun aLimitedActivationLoadsOnTheFirstTickAfterTheWindow() = blocking {
        installFakes()
        loadedThenLimited()
        TraktTrackingProgressProvider.onActivated()
        TraktTrackingProgressProvider.refresh(force = false, sourceChanged = true)
        assertEquals(emptyList(), sent())
        assertFalse(repo.uiState.value.hasLoadedRemoteProgress)
        assertNotNull(repo.uiState.value.errorMessage)
        now += 120_000L
        tick()
        assertTrue(repo.uiState.value.hasLoadedRemoteProgress, "sent: ${sent()}")
    }

    @Test
    fun anAnswerThatLandsAfterASwitchIsChargedToItsSender() = blocking {
        installFakes()
        val first = credential
        val second = TraktCredentialFixture.credential(slot = 2, accountSlug = "slug-b")
        val hold = CompletableDeferred<Unit>()
        activityHold = hold
        activityStatus = 429
        val captured = repo.currentRequestId()
        val job = launch(Dispatchers.Default) { repo.refreshIfActivityChanged(captured) }
        activityEntered.await()
        credential = second
        IdentityLocks.withCommit { repo.onApplyStartLocked() }
        activityHold = null
        activityStatus = 200
        hold.complete(Unit)
        job.join()
        assertTrue(traktRequestLimits.isLimited(first), "the sender is limited")
        assertFalse(traktRequestLimits.isLimited(second), "the new slot is not")
        forget()
        repo.refreshNow()
        assertTrue(sent().isNotEmpty(), "the new slot refreshes")
    }

    @Test
    fun aServerErrorDoesNotLimit() = blocking {
        installFakes()
        activityStatus = 500
        tick()
        activityStatus = 200
        forget()
        repo.refreshNow()
        assertTrue(sent().any { it.endsWith("/sync/playback/movies") }, "sent: ${sent()}")
    }

    @Test
    fun aHistoryPage429Limits() = blocking {
        installFakes()
        historyStatus = 429
        repo.refreshNow()
        assertTrue(sent().any { "/sync/history/episodes" in it }, "control: the history page was asked")
        historyStatus = 200
        forget()
        repo.refreshNow()
        tick()
        assertEquals(emptyList(), sent())
    }

    @Test
    fun aHistoryPageAnswerAfterASwitchIsChargedToItsSender() = blocking {
        installFakes()
        val first = credential
        val second = TraktCredentialFixture.credential(slot = 2, accountSlug = "slug-b")
        val hold = CompletableDeferred<Unit>()
        historyHold = hold
        historyStatus = 429
        val job = launch(Dispatchers.Default) { repo.refreshNow() }
        historyEntered.await()
        credential = second
        IdentityLocks.withCommit { repo.onApplyStartLocked() }
        hold.complete(Unit)
        job.join()
        assertTrue(traktRequestLimits.isLimited(first), "the sender is limited")
        assertFalse(traktRequestLimits.isLimited(second), "the new slot is not")
    }

    // The owner-bound refreshes read the real Trakt sign-in store, so these sign slot 1 in with a made-up token.

    private fun signInOwner(): PlaybackOwner {
        PersistedSignInKeys.blank("TraktProgressRateLimitTest")
        TraktAuthStorage.savePayload(
            1,
            Json { encodeDefaults = true }.encodeToString(
                TraktAuthState(
                    accessToken = "access-1",
                    refreshToken = "refresh-1",
                    tokenType = "bearer",
                    createdAt = 4_000_000_000L,
                    expiresIn = 1_000_000_000,
                    username = "user-1",
                    userSlug = "slug-1",
                ),
            ),
        )
        signedIn = true
        val owner = PlaybackOwner(OwnerFixture.enter(slot = 1))
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
        repo.resetStateForTest()
        traktRequestLimits.nowEpochMs = { now }
        // Only the transport is faked: the credentials come from the sign-in above.
        installTransport()
        repo.authenticatedProvider = { true }
        return owner
    }

    /** A limit recorded by the activity check, then [body] sends nothing; after the window it does. */
    private suspend fun assertOwnerRefreshIsGated(body: suspend (PlaybackOwner) -> Unit) {
        val owner = signInOwner()
        activityStatus = 429
        repo.refreshIfActivityChanged(repo.currentRequestId())
        activityStatus = 200
        forget()
        body(owner)
        assertEquals(emptyList(), sent())
        now += 120_000L
        body(owner)
        assertTrue(sent().any { it.endsWith("/sync/playback/movies") }, "control, after the window: ${sent()}")
    }

    @Test
    fun anOwnersRefreshSendsNothingInsideTheWindow() = blocking {
        assertOwnerRefreshIsGated { repo.refreshNow(it) }
    }

    @Test
    fun aScrobbleStopsRefreshSendsNothingInsideTheWindowAndTheNextTickLoads() = blocking {
        val owner = signInOwner()
        activityStatus = 429
        tick()
        activityStatus = 200
        forget()
        repo.invalidateAndRefresh(owner)
        assertEquals(emptyList(), sent())
        assertFalse(repo.uiState.value.hasLoadedRemoteProgress)
        now += 120_000L
        tick()
        assertTrue(repo.uiState.value.hasLoadedRemoteProgress, "sent: ${sent()}")
    }
}
