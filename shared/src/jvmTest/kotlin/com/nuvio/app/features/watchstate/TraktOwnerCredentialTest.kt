@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktEpisodeMappingService
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopStorage
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktScrobbleItem
import com.nuvio.app.features.trakt.TraktScrobbleRepository
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O2 B1a (docs/batch-open-reports-spec-o2.md 2.4.4, 2.4.8, 2.5.4, 2.6.9) on the real repositories:
 * the issuer, the mapping's credential, the seam, TPR's owner refresh and freshness clear, and the
 * three base-mode `*Current` functions in barrier mode. The network is [FakeTraktHttps]; slots 1
 * and 2 hold made-up sign-ins whose bearer tokens are `access-1` and `access-2`.
 */
class TraktOwnerCredentialTest {
    private val json = Json { encodeDefaults = true }
    private lateinit var fake: FakeTraktHttps
    private lateinit var ownerA: PlaybackOwner

    private fun seed(slot: Int) {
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
        PersistedSignInKeys.blank("TraktOwnerCredentialTest")
        fake = FakeTraktHttps()
        seed(1)
        seed(2)
        ownerA = PlaybackOwner(OwnerFixture.enter(slot = 1, rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))))
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
    }

    @AfterTest
    fun leave() {
        try {
            TraktAuthRepository.clearLocalState()
            fake.releaseAll()
            TraktPendingScrobbleStopStorage.clear(1)
            TraktPendingScrobbleStopStorage.clear(2)
            TraktEpisodeMappingService.clearCache()
            TraktProgressRepository.resetSeamsForTest()
            OwnerFixture.exit(slot = 1)
            OwnerFixture.exit(slot = 2)
        } finally {
            try {
                PersistedSignInKeys.blank("TraktOwnerCredentialTest")
            } finally {
                fake.close()
            }
        }
    }

    /** A full profile switch to slot 2: the watch-state owner loads it, then TAR's own load as the fan-out does it. */
    private fun switchToSlotTwo() {
        IdentityRuntime.activeSlot = { 2 }
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.row(2))
        OwnerFixture.loadInApply(2)
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        CredentialContext.during(2) { TraktAuthRepository.onProfileChanged(2, it) }
        IdentityRuntime.setForTest(open)
        assertEquals("slug-2", TraktAuthRepository.currentAccountSlug())
        assertEquals(2, PlaybackOwner.capture()?.ref?.slot)
    }

    private val showA = "tt-fake-show-a"

    // ── The issuer (2.4.4 item 2) ───────────────────────────────────────────────────────

    @Test
    fun theIssuerAdmitsOnlyWhileTheOwnerHolds() = runBlocking {
        withTimeout(60_000) {
            assertNotNull(TraktAuthRepository.credentialFor(ownerA), "held: issued")
            // Another incarnation of slot 1: TAR would admit the slot, OwnerGate refuses the owner.
            val replaced = PlaybackOwner(ownerA.ref.copy(incarnation = Incarnation.Server("srv-fake-replaced")))
            assertNull(TraktAuthRepository.credentialFor(replaced))
            val open = IdentityRuntime.snapshot()
            IdentityRuntime.setForTest(open.copy(window = TransitionKind.ProfileSelect))
            assertNull(TraktAuthRepository.credentialFor(ownerA), "a closed window refuses")
            IdentityRuntime.setForTest(open)
            switchToSlotTwo()
            assertNull(TraktAuthRepository.credentialFor(ownerA), "after the switch A is refused")
            assertNotNull(TraktAuthRepository.credentialFor(PlaybackOwner.capture()!!), "B is issued its own")
            assertTrue(fake.requests.isEmpty(), "no refresh and no request: tokens are far from expiry")
        }
    }

    @Test
    fun theConnectionIsTheOwnersOnlyWhileItHolds() {
        assertEquals("slug-1", TraktAuthRepository.connectionFor(ownerA)?.accountSlug)
        switchToSlotTwo()
        assertNull(TraktAuthRepository.connectionFor(ownerA))
    }

    // ── The mapping carries the credential it is given (R6; T-B17, T-B26's carriage) ─────

    @Test
    fun theSeasonsRequestCarriesTheGivenCredentialAndNoneWithoutOne() = runBlocking {
        withTimeout(60_000) {
            val credentialA = TraktAuthRepository.credentialFor(ownerA)
            switchToSlotTwo()
            TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA)
            val seasons = fake.requests.filter { it.path.endsWith("/seasons") }
            assertEquals(listOf("access-1"), seasons.map { it.bearer }, "A's credential, after the switch to B (T-B26)")
            fake.requests.clear()
            TraktEpisodeMappingService.clearCache()
            TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = null)
            assertTrue(fake.requests.none { it.path.endsWith("/seasons") }, "no credential: no seasons GET (T-B17)")
        }
    }

    @Test
    fun r2_aFailedSeasonsLookupCompletesTheCallerThatJoinedIt() = runBlocking {
        withTimeout(60_000) {
            val credentialA = TraktAuthRepository.credentialFor(ownerA)
            val held = fake.hold("/shows/$showA/seasons", 500, "{}")
            val first = async(Dispatchers.Default) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            assertTrue(held.awaitArrived(), "the first lookup's GET")
            val joined = async(Dispatchers.Default) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            delay(300) // the second call finds the first's flight and waits on it
            held.release()
            first.await()
            withTimeout(15_000) { joined.await() } // before the fix: never completed
            assertEquals(1, fake.requests.count { it.path.endsWith("/seasons") }, "the joined caller shared the flight")
        }
    }

    @Test
    fun r3_aCancelledSeasonsLookupCompletesItsJoinedCallerAndALaterLookupRunsAgain() = runBlocking {
        withTimeout(60_000) {
            val credentialA = TraktAuthRepository.credentialFor(ownerA)
            val held = fake.hold("/shows/$showA/seasons", 200, "[]")
            val first = async(Dispatchers.Default) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            assertTrue(held.awaitArrived(), "the first lookup's GET")
            val joined = async(Dispatchers.Default) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            delay(300) // the second call finds the first's flight and waits on it
            first.cancel() // e.g. a hydration job cancelled during the GET
            held.release()
            withTimeout(15_000) { joined.await() } // before the fix: never completed
            withTimeout(15_000) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            assertEquals(2, fake.requests.count { it.path.endsWith("/seasons") }, "the later lookup ran its own GET")
        }
    }

    @Test
    fun tB17_aStaleOwnersItemUsesTheRawNumbersAndMakesNoRequest() = runBlocking {
        withTimeout(60_000) {
            switchToSlotTwo()
            val item = TraktScrobbleRepository.buildItem(
                owner = ownerA,
                contentType = "series",
                parentMetaId = showA,
                videoId = "$showA:1:2",
                title = "Show",
                seasonNumber = 1,
                episodeNumber = 2,
                episodeTitle = null,
            ) as TraktScrobbleItem.Episode
            assertEquals(1 to 2, item.season to item.number)
            assertTrue(fake.requests.none { it.bearer == "access-2" }, "never B's credential")
        }
    }

    // ── The seam (T-B18's seam case, T-B25) ──────────────────────────────────────────────

    private fun stopEvent() = TrackingScrobbleEvent(
        media = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Film", ids = TrackingExternalIds(imdb = "tt-fake-film")),
        progressPercent = 50.0,
    )

    @Test
    fun tB18_theSeamSendsNothingWhenNoOwnerIsCaptured() = runBlocking {
        withTimeout(60_000) {
            // O2 B1b: the seam takes the owner it is given; a closed window refuses its credential.
            val open = IdentityRuntime.snapshot()
            IdentityRuntime.setForTest(open.copy(window = TransitionKind.ProfileSelect))
            try {
                TraktScrobbleRepository.scrobble(ownerA, TrackingScrobbleAction.STOP, stopEvent())
            } finally {
                IdentityRuntime.setForTest(open)
            }
            assertTrue(fake.requests.none { it.path.startsWith("/scrobble") })
            assertNull(TraktPendingScrobbleStopStorage.load(1), "nothing queued")
        }
    }

    @Test
    fun b1b_theSeamRefusesAPassedOwnerThatNoLongerHolds() = runBlocking {
        withTimeout(60_000) {
            // O2 B1b: B1a's slot check went with the capture (9c item 3); the passed owner is refused instead.
            fake.reply("/scrobble/stop", 201, "{}")
            switchToSlotTwo() // the coordinator accepted A's stop; the switch lands before the seam
            TraktScrobbleRepository.scrobble(ownerA, TrackingScrobbleAction.STOP, stopEvent())
            assertTrue(fake.requests.none { it.path.startsWith("/scrobble") }, "never sent")
            assertNull(TraktPendingScrobbleStopStorage.load(1), "nothing queued for slot 1")
            assertNull(TraktPendingScrobbleStopStorage.load(2), "nothing queued for slot 2")
        }
    }

    @Test
    fun r4_aCancellationWhileTheFailedFlightsCleanupWaitsStillRemovesIt() = runBlocking {
        withTimeout(60_000) {
            val credentialA = TraktAuthRepository.credentialFor(ownerA)
            val cacheMutex = TraktEpisodeMappingService::class.java.getDeclaredField("cacheMutex")
                .apply { isAccessible = true }.get(TraktEpisodeMappingService) as Mutex
            val held = fake.hold("/shows/$showA/seasons", 500, "{}")
            val first = async(Dispatchers.Default) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            assertTrue(held.awaitArrived(), "the first lookup's GET")
            cacheMutex.lock()
            held.release()
            delay(500) // the failed lookup's cleanup now waits on the mutex
            first.cancel()
            cacheMutex.unlock()
            first.join()
            withTimeout(15_000) { TraktEpisodeMappingService.prefetchEpisodes(listOf(showA), credential = credentialA) }
            assertEquals(2, fake.requests.count { it.path.endsWith("/seasons") }, "the later lookup runs its own GET")
        }
    }

    @Test
    fun tB18_controlTheSeamSendsForTheCapturedOwner() = runBlocking {
        withTimeout(60_000) {
            fake.reply("/scrobble/stop", 201, "{}")
            TraktScrobbleRepository.scrobble(ownerA, TrackingScrobbleAction.STOP, stopEvent())
            assertEquals(listOf("access-1"), fake.requests.filter { it.path == "/scrobble/stop" }.map { it.bearer })
        }
    }

    @Test
    fun tB25_aSwitchAfterTheSeamsCaptureRefusesItsCredentialAndItsSend() = runBlocking {
        withTimeout(60_000) {
            // The owner is passed at entry; TAR's refresh lock is held so the switch lands before the read.
            val refreshMutex = TraktAuthRepository::class.java.getDeclaredField("refreshMutex")
                .apply { isAccessible = true }.get(TraktAuthRepository) as Mutex
            fake.reply("/scrobble/stop", 201, "{}")
            assertTrue(refreshMutex.tryLock())
            val seam = async(Dispatchers.Default) {
                TraktScrobbleRepository.scrobble(ownerA, TrackingScrobbleAction.STOP, stopEvent())
            }
            // No hook marks "captured, waiting on the lock": losing this race fails red (B's send), never green.
            delay(500)
            switchToSlotTwo()
            refreshMutex.unlock()
            seam.await()
            assertTrue(fake.requests.none { it.bearer == "access-2" }, "never B's credential")
            assertTrue(fake.requests.none { it.path.startsWith("/scrobble") }, "A's send is refused")
        }
    }

    // ── T-B2: the same as T-B1 with the sign-out window open at the enqueue (R3) ─────────

    @Test
    fun tB2_aStopDuringTheSignOutWindowQueuesAndSendsNothing() = runBlocking {
        withTimeout(60_000) {
            fake.reply("/scrobble/stop", 201, "{}")
            fun movie(imdb: String) = TraktScrobbleItem.Movie(title = "Film", year = null, ids = com.nuvio.app.features.trakt.TraktExternalIds(imdb = imdb))
            // Control first: the held owner's stop is sent with A's credential. (After a sign-out window
            // A no longer holds at all, so the control cannot come after it.)
            TraktScrobbleRepository.scrobbleStop(ownerA, movie("tt-fake-control"), 50f)
            assertEquals(listOf("access-1"), fake.requests.filter { it.path == "/scrobble/stop" }.map { it.bearer })
            fake.requests.clear()
            val open = IdentityRuntime.snapshot()
            IdentityRuntime.setForTest(open.copy(window = TransitionKind.SignOut))
            try {
                TraktScrobbleRepository.scrobbleStop(ownerA, movie("tt-fake-film"), 50f)
            } finally {
                IdentityRuntime.setForTest(open)
            }
            assertTrue(fake.requests.none { it.path.startsWith("/scrobble") }, "nothing sent")
            assertFalse(TraktPendingScrobbleStopStorage.load(1).orEmpty().contains("tt-fake-film"), "nothing queued")
        }
    }

    // ── TPR's owner refresh (T-B14's second half, I13) and freshness clear (T-B23) ───────

    @Test
    fun tB14_theOwnersRefreshAfterASwitchInvalidatesNothingAndRequestsNothing() = runBlocking {
        withTimeout(60_000) {
            switchToSlotTwo()
            fake.requests.clear()
            val before = TraktProgressRepository.requestIdForTest()
            TraktProgressRepository.invalidateAndRefresh(ownerA)
            assertEquals(before, TraktProgressRepository.requestIdForTest(), "no invalidation")
            assertTrue(fake.requests.isEmpty(), "no progress request")
        }
    }

    @Test
    fun tB14_controlTheHeldOwnersRefreshInvalidatesAndRequestsWithItsCredential() = runBlocking {
        withTimeout(60_000) {
            val before = TraktProgressRepository.requestIdForTest()
            TraktProgressRepository.invalidateAndRefresh(ownerA)
            assertNotEquals(before, TraktProgressRepository.requestIdForTest())
            val sync = fake.requests.filter { it.path.startsWith("/sync") }
            assertTrue(sync.isNotEmpty())
            assertTrue(sync.all { it.bearer == "access-1" })
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> tprField(name: String): T =
        TraktProgressRepository::class.java.getDeclaredField(name).apply { isAccessible = true }.get(TraktProgressRepository) as T

    @Test
    fun tB23_aStaleOwnersFreshnessClearLeavesTheNewOwnersMarkersAlone() = runBlocking {
        withTimeout(60_000) {
            val mutex = tprField<Mutex>("episodeProgressMutex")
            val fetchedAt = tprField<MutableMap<String, Long>>("episodeProgressFetchedAtMsByContentId")
            val inFlight = tprField<MutableSet<String>>("inFlightEpisodeProgressContentIds")
            val before = TraktProgressRepository.requestIdForTest()
            assertTrue(mutex.tryLock())
            val clear = async(Dispatchers.Default) { TraktProgressRepository.invalidateAndRefresh(ownerA) }
            // A held for the first section (it invalidated); the clear now waits on the mutex.
            while (TraktProgressRepository.requestIdForTest() == before) delay(10)
            switchToSlotTwo()
            val afterSwitch = TraktProgressRepository.requestIdForTest()
            fetchedAt["show:b"] = 42L
            inFlight += "show:b"
            mutex.unlock()
            clear.await()
            assertEquals(mapOf("show:b" to 42L), fetchedAt.filterKeys { it == "show:b" }, "B's freshness time is untouched")
            assertTrue("show:b" in inFlight, "B's in-flight marker is untouched")
            // Codex r1 P2: A's refresh after the clear allocates no request id, so B's work is not invalidated.
            assertEquals(afterSwitch, TraktProgressRepository.requestIdForTest(), "no request id after the switch")
        }
    }

    // ── The base-mode `*Current` functions in barrier mode (r9b) ─────────────────────────

    private suspend fun buildCurrentMovie() = TraktScrobbleRepository.buildItemCurrent(
        contentType = "movie",
        parentMetaId = "tt-fake-film",
        videoId = "tt-fake-film",
        title = "Film",
        seasonNumber = null,
        episodeNumber = null,
        episodeTitle = null,
    )

    @Test
    fun theCurrentFunctionsDoNothingInBarrierMode() = runBlocking {
        withTimeout(60_000) {
            fake.reply("/scrobble/start", 201, "{}")
            fake.reply("/scrobble/stop", 201, "{}")
            assertNull(buildCurrentMovie(), "no item in barrier mode")
            val item = TraktScrobbleItem.Movie(title = "Film", year = null, ids = com.nuvio.app.features.trakt.TraktExternalIds(imdb = "tt-fake-film"))
            TraktScrobbleRepository.scrobbleStartCurrent(1, item, 5f)
            TraktScrobbleRepository.scrobbleStopCurrent(1, item, 50f)
            assertTrue(fake.requests.none { it.path.startsWith("/scrobble") }, "no request")
            assertNull(TraktPendingScrobbleStopStorage.load(1), "no queue entry")
        }
    }

    @Test
    fun theCurrentFunctionsControlSendInBaseMode() = runBlocking {
        withTimeout(60_000) {
            fake.reply("/scrobble/start", 201, "{}")
            fake.reply("/scrobble/stop", 201, "{}")
            IdentityGate.barrierMode = false
            try {
                assertNotNull(buildCurrentMovie())
                val item = TraktScrobbleItem.Movie(title = "Film", year = null, ids = com.nuvio.app.features.trakt.TraktExternalIds(imdb = "tt-fake-film"))
                TraktScrobbleRepository.scrobbleStartCurrent(1, item, 5f)
                TraktScrobbleRepository.scrobbleStopCurrent(1, item, 50f)
            } finally {
                IdentityGate.barrierMode = true
            }
            assertEquals(listOf("/scrobble/start", "/scrobble/stop"), fake.requests.map { it.path }.filter { it.startsWith("/scrobble") })
        }
    }
}
