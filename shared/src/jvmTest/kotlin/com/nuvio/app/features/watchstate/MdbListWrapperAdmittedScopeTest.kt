package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.mdblist.MdbListAccountController
import com.nuvio.app.features.mdblist.MdbListApiClient
import com.nuvio.app.features.mdblist.MdbListAuthRepository
import com.nuvio.app.features.mdblist.MdbListAuthScope
import com.nuvio.app.features.mdblist.MdbListConfiguration
import com.nuvio.app.features.mdblist.MdbListHttpClient
import com.nuvio.app.features.mdblist.MdbListHttpRequest
import com.nuvio.app.features.mdblist.MdbListHttpResponse
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTestEngine
import com.nuvio.app.features.mdblist.MdbListTestHarness
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.mdblist.connectChecked
import com.nuvio.app.features.mdblist.disconnectChecked
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
 * O1a r6 finding 5: the account wrappers act on the scope their admission captured, not on
 * whichever profile the store holds when the controller runs.
 *
 * The controller and API client under test are built here over [MdbListTracker.store] and a fake
 * engine (the tracker's own network engine has no JVM actual), so a request can be held in flight
 * while the store is switched to slot 2. The wrappers admit through the real [MdbListTracker.admitScope].
 *
 * Production lines: MdbListAccountControllerBridging.kt `connectChecked`, `disconnectChecked`
 * (`MdbListTracker.admitScope() ?: throw ...` passed into `connect(scope)` / `disconnect(scope)`);
 * MdbListAccountController.kt `connect` (`store.checkScope(requestedScope)`, `startDeviceAuthorization(requestedScope)`),
 * `disconnect` (`store.checkScope(scope)`), `cancel` / `resumePolling` (`store.checkScope(scope)`);
 * MdbListAuthRepository.kt `oauth` (`checkScope = { store.checkScope(scope) }`); MdbListApiClient.kt
 * `refreshUser(scope)`.
 */
class MdbListWrapperAdmittedScopeTest {
    private val store get() = MdbListTracker.store
    private val engine = MdbListTestEngine()
    private val job = Job()
    private val configuration = MdbListConfiguration("public-client", "test")
    private val http = MdbListHttpClient(engine, { 1_700_000_000_000L }, { })
    private val auth = MdbListAuthRepository(http, configuration, store) { 1_700_000_000_000L }
    private val controller = MdbListAccountController(auth, store, CoroutineScope(job), {}, { 1_700_000_000_000L })

    private fun stored(access: String, refresh: String): String =
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, refresh, Long.MAX_VALUE)))

    private var slot2Persisted: String? = null

    @BeforeTest
    fun enter() {
        // O1b isolation (addendum 3, C2), before the first profile select: no owner job of an earlier
        // class still runs, and the requested source is the default (TRAKT).
        resetOwnerJobsForTest()
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings("MdbListWrapperAdmittedScopeTest")
        PersistedSignInKeys.blank("MdbListWrapperAdmittedScopeTest")
        OwnerFixture.enter(slot = 1)
        PlatformMdbListAuthPersistence.write(1, null)
        PlatformMdbListAuthPersistence.write(2, stored("access-2", "refresh-2"))
        MdbListTracker.clearLocalState()
        MdbListTracker.ensureLoaded(1)
        store.reloadCurrentProfile()
        assertEquals(1, store.scope().profileId)
        assertNull(store.authorization())
        slot2Persisted = PlatformMdbListAuthPersistence.read(2)
    }

    @AfterTest
    fun leave() {
        try {
            job.cancel()
            OwnerFixture.exit(slot = 1)
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            PersistedSignInKeys.blank("MdbListWrapperAdmittedScopeTest")
        }
    }

    /** The runtime moves to slot 2 and the store follows, as a profile switch does. */
    private fun switchToSlotTwo() {
        IdentityRuntime.activeSlot = { 2 }
        store.selectProfile(2)
        assertEquals(2, store.scope().profileId)
    }

    private fun slotTwoUntouched() {
        assertEquals(2, store.scope().profileId)
        assertEquals(true, store.authorization()?.tokens?.accessToken == "access-2")
        assertNull(store.state.value.session)
        assertEquals(slot2Persisted, PlatformMdbListAuthPersistence.read(2))
    }

    /** True when any held request names slot 2: its limit key, its token, or its refresh token. */
    private fun anyRequestCarriesSlotTwo(): Boolean = engine.requests.any { it.carriesSlotTwo() }

    private fun MdbListHttpRequest.carriesSlotTwo(): Boolean =
        limitKey.endsWith(":2") || accessToken == "access-2" || form?.get("token") == "refresh-2" ||
            form?.get("refresh_token") == "refresh-2"

    private fun deviceReply() { engine.responses += MdbListHttpResponse(200, MdbListTestHarness.DEVICE_RESPONSE, emptyMap()) }

    @Test
    fun controlConnectCheckedWithoutASwitchStartsTheSignInForSlotOne() = runBlocking {
        deviceReply()
        assertNotNull(controller.connectChecked())
        assertTrue(engine.requests.isNotEmpty())
        assertTrue(engine.requests.all { it.limitKey == "oauth:1" })
        assertEquals(1, store.scope().profileId)
        Unit
    }

    @Test
    fun connectCheckedSwitchedToSlotTwoMidRequestFailsAndNeverTouchesSlotTwo() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        engine.intercept = { reached.complete(Unit); release.await() }
        deviceReply()

        val call = async { runCatching { controller.connectChecked() } }
        reached.await()
        switchToSlotTwo()
        release.complete(Unit)
        val outcome = call.await()

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        slotTwoUntouched()
        assertFalse(anyRequestCarriesSlotTwo())
        assertTrue(engine.requests.all { it.limitKey == "oauth:1" })
        assertNull(PlatformMdbListAuthPersistence.read(1))
    }

    @Test
    fun disconnectCheckedAdmittedForSlotOneThenSwitchedBeforeTheControllerActsNeverTouchesSlotTwo() = runBlocking {
        // A connect holds the controller's action lock while its request is in flight; the
        // disconnect is admitted for slot 1 and waits behind it, the switch lands, the connect fails.
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        engine.intercept = { reached.complete(Unit); release.await() }
        deviceReply()
        val connect = async { runCatching { controller.connectChecked() } }
        reached.await()
        val disconnect = async { runCatching { controller.disconnectChecked() } }
        yield()
        switchToSlotTwo()
        release.complete(Unit)

        assertTrue(connect.await().exceptionOrNull() is CancellationException)
        assertTrue(disconnect.await().exceptionOrNull() is CancellationException)

        slotTwoUntouched()
        assertFalse(anyRequestCarriesSlotTwo())
        assertTrue(engine.requests.none { it.path == "/oauth/revoke_token/" })
    }

    @Test
    fun cancelAndResumePollingOfTheAdmittedScopeAreRefusedAfterTheSwitch() {
        val admitted: MdbListAuthScope = checkNotNull(MdbListTracker.admitScope())
        switchToSlotTwo()

        assertTrue(runCatching { controller.cancel(admitted) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { controller.resumePolling(admitted) }.exceptionOrNull() is CancellationException)

        slotTwoUntouched()
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun refreshUserOfTheAdmittedScopeFailsAfterASwitchMidRequestAndNeverSendsSlotTwosToken() = runBlocking {
        // The wrapper (`refreshUserChecked`) passes `admitScope()` to `api.refreshUser`; the tracker's
        // own api has no JVM engine, so the same call is made on an API client over the fake engine.
        PlatformMdbListAuthPersistence.write(1, stored("access-1", "refresh-1"))
        store.reloadCurrentProfile()
        slot2Persisted = PlatformMdbListAuthPersistence.read(2)
        val api = MdbListApiClient(http, auth, store)
        val admitted: MdbListAuthScope = checkNotNull(MdbListTracker.admitScope())
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        engine.intercept = { reached.complete(Unit); release.await() }
        engine.responses += MdbListHttpResponse(200, """{"id":5,"username":"slot-one"}""", emptyMap())

        val call = async { runCatching { api.refreshUser(admitted) } }
        reached.await()
        switchToSlotTwo()
        release.complete(Unit)

        assertTrue(call.await().exceptionOrNull() is CancellationException)
        assertEquals(1, engine.requests.size)
        assertEquals(true, engine.requests.single().accessToken == "access-1")
        assertFalse(anyRequestCarriesSlotTwo())
        assertNull(store.state.value.user)
        slotTwoUntouched()
    }
}
