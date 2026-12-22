@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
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
import com.nuvio.app.features.trakt.TraktCredentialSync
import com.nuvio.app.features.trakt.TraktHeadersRefused
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopStorage
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1a code round 6 (design note r6-fix-design.md, Revision 2), the jvmTest half: finding 4
 * (admission and capture are one section), finding 3 / R6 (header lookup), R8 (a flow's own
 * send), R7 (device-flow cancel), finding 2 / R3 (invalidation and the remote-delete predicate),
 * and a flow's own follow-up across its own generation bump (`establish`).
 *
 * Owners are the private `FlowOwner` captured by `admitOwner`; the tests take them and call the
 * private flow bodies through reflection (no production change), the way [TraktActionGuardTest]
 * does. No token value is ever printed: tokens are compared with `==` into a Boolean.
 *
 * Not observable in jvmTest (no seam, none added): the Supabase RPCs of [TraktCredentialSync]. It
 * returns before the predicate when the Nuvio account is not signed in, which is every JVM test, so
 * "no sync_delete_provider_credentials sent" cannot be asserted. The owner predicate those calls
 * carry (`owns(owner, ...)`) IS asserted directly through reflection, see
 * [anInvalidationThenAReconnectByTheSameAccountEndsTheClearedSignInsOwnership].
 */
class TraktFlowOwnerRound6Test {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource
    private val otherAccount = AccountKey.Account("user-other")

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

    private val deviceCodeJson =
        """{"device_code":"d","user_code":"UC","verification_url":"https://trakt.tv/activate","expires_in":600,"interval":1}"""

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktFlowOwnerRound6Test")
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
            // Cancels a device flow still polling, then lets parked answers return.
            TraktAuthRepository.clearLocalState()
            fake.releaseAll()
            drainTraktAuthLaunches()
            OwnerFixture.exit(slot = 1)
            TraktPendingScrobbleStopStorage.clear(1)
            TraktPendingScrobbleStopStorage.clear(2)
        } finally {
            try {
                PersistedSignInKeys.blank("TraktFlowOwnerRound6Test")
            } finally {
                fake.close()
            }
        }
    }

    // ---- steps -------------------------------------------------------------------------------

    private fun signInThroughFanOut(slot: Int, state: TraktAuthState) {
        TraktAuthStorage.savePayload(slot, payload(state))
        CredentialContext.during(slot) { TraktAuthRepository.onProfileChanged(slot, it) }
        assertEquals(state.userSlug, TraktAuthRepository.currentAccountSlug())
        drainTraktAuthLaunches()
        fake.requests.clear()
    }

    private fun loadBlankSlotOne() {
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertFalse(TraktAuthRepository.isAuthenticated.value)
        drainTraktAuthLaunches()
        fake.requests.clear()
    }

    private fun wipe() {
        TraktAuthRepository.clearLocalState()
        TraktAuthStorage.savePayload(1, "")
    }

    private fun signInY(): String {
        val y = payload(state("access-y", "refresh-y", "slug-y", expired = false))
        TraktAuthStorage.savePayload(1, y)
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-y", TraktAuthRepository.currentAccountSlug(), "Y was not loaded through the store")
        return y
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    private fun switchTo(slot: Int, open: BarrierState) {
        IdentityRuntime.activeSlot = { slot }
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        CredentialContext.during(slot) { TraktAuthRepository.onProfileChanged(slot, it) }
        IdentityRuntime.setForTest(open)
    }

    private fun paths(): List<String> = fake.requests.map { it.path }

    private fun needCredentials() = assumeTrue(TraktAuthRepository.hasRequiredCredentials())

    private fun <T> capturingLogs(block: () -> T): Pair<T, List<String>> {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                lines += message
            }
        }
        val before = Logger.config.logWriterList
        Logger.addLogWriter(writer)
        try {
            return block() to lines.toList()
        } finally {
            Logger.setLogWriters(before)
        }
    }

    // ---- reflection seams (no production change) --------------------------------------------

    private fun field(name: String): java.lang.reflect.Field =
        TraktAuthRepository::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun generation(): Long = field("profileGeneration").getLong(TraktAuthRepository)

    private fun deviceFlowJob(): Job? = field("deviceFlowJob").get(TraktAuthRepository) as Job?

    private fun deviceFlowOwner(): Any? = field("deviceFlowOwner").get(TraktAuthRepository)

    /** The owner `admitOwner` captures, null when the admission refuses. */
    private fun admitOwner(slot: Int): Any? = TraktAuthRepository::class.java.declaredMethods
        .single { it.name == "admitOwner" }
        .apply { isAccessible = true }
        .invoke(TraktAuthRepository, slot)

    private fun owns(owner: Any, site: String): Boolean = TraktAuthRepository::class.java.declaredMethods
        .single { it.name == "owns" }
        .apply { isAccessible = true }
        .invoke(TraktAuthRepository, owner, site) as Boolean

    /** Calls the private suspend function [name] whose first parameter is the private FlowOwner. */
    private suspend fun callWithOwner(name: String, owner: Any): Any? {
        val method = TraktAuthRepository::class.java.declaredMethods
            .single { it.name == name && it.parameterCount == 2 && it.parameterTypes[0].simpleName == "FlowOwner" }
            .apply { isAccessible = true }
        return suspendCoroutineUninterceptedOrReturn { continuation ->
            try {
                method.invoke(TraktAuthRepository, owner, continuation)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }

    private fun scopeOnDefault() = CoroutineScope(Dispatchers.Default)

    // ---- 2. finding 4: admission and capture are one section --------------------------------

    @Test
    fun aDisconnectAdmittedForOneSignInThenSuperseededOnTheSameSlotSendsAndWritesNothing() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val ownerX = checkNotNull(admitOwner(1)) { "admission refused while open" }
        wipe()
        val y = signInY()
        val yStops = "y-pending-stops-marker"
        TraktPendingScrobbleStopStorage.save(1, yStops)

        val (_, logs) = capturingLogs { runBlocking { withTimeout(30_000) { callWithOwner("disconnect", ownerX) } } }
        drainTraktAuthLaunches()

        assertEquals(emptyList(), paths(), "no revoke, no other request, for a superseded owner")
        assertEquals(y, TraktAuthStorage.loadPayload(1), "Y's stored payload moved")
        assertEquals(yStops, TraktPendingScrobbleStopStorage.load(1), "Y's pending stops were cleared")
        assertEquals("slug-y", TraktAuthRepository.currentAccountSlug())
        assertTrue(TraktAuthRepository.isAuthenticated.value)
        assertTrue(logs.any { it.contains("site=disconnect") && it.contains("why=NewSignIn") }, "the drop was not logged with why=NewSignIn: ${logs.filter { it.contains("dropped") }}")
    }

    @Test
    fun aDisconnectAdmittedForOneAccountThenAnotherAccountOnTheSameSlotSendsAndWritesNothing() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val before = TraktAuthStorage.loadPayload(1)
        val ownerX = checkNotNull(admitOwner(1))
        // The Nuvio account behind the barrier changes while the store still holds X on slot 1.
        val snapshot = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(snapshot.copy(latestAccount = otherAccount))

        val (_, logs) = capturingLogs { runBlocking { withTimeout(30_000) { callWithOwner("disconnect", ownerX) } } }
        drainTraktAuthLaunches()
        IdentityRuntime.setForTest(snapshot)

        assertEquals(emptyList(), paths(), "no revoke for another account's session")
        assertEquals(before, TraktAuthStorage.loadPayload(1))
        assertTrue(TraktAuthRepository.isAuthenticated.value)
        assertTrue(logs.any { it.contains("site=disconnect") && it.contains("why=OtherAccount") }, "the drop was not logged with why=OtherAccount")
    }

    @Test
    fun aRefusedAdmissionCapturesNoOwnerAndTheActionsDoNothing() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val before = TraktAuthStorage.loadPayload(1)
        closedByAuthWindow()

        assertNull(admitOwner(1), "a Closed window admits no owner")
        TraktAuthRepository.onDisconnectRequested(1)
        TraktAuthRepository.onStartDeviceFlow(1)
        assertNull(TraktAuthRepository.onConnectRequested(1))
        TraktAuthRepository.onCancelDeviceFlow(1)
        drainTraktAuthLaunches()

        assertNull(deviceFlowOwner(), "a refused start must capture no device-flow owner")
        assertNull(deviceFlowJob(), "a refused start must launch no device flow")
        assertEquals(emptyList(), paths())
        assertEquals(before, TraktAuthStorage.loadPayload(1))
        assertTrue(TraktAuthRepository.isAuthenticated.value)
    }

    @Test
    fun aSlotThatIsNotTheActiveOneAdmitsNoOwnerEither() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        val before = TraktAuthStorage.loadPayload(1)

        assertNull(admitOwner(2), "slot 2 is not the active slot")
        TraktAuthRepository.onDisconnectRequested(2)
        TraktAuthRepository.onStartDeviceFlow(2)
        drainTraktAuthLaunches()

        assertNull(deviceFlowOwner())
        assertEquals(emptyList(), paths())
        assertEquals(before, TraktAuthStorage.loadPayload(1))
        assertNotNull(admitOwner(1), "control: the active, open slot does admit")
    }

    // ---- 3. finding 3 / R6: a header lookup never carries another slot's token ---------------

    @Test
    fun aLookupWaitingOnTheRefreshMutexNeverReturnsTheTokenOfTheSlotThatIsHeldAfterASwitch() {
        needCredentials()
        TraktAuthStorage.savePayload(2, payload(state("access-b", "refresh-b", "slug-b", expired = false)))
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val open = IdentityRuntime.snapshot()
        val refresh = fake.hold("/oauth/token", 500, "{}")

        val outcome: Result<Map<String, String>?> = runBlocking {
            val a = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { TraktAuthRepository.credentialForSlot(1).credential?.headers }
            assertTrue(refresh.awaitArrived(), "A's refresh never reached the server")
            // B is parked on the refresh mutex that A's in-flight refresh holds: no timing involved.
            val b = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { TraktAuthRepository.credentialForSlot(1).orThrow()?.headers }
            }
            assertFalse(b.isCompleted, "the second lookup must be waiting on the mutex")
            switchTo(2, open)
            assertEquals("slug-b", TraktAuthRepository.currentAccountSlug(), "slot 2's fresh sign-in is held")
            refresh.release()
            withTimeout(30_000) { a.await() }
            withTimeout(30_000) { b.await() }
        }
        drainTraktAuthLaunches()

        val leakedB = outcome.getOrNull()?.get("Authorization") == "Bearer access-b"
        assertFalse(leakedB, "slot 1's lookup returned headers built from slot 2's token")
        assertTrue(
            outcome.exceptionOrNull() is TraktHeadersRefused || outcome.getOrNull() == null,
            "slot 1's lookup must be refused or empty",
        )
        assertEquals(listOf("/oauth/token"), paths(), "only A's own refresh went out")
    }

    @Test
    fun aLookupForTheHeldSlotWithAFreshTokenIsKeptWhileALoadIsRefused() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        closedByAuthWindow()

        val headers = runBlocking { withTimeout(30_000) { TraktAuthRepository.credentialForSlot(1).orThrow()?.headers } }
        val refusedForOther = runBlocking { withTimeout(30_000) { runCatching { TraktAuthRepository.credentialForSlot(2).orThrow()?.headers } } }

        assertTrue(headers?.get("Authorization") == "Bearer access-x", "the held slot's fresh token must still be served")
        assertTrue(refusedForOther.exceptionOrNull() is TraktHeadersRefused, "a slot that is not held is refused, not served from the held one")
        assertEquals(emptyList(), paths())
    }

    // ---- 4. R8: a flow's own send carries only its own sign-in --------------------------------

    @Test
    fun aUserSettingsFetchOfAnOwnerThatWasReloadedSendsNothing() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = false))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        val ownerX = checkNotNull(admitOwner(1))
        // Control: the owner that still holds the sign-in does send.
        val control = runBlocking { withTimeout(30_000) { callWithOwner("refreshUserSettings", ownerX) } }
        assertEquals("user-slug-x", control)
        assertEquals(listOf("/users/settings"), paths())
        fake.requests.clear()

        // A same-slot reload: a new sign-in, a new generation.
        val generationBefore = generation()
        val y = payload(state("access-y", "refresh-y", "slug-y", expired = false))
        TraktAuthStorage.savePayload(1, y)
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertTrue(generation() > generationBefore, "the reload must bump the generation")
        assertEquals("slug-y", TraktAuthRepository.currentAccountSlug())

        val result = runBlocking { withTimeout(30_000) { callWithOwner("refreshUserSettings", ownerX) } }
        drainTraktAuthLaunches()

        assertNull(result)
        assertEquals(emptyList(), fake.requestsTo("/users/settings"), "a settings GET went out with the new sign-in's token")
        assertEquals(emptyList(), paths())
        assertEquals(y, TraktAuthStorage.loadPayload(1))
    }

    // ---- 5. R7: a device-flow cancel stops only its own owner's flow --------------------------

    @Test
    fun aCancelFromAnotherAccountsOwnerDoesNotStopTheRunningFlowAndTheOwnersOwnCancelDoes() {
        needCredentials()
        loadBlankSlotOne()
        fake.reply("/oauth/device/code", 200, deviceCodeJson)
        val poll = fake.hold("/oauth/device/token", 400, "{}")
        TraktAuthRepository.onStartDeviceFlow(1)
        assertTrue(poll.awaitArrived(), "the device flow never polled")
        val job = checkNotNull(deviceFlowJob())
        assertTrue(job.isActive)
        assertEquals("UC", TraktAuthRepository.uiState.value.deviceUserCode)

        // Another account's session on the same slot asks to cancel: its owner is not the flow's.
        val snapshot = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(snapshot.copy(latestAccount = otherAccount))
        assertNotNull(admitOwner(1), "control: the cancel is admitted, so only the owner rule can stop it")
        TraktAuthRepository.onCancelDeviceFlow(1)
        IdentityRuntime.setForTest(snapshot)

        assertTrue(job.isActive, "another owner's cancel stopped the flow")
        assertEquals("UC", TraktAuthRepository.uiState.value.deviceUserCode)
        assertTrue(deviceFlowJob() === job)

        TraktAuthRepository.onCancelDeviceFlow(1)

        assertTrue(job.isCancelled, "the owner's own cancel must stop its flow")
        assertNull(deviceFlowJob())
        assertNull(deviceFlowOwner())
        assertNull(TraktAuthRepository.uiState.value.deviceUserCode)
    }

    // ---- 6. finding 2: owner-checked remote delete and invalidation ---------------------------

    @Test
    fun theRemoteDeleteWithAFalsePredicateReturnsFalse() {
        // Predicate wiring only: the RPC cannot be faked here (see the class note), and with no
        // Nuvio account signed in the call returns before it asks. Both give false.
        var asked = 0
        val result = runBlocking { TraktCredentialSync.deleteRemote(1) { asked++; false } }
        assertFalse(result)
        assertEquals(emptyList(), paths())
        assertTrue(asked <= 1)
    }

    @Test
    fun anInvalidationThenAReconnectByTheSameAccountEndsTheClearedSignInsOwnership() {
        needCredentials()
        signInThroughFanOut(1, state("access-x", "refresh-x", "slug-x", expired = true))
        val ownerX = checkNotNull(admitOwner(1))
        assertTrue(owns(ownerX, "test"), "control: X's owner holds before the refresh")
        val generationBefore = generation()
        fake.reply("/oauth/token", 400, "{}")

        val headers = runBlocking { withTimeout(30_000) { TraktAuthRepository.credentialForSlot(1).credential?.headers } }
        drainTraktAuthLaunches()

        assertNull(headers, "a rejected refresh answers no headers")
        assertFalse(TraktAuthRepository.isAuthenticated.value, "the rejected refresh clears the store")
        assertTrue(generation() > generationBefore, "the invalidation is a new sign-in state: the generation moves")
        assertFalse(owns(ownerX, "test"), "the owner captured before the invalidation must be dropped")
        // The owner the invalidation hands to its remote delete is the cleared state's.
        val cleared = checkNotNull(admitOwner(1))
        assertTrue(owns(cleared, "test"), "control: the cleared state's own owner holds")
        val generationCleared = generation()

        // The same account reconnects on the same slot through a device flow.
        fake.reply("/oauth/device/code", 200, deviceCodeJson)
        fake.reply("/oauth/device/token", 200, tokenJson("access-x2", "refresh-x2"))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        TraktAuthRepository.onStartDeviceFlow(1)
        drainTraktAuthLaunches()

        assertTrue(TraktAuthRepository.isAuthenticated.value, "the reconnect installed its token")
        assertTrue(generation() > generationCleared, "the token install bumps the generation")
        assertFalse(owns(cleared, "test"), "the remote delete's predicate must be false after the reconnect")
    }

    // ---- addition: a flow's own follow-up across its own bump ---------------------------------

    @Test
    fun aDeviceSignInsOwnUsernameFetchLandsButAnOlderOwnersFollowUpsAreDropped() {
        needCredentials()
        loadBlankSlotOne()
        fake.reply("/oauth/device/code", 200, deviceCodeJson)
        fake.reply("/oauth/device/token", 200, tokenJson("access-x", "refresh-x"))
        fake.reply("/users/settings", 200, settingsJson("slug-x"))
        // Taken before the completion, for the same slot: an older flow's owner.
        val older = checkNotNull(admitOwner(1))
        val generationBefore = generation()

        TraktAuthRepository.onStartDeviceFlow(1)
        drainTraktAuthLaunches()

        assertEquals(listOf("/oauth/device/code", "/oauth/device/token", "/users/settings"), paths())
        assertTrue(generation() > generationBefore, "the deviceToken install bumps the generation")
        assertTrue(TraktAuthRepository.isAuthenticated.value)
        assertEquals("user-slug-x", TraktAuthRepository.uiState.value.username, "the flow's own username fetch must land")
        assertEquals("slug-x", TraktAuthRepository.currentAccountSlug())
        val stored = TraktAuthStorage.loadPayload(1).orEmpty()
        assertTrue(stored.contains("user-slug-x"), "the username must reach storage")

        fake.requests.clear()
        val settings = runBlocking { withTimeout(30_000) { callWithOwner("refreshUserSettings", older) } }
        runBlocking { withTimeout(30_000) { callWithOwner("disconnect", older) } }
        drainTraktAuthLaunches()

        assertNull(settings, "the older owner's settings fetch must report nothing")
        assertEquals(emptyList(), paths(), "the older owner sends no settings GET and no revoke")
        assertEquals(stored, TraktAuthStorage.loadPayload(1), "the older owner's disconnect moved the new sign-in")
        assertTrue(TraktAuthRepository.isAuthenticated.value)
    }
}
