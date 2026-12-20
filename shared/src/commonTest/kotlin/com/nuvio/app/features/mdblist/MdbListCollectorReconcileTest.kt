package com.nuvio.app.features.mdblist

import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O3a-mdb-min F2 (BUG-282, spec revision 3, section 4): the sync collector clears a stale
 * publication and reloads under the repository mutex, so its clear cannot interleave with a load,
 * a refresh or a commit. The raw state keeps the old scope while an in-flight refresh holds the
 * mutex (C-5); nothing reads it unfiltered.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MdbListCollectorReconcileTest {
    /**
     * (a) With a refresh held at its remote call, a profile switch leaves the raw state on the old
     * scope until the refresh ends; the collector then publishes the new profile's snapshot. The test
     * loads nothing itself after the switch, so only the collector's own load can publish it.
     */
    @Test
    fun aSwitchDuringAHeldRefreshKeepsTheOldScopeUntilItEndsThenPublishesTheNewOne() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed()
        h.seed(h.snapshot(accountId = 99), profileId = 2)
        h.repository.ensureLoaded()
        val old = h.repository.currentScope()
        val release = CompletableDeferred<Unit>()
        h.remote.beforeActivities = { release.await() }
        val refresh = async { h.repository.refresh(TrackingRefreshIntent.USER_INITIATED) }
        runCurrent()
        assertTrue(h.repository.state.value.isLoading, "the refresh is not held at its remote call")

        h.switch(2, 99)
        runCurrent()
        assertEquals(old, h.repository.state.value.scope, "the collector cleared while the refresh held the mutex")

        release.complete(Unit)
        expectMdbListFailure<CancellationException> { refresh.await() }
        runCurrent()
        val current = h.http.store.scope()
        assertEquals(current, h.repository.state.value.scope, "the collector never published the new scope")
        assertEquals(current, h.repository.progressState.value.scope)
        assertEquals(99L, h.repository.currentSnapshot()?.accountId)
    }

    /** (b) A switch to a profile with no MDBList sign-in ends with nothing published. */
    @Test
    fun aSwitchToAnUnauthenticatedProfileEndsCleared() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed()
        h.repository.ensureLoaded()
        h.switch(2)
        runCurrent()
        assertNull(h.repository.state.value.scope)
        assertNull(h.repository.progressState.value.scope)
        assertNull(h.repository.currentSnapshot())
    }

    /**
     * (c) The stale clear on its own: the new profile holds tokens but no user record, so the load
     * returns before it publishes anything (`authorization.user?.id ?: return null`). Only the
     * collector's explicit clear removes the old profile's rows.
     */
    @Test
    fun aSwitchToAProfileWithTokensButNoUserClearsTheOldPublication() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed()
        h.repository.ensureLoaded()
        h.http.persistence.write(
            2,
            Json.encodeToString(MdbListStoredAuth(tokens = MdbListTokens("access-test", "refresh-test", h.http.now + 120_000L))),
        )
        h.activeProfile.value = 2
        h.http.store.selectProfile(2)
        assertTrue(h.http.store.state.value.isAuthenticated && h.http.store.state.value.user == null, "the fixture is not tokens-without-user")
        runCurrent()
        assertNull(h.repository.state.value.scope, "the old scope's state is still published")
        assertNull(h.repository.progressState.value.scope, "the old scope's projection is still published")
    }
}
