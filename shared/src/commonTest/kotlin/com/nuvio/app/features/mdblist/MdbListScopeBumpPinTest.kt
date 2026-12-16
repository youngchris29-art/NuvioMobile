package com.nuvio.app.features.mdblist

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * O1a r6 (R4): the controller derives the scope a store call produces instead of re-reading it
 * (`requestedScope.copy(generation = requestedScope.generation + 1)` in connect, `scope.copy(...)`
 * in resumePolling's Authorized branch, cancel and disconnect). That is only right while each
 * mutation advances the generation by exactly one. These pins fail the day a port changes that.
 *
 * Production lines: MdbListAuthStore.kt `saveSession` / `authorize` / `cancelSession`
 * (`mutate(scope, advanceGeneration = true)`, and the `+ 1` in `mutate`); MdbListAccountController.kt
 * `connect` (`val polled = ... generation + 1`), `cancel` (`val cancelled = ...`), `resumePolling`
 * Authorized branch.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MdbListScopeBumpPinTest {
    private val session = MdbListDeviceSession(
        userCode = "ABCD-EFGH",
        verificationUri = "https://mdblist.com/oauth/device/",
        verificationUriComplete = "https://mdblist.com/oauth/device/?user_code=ABCD-EFGH",
        expiresAtEpochMs = Long.MAX_VALUE,
        intervalSeconds = 5,
        nextPollAtEpochMs = 0L,
    )

    private val started = mutableListOf<MdbListAccountController>()

    private fun TestScope.controller(h: MdbListTestHarness, onApproved: (MdbListAuthScope) -> Unit = {}): MdbListAccountController {
        val controller = MdbListAccountController(h.auth, h.store, backgroundScope, { onApproved(it) }, { h.now })
        started += controller
        return controller
    }

    /** Stops every controller a test started, so no poll job outlives its test. */
    @AfterTest
    fun stopControllers() {
        started.forEach { it.stopPolling() }
        started.clear()
    }

    @Test
    fun saveSessionAdvancesTheGenerationByExactlyOne() {
        val store = MdbListAuthStore(MdbListTestPersistence(), 1)
        val scope = store.scope()
        assertTrue(store.saveSession(session, "device-secret", scope))
        assertEquals(scope.copy(generation = scope.generation + 1), store.scope())
    }

    @Test
    fun authorizeAdvancesTheGenerationByExactlyOne() {
        val store = MdbListAuthStore(MdbListTestPersistence(), 1)
        val scope = store.scope()
        assertTrue(store.authorize(MdbListTokens("access", "refresh", Long.MAX_VALUE), scope))
        assertEquals(scope.copy(generation = scope.generation + 1), store.scope())
    }

    @Test
    fun cancelSessionAdvancesTheGenerationByExactlyOne() {
        val store = MdbListAuthStore(MdbListTestPersistence(), 1)
        assertTrue(store.saveSession(session, "device-secret", store.scope()))
        val scope = store.scope()
        assertTrue(store.cancelSession(scope = scope))
        assertEquals(scope.copy(generation = scope.generation + 1), store.scope())
    }

    @Test
    fun connectEndsWithPollingRunningOnTheScopeTheStartProduced() = runTest {
        val h = MdbListTestHarness()
        val controller = controller(h)
        val s = h.store.scope()
        h.reply(body = MdbListTestHarness.DEVICE_RESPONSE)

        assertNotNull(controller.connect(s))
        runCurrent()

        val expected = s.copy(generation = s.generation + 1)
        assertEquals(expected, h.store.scope())
        assertEquals(expected, controller.status.value.scope)
        // Polling runs on that scope: it passes the store's scope check and reaches the token endpoint.
        h.reply(body = MdbListTestHarness.TOKEN_RESPONSE)
        h.now += 5_000
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, h.engine.requests.size)
        assertTrue(h.store.state.value.isAuthenticated)
    }

    @Test
    fun authorizedPollPublishesTheScopeAuthorizeProduced() = runTest {
        val h = MdbListTestHarness()
        var approved: MdbListAuthScope? = null
        val controller = controller(h) { approved = it }
        val s = h.store.scope()
        h.reply(body = MdbListTestHarness.DEVICE_RESPONSE)
        controller.connect(s)
        runCurrent()
        val polled = h.store.scope()
        h.reply(body = MdbListTestHarness.TOKEN_RESPONSE)
        h.now += 5_000
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(polled.copy(generation = polled.generation + 1), approved)
        assertEquals(h.store.scope(), approved)
    }

    @Test
    fun cancelOfAStaleScopeDoesNotClearTheCurrentProfilesSession() = runTest {
        val h = MdbListTestHarness()
        val controller = controller(h)
        val stale = h.store.scope()
        h.store.selectProfile(2)
        h.pending()
        val current = h.store.scope()
        assertNotNull(h.store.state.value.session)

        var refused = false
        try {
            controller.cancel(stale)
        } catch (_: CancellationException) {
            refused = true
        }

        assertTrue(refused)
        assertNotNull(h.store.state.value.session)
        assertEquals(current, h.store.scope())
        assertFalse(h.store.deviceCode(current) == null)
    }
}
