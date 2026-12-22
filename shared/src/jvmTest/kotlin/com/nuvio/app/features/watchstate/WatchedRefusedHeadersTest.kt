@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.StoredProviderWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.compactExtraWatchedKeys
import com.nuvio.app.features.watched.compactProviderWatchedItems
import com.nuvio.app.features.watched.expandExtraWatchedKeys
import com.nuvio.app.features.watched.expandProviderWatchedItems
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.features.watching.sync.TraktWatchedSyncAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Spec 2.6.2 (O1a round 5), the watched-sync half. `TraktWatchedSyncAdapter.pull` reads its headers
 * through the checked lookup, so a lookup the identity gate refused throws to `WatchedRepository`'s
 * refresh catch (logged, returns false) instead of reading as "signed out". Reading as signed out
 * set the adapter's extra watched keys to empty and returned an empty successful pull, which
 * `pullSnapshotFromAdapter` merged over the stored Trakt items and persisted.
 *
 * Every assertion reads the persisted payload (`WatchedStorage`), not only memory. The Trakt token
 * is expired, so the lookup would need a refresh: that is the case the gate refuses in Closed,
 * Applying without a context and Recovery. The fake records every request; a refusal must send none.
 */
class WatchedRefusedHeadersTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps

    private val seededItem = WatchedItem(
        id = "tt0111161", type = "movie", name = "Seeded Movie", markedAtEpochMs = 1_700_000_000_000L,
    )
    private val seededEpisode = WatchedItem(
        id = "tt0944947", type = "series", name = "Seeded Show", season = 1, episode = 2, markedAtEpochMs = 1_700_000_100_000L,
    )
    private val seededExtraKey = watchedItemKey(type = "movie", id = "tmdb:278")

    private class Stored(val items: Set<WatchedItem>, val extraKeys: Set<String>)

    /** An expired access token with a refresh token: the lookup has to refresh before it can answer. */
    private fun seedExpiredSignIn(slot: Int) {
        val state = TraktAuthState(
            accessToken = "access-$slot", refreshToken = "refresh-$slot", tokenType = "bearer",
            createdAt = 1_000L, expiresIn = 100, username = "user-$slot", userSlug = "slug-$slot",
        )
        TraktAuthStorage.savePayload(slot, json.encodeToString(state))
    }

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

    /** What is on disk for Trakt in [slot], decoded through the same expansion the load path uses. */
    private fun storedTrakt(slot: Int): Stored {
        awaitWatchedPersisted("WatchedRefusedHeadersTest.storedTrakt($slot)")
        val payload = json.decodeFromString<StoredWatchedPayload>(WatchedStorage.loadPayload(slot).orEmpty())
        val provider = payload.providerPayloads[TrackingProviderId.TRAKT.storageId] ?: return Stored(emptySet(), emptySet())
        return Stored(
            items = (provider.items + expandProviderWatchedItems(provider.itemGroups)).toSet(),
            extraKeys = provider.extraWatchedKeys + expandExtraWatchedKeys(provider.extraWatchedKeyGroups),
        )
    }

    /** The library's header seam as found; restored after each test. */
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource

    /** O1b 4.14: every D7 retry this class's pulls schedule (none may be scheduled for a refusal). */
    private val retryWaits = java.util.concurrent.CopyOnWriteArrayList<kotlin.time.Duration>()
    private val savedRetryWait = WatchedRepository.retryWait

    @BeforeTest
    fun enter() {
        // O1b isolation (addendum 3, C2), before the first profile select: no owner, WR or action job
        // of an earlier class still runs. The class sets its own source (NUVIO_SYNC) below.
        resetOwnerJobsForTest()
        PersistedSignInKeys.blank("WatchedRefusedHeadersTest")
        // LibraryRepository's connection observer (process-wide, no stop) calls prepare() on every
        // connected library provider when Trakt connects, whatever the library source: Trakt's
        // prepare preloads the list tabs and asks for headers, sending its own refresh of the seeded
        // sign-in in phase Open (named by a probe 2026-12-16; base behaviour). Its seam answers null
        // here, so every request the fake records is this test's own.
        TraktLibraryRepository.authorizedHeadersSource = { null }
        // No production observer may act on the sign-in seeded below. The library observer refreshes
        // the active library provider when it connects (default: Trakt), and the source coordinator's
        // automatic transition refreshes Trakt progress when Trakt is the progress source (default:
        // Trakt). Both live for the whole JVM and have no stop, so this test sets a local library and
        // the Nuvio progress source: the calls below name Trakt explicitly, and every /oauth/token is
        // then this test's own (counted exactly). leave() blanks the settings again.
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.NUVIO_SYNC, LibrarySourceMode.LOCAL, null)
        drainTraktAuthLaunches()
        fake = FakeTraktHttps()
        WatchedRepository.clearLocalState()
        WatchedRepository.retryWait = { retryWaits += it; kotlinx.coroutines.awaitCancellation() }
        seedExpiredSignIn(1)
        seedStoredTraktWatched(1)
        OwnerFixture.enter(slot = 1)
        // Slot 1 is the active slot, in Open: the one load the rule admits. The store now holds it.
        // Loaded as the fan-out's own step, which always re-reads storage: a job still running from an
        // earlier test may have loaded slot 1 before the seed, and a plain ensureLoaded would keep that.
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        assertEquals("slug-1", TraktAuthRepository.currentAccountSlug())
        // The load above refreshes the seeded expired sign-in on the repository's own scope; let it
        // finish, then drop its request, so each test sees only what the test itself sends.
        drainTraktAuthLaunches()
        fake.requests.clear()
        // The precondition every test relies on: the seeded disk state is what the test starts from.
        assertEquals(setOf(seededItem, seededEpisode), storedTrakt(1).items)
        assertEquals(setOf(seededExtraKey), storedTrakt(1).extraKeys)
    }

    @AfterTest
    fun leave() {
        TraktLibraryRepository.authorizedHeadersSource = libraryHeaders
        try {
            fake.releaseAll()
            WatchedRepository.clearLocalState()
            WatchedRepository.retryWait = savedRetryWait
            OwnerFixture.exit(slot = 1)
            // A load or refresh this test's fan-out started must finish before the next test's fake exists.
            drainTraktAuthLaunches()
            WatchedStorage.savePayload(1, "")
        } finally {
            // The closing clear runs while the fake still answers (see TraktActionGuardTest).
            try {
                PersistedSignInKeys.blank("WatchedRefusedHeadersTest")
            } finally {
                fake.close()
            }
        }
    }

    private fun closedByAuthWindow() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    private fun applyingWithoutContext() {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7)),
        )
    }

    /** The real path: `refreshForSource` for Trakt reaches `pullSnapshotFromAdapter` with the Trakt adapter. */
    /** The refresh token a request body carries (names whose sign-in was refreshed), never the client secret. */
    private fun refreshTokenOf(body: String): String =
        Regex("\"refresh_token\":\"([^\"]*)\"").find(body)?.groupValues?.get(1)?.let { "refresh_token=$it" } ?: ""

    /**
     * G8 (2026-12-18): every job the refresh started on WR's account scope (where D7 launches a retry)
     * is joined before it returns; a retry waits in [WatchedRepository.retryWait] until cancelled, so a
     * scheduled one fails the join (and lands in [retryWaits]).
     */
    private fun refreshTrakt(): Pair<Boolean, Boolean> = joinWatchedLaunches("the Trakt refresh") {
        runBlocking {
            withTimeout(60_000) {
                val job = checkNotNull(currentCoroutineContext()[Job])
                // An exception escaping refreshForSource fails the test here; a cancellation would too.
                val applied = WatchedRepository.refreshForSource(profileId = 1, source = WatchProgressSource.TRAKT, forceSnapshot = true)
                applied to job.isActive
            }
        }
    }.first

    private fun assertRefusalKeptEverything(applied: Boolean, callerStillActive: Boolean) {
        assertTrue(callerStillActive, "the calling job must not be cancelled by a refusal")
        val stored = storedTrakt(1)
        assertEquals(setOf(seededItem, seededEpisode), stored.items, "stored Trakt watched items")
        assertEquals(setOf(seededExtraKey), stored.extraKeys, "stored Trakt extraWatchedKeys")
        assertFalse(applied, "a refused lookup is a failed refresh")
        assertTrue(fake.requests.isEmpty(), "a refusal sends nothing: ${fake.requests.map { it.path + " from " + it.caller }}")
        assertEquals(emptySet(), runBlocking { TraktWatchedSyncAdapter.pullExtraWatchedKeys(1) }, "the adapter's keys were never touched")
        // O1b 4.14: nothing here schedules a retry (these refusals come before a pull is issued; the
        // cause rule itself is TraktWatchedUnavailableTest.onlyATransientCauseSetsUpARetry). refreshTrakt
        // joined every job the refresh launched on WR's account scope, so a retry would be here by now.
        assertTrue(retryWaits.isEmpty(), "a refused lookup schedules no retry: $retryWaits")
    }

    @Test
    fun closedKeepsStoredItemsAndExtraKeys() {
        closedByAuthWindow()
        val (applied, active) = refreshTrakt()
        assertRefusalKeptEverything(applied, active)
    }

    @Test
    fun applyingWithoutAContextKeepsStoredItemsAndExtraKeys() {
        applyingWithoutContext()
        val (applied, active) = refreshTrakt()
        assertRefusalKeptEverything(applied, active)
    }

    /**
     * Control. In Open the lookup is admitted; the refresh really fails (HTTP 500 to the token POST),
     * so the header lookup returns null, exactly as in base. Base behaviour: the pull is an empty
     * success, the adapter's extra keys become empty, and the empty snapshot is merged over the stored
     * Trakt items and persisted. The fix must not change this.
     *
     * O1b D7 (H18): in barrier mode a failed refresh is `Unavailable(Transient)` and keeps the items
     * (`TraktWatchedUnavailableTest`); this control now pins the base-mode half, which is unchanged.
     */
    @Test
    fun controlOpenWithAFailedRefreshStillPullsEmptyAndMergesIt() {
        fake.reply("/oauth/token", 500, "{}")
        IdentityGate.barrierMode = false
        val (applied, active) = try { refreshTrakt() } finally { IdentityGate.barrierMode = true }
        assertTrue(active)
        assertTrue(applied, "an empty pull is still a successful pull")
        // Exactly one: the pull's own call (one call does not retry: a 500 returns false once). The
        // library observer's preload, the one other sender seen, is held off in enter().
        val requests = fake.requests.toList()
        assertEquals(
            1,
            requests.count { it.method == "POST" && it.path == "/oauth/token" && refreshTokenOf(it.body) == "refresh_token=refresh-1" },
            "the refresh was really attempted, once; ${requests.size} request(s): ${requests.map { "${it.method} ${it.path} ${refreshTokenOf(it.body)} from ${it.caller}" }}",
        )
        assertEquals(1, requests.size, "nothing else was sent; ${requests.map { "${it.method} ${it.path} ${refreshTokenOf(it.body)} from ${it.caller}" }}")
        val stored = storedTrakt(1)
        assertEquals(emptySet(), stored.items, "base: the empty snapshot replaces the stored Trakt items")
        assertEquals(emptySet(), stored.extraKeys, "base: the extra watched keys are emptied")
    }

    /** Control. A sign-in that is not there at all (no refresh token): null, the same empty success. */
    @Test
    fun controlOpenWithNoRefreshTokenStillPullsEmptyAndMergesIt() {
        TraktAuthStorage.savePayload(
            1,
            json.encodeToString(
                TraktAuthState(
                    accessToken = "access-1", refreshToken = null, tokenType = "bearer",
                    createdAt = 1_000L, expiresIn = 100, username = "user-1", userSlug = "slug-1",
                ),
            ),
        )
        TraktAuthRepository.clearLocalState()
        TraktAuthRepository.ensureLoaded(1)
        val (applied, active) = refreshTrakt()
        assertTrue(active)
        assertTrue(applied)
        assertTrue(fake.requests.isEmpty(), "nothing to refresh with: ${fake.requests.map { "${it.method} ${it.path} ${refreshTokenOf(it.body)} from ${it.caller}" }}")
        val stored = storedTrakt(1)
        assertEquals(emptySet(), stored.items)
        assertEquals(emptySet(), stored.extraKeys)
    }
}
