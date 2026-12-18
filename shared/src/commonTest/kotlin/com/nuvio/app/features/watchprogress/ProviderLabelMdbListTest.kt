package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.mdblist.MDBLIST_TEST_TIME
import com.nuvio.app.features.mdblist.MdbListItemType
import com.nuvio.app.features.mdblist.MdbListPlayback
import com.nuvio.app.features.mdblist.MdbListScrobbleService
import com.nuvio.app.features.mdblist.MdbListSyncTestHarness
import com.nuvio.app.features.mdblist.MdbListTrackingProgressProvider
import com.nuvio.app.features.mdblist.mdbListTestEpisodeMappings
import com.nuvio.app.features.mdblist.mdbListTestMovie
import com.nuvio.app.features.mdblist.mdbListTestPlayback
import com.nuvio.app.features.tracking.ProviderLabel
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.WatchView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 1, fixes 1 and 2 for MDBList: the removal writes on the scope
 * captured in the requesting owner section, and rows publish only while the scope captured for the
 * loaded slot is current.
 *
 * A real [MdbListTrackingProgressProvider] over [MdbListSyncTestHarness] (fake HTTP engine), wrapped
 * in [GatedProgressProvider] and registered for the test. Profile 1 (account 42) holds movie 1,
 * profile 2 (account 99) holds movie 2.
 */
class ProviderLabelMdbListTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val h = MdbListSyncTestHarness(scope)
    private val rig = ProviderOwnerRig()
    private lateinit var spy: GatedProgressProvider
    private lateinit var real: MdbListTrackingProgressProvider
    private lateinit var original: com.nuvio.app.features.tracking.TrackingProgressProvider

    private fun playbackOf(n: Long) = MdbListPlayback(7L + n, MdbListItemType.MOVIE, mdbListTestMovie(n).media, 40f, MDBLIST_TEST_TIME)

    @BeforeTest
    fun setUp() {
        h.seed(h.snapshot().copy(watched = emptyList(), playback = listOf(playbackOf(1))), profileId = 1)
        h.seed(h.snapshot(accountId = 99).copy(watched = emptyList(), playback = listOf(playbackOf(2))), profileId = 2)
        rig.enter()
        com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered()
        original = checkNotNull(TrackingProviderRegistry.progressProvider(TrackingProviderId.MDBLIST))
        real = MdbListTrackingProgressProvider(
            h.repository, MdbListScrobbleService(h.http.api, h.repository), mdbListTestEpisodeMappings(), h.http.store, h.activeProfile, {},
        )
        spy = GatedProgressProvider(real)
        rig.register(original, spy)
    }

    @AfterTest
    fun tearDown() {
        try {
            spy.gate.complete(Unit)
            rig.exit()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun load(profile: Int) {
        // The profile's scope is selected explicitly: in a fresh JVM nothing else has (test-order independent).
        h.switch(profile, if (profile == 1) 42L else 99L)
        awaitCollectorPublished(profile, "load($profile)")
        assertEquals(1, real.snapshot().entries.size, "the provider holds profile $profile's row: ${h.repository.currentSnapshot()}")
        assertTrue(rig.activate(WatchProgressSource.MDBLIST))
        assertEquals(profile, WatchStateOwner.loadStateForTest().let { (it as com.nuvio.app.features.watchstate.LoadState.Loaded).ref.slot })
    }

    /**
     * BUG-282 (pre-existing, MDBList wave): MdbListSyncRepository's collector clears the published
     * projection and reloads it on every sign-in generation change (a switch's `connected()` or
     * `selectProfile`), and its stale check and clear run outside the repository mutex. A load the test
     * runs itself (`ensureLoaded`) can publish between that check and that clear and be wiped, and the
     * row can be present before the clear lands (O1b 12-18, solo run 1). So the test does not load the
     * repository itself after a switch: it waits until the collector's own load has published the
     * current scope with the row, which comes after the collector's clear. This is that wait, not slack.
     * Fails by [what] after 10 s.
     */
    private suspend fun awaitCollectorPublished(profile: Int, what: String) = withContext(Dispatchers.Default) {
        val start = kotlin.time.TimeSource.Monotonic.markNow()
        while (true) {
            val scope = h.http.store.scope()
            if (h.repository.state.value.scope == scope && real.snapshot().entries.size == 1) return@withContext
            check(start.elapsedNow().inWholeMilliseconds < 10_000) {
                "$what: MDBList's collector never published profile $profile's row on scope $scope: state scope=${h.repository.state.value.scope} snapshot=${h.repository.currentSnapshot()}"
            }
            kotlinx.coroutines.delay(5)
        }
    }

    private fun parentIds(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId }

    private suspend fun awaitView(predicate: (WatchView) -> Boolean): WatchView =
        withContext(Dispatchers.Default) { withTimeout(10_000) { WatchStateOwner.view.first(predicate) } }

    private suspend fun awaitFinished() = withContext(Dispatchers.Default) { withTimeout(10_000) { spy.finished.receive() } }

    private val clearBody = """{"action":"clear","deleted":true}"""

    @Test
    fun anMdbListRemovalRequestedUnderProfile1AndReleasedAfterASwitchSendsNothing() = runTest {
        load(1)
        assertEquals(setOf("tt1"), parentIds())
        // B's snapshot holds the same show, so a send on B's current scope would find a session to clear.
        h.seed(h.snapshot(accountId = 99).copy(watched = emptyList(), playback = listOf(playbackOf(1))), profileId = 2)
        WatchProgressRepository.clearProgress("tt1")
        val label = withContext(Dispatchers.Default) { withTimeout(10_000) { spy.entered.receive() } }
        assertIs<ProviderLabel.MdbListScope>(label)
        assertEquals(1, label.scope.profileId)

        rig.loadOwner(2)
        h.switch(2, 99)
        awaitCollectorPublished(2, "the switch to profile 2 before the release")
        val playbackBefore = h.repository.currentSnapshot()?.playback.orEmpty()
        assertEquals(1, playbackBefore.size, "MDBList now holds profile 2's state")
        h.http.reply(body = clearBody)

        spy.gate.complete(Unit)
        awaitFinished()

        assertEquals(emptyList(), h.http.engine.requests.map { it.path }.filter { "scrobble" in it }, "no clear was sent")
        assertEquals(playbackBefore, h.repository.currentSnapshot()?.playback.orEmpty(), "profile 2's state is unchanged")
    }

    @Test
    fun anMdbListRemovalForTheSameProfileGoesOut() = runTest {
        load(1)
        h.http.reply(body = clearBody)
        WatchProgressRepository.clearProgress("tt1")
        spy.gate.complete(Unit)
        awaitFinished()

        val sent = h.http.engine.requests.map { it.path }
        assertTrue(sent.any { "/scrobble/clear" in it }, "the clear went out: $sent")
    }

    @Test
    fun anMdbListRemovalWithNoLabelSendsNothingInBarrierMode() = runTest {
        // Profile 1's scope is selected explicitly: in a fresh JVM nothing else has (test-order independent).
        h.switch(1, 42)
        h.repository.ensureLoaded()
        val entry = sweepEntry("tt1")
        h.http.reply(body = clearBody)
        real.removeProgress(listOf(entry), null)
        assertTrue(h.http.engine.requests.isEmpty())
    }

    @Test
    fun anMdbListCacheStillOnProfile1PublishesNoRowsUnderProfile2sLoad() = runTest {
        load(1)
        assertEquals(setOf("tt1"), parentIds())

        // The owner loads slot 2 while MDBList's scope is still profile 1's: no label for slot 2.
        rig.loadOwner(2)
        assertTrue(rig.activate(WatchProgressSource.MDBLIST))
        assertEquals(emptySet(), parentIds(), "profile 1's rows are not published under slot 2's load")

        // MDBList moves to profile 2: its change publishes profile 2's rows.
        h.switch(2, 99)
        awaitCollectorPublished(2, "the switch to profile 2")
        assertEquals(1, real.snapshot().entries.size, "the provider now holds profile 2's row: ${h.repository.currentSnapshot()}")
        // The repository's provider-changed collectors were started on the real MDBList instance, not
        // this one, so the publish is asked for the way the coordinator does: activating the same source.
        assertTrue(rig.activate(WatchProgressSource.MDBLIST))
        val view = awaitView { v -> v.progress.entries.any { it.parentMetaId == "tt2" } }
        assertEquals(setOf("tt2"), view.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId })
        assertNotNull(WatchStateOwner.loadedSeq())
    }
}
