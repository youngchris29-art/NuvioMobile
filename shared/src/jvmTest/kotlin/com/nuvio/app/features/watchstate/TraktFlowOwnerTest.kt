@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktConfig
import com.nuvio.app.features.trakt.TraktConnectionMode
import com.nuvio.app.features.trakt.TraktHeadersRefused
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopStorage
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec 2.6.2 (O1a round 5), row T51: a Trakt sign-in flow carries its owner. Every flow captures
 * `FlowOwner(slot, generation)` right after admission; its writes, its sends after a suspension and
 * its side effects hold only while the store still holds that sign-in (same slot AND same
 * generation, every load and every wipe bumping the generation). The token refresh is the one
 * exception: it is identified by the refresh token it spent, because Trakt rotates refresh tokens.
 *
 * Each path below: sign-in X on slot 1, the flow's HTTP answer held at [FakeTraktHttps], then the
 * wipe (`clearLocalState`, then the storage erase, the tvOS cleaner's order), then sign-in Y on slot
 * 1 loaded through the store, then the held answer released. Y must be untouched: memory, headers,
 * persisted payload, no revoke carrying Y's token, no stop clear under Y. Every assertion reads the
 * persisted payload as well as memory, and every test asserts the exact list of requests sent.
 *
 * Not observable here (no seam, none added): `TraktCredentialSync.deleteRemote`. It returns before
 * any request when the Nuvio account is not signed in, which is the state of every JVM test, so a
 * remote delete under Y leaves no trace. The stop clear IS observable (a stored pending-stop payload
 * for Y on slot 1 survives or not) and is asserted.
 */
class TraktFlowOwnerTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource

    private val yStops = "y-pending-stops-marker"

    private fun state(access: String, refresh: String, slug: String, expired: Boolean) = TraktAuthState(
        accessToken = access,
        refreshToken = refresh,
        tokenType = "bearer",
        createdAt = if (expired) 1_000L else 4_000_000_000L,
        expiresIn = if (expired) 100 else 1_000_000_000,
        username = "user-$slug",
        userSlug = slug,
    )

    private fun payload(state: TraktAuthState): String = json.encodeToString(state)

    private fun tokenJson(access: String, refresh: String) =
        """{"access_token":"$access","refresh_token":"$refresh","token_type":"bearer","expires_in":1000000000,"created_at":4000000000}"""

    private fun settingsJson(slug: String) = """{"user":{"username":"user-$slug","ids":{"slug":"$slug"}}}"""

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktFlowOwnerTest")
        // See WatchedRefusedHeadersTest.enter: no production observer may act on a sign-in seeded here.
        TraktLibraryRepository.authorizedHeadersSource = { null }
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.NUVIO_SYNC, LibrarySourceMode.LOCAL, null)
        drainTraktAuthLaunches()
        fake = FakeTraktHttps()
        OwnerFixture.enter(slot = 1)
        TraktPendingScrobbleStopStorage.clear(1)
        TraktPendingScrobbleStopStorage.clear(2)
    }

    @AfterTest
    fun leave() {
        TraktAuthRepository.beforeDeviceTokenApply = {}
        TraktLibraryRepository.authorizedHeadersSource = libraryHeaders
        try {
            fake.releaseAll()
            drainTraktAuthLaunches()
            OwnerFixture.exit(slot = 1)
            TraktPendingScrobbleStopStorage.clear(1)
            TraktPendingScrobbleStopStorage.clear(2)
        } finally {
            try {
                PersistedSignInKeys.blank("TraktFlowOwnerTest")
            } finally {
                fake.close()
            }
        }
    }

    // ---- the sign-in, wipe and switch steps --------------------------------------------------

    /** Stores [state] for [slot] and loads it as the fan-out's own step (always re-reads storage). */
    private fun signInThroughFanOut(slot: Int, state: TraktAuthState) {
        TraktAuthStorage.savePayload(slot, payload(state))
        CredentialContext.during(slot) { TraktAuthRepository.onProfileChanged(slot, it) }
        assertEquals(state.userSlug, TraktAuthRepository.currentAccountSlug())
        // A load may start work on the repository's own scope; let it finish, then forget its requests.
        drainTraktAuthLaunches()
        fake.requests.clear()
    }

    /** A blank slot 1, loaded (nobody signed in yet): the state a connect flow starts from. */
    private fun loadBlankSlotOne() {
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertFalse(TraktAuthRepository.isAuthenticated.value)
        drainTraktAuthLaunches()
        fake.requests.clear()
    }

    /** The tvOS wipe order: in-memory first, storage erase after. */
    private fun wipe() {
        TraktAuthRepository.clearLocalState()
        TraktAuthStorage.savePayload(1, "")
    }

    /** Y signs in on slot 1 after the wipe: stored, then loaded through the store as the app would. */
    private fun signInY(): String {
        val y = payload(state("access-y", "refresh-y", "slug-y", expired = false))
        TraktAuthStorage.savePayload(1, y)
        TraktPendingScrobbleStopStorage.save(1, yStops)
        // The fan-out's own step: always re-reads storage. (A plain ensureLoaded can find the store already
        // "loaded" blank: the wipe flips isAuthenticated, and the process-wide observers it wakes load slot 1.)
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-y", TraktAuthRepository.currentAccountSlug(), "Y was not loaded through the store")
        return y
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    private fun switchTo(slot: Int, open: com.nuvio.app.core.identity.BarrierState) {
        IdentityRuntime.activeSlot = { slot }
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        CredentialContext.during(slot) { TraktAuthRepository.onProfileChanged(slot, it) }
        IdentityRuntime.setForTest(open)
    }

    private fun awaitArrived(hold: FakeTraktHttps.Hold, what: String) {
        assertTrue(hold.awaitArrived(), "$what never reached the server")
    }

    private fun paths(): List<String> = fake.requests.map { it.path }

    /** Y is exactly as signed in: memory, persisted payload, headers, no revoke of Y, stops kept. */
    private fun assertYIntact(y: String) {
        assertTrue(TraktAuthRepository.isAuthenticated.value, "Y is no longer signed in")
        assertEquals(TraktConnectionMode.CONNECTED, TraktAuthRepository.uiState.value.mode)
        assertEquals("user-slug-y", TraktAuthRepository.uiState.value.username)
        assertEquals("slug-y", TraktAuthRepository.currentAccountSlug())
        assertEquals(y, TraktAuthStorage.loadPayload(1), "slot 1 storage is no longer Y's payload")
        assertEquals(yStops, TraktPendingScrobbleStopStorage.load(1), "Y's pending stops were cleared")
        assertTrue(fake.requestsTo("/oauth/revoke").none { it.body.contains("access-y") }, "a revoke carried Y's token")
        assertEquals(
            "Bearer access-y",
            runBlocking { withTimeout(30_000) { TraktAuthRepository.credentialForSlot(1).credential?.headers } }?.get("Authorization"),
        )
    }

    private fun needCredentials() = assumeTrue(TraktAuthRepository.hasRequiredCredentials())

    // ---- 1. device-flow completion -----------------------------------------------------------

    @Test
    fun aDeviceFlowCompletingPastTheWipeAndASecondSignInWritesNothingUnderTheSecond() {
        needCredentials()
        fake.reply("/oauth/device/code", 200, """{"device_code":"d","user_code":"UC","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":1}""")
        fake.reply("/oauth/device/token", 200, tokenJson("access-x", "refresh-x"))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        val arrived = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        // The completion runs past cancellation, as one past its last suspension would.
        TraktAuthRepository.beforeDeviceTokenApply = {
            withContext(NonCancellable) {
                arrived.complete(Unit)
                proceed.await()
            }
        }
        loadBlankSlotOne()

        TraktAuthRepository.onStartDeviceFlow(1)
        runBlocking { withTimeout(30_000) { arrived.await() } }
        wipe()
        val y = signInY()
        proceed.complete(Unit)
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/device/code", "/oauth/device/token"), paths(), "the completion must send nothing after the wipe")
        assertYIntact(y)
    }

    // ---- 2. code exchange --------------------------------------------------------------------

    @Test
    fun aCodeExchangeAnsweringAfterTheWipeAndASecondSignInWritesNothingUnderTheSecond() {
        needCredentials()
        loadBlankSlotOne()
        val exchange = fake.hold("/oauth/token", 200, tokenJson("access-x", "refresh-x"))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        val state = checkNotNull(Url(checkNotNull(TraktAuthRepository.onConnectRequested(1))).parameters["state"])
        TraktAuthRepository.onAuthCallbackReceived("${TraktConfig.REDIRECT_URI}?code=abc&state=$state")
        awaitArrived(exchange, "the code exchange")

        wipe()
        val y = signInY()
        exchange.release()
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/token"), paths())
        assertYIntact(y)
    }

    // ---- 3. user settings --------------------------------------------------------------------

    @Test
    fun aUserSettingsFetchAnsweringAfterTheWipeAndASecondSignInWritesNothingUnderTheSecond() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val settings = fake.hold("/users/settings", 200, settingsJson("slug-x"))
        val fetch = CoroutineScopeForTest.async { TraktAuthRepository.refreshUserSettings(1) }
        awaitArrived(settings, "the settings fetch")

        wipe()
        val y = signInY()
        settings.release()
        val result = runBlocking { withTimeout(30_000) { fetch.await() } }
        drainTraktAuthLaunches()

        assertNull(result, "the fetch must not report a username it did not write")
        assertEquals(listOf("/users/settings"), paths())
        assertYIntact(y)
    }

    // ---- 4. disconnect -----------------------------------------------------------------------

    @Test
    fun aDisconnectWhoseRevokeReturnsAfterTheWipeAndASecondSignInClearsNothingOfTheSecond() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val revoke = fake.hold("/oauth/revoke", 200, "{}")
        TraktAuthRepository.onDisconnectRequested(1)
        awaitArrived(revoke, "the revoke")

        wipe()
        val y = signInY()
        revoke.release()
        drainTraktAuthLaunches()

        val revokes = fake.requestsTo("/oauth/revoke")
        assertEquals(1, revokes.size, "exactly the one revoke, sent before the wipe")
        assertTrue(revokes.single().body.contains("access-x"), "the revoke carries X's token")
        assertEquals(listOf("/oauth/revoke"), paths())
        assertYIntact(y)
    }

    // ---- 5. refresh invalidation / success ---------------------------------------------------

    @Test
    fun aRefreshRejectedAfterTheWipeAndASecondSignInDoesNotClearTheSecond() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val refresh = fake.hold("/oauth/token", 400, "{}")
        val lookup = CoroutineScopeForTest.async { TraktAuthRepository.credentialForSlot(1).credential?.headers }
        awaitArrived(refresh, "the refresh")
        assertEquals("refresh-x", Regex("\"refresh_token\":\"([^\"]*)\"").find(fake.requestsTo("/oauth/token").single().body)?.groupValues?.get(1))

        wipe()
        val y = signInY()
        refresh.release()
        // Y's own lookup queues behind the refresh on its mutex, so Y is read only after the refresh ended.
        val xLookup = runBlocking { withTimeout(30_000) { lookup.await() } }
        drainTraktAuthLaunches()

        assertNull(xLookup, "a rejected refresh answers no headers")
        assertEquals(listOf("/oauth/token"), paths())
        assertYIntact(y)
    }

    @Test
    fun aRefreshAnsweredAfterTheWipeAndASecondSignInDoesNotOverwriteTheSecond() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val refresh = fake.hold("/oauth/token", 200, tokenJson("access-x2", "refresh-x2"))
        val lookup = CoroutineScopeForTest.async { TraktAuthRepository.credentialForSlot(1).credential?.headers }
        awaitArrived(refresh, "the refresh")

        wipe()
        val y = signInY()
        refresh.release()
        runBlocking { withTimeout(30_000) { lookup.await() } }
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/token"), paths())
        assertYIntact(y)
    }

    // ---- 6. wipe with no sign-in after -------------------------------------------------------

    @Test
    fun aCodeExchangeAnsweringAfterTheWipeWithNoSignInAfterDoesNotResurrectTheFirst() {
        needCredentials()
        loadBlankSlotOne()
        val exchange = fake.hold("/oauth/token", 200, tokenJson("access-x", "refresh-x"))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        val state = checkNotNull(Url(checkNotNull(TraktAuthRepository.onConnectRequested(1))).parameters["state"])
        TraktAuthRepository.onAuthCallbackReceived("${TraktConfig.REDIRECT_URI}?code=abc&state=$state")
        awaitArrived(exchange, "the code exchange")

        wipe()
        exchange.release()
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/token"), paths())
        assertTrue(TraktAuthStorage.loadPayload(1).isNullOrBlank(), "slot 1 storage was written after the wipe: ${TraktAuthStorage.loadPayload(1)}")
        assertFalse(TraktAuthRepository.isAuthenticated.value, "X was resurrected in memory")
        assertNull(TraktAuthRepository.currentAccountSlug())
    }

    // ---- 7. kept case: a same-slot reload keeps the rotated refresh token --------------------

    @Test
    fun aRefreshAnsweredAfterASwitchAwayAndBackToTheSameSignInIsKept() {
        needCredentials()
        TraktAuthStorage.savePayload(2, payload(state("access-2", "refresh-2", "slug-2", expired = false)))
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val open = IdentityRuntime.snapshot()
        val refresh = fake.hold("/oauth/token", 200, tokenJson("access-x2", "refresh-x2"))
        val lookup = CoroutineScopeForTest.async { TraktAuthRepository.credentialForSlot(1).credential?.headers }
        awaitArrived(refresh, "the refresh")

        switchTo(2, open)
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        switchTo(1, open)
        assertEquals("slug-x", TraktAuthRepository.currentAccountSlug(), "the same stored sign-in is back")
        refresh.release()
        val headers = runBlocking { withTimeout(30_000) { lookup.await() } }
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/token"), paths())
        assertEquals("Bearer access-x2", headers?.get("Authorization"))
        val stored = json.decodeFromString<TraktAuthState>(TraktAuthStorage.loadPayload(1).orEmpty())
        assertEquals("refresh-x2", stored.refreshToken, "the rotated token must reach storage")
        assertEquals("access-x2", stored.accessToken)
        assertEquals(
            "Bearer access-x2",
            runBlocking { withTimeout(30_000) { TraktAuthRepository.credentialForSlot(1).credential?.headers } }?.get("Authorization"),
            "and memory",
        )
        assertEquals(listOf("/oauth/token"), paths(), "no second refresh")
    }

    // ---- 8. the re-check at send -------------------------------------------------------------

    @Test
    fun aRefreshWaitingOnTheMutexIsRefusedWhenTheGateClosesBeforeItSends() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val refresh = fake.hold("/oauth/token", 500, "{}")

        val refusal: Throwable? = runBlocking {
            // UNDISPATCHED: each call runs on this thread up to its first suspension, so A is parked
            // at the fake (it holds the refresh mutex) and B is parked on the mutex, with no timing.
            val a = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { TraktAuthRepository.credentialForSlot(1).credential?.headers }
            awaitArrived(refresh, "A's refresh")
            val b = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { TraktAuthRepository.credentialForSlot(1).orThrow()?.headers }
            }
            assertFalse(b.isCompleted, "B must be waiting on the refresh mutex, not finished")
            closedByAuthWindow()
            refresh.release()
            withTimeout(30_000) { a.await() }
            withTimeout(30_000) { b.await() }.exceptionOrNull()
        }
        drainTraktAuthLaunches()

        assertEquals(1, fake.requestsTo("/oauth/token").size, "B must send nothing: ${fake.requests.map { it.path + " from " + it.caller }}")
        assertEquals(listOf("/oauth/token"), paths())
        assertTrue(refusal is TraktHeadersRefused, "B's checked lookup must be refused, got $refusal")
    }

    // ---- 9. T-B9 (HQ = A): a refresh across a switch is dropped, as at beta.30 ------------------

    @Test
    fun tB9_aRefreshAnsweredAfterASwitchIsDroppedAndSendsNothing() {
        needCredentials()
        TraktAuthStorage.savePayload(2, payload(state("access-2", "refresh-2", "slug-2", expired = false)))
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val open = IdentityRuntime.snapshot()
        val refresh = fake.hold("/oauth/token", 200, tokenJson("access-x2", "refresh-x2"))
        val lookup = CoroutineScopeForTest.async { TraktAuthRepository.credentialForSlot(1).credential?.headers }
        awaitArrived(refresh, "the refresh")

        switchTo(2, open)
        refresh.release()
        val headers = runBlocking { withTimeout(30_000) { lookup.await() } }
        drainTraktAuthLaunches()

        assertNull(headers, "the answer reaches no caller (WriteRefused)")
        assertEquals(listOf("/oauth/token"), paths(), "nothing is sent with the rotated token")
        val stored = json.decodeFromString<TraktAuthState>(TraktAuthStorage.loadPayload(1).orEmpty())
        // Pins today's outcome: the rotated tokens are dropped and slot 1 keeps the refresh token Trakt has now spent.
        assertEquals("refresh-x", stored.refreshToken)
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug(), "slot 2's sign-in is untouched")
        assertEquals("refresh-2", json.decodeFromString<TraktAuthState>(TraktAuthStorage.loadPayload(2).orEmpty()).refreshToken)
    }

    private object CoroutineScopeForTest {
        fun <T> async(block: suspend () -> T) = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async { block() }
    }
}
