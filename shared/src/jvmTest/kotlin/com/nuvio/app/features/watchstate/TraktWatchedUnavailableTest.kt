@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watched.StoredProviderWatchedPayload
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.compactExtraWatchedKeys
import com.nuvio.app.features.watched.compactProviderWatchedItems
import com.nuvio.app.features.watched.expandExtraWatchedKeys
import com.nuvio.app.features.watched.expandProviderWatchedItems
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertIs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * O1b D7 (H18, decision CD; B-T8, the real-seam half): a watched pull of the Trakt source in barrier
 * mode, through the real `TraktAuthRepository` refresh against [FakeTraktHttps]. Only a confirmed
 * sign-out (an HTTP 400 whose clear `establish` admitted) empties the stored Trakt items; every
 * `Unavailable` fails the pull and leaves the persisted payload byte-equal, and a `Transient` one is
 * retried at most twice in the load seq (60 s, then 5 min; the wait is the test's).
 *
 * Tokens are fakes and are compared for equality only; no failure message carries a token or the
 * payload (decision BJ). The setup follows `WatchedRefusedHeadersTest`.
 */
class TraktWatchedUnavailableTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps
    private val waits = CopyOnWriteArrayList<Duration>()
    private val savedWait = WatchedRepository.retryWait
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource

    private val seededItem = WatchedItem(id = "tt0111161", type = "movie", name = "Seeded Movie", markedAtEpochMs = 1_700_000_000_000L)
    private val seededEpisode = WatchedItem(
        id = "tt0944947", type = "series", name = "Seeded Show", season = 1, episode = 2, markedAtEpochMs = 1_700_000_100_000L,
    )
    private val seededExtraKey = watchedItemKey(type = "movie", id = "tmdb:278")

    private fun signIn(slot: Int, refresh: String, expired: Boolean, slug: String) = TraktAuthStorage.savePayload(
        slot,
        json.encodeToString(
            TraktAuthState(
                accessToken = "access-$refresh", refreshToken = refresh, tokenType = "bearer",
                createdAt = if (expired) 1_000L else 4_000_000_000L, expiresIn = if (expired) 100 else 1_000_000_000,
                username = "user-$slug", userSlug = slug,
            ),
        ),
    )

    private fun seedStoredTraktWatched(slot: Int) {
        val provider = StoredProviderWatchedPayload(
            itemGroups = compactProviderWatchedItems(listOf(seededItem, seededEpisode)),
            extraWatchedKeyGroups = compactExtraWatchedKeys(setOf(seededExtraKey)),
        )
        WatchedStorage.savePayload(
            slot,
            json.encodeToString(StoredWatchedPayload(providerPayloads = mapOf(TrackingProviderId.TRAKT.storageId to provider))),
        )
    }

    private fun storedTraktItems(slot: Int): Set<WatchedItem> {
        val payload = json.decodeFromString<StoredWatchedPayload>(WatchedStorage.loadPayload(slot).orEmpty())
        val provider = payload.providerPayloads[TrackingProviderId.TRAKT.storageId] ?: return emptySet()
        return (provider.items + expandProviderWatchedItems(provider.itemGroups)).toSet()
    }

    private fun storedTraktExtraKeys(slot: Int): Set<String> {
        val payload = json.decodeFromString<StoredWatchedPayload>(WatchedStorage.loadPayload(slot).orEmpty())
        val provider = payload.providerPayloads[TrackingProviderId.TRAKT.storageId] ?: return emptySet()
        return provider.extraWatchedKeys + expandExtraWatchedKeys(provider.extraWatchedKeyGroups)
    }

    private var before: String? = null
    private val ownerPulls = java.util.concurrent.atomic.AtomicInteger()

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktWatchedUnavailableTest")
        // As WatchedRefusedHeadersTest: no process-wide observer may send its own Trakt request.
        TraktLibraryRepository.authorizedHeadersSource = { null }
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.NUVIO_SYNC, LibrarySourceMode.LOCAL, null)
        drainTraktAuthLaunches()
        fake = FakeTraktHttps()
        WatchedRepository.clearLocalState()
        // Default: a retry waits until the test's teardown cancels it (the wipe's scope cancel).
        WatchedRepository.retryWait = { waits += it; awaitCancellation() }
        signIn(1, refresh = "refresh-1", expired = true, slug = "slug-1")
        seedStoredTraktWatched(1)
        // 4.22 (J): a retry is an owed request, so the class runs the production watched runner.
        OwnerFixture.enter(slot = 1, watchedPull = { seq, generation, snapshot -> ownerPulls.incrementAndGet(); WatchedRepository.refreshWatchedFor(seq, forceSnapshot = snapshot, generation = generation) })
        // The driver's first owed pull at the load's Open has started and ended, so none starts after a test's source change.
        eventually("the load's first owed pull started") { ownerPulls.get() >= 1 }
        awaitOwnerJobsQuiet("the load's owed pulls")
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
        drainTraktAuthLaunches()
        fake.requests.clear()
        assertEquals(setOf(seededItem, seededEpisode), storedTraktItems(1))
        assertEquals(setOf(seededExtraKey), storedTraktExtraKeys(1))
        before = WatchedStorage.loadPayload(1)
    }

    @AfterTest
    fun leave() {
        TraktLibraryRepository.authorizedHeadersSource = libraryHeaders
        try {
            fake.releaseAll()
            WatchedRepository.clearLocalState()
            WatchedRepository.retryWait = savedWait
            OwnerFixture.exit(slot = 1)
            drainTraktAuthLaunches()
            WatchedStorage.savePayload(1, "")
        } finally {
            try {
                PersistedSignInKeys.blank("TraktWatchedUnavailableTest")
            } finally {
                fake.close()
            }
        }
    }

    private fun tokenPosts() = fake.requests.count { it.method == "POST" && it.path == "/oauth/token" }

    private fun refreshTrakt(): Boolean = runBlocking {
        withTimeout(60_000) { WatchedRepository.refreshForSource(profileId = 1, source = WatchProgressSource.TRAKT, forceSnapshot = true) }
    }

    private fun eventually(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(condition(), what)
    }

    /** Barrier-mode saves go through the watched queue: assert the file only once it is idle. */
    private fun queueIdle() = eventually("the watched queue went idle") { WatchedRepository.ownedWatchedQueue.accountsWithWork().isEmpty() }

    private fun assertKeptByteEqual() {
        queueIdle()
        assertTrue(WatchedStorage.loadPayload(1) == before, "the persisted watched payload changed")
        assertEquals(setOf(seededItem, seededEpisode), storedTraktItems(1), "stored Trakt items")
    }

    /** A refresh whose answer is held until the slot's credentials were replaced by another sign-in. */
    private fun refreshAcrossAReplacedSignIn(status: Int, body: String): Boolean {
        val hold = fake.hold("/oauth/token", status, body)
        val pull = CoroutineScope(Dispatchers.Default).async {
            WatchedRepository.refreshForSource(profileId = 1, source = WatchProgressSource.TRAKT, forceSnapshot = true)
        }
        assertTrue(hold.awaitArrived(), "the refresh reached the server")
        signIn(1, refresh = "refresh-new", expired = false, slug = "slug-new")
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-new", TraktAuthRepository.currentAccountSlug())
        hold.release()
        return runBlocking { withTimeout(60_000) { pull.await() } }
    }

    @Test
    fun aFailedRefreshFailsThePullKeepsTheItemsByteEqualAndRetriesAtMostTwice() {
        fake.reply("/oauth/token", 500, "{}")
        WatchedRepository.retryWait = { waits += it; ownerJobsEnded() }
        assertFalse(refreshTrakt(), "an unavailable token is a failed pull")
        eventually("the pull and its two retries each sent one refresh") { tokenPosts() == 3 }
        // Round 2 (2026-12-18), in place of a 500 ms sleep: the retries, and whatever their failures scheduled, have ended.
        // Code review round 2 (2c-3): in one pass, as a failing owner job launches its retry on WR's account scope.
        awaitOwnerAndWatchedQuiet("the retries and their pulls")
        assertEquals(3, tokenPosts(), "no third retry")
        assertEquals(listOf(60.seconds, 5.minutes), waits.toList(), "60 s, then 5 min")
        assertKeptByteEqual()
    }

    /**
     * 4.14: only one retry waits at a time. A `Transient` failure while one waits schedules nothing and
     * is not counted: the waiting retry's own failure still schedules the second, 5 min retry.
     */
    @Test
    fun aTransientFailureWhileARetryWaitsSchedulesNothingAndIsNotCounted() {
        fake.reply("/oauth/token", 500, "{}")
        val first = CompletableDeferred<Unit>()
        WatchedRepository.retryWait = { waits += it; if (waits.size == 1) first.await(); ownerJobsEnded() }
        assertFalse(refreshTrakt())
        eventually("the first retry waits") { waits.size == 1 }
        // Round 2, in place of a 300 ms sleep: whatever the second failure launched on WR's account scope has ended.
        assertFalse(joinWatchedLaunches("the second refresh") { refreshTrakt() }.first, "a second Transient failure while the retry waits")
        assertEquals(listOf(60.seconds), waits.toList(), "nothing scheduled while one waits")
        assertEquals(2, tokenPosts())
        first.complete(Unit)
        eventually("the waiting retry ran, failed and scheduled the second") { waits.size == 2 && tokenPosts() == 4 }
        awaitOwnerAndWatchedQuiet("the second retry and its pull") // round 2: in place of a 500 ms sleep; 2c-3: one pass
        assertEquals(listOf(60.seconds, 5.minutes), waits.toList(), "the second failure was not counted")
        assertEquals(4, tokenPosts(), "no third retry")
        assertKeptByteEqual()
    }

    /**
     * 4.14: only a `Transient` cause sets up a retry. A refused lookup (`TraktHeadersRefused`) and any
     * other failed pull reach the policy with no cause (WR's catch maps only `TraktPullUnavailable`);
     * `BlankToken`, `NoRefreshToken` and `NotOwned` carry theirs. None of those is retried. Driven at
     * the policy seam: `WatchedRefusedHeadersTest`'s refusals are refused before a pull is issued.
     * 4.22: each failure is its own pull's, under a fresh ticket of the load.
     */
    @Test
    fun onlyATransientCauseSetsUpARetry() {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        fun ticket() = assertIs<SectionResult.Done<LoadTicket>>(
            WatchStateOwner.section(Binding.Load(seq), "test.failedTicket", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) },
        ).value
        // Round 2, in place of a 200 ms sleep: whatever the four failures launched on WR's account scope has ended.
        joinWatchedLaunches("the four failures that are not retried") {
            WatchedRepository.pullFailed(ticket(), null)
            WatchedRepository.pullFailed(ticket(), TraktTokenUnavailableCause.BlankToken)
            WatchedRepository.pullFailed(ticket(), TraktTokenUnavailableCause.NoRefreshToken)
            WatchedRepository.pullFailed(ticket(), TraktTokenUnavailableCause.NotOwned)
        }
        assertTrue(waits.isEmpty(), "a refused lookup, BlankToken, NoRefreshToken and NotOwned are not retried: $waits")
        WatchedRepository.pullFailed(ticket(), TraktTokenUnavailableCause.Transient)
        eventually("a Transient failure schedules one retry") { waits.size == 1 }
        assertEquals(listOf(60.seconds), waits.toList())
    }

    /** 4.14: the count is per load seq; a new load starts it at zero. */
    @Test
    fun aNewLoadSeqStartsTheRetryCountAtZero() {
        fake.reply("/oauth/token", 500, "{}")
        WatchedRepository.retryWait = { waits += it; ownerJobsEnded() }
        assertFalse(refreshTrakt())
        eventually("two retries in the first load") { waits.size == 2 && tokenPosts() == 3 }
        val first = WatchStateOwner.loadedSeq()
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(checkNotNull(WatchStateOwner.loadedSeq()) > checkNotNull(first), "a new load seq")
        assertFalse(refreshTrakt())
        eventually("two more in the new load") { waits.size == 4 }
        awaitOwnerAndWatchedQuiet("the new load's retries and their pulls") // round 2: in place of a 500 ms sleep; 2c-3: one pass
        assertEquals(listOf(60.seconds, 5.minutes, 60.seconds, 5.minutes), waits.toList(), "the new seq started at zero, and is capped at two")
    }

    @Test
    fun aParseFailureIsTransientAndKeepsTheItems() {
        fake.reply("/oauth/token", 200, "not json")
        assertFalse(refreshTrakt())
        eventually("one retry scheduled") { waits.size == 1 }
        assertEquals(listOf(60.seconds), waits.toList())
        assertEquals(1, tokenPosts())
        assertKeptByteEqual()
    }

    @Test
    fun aBlankTokenFromAnAcceptedRefreshKeepsTheItemsAndIsNotRetried() {
        fake.reply(
            "/oauth/token", 200,
            """{"access_token":"","refresh_token":"refresh-2","token_type":"bearer","expires_in":1000000000,"created_at":4000000000}""",
        )
        // Round 2, in place of a 300 ms sleep: whatever the refresh launched on WR's account scope has ended.
        assertFalse(joinWatchedLaunches("the refresh with a blank token") { refreshTrakt() }.first)
        assertEquals(1, tokenPosts())
        assertTrue(waits.isEmpty(), "BlankToken is not retried")
        assertKeptByteEqual()
    }

    @Test
    fun http400WhoseClearIsAdmittedEmptiesAsSignedOutInTheSameCall() {
        fake.reply("/oauth/token", 400, "{}")
        assertTrue(refreshTrakt(), "a confirmed sign-out is an empty successful pull")
        assertEquals(1, tokenPosts())
        assertNull(TraktAuthRepository.currentAccountSlug(), "the sign-in was cleared")
        eventually("the emptied snapshot reached the file") { storedTraktItems(1).isEmpty() }
        assertEquals(emptySet(), storedTraktItems(1), "signed out: the stored Trakt items are emptied")
        assertEquals(emptySet(), storedTraktExtraKeys(1))
        assertTrue(waits.isEmpty())
    }

    @Test
    fun http400WhoseClearEstablishRefusesIsNotOwnedAndKeepsTheItems() {
        assertFalse(refreshAcrossAReplacedSignIn(400, "{}"), "a refused clear is not a sign-out")
        assertEquals("slug-new", TraktAuthRepository.currentAccountSlug(), "the new sign-in was not cleared")
        assertKeptByteEqual()
        assertTrue(waits.isEmpty(), "NotOwned is not retried")
    }

    @Test
    fun credentialsReplacedDuringTheRefreshRefuseItsWriteAndKeepTheItems() {
        val accepted = """{"access_token":"access-r","refresh_token":"refresh-r","token_type":"bearer","expires_in":1000000000,"created_at":4000000000}"""
        assertFalse(refreshAcrossAReplacedSignIn(200, accepted), "the refresh's write is refused: not owned")
        assertEquals("slug-new", TraktAuthRepository.currentAccountSlug())
        assertKeptByteEqual()
        assertTrue(waits.isEmpty())
    }
}
