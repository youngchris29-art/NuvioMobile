@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.features.trakt.TraktCredentialFixture

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktHeadersRefused
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktProgressUiState
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceTraktPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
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
 * Spec 2.6.2 (O1a round 5), the progress half. `TraktProgressRepository`'s production
 * `headersProvider` is the checked lookup, so a refused lookup:
 *  - makes `refreshNow` publish nothing (a real null still publishes the empty snapshot and a
 *    default [TraktProgressUiState]);
 *  - reads as the existing null return in `refreshEpisodeProgress`, the activity check and
 *    `removeProgress`.
 *
 * The refusal is reached with the real provider (`resetSeamsForTest`) in barrier mode: Open, the
 * store holding slot 1 with an expired token, and the active slot having moved to 2. The store
 * then does not hold the active slot and the token needs a refresh, which the gate refuses
 * (`OtherProfile`). Closed and Applying-without-context never get this far in the progress
 * repository: its own admission refuses the operation first, so those two phases are asserted
 * only for "nothing moves" (they hold with or without the fix).
 */
class TraktRefusedHeadersProgressTest {
    private val repo = TraktProgressRepository
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps
    private val getUrls = mutableListOf<String>()
    private val rawCalls = mutableListOf<String>()

    private fun entry(id: String) = WatchProgressEntry(
        contentType = "movie", parentMetaId = id, parentMetaType = "movie", videoId = id, title = id,
        lastPositionMs = 10L, durationMs = 100L, lastUpdatedEpochMs = 1_000L, source = WatchProgressSourceTraktPlayback,
    )

    private fun seedSignIn(slot: Int, expired: Boolean) {
        val state = TraktAuthState(
            accessToken = "access-$slot", refreshToken = "refresh-$slot", tokenType = "bearer",
            createdAt = if (expired) 1_000L else 4_000_000_000L, expiresIn = if (expired) 100 else 1_000_000_000,
            username = "user-$slot", userSlug = "slug-$slot",
        )
        TraktAuthStorage.savePayload(slot, json.encodeToString(state))
    }

    private fun response(url: String, status: Int, body: String) =
        RawHttpResponse(status = status, statusText = "", url = url, body = body, headers = emptyMap())

    /** A previously published, non-empty state: a real refresh first (fake seams), then seeded entries over it. */
    private fun publishPreviousState() = runBlocking {
        withTimeout(60_000) {
            repo.headersProvider = { TraktCredentialFixture.answer(mapOf("Authorization" to "Bearer previous")) }
            repo.authenticatedProvider = { true }
            repo.getHook = { _, _ -> "[]" }
            repo.rawHook = { _, url, _, _ -> response(url, 200, "[]") }
            // The watched-shows snapshot has its own HTTP engine (the real network edge): answer it from the fake.
            fake.reply("/sync/watched/shows", 200, "[]")
            repo.refreshNow()
        }
        repo.seedRemoteForTest(listOf(entry("tt-previous-1"), entry("tt-previous-2")))
        // The real provider and a recorder on the transport: a refusal must send nothing.
        repo.resetSeamsForTest()
        repo.getHook = { url, _ -> getUrls += url; "[]" }
        repo.rawHook = { method, url, _, _ -> rawCalls += "$method $url"; response(url, 404, "") }
        fake.requests.clear()
        val published = repo.uiState.value
        assertEquals(listOf("tt-previous-1", "tt-previous-2"), published.entries.map { it.videoId })
        assertTrue(published.hasLoadedRemoteProgress, "the previous state came from a successful refresh")
    }

    /** The library's header seam as found; restored after each test. */
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktRefusedHeadersProgressTest")
        // LibraryRepository's connection observer (process-wide, no stop) calls prepare() on every
        // connected library provider when Trakt connects, whatever the library source: Trakt's
        // prepare preloads the list tabs and asks for headers, sending its own refresh of the seeded
        // sign-in in phase Open (named by a probe 2026-12-16; base behaviour). Its seam answers null
        // here, so every request the fake records is this test's own.
        TraktLibraryRepository.authorizedHeadersSource = { null }
        // No production observer may act on the sign-in seeded below. The library observer refreshes
        // the active library provider when it connects (default: Trakt), and the source coordinator's
        // automatic transition refreshes Trakt progress when Trakt is the progress source (default:
        // Trakt). Both live for the whole JVM and have no stop, so this test sets a local library and
        // the Nuvio progress source: the calls below name Trakt explicitly, and every /oauth/token is
        // then this test's own (counted exactly). leave() blanks the settings again.
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.NUVIO_SYNC, LibrarySourceMode.LOCAL, null)
        drainTraktAuthLaunches()
        fake = FakeTraktHttps()
        seedSignIn(1, expired = true)
        OwnerFixture.enter(slot = 1)
        // Loaded as the fan-out's own step, which always re-reads storage: a job still running from an
        // earlier test may have loaded slot 1 before the seed, and a plain ensureLoaded would keep that.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
        // The load above refreshes the seeded expired sign-in on the repository's own scope; let it
        // finish before the test starts counting requests.
        drainTraktAuthLaunches()
        fake.requests.clear()
        repo.resetSeamsForTest()
        repo.resetStateForTest()
        getUrls.clear()
        rawCalls.clear()
    }

    @AfterTest
    fun leave() {
        TraktLibraryRepository.authorizedHeadersSource = libraryHeaders
        try {
            fake.releaseAll()
            repo.resetSeamsForTest()
            repo.resetStateForTest()
            OwnerFixture.exit(slot = 1)
            // A load or refresh this test's fan-out started must finish before the next test's fake exists.
            drainTraktAuthLaunches()
        } finally {
            // The closing clear runs while the fake still answers (see TraktActionGuardTest).
            try {
                PersistedSignInKeys.blank("TraktRefusedHeadersProgressTest")
            } finally {
                fake.close()
            }
        }
    }

    /** Open, but the active slot is no longer the one the store holds. */
    private fun activeSlotMovedOn() {
        IdentityRuntime.activeSlot = { 2 }
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    private fun applyingWithoutContext() {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7)),
        )
    }

    private suspend fun callPrivateSuspend(name: String, vararg args: Any?): Any? {
        val method = TraktProgressRepository::class.java.declaredMethods
            .single { it.name == name && it.parameterCount == args.size + 1 }
            .apply { isAccessible = true }
        return suspendCoroutineUninterceptedOrReturn { continuation ->
            try {
                method.invoke(TraktProgressRepository, *args, continuation)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }

    private fun assertNothingSent() {
        assertTrue(getUrls.isEmpty(), "GETs: $getUrls")
        assertTrue(rawCalls.isEmpty(), "raw calls: $rawCalls")
        assertTrue(fake.requests.isEmpty(), "token refresh or other request: ${fake.requests.map { it.path + " from " + it.caller }}")
    }

    // ---- 3: the exception type -----------------------------------------------------------------

    @Test
    fun refusedIsAnIllegalStateAndNeverACancellation() {
        val refused: Throwable = TraktHeadersRefused()
        assertTrue(refused is IllegalStateException)
        assertFalse(refused is CancellationException)
    }

    // ---- the lookup itself ---------------------------------------------------------------------

    @Test
    fun checkedLookupThrowsWhereTheUncheckedOneReturnsNull() = runBlocking {
        withTimeout(60_000) {
            activeSlotMovedOn()
            assertFailsWith<TraktHeadersRefused> { TraktAuthRepository.credentialForCurrent().orThrow()?.headers }
            assertNull(TraktAuthRepository.credentialForCurrent().credential?.headers, "every other caller still sees null")
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun controlRealFailuresAreNullFromBothLookups() = runBlocking {
        withTimeout(60_000) {
            // Open, admitted, the refresh really fails.
            fake.reply("/oauth/token", 500, "{}")
            assertNull(TraktAuthRepository.credentialForCurrent().orThrow()?.headers)
            assertNull(TraktAuthRepository.credentialForCurrent().credential?.headers)
            // Open, no sign-in at all.
            TraktAuthStorage.savePayload(1, "")
            TraktAuthRepository.clearLocalState()
            TraktAuthRepository.ensureLoaded(1)
            assertNull(TraktAuthRepository.credentialForCurrent().orThrow()?.headers)
            assertNull(TraktAuthRepository.credentialForCurrent().credential?.headers)
        }
    }

    // ---- 2: refreshNow ---------------------------------------------------------------------------

    @Test
    fun refusedRefreshNowLeavesThePublishedStateUnchanged() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            activeSlotMovedOn()
            val job = checkNotNull(currentCoroutineContext()[Job])

            repo.refreshNow()

            assertTrue(job.isActive)
            assertEquals(before, repo.uiState.value, "entries and hasLoadedRemoteProgress both survive a refusal")
            assertEquals(2, repo.uiState.value.entries.size)
            assertTrue(repo.uiState.value.hasLoadedRemoteProgress)
            assertNothingSent()
        }
    }

    @Test
    fun closedRefreshNowLeavesThePublishedStateUnchanged() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            closedByAuthWindow()
            repo.refreshNow()
            assertEquals(before, repo.uiState.value)
            assertNothingSent()
        }
    }

    @Test
    fun applyingWithoutContextRefreshNowLeavesThePublishedStateUnchanged() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            applyingWithoutContext()
            repo.refreshNow()
            assertEquals(before, repo.uiState.value)
            assertNothingSent()
        }
    }

    /** Control: a real null (no sign-in) in Open still resets to the default state, as in base. */
    @Test
    fun controlNoSignInStillResetsToTheDefaultState() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            TraktAuthStorage.savePayload(1, "")
            TraktAuthRepository.clearLocalState()
            TraktAuthRepository.ensureLoaded(1)

            repo.refreshNow()

            assertEquals(TraktProgressUiState(), repo.uiState.value.withVersion(0))
            assertNothingSent()
        }
    }

    /** Control: a refresh that really fails (HTTP 500) in Open is a real null too: the default state. */
    @Test
    fun controlFailedTokenRefreshStillResetsToTheDefaultState() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            fake.reply("/oauth/token", 500, "{}")

            repo.refreshNow()

            assertEquals(1, fake.requestsTo("/oauth/token").size, "the refresh was really attempted")
            assertEquals(TraktProgressUiState(), repo.uiState.value.withVersion(0))
        }
    }

    // ---- 2: the other three sites --------------------------------------------------------------

    @Test
    fun refusedRefreshEpisodeProgressReturnsAndKeepsState() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            activeSlotMovedOn()
            val job = checkNotNull(currentCoroutineContext()[Job])

            repo.refreshEpisodeProgress("tt0944947", forceRefresh = true)

            assertTrue(job.isActive)
            assertEquals(before, repo.uiState.value)
            assertNothingSent()
        }
    }

    @Test
    fun refusedActivityCheckReturnsAndKeepsState() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            activeSlotMovedOn()
            val job = checkNotNull(currentCoroutineContext()[Job])
            val captured = assertNotNull(repo.admit("activity"))

            callPrivateSuspend("refreshIfActivityChanged", captured)

            assertTrue(job.isActive)
            assertEquals(before, repo.uiState.value)
            assertNothingSent()
        }
    }

    @Test
    fun refusedRemoveProgressReturnsFalseAndKeepsState() = runBlocking {
        withTimeout(60_000) {
            publishPreviousState()
            val before = repo.uiState.value
            activeSlotMovedOn()
            val job = checkNotNull(currentCoroutineContext()[Job])

            val removed = repo.removeProgress(contentId = "tt-previous-1")

            assertFalse(removed)
            assertTrue(job.isActive)
            assertEquals(before, repo.uiState.value, "no optimistic removal ran")
            assertNothingSent()
        }
    }
}
