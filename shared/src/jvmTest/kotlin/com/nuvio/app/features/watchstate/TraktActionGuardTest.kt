@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktAuthUiState
import com.nuvio.app.features.trakt.TraktConfig
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec 2.6.2 (O1a round 5), the action half. In barrier mode:
 *  - A. a refused credential load refuses the action that asked for it (nothing runs, nothing is
 *    sent, neither slot's storage moves);
 *  - B. a sign-in flow captured slot N when it started; a completion that lands after the store
 *    moved to another slot changes nothing, in memory or in storage, and sends no revoke.
 *
 * The HTTP edge is [FakeTraktHttps] (a loopback TLS proxy: the real build config carries live Trakt
 * client credentials, so nothing may reach the real host). The repository's `scope` is a real
 * dispatcher: the tests join its children through reflection instead of sleeping, and drive the
 * private flow functions directly where a flow has to be held mid-way (`runDeviceFlow`,
 * `disconnect`), since `scope` has no test dispatcher seam.
 */
class TraktActionGuardTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps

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
        PersistedSignInKeys.blank("TraktActionGuardTest")
        fake = FakeTraktHttps()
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
        // clearLocalState cancels a running device flow; release parked answers so its blocked call
        // returns, then wait for everything the repository launched before tearing the fixture down.
        try {
            TraktAuthRepository.clearLocalState()
            fake.releaseAll()
            drain()
            OwnerFixture.exit(slot = 1)
        } finally {
            // The closing clear runs while the fake still answers: a request a cancelled job was
            // already making lands in this test's fake, not the next one's.
            try {
                PersistedSignInKeys.blank("TraktActionGuardTest")
            } finally {
                fake.close()
            }
        }
    }

    // ---- the auth-window and switch helpers --------------------------------------------------

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    /** The profile switch the fan-out performs: the barrier's own context loads slot 2, then Open on slot 2. */
    private fun switchToSlotTwo() {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.activeSlot = { 2 }
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        CredentialContext.during(2) { TraktAuthRepository.onProfileChanged(2, it) }
        IdentityRuntime.setForTest(open)
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
    }

    // ---- reflection seams (no production change) --------------------------------------------

    private fun repositoryScopeJob(): Job {
        val field = TraktAuthRepository::class.java.getDeclaredField("scope").apply { isAccessible = true }
        return checkNotNull((field.get(TraktAuthRepository) as CoroutineScope).coroutineContext[Job])
    }

    /** Waits for every coroutine the repository launched (connect/callback/disconnect launches). */
    private fun drain() {
        runBlocking {
            withTimeout(60_000) { repositoryScopeJob().children.toList().forEach { it.join() } }
        }
    }

    /** The flow owner the store's admission captures (O1a r6: `admitOwner`, one section): taken while it holds [slot]. */
    private fun ownerFor(slot: Int): Any = requireNotNull(
        TraktAuthRepository::class.java.declaredMethods
            .single { it.name == "admitOwner" }
            .apply { isAccessible = true }
            .invoke(TraktAuthRepository, slot),
    ) { "admission refused slot $slot" }

    private suspend fun callPrivateSuspend(name: String, vararg args: Any?): Any? {
        val method = TraktAuthRepository::class.java.declaredMethods
            .single { it.name == name && it.parameterCount == args.size + 1 }
            .apply { isAccessible = true }
        return suspendCoroutineUninterceptedOrReturn { continuation ->
            try {
                method.invoke(TraktAuthRepository, *args, continuation)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }

    // ---- what "nothing changed" means --------------------------------------------------------

    private class Seen(
        val storage1: String?,
        val storage2: String?,
        val ui: TraktAuthUiState,
        val slug: String?,
        val authenticated: Boolean,
    )

    private fun seen() = Seen(
        storage1 = TraktAuthStorage.loadPayload(1),
        storage2 = TraktAuthStorage.loadPayload(2),
        ui = TraktAuthRepository.uiState.value,
        slug = TraktAuthRepository.currentAccountSlug(),
        authenticated = TraktAuthRepository.isAuthenticated.value,
    )

    private fun assertUnchanged(before: Seen, why: String) {
        val after = seen()
        assertEquals(before.storage1, after.storage1, "slot 1 storage moved: $why")
        assertEquals(before.storage2, after.storage2, "slot 2 storage moved: $why")
        assertEquals(before.ui, after.ui, "published state moved: $why")
        assertEquals(before.slug, after.slug, "held sign-in moved: $why")
        assertEquals(before.authenticated, after.authenticated, "authenticated flag moved: $why")
        assertEquals(emptyList(), fake.requests.map { "${it.method} ${it.path}" }, "a request went out: $why")
    }

    private fun tokenJson(access: String, refresh: String) =
        """{"access_token":"$access","refresh_token":"$refresh","token_type":"bearer","expires_in":1000000000,"created_at":4000000000}"""

    private fun settingsJson(user: String, slug: String) = """{"user":{"username":"$user","ids":{"slug":"$slug"}}}"""

    // ---- 1. actions --------------------------------------------------------------------------

    @Test
    fun closedRefusesDisconnectConnectCancelAndCallbackAndNothingMoves() {
        closedByAuthWindow()
        val before = seen()

        TraktAuthRepository.onDisconnectRequested(1)
        assertNull(TraktAuthRepository.onConnectRequested(1))
        TraktAuthRepository.onCancelAuthorization(1)
        TraktAuthRepository.onCancelDeviceFlow(1)
        TraktAuthRepository.onStartDeviceFlow(1)
        TraktAuthRepository.onAuthCallbackReceived("${TraktConfig.REDIRECT_URI}?code=abc&state=zzz")
        drain()

        assertUnchanged(before, "Closed, slot 1 active and loaded")
        assertEquals("user-1", TraktAuthRepository.uiState.value.username)
    }

    @Test
    fun closedRefusesRefreshUserSettingsAndSendsNothing() = runBlocking {
        closedByAuthWindow()
        val before = seen()
        fake.reply("/users/settings", 200, settingsJson("other", "other-slug"))

        assertNull(TraktAuthRepository.refreshUserSettings(1))

        assertUnchanged(before, "Closed refreshUserSettings(1)")
    }

    @Test
    fun openRefusesActionsForAnotherSlotAndNothingMovesInEitherSlot() = runBlocking {
        // No reply for the device-code request: a flow wrongly started for slot 2 gets a 404 and ends
        // after one recorded request, so the drain below returns instead of polling for ten minutes.
        fake.reply("/users/settings", 200, settingsJson("other", "other-slug"))
        val before = seen()

        TraktAuthRepository.onDisconnectRequested(2)
        assertNull(TraktAuthRepository.onConnectRequested(2))
        TraktAuthRepository.onCancelAuthorization(2)
        TraktAuthRepository.onStartDeviceFlow(2)
        assertNull(TraktAuthRepository.refreshUserSettings(2))
        drain()

        assertUnchanged(before, "Open, slot 1 active, actions for slot 2")
        assertEquals("access-1", TraktAuthRepository.credentialForCurrent().credential?.headers?.get("Authorization")?.removePrefix("Bearer "))
    }

    @Test
    fun openRefusesCancelingAnotherSlotsRunningDeviceFlow() = runBlocking {
        fake.reply("/oauth/device/code", 200, """{"device_code":"d","user_code":"USERCODE1","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":1}""")
        val poll = fake.hold("/oauth/device/token", 400, "{}")
        TraktAuthRepository.onStartDeviceFlow(1)
        // The first token poll follows the published code, so the flow is now up and waiting.
        assertTrue(poll.awaitArrived(), "the device flow never polled")
        assertEquals("USERCODE1", TraktAuthRepository.uiState.value.deviceUserCode)

        TraktAuthRepository.onCancelDeviceFlow(2)

        assertEquals("USERCODE1", TraktAuthRepository.uiState.value.deviceUserCode)
    }

    @Test
    fun controlOpenDisconnectOfTheActiveSlotClearsItAndOnlyIt() {
        val slotTwoBefore = TraktAuthStorage.loadPayload(2)
        fake.reply("/oauth/revoke", 200, "{}")

        TraktAuthRepository.onDisconnectRequested(1)
        drain()

        val stored = json.decodeFromString<TraktAuthState>(TraktAuthStorage.loadPayload(1).orEmpty())
        assertNull(stored.accessToken)
        assertNull(stored.userSlug)
        assertNull(TraktAuthRepository.currentAccountSlug())
        assertEquals(slotTwoBefore, TraktAuthStorage.loadPayload(2))
        if (TraktAuthRepository.hasRequiredCredentials()) {
            val revokes = fake.requestsTo("/oauth/revoke")
            assertEquals(1, revokes.size, "one revoke for the active slot's token")
            assertTrue(revokes.single().body.contains("access-1"))
        }
    }

    @Test
    fun controlOpenConnectOfTheActiveSlotReturnsAUrlAndSetsPending() {
        assumeTrue(TraktAuthRepository.hasRequiredCredentials())
        val slotTwoBefore = TraktAuthStorage.loadPayload(2)

        val url = TraktAuthRepository.onConnectRequested(1)

        assertNotNull(url)
        val state = checkNotNull(Url(url).parameters["state"])
        val stored = json.decodeFromString<TraktAuthState>(TraktAuthStorage.loadPayload(1).orEmpty())
        assertEquals(state, stored.pendingAuthorizationState)
        assertEquals("access-1", stored.accessToken)
        assertEquals(slotTwoBefore, TraktAuthStorage.loadPayload(2))
    }

    // ---- 3. late writes ----------------------------------------------------------------------

    @Test
    fun aDeviceFlowThatCompletesAfterTheSwitchWritesNothing() = runBlocking {
        fake.reply("/oauth/device/code", 200, """{"device_code":"d","user_code":"U","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":1}""")
        val tokenPoll = fake.hold("/oauth/device/token", 200, tokenJson("late-access-1", "late-refresh-1"))
        fake.reply("/users/settings", 200, settingsJson("late-user-1", "late-slug-1"))
        val storage1 = TraktAuthStorage.loadPayload(1)
        val storage2 = TraktAuthStorage.loadPayload(2)

        // The real flow body, started for slot 1 (the polling delay is its own one second).
        val owner = ownerFor(1)
        val flow = CoroutineScope(Dispatchers.Default).async { callPrivateSuspend("runDeviceFlow", owner) }
        assertTrue(tokenPoll.awaitArrived(), "the token poll never reached the server")
        switchToSlotTwo()
        val atSwitch = seen()
        tokenPoll.release()
        flow.await()
        drain()

        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        assertEquals("user-2", TraktAuthRepository.uiState.value.username)
        assertEquals("Bearer access-2", TraktAuthRepository.credentialForCurrent().credential?.headers?.get("Authorization"))
        assertEquals(storage1, TraktAuthStorage.loadPayload(1))
        assertEquals(storage2, TraktAuthStorage.loadPayload(2))
        assertEquals(atSwitch.ui, TraktAuthRepository.uiState.value)
        assertEquals(emptyList(), fake.requestsTo("/users/settings"), "the late token must not trigger a settings fetch for slot 1")
    }

    @Test
    fun aBrowserCallbackThatCompletesAfterTheSwitchWritesNothing() = runBlocking {
        assumeTrue(TraktAuthRepository.hasRequiredCredentials())
        val exchange = fake.hold("/oauth/token", 200, tokenJson("late-access-1", "late-refresh-1"))
        fake.reply("/users/settings", 200, settingsJson("late-user-1", "late-slug-1"))
        val storage2 = TraktAuthStorage.loadPayload(2)

        val state = checkNotNull(Url(checkNotNull(TraktAuthRepository.onConnectRequested(1))).parameters["state"])
        val storage1 = TraktAuthStorage.loadPayload(1)
        TraktAuthRepository.onAuthCallbackReceived("${TraktConfig.REDIRECT_URI}?code=abc&state=$state")
        assertTrue(exchange.awaitArrived(), "the code exchange never reached the server")
        switchToSlotTwo()
        val atSwitch = seen()
        exchange.release()
        drain()

        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        assertEquals("user-2", TraktAuthRepository.uiState.value.username)
        assertEquals("Bearer access-2", TraktAuthRepository.credentialForCurrent().credential?.headers?.get("Authorization"))
        assertEquals(storage1, TraktAuthStorage.loadPayload(1), "slot 1 storage is what connect left")
        assertEquals(storage2, TraktAuthStorage.loadPayload(2))
        assertEquals(atSwitch.ui, TraktAuthRepository.uiState.value)
        assertEquals(emptyList(), fake.requestsTo("/users/settings"))
    }

    @Test
    fun aDisconnectForSlotOneThatRunsAfterTheSwitchSendsNoRevokeAndWritesNothing() = runBlocking {
        fake.reply("/oauth/revoke", 200, "{}")
        val storage1 = TraktAuthStorage.loadPayload(1)
        val storage2 = TraktAuthStorage.loadPayload(2)
        // onDisconnectRequested(1) captured slot 1's owner and queued `disconnect(owner)` on the
        // repository's scope; the switch lands before the body runs. The scope has no test dispatcher,
        // so the queued body is run here, after the switch, by calling it directly.
        val owner = ownerFor(1)
        switchToSlotTwo()
        val atSwitch = seen()

        callPrivateSuspend("disconnect", owner)

        assertEquals(emptyList(), fake.requests.map { "${it.method} ${it.path}" }, "slot 2's token must not be revoked for slot 1's disconnect")
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        assertEquals("user-2", TraktAuthRepository.uiState.value.username)
        assertEquals("Bearer access-2", TraktAuthRepository.credentialForCurrent().credential?.headers?.get("Authorization"))
        assertEquals(storage1, TraktAuthStorage.loadPayload(1))
        assertEquals(storage2, TraktAuthStorage.loadPayload(2))
        assertEquals(atSwitch.ui, TraktAuthRepository.uiState.value)
    }
}
