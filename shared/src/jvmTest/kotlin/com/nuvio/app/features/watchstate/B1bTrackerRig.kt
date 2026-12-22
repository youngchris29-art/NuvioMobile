@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.mdblist.MdbListHttpEngine
import com.nuvio.app.features.mdblist.MdbListHttpRequest
import com.nuvio.app.features.mdblist.MdbListHttpResponse
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListSyncSnapshot
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.MdbListUser
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.mdblist.mdbListTestMovie
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.simkl.SimklApi
import com.nuvio.app.features.simkl.SimklAuthRepository
import com.nuvio.app.features.simkl.SimklAuthState
import com.nuvio.app.features.simkl.SimklAuthStorage
import com.nuvio.app.features.simkl.SimklBarrierFixture
import com.nuvio.app.features.simkl.SimklSyncRepository
import com.nuvio.app.features.simkl.SimklSyncStorage
import com.nuvio.app.features.simkl.SimklTestHooks
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingScrobbleCoordinator
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.tracking.buildTrackingMediaReference
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktEpisodeMappingService
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopStorage
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * O2 B1b (docs/batch-open-reports-spec-o2.md 2.6.9): the three trackers on their real repositories
 * in barrier mode, over fakes. Slot 1 (A) and slot 2 (B) are both connected to Trakt (bearer
 * `access-<slot>`), Simkl (`simkl-<slot>`) and MDBList (`mdb-<slot>`); A is loaded. Every token, id
 * and name is made up. A switch and a replacement move the identity epoch as a real apply does, so a
 * stamp taken before one is stale.
 */
internal class B1bTrackerRig(private val tag: String) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    lateinit var trakt: FakeTraktHttps
    val simkl = SimklBarrierFixture.FakeEngine()
    val mdb = RecordingMdbListEngine()
    lateinit var ownerA: PlaybackOwner
    private var savedProvider: ActiveProfileIdProvider = ActiveProfileProvider.provider

    /** One line per request that carries a tracker credential: `provider path bearer`. */
    fun sends(): List<String> =
        trakt.requests.filter { it.bearer != null }.map { "trakt ${it.path} ${it.bearer}" } +
            simkl.calls.filter { it.authorization != null }.map { "simkl ${it.path} ${it.authorization?.removePrefix("Bearer ")}" } +
            mdb.requests.filter { it.accessToken != null }.map { "mdblist ${it.path} ${it.accessToken}" }

    fun scrobbleSends(): List<String> = sends().filter { "/scrobble" in it }

    fun enter() {
        PersistedSignInKeys.blank(tag)
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings(tag)
        trakt = FakeTraktHttps()
        for (slot in 1..2) {
            TraktAuthStorage.savePayload(slot, json.encodeToString(TraktAuthState(
                accessToken = "access-$slot", refreshToken = "refresh-$slot", tokenType = "bearer",
                createdAt = 4_000_000_000L, expiresIn = 1_000_000_000, username = "user-$slot", userSlug = "slug-$slot",
            )))
            SimklAuthStorage.savePayload(slot, json.encodeToString(SimklAuthState(
                accessToken = "simkl-$slot", tokenType = "bearer", username = "fake-simkl-$slot", connectedAtEpochMs = 1L,
            )))
            SimklSyncStorage.savePayload(slot, json.encodeToString(SimklBarrierFixture.seeded(showId = 100L + slot)))
            PlatformMdbListAuthPersistence.write(slot, json.encodeToString(MdbListStoredAuth(
                tokens = MdbListTokens("mdb-$slot", "mdb-refresh-$slot", Long.MAX_VALUE), user = MdbListUser(40L + slot, "viewer-$slot"),
            )))
            runBlocking {
                PlatformMdbListSyncStorage.save(slot, json.encodeToString(MdbListSyncSnapshot(40L + slot, watched = listOf(mdbListTestMovie()), isInitialized = true))) {}
            }
        }
        savedProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }
        ownerA = PlaybackOwner(OwnerFixture.enter(slot = 1, rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))))
        SimklApi.engineForTest = simkl
        simkl.respond = { SimklBarrierFixture.ok("{}") }
        MdbListTracker.engineForTest = mdb
        MdbListTracker.clearLocalState()
        MdbListTracker.store.reloadCurrentProfile() // the store's slot is already 1: read its sign-in back
        ensureTrackingProvidersRegistered()
        loadTrackers(1)
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug(), "$tag: Trakt A loaded")
        assertTrue(SimklAuthRepository.isAuthenticated.value, "$tag: Simkl A loaded")
        assertTrue(MdbListTracker.isAuthenticated.value, "$tag: MDBList A loaded")
        assertEquals(1, MdbListTracker.store.scope().profileId)
    }

    fun leave() {
        try {
            SimklTestHooks.resetForTest()
            TraktAuthRepository.clearLocalState()
            trakt.releaseAll()
            OwnerFixture.exit(slot = 1)
            OwnerFixture.exit(slot = 2)
            for (slot in 1..2) {
                TraktPendingScrobbleStopStorage.clear(slot)
                ProfileRepository.selectProfile(slot)
                SimklSyncRepository.clearLocalState()
                SimklSyncStorage.removeProfile(slot)
                SimklAuthStorage.removeProfile(slot)
            }
            SimklAuthRepository.clearLocalState()
            TraktEpisodeMappingService.clearCache()
            TraktProgressRepository.resetSeamsForTest()
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
        } finally {
            try {
                SimklApi.engineForTest = null
                MdbListTracker.engineForTest = null
                TrackingScrobbleCoordinator.afterRecipientsForTest = {}
                ActiveProfileProvider.provider = savedProvider
                ProfileRepository.clearInMemory()
                PersistedSignInKeys.blank(tag)
            } finally {
                trakt.close()
            }
        }
    }

    /** The fan-out's tracker loads for [slot], inside the apply as the barrier runs them. */
    private fun loadTrackers(slot: Int) {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        try {
            CredentialContext.during(slot) { TraktAuthRepository.onProfileChanged(slot, it) }
            CredentialContext.during(slot) { MdbListTracker.onProfileChanged(slot, it) }
        } finally {
            IdentityRuntime.setForTest(open)
        }
        IdentityLocks.withCommit { ProfileRepository.selectProfile(slot) }
        SimklAuthRepository.onProfileChanged(slot)
        SimklSyncRepository.onProfileChanged()
    }

    /** MDBList alone moves to [slot] (its load ran while the watch state stayed): its store is out of step with the owner. */
    fun loadMdbListOnly(slot: Int) {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        try {
            CredentialContext.during(slot) { MdbListTracker.onProfileChanged(slot, it) }
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    /** The Open state after an apply: a new epoch (stamps taken before are stale), on [account] and [slot]. */
    private fun nextOpen(account: AccountKey, slot: Int) = IdentityRuntime.snapshot().let {
        it.copy(scope = IdentityScope(account, slot), latestAccount = account, epoch = it.epoch.next())
    }

    /** A full profile switch to slot 2. */
    fun switchToSlotTwo() {
        IdentityRuntime.activeSlot = { 2 }
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.row(2))
        OwnerFixture.loadInApply(2, transitionId = 2, open = nextOpen(OwnerFixture.account, 2))
        loadTrackers(2)
        assertEquals(2, PlaybackOwner.capture()?.ref?.slot, "$tag: B is loaded")
    }

    /**
     * Slot 1 replaced (T-B29 (a)): [otherAccount] false is a new row of the same Nuvio account at the
     * slot (a1), true another account's profile there (a2). The list publication holds the slot,
     * then the reload applies the new row at a new epoch. The trackers stay on slot 1, so MDBList's
     * store keeps its scope (same slot, no generation bump) and only the owner check can refuse.
     */
    fun replaceSlotOne(otherAccount: Boolean) {
        val account = if (otherAccount) AccountKey.Account("user-fake-other") else OwnerFixture.account
        val row = OwnerFixture.row(1, id = if (otherAccount) "srv-fake-other-1" else "srv-fake-replaced-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(
            profiles = listOf(row, OwnerFixture.row(2)),
            activeProfile = row,
            listToken = if (otherAccount) AccountToken(account, 2) else OwnerFixture.profiles.listToken,
        )
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        OwnerFixture.loadInApply(1, transitionId = 3, open = nextOpen(account, 1))
        val now = assertNotNull(PlaybackOwner.capture(), "$tag: the replacement is loaded")
        assertTrue(now != ownerA && now.ref.slot == 1, "$tag: slot 1 holds another owner: $now")
    }

    /**
     * The same-slot replacement's Held window (T-B29 (g)): the list publication replaces slot 1's row
     * with a new row of the same account, and the reload has not run. The epoch has not moved, so a
     * stamp taken before is still current; only the owner check tells the old viewing apart.
     */
    fun holdSlotOneReplaced() {
        val row = OwnerFixture.row(1, id = "srv-fake-replaced-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(row, OwnerFixture.row(2)), activeProfile = row)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertTrue(WatchStateOwner.loadStateForTest() is LoadState.Held, "$tag: slot 1 is Held")
        assertEquals(null, PlaybackOwner.capture(), "$tag: no owner holds in the Held window")
    }

    fun movieStop(percent: Double = 50.0) = TrackingScrobbleEvent(
        media = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film", ids = TrackingExternalIds(imdb = "tt1", tmdb = 1)),
        progressPercent = percent,
    )

    /** An episode stop: Trakt's seam looks the episode up (a seasons GET with the issued credential) before its attempt. */
    fun episodeStop(show: String = "tt-fake-show-g") = TrackingScrobbleEvent(
        media = buildTrackingMediaReference(
            contentType = "series", parentMetaId = show, videoId = "$show:1:2", title = "Fake Show",
            seasonNumber = 1, episodeNumber = 2, episodeTitle = null,
        ),
        progressPercent = 50.0,
    )

    /** Replies so every tracker accepts a stop. */
    fun acceptStops() {
        trakt.reply("/scrobble/stop", 201, "{}")
        simkl.respond = { SimklBarrierFixture.ok("{}") }
        mdb.reply = { MdbListHttpResponse(200, """{"action":"stop","progress":50,"paused_at":"2026-01-01T00:00:00Z"}""", emptyMap()) }
    }
}

/** MDBList's engine for the real tracker (`MdbListTracker.engineForTest`): records every request. */
internal class RecordingMdbListEngine : MdbListHttpEngine {
    val requests = CopyOnWriteArrayList<MdbListHttpRequest>()

    @Volatile
    var reply: suspend (MdbListHttpRequest) -> MdbListHttpResponse = { MdbListHttpResponse(200, "{}", emptyMap()) }

    @Volatile
    var intercept: suspend (MdbListHttpRequest) -> Unit = {}

    override suspend fun execute(request: MdbListHttpRequest): MdbListHttpResponse {
        requests += request
        intercept(request)
        return reply(request)
    }
}
