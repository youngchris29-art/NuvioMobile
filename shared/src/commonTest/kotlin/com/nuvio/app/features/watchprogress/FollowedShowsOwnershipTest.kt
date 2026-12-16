package com.nuvio.app.features.watchprogress

import com.nuvio.app.testing.withLockDiagnosis
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 2 finding 2: the two collectors in WatchProgressRepository's init
 * (an inactive provider's `changes`, and `TrackingProviderRegistry.connectedProviderIds`) recompute
 * `followedShows` inside an owner section bound to the current load, so a copy taken for one load
 * cannot publish after the next one installs; `publishFollowedShows` itself is guarded, and the
 * owned clear empties the list.
 *
 * Trakt is the inactive provider (the fixture's source is NUVIO_SYNC). A fake auth provider for
 * Trakt stands in for the sign-in: its flag decides whether Trakt's seeded rows may join
 * `followedShows`, and flipping it is the `connectedProviderIds` change. Every assertion waits on the
 * `followedShows` flow itself, never on a delay. Without the section wrapper in
 * `publishFollowedShowsFromCollector`, strict mode throws "unowned write site=followedShows" inside the
 * collector, `followedShows` is never updated, and the waits below time out.
 */
class FollowedShowsOwnershipTest {
    private class FakeTraktAuth(initial: Boolean) : TrackingAuthProvider {
        val flag = MutableStateFlow(initial)
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = flag
        override fun ensureLoaded() = Unit
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    // Unique per test run: a StateFlow collector skips a value equal to the last one it saw, so a seed repeated
    // after a reset the collector missed would never be delivered (the equality gap) and the wait would time out.
    private val nonce = "fso${nextNonce++}"

    private var originalAuth: TrackingAuthProvider? = null
    private var rig: ProviderOwnerRig? = null
    private var barrierFixture = false
    private var slotForExit = 1

    private fun series(show: String, updated: Long = 1_000L) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = show,
        parentMetaType = "series",
        videoId = "$show:1:1",
        title = show,
        seasonNumber = 1,
        episodeNumber = 1,
        lastPositionMs = 10_000L,
        durationMs = 100_000L,
        lastUpdatedEpochMs = updated,
    )

    private fun installTraktAuth(fake: FakeTraktAuth) {
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(fake)
    }

    private fun shows(): Set<String> = WatchProgressRepository.followedShows.value.mapTo(mutableSetOf()) { it.parentMetaId }

    private suspend fun awaitShows(predicate: (Set<String>) -> Boolean): Set<String> = withContext(Dispatchers.Default) {
        withLockDiagnosis {
            withTimeout(10_000) {
                WatchProgressRepository.followedShows.first { list -> predicate(list.mapTo(mutableSetOf()) { it.parentMetaId }) }
                    .mapTo(mutableSetOf()) { it.parentMetaId }
            }
        }
    }

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("FollowedShowsOwnershipTest")
    }

    @AfterTest
    fun tearDown() {
        try {
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
            originalAuth?.let { TrackingProviderRegistry.register(it) }
            originalAuth = null
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            val r = rig
            rig = null
            if (r != null) r.exit() else if (barrierFixture) OwnerFixture.exit(slotForExit)
            barrierFixture = false
            IdentityGate.barrierMode = false
        }
    }

    // (a) an inactive provider's change, barrier strict mode, owner loaded.
    @Test
    fun anInactiveProvidersChangeRecomputesFollowedShowsInAnOwnerSectionWithoutAnUnownedWrite() = runTest {
        installTraktAuth(FakeTraktAuth(initial = true))
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        barrierFixture = true
        // A connected Trakt would load as the active source; move the load to MDBList so Trakt is the inactive provider.
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))
        assertEquals(WatchProgressSource.MDBLIST, WatchProgressRepository.activeSourceState.value, "Trakt is the inactive provider")

        // Trakt's uiState changes: the inactive-provider collector runs publishFollowedShowsFromCollector.
        TraktProgressRepository.seedRemoteForTest(listOf(series("tt-trakt-a-$nonce")))

        val seen = awaitShows { "tt-trakt-a-$nonce" in it }
        assertEquals(setOf("tt-local", "tt-trakt-a-$nonce"), seen, "followedShows carries the loaded profile's shows plus the connected provider's")

        // A second change, after the first landed, goes through the same section.
        TraktProgressRepository.seedRemoteForTest(listOf(series("tt-trakt-a-$nonce"), series("tt-trakt-b-$nonce")))
        assertEquals(setOf("tt-local", "tt-trakt-a-$nonce", "tt-trakt-b-$nonce"), awaitShows { "tt-trakt-b-$nonce" in it })
    }

    // (b) connectedProviderIds change.
    @Test
    fun aConnectedProvidersChangeRecomputesFollowedShowsInAnOwnerSectionWithoutAnUnownedWrite() = runTest {
        val fake = FakeTraktAuth(initial = false)
        installTraktAuth(fake)
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        barrierFixture = true
        TraktProgressRepository.seedRemoteForTest(listOf(series("tt-trakt-a-$nonce")))
        // Trakt is not connected, so its rows stay out.
        assertFalse("tt-trakt-a-$nonce" in shows(), "a disconnected provider contributes nothing: ${shows()}")

        // Connecting changes TrackingProviderRegistry.connectedProviderIds; the collector recomputes.
        fake.flag.value = true
        assertEquals(setOf("tt-local", "tt-trakt-a-$nonce"), awaitShows { "tt-trakt-a-$nonce" in it })

        // Disconnecting drops them again, through the same collector.
        fake.flag.value = false
        assertEquals(setOf("tt-local"), awaitShows { "tt-trakt-a-$nonce" !in it })
    }

    // (c) switch A -> B.
    // CHARACTERISATION, not a regression test: it does not detect removal of the owner section; the regression is
    // caught by the inactive-provider and connected-provider tests above.
    @Test
    fun characterisation_followedShowsHoldsNoneOfProfileAsShowsAfterASwitch() = runTest {
        val r = ProviderOwnerRig()
        rig = r
        r.enter()
        val refA = com.nuvio.app.features.watchstate.ProfileRef.of(OwnerFixture.account, r.rows.first { it.profileIndex == 1 })!!
        OwnerFixture.writeFile(1, listOf(series("tt-a1"), series("tt-a2")), refA.toStoredStamp())
        r.loadOwner(1)
        assertEquals(setOf("tt-a1", "tt-a2"), awaitShows { "tt-a1" in it }, "profile A's shows are followed")

        r.loadOwner(2)

        assertTrue(shows().none { it.startsWith("tt-a") }, "none of A's shows after the switch: ${shows()}")
        assertEquals(emptySet(), WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId })
    }

    // (c, change pending) The switch lands right after an inactive-provider change. The rig has no
    // hook that holds the collector between its copy and its publish, so this asserts the invariant
    // after the race settles (the section binds the publish to the load that is current when it runs).
    // CHARACTERISATION, not a regression test: it does not detect removal of the owner section; the regression is
    // caught by the inactive-provider and connected-provider tests above.
    @Test
    fun characterisation_aSwitchRightAfterAProviderChangeLeavesNoneOfProfileAsShows() = runTest {
        val r = ProviderOwnerRig()
        rig = r
        r.enter()
        val refA = com.nuvio.app.features.watchstate.ProfileRef.of(OwnerFixture.account, r.rows.first { it.profileIndex == 1 })!!
        OwnerFixture.writeFile(1, listOf(series("tt-a1")), refA.toStoredStamp())
        r.loadOwner(1)
        awaitShows { "tt-a1" in it }

        // Trakt (not connected, so inactive) changes, and the switch lands straight after.
        TraktProgressRepository.seedRemoteForTest(listOf(series("tt-trakt-x-$nonce")))
        r.loadOwner(2)

        assertTrue(shows().none { it.startsWith("tt-a") }, "no show of A after the switch: ${shows()}")
    }

    // (d) base mode.
    @Test
    fun inBaseModeAnInactiveProvidersChangeStillPublishesFollowedShows() = runTest {
        installTraktAuth(FakeTraktAuth(initial = true))
        IdentityGate.barrierMode = false
        WatchProgressRepository.clearLocalState()
        assertEquals(WatchProgressSource.NUVIO_SYNC, WatchProgressRepository.activeSourceState.value)

        TraktProgressRepository.seedRemoteForTest(listOf(series("tt-trakt-base-$nonce")))

        assertEquals(setOf("tt-trakt-base-$nonce"), awaitShows { "tt-trakt-base-$nonce" in it })
    }

    private companion object {
        var nextNonce = 0
    }
}
