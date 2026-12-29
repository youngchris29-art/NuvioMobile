@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.library.LibrarySourceMode
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktCredentialFixture
import com.nuvio.app.features.trakt.TraktLibraryRepository
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.watched.EpisodeWatchIds
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Clearing one progress row never deletes another episode's playback on Trakt. A row without a season and
 * episode number used to be sent as the bare show, which Trakt's removal reads as every episode of it.
 * Trakt is a recorder: the playback list and every DELETE go through `getHook` / `rawHook`, and
 * FakeTraktHttps closes the real network for this JVM. The account holds S1E2 (playback 102, the pressed
 * episode) and S1E3 (103, another episode).
 */
class TraktWholeShowClearTest {
    private class NoSends : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val repo = TraktProgressRepository
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var fake: FakeTraktHttps
    private lateinit var savedAdapter: WatchedSyncAdapter
    private val libraryHeaders = TraktLibraryRepository.authorizedHeadersSource
    private val deletes = CopyOnWriteArrayList<String>()
    private var rowsLeft = -1

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("TraktWholeShowClearTest")
        TraktLibraryRepository.authorizedHeadersSource = { null }
        TraktSettingsRepository.applyFromRemoteSync(WatchProgressSource.NUVIO_SYNC, LibrarySourceMode.LOCAL, null)
        drainTraktAuthLaunches()
        fake = FakeTraktHttps()
        savedAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = NoSends()
        TraktAuthStorage.savePayload(1, json.encodeToString(TraktAuthState(
            accessToken = "access-1", refreshToken = "refresh-1", tokenType = "bearer",
            createdAt = 4_000_000_000L, expiresIn = 1_000_000_000, username = "user-1", userSlug = "slug-1",
        )))
    }

    @AfterTest
    fun leave() {
        TraktLibraryRepository.authorizedHeadersSource = libraryHeaders
        try {
            fake.releaseAll()
            repo.resetSeamsForTest()
            repo.resetStateForTest()
            OwnerFixture.exit(slot = 1)
            WatchedRepository.syncAdapter = savedAdapter
            drainTraktAuthLaunches()
        } finally {
            try { PersistedSignInKeys.blank("TraktWholeShowClearTest") } finally { fake.close() }
        }
    }

    private fun launched(): Set<Job> {
        val field = WatchProgressRepository::class.java.getDeclaredField("syncScope").apply { isAccessible = true }
        return (field.get(WatchProgressRepository) as CoroutineScope).coroutineContext[Job]!!.children.toSet()
    }

    /** The playback ids deleted on the fake account when [video] of a page ([resolved], [listing]) is unmarked over one saved row. */
    private fun deletedBy(
        resolved: String, listing: String, video: MetaVideo, parent: String, videoId: String, season: Int?, episode: Int?,
        press: ((ProfileRef) -> Unit)? = null,
    ): Set<String> {
        val ref = OwnerFixture.enter(slot = 1)
        CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        drainTraktAuthLaunches()
        repo.resetSeamsForTest()
        repo.resetStateForTest()
        // Trakt names a show by its IMDb id when it has one: it knows the show under the row's parent here.
        val showIds = if (parent.startsWith("tt")) """{"imdb":"$parent","tmdb":123}""" else """{"tmdb":123}"""
        fun item(id: Int, number: Int) = """{"id":$id,"progress":40.0,"show":{"title":"Show","ids":$showIds},"episode":{"season":1,"number":$number}}"""
        repo.headersProvider = { TraktCredentialFixture.answer(mapOf("Authorization" to "Bearer made-up")) }
        repo.authenticatedProvider = { true }
        deletes.clear()
        repo.getHook = { url, _ ->
            val left = listOf(102 to 2, 103 to 3).filterNot { (id, _) -> "$id" in deletes }
            if (url.substringBefore('?').endsWith("/sync/playback/episodes")) left.joinToString(",", "[", "]") { (id, number) -> item(id, number) } else "[]"
        }
        repo.rawHook = { method, url, _, _ ->
            if (method == "DELETE") deletes += url.substringAfterLast('/')
            RawHttpResponse(status = 204, statusText = "", url = url, body = "", headers = emptyMap())
        }
        assertTrue(WatchProgressRepository.activateSourceFor(checkNotNull(WatchStateOwner.loadedSeq()), WatchProgressSource.TRAKT), "Trakt is not the source")
        repo.applyOptimisticProgress(
            sweepEntry(videoId, parentMetaId = parent, type = "series", season = season, episode = episode)
                .copy(lastUpdatedEpochMs = System.currentTimeMillis(), title = "Show"),
        )
        assertTrue(WatchProgressRepository.activateSourceFor(checkNotNull(WatchStateOwner.loadedSeq()), WatchProgressSource.TRAKT))
        assertTrue(WatchStateOwner.view.value.progress.entries.any { it.videoId == videoId && it.parentMetaId == parent }, "the row ($parent, $videoId) is not shown")
        val before = launched()
        val meta = MetaDetails(id = resolved, type = "series", name = "Show", videos = listOf(video))
        if (press != null) press(ref) else {
            WatchingActions.toggleEpisodeWatched(meta, video, isCurrentlyWatched = true, ref = ref, ids = EpisodeWatchIds(resolved, listing))
        }
        runBlocking { (launched() - before).forEach { withTimeoutOrNull(5_000) { it.join() } } }
        rowsLeft = WatchStateOwner.view.value.progress.entries.count { it.videoId == videoId }
        return deletes.toSet()
    }

    private val numbered = MetaVideo("opaque-2", "Episode 2", released = "2020-01-08", season = 1, episode = 2)
    private val numberless = MetaVideo("opaque-x", "Special", released = "2020-01-08", season = null, episode = null)

    private val bothWays = listOf("tt456" to "tmdb:123", "tmdb:123" to "tt456")

    @Test
    fun aRowWithItsNumbersDeletesItsOwnEpisode() {
        assertEquals(setOf("102"), deletedBy("tt456", "tmdb:123", numbered, "tt456", "tt456:1:2", 1, 2))
        assertEquals(0, rowsLeft)
    }

    /** The pressed episode's numbers go out for a row that lacks one, whichever id the row or its video id uses. */
    @Test
    fun aRowLackingANumberDeletesThePressedEpisodeOnly() {
        for ((resolved, listing) in bothWays) for (parent in listOf(resolved, listing)) for (id in listOf(resolved, listing)) {
            for ((season, episode) in listOf(null to null, 1 to null, null to 2)) {
                val what = "page ($resolved, $listing), row ($parent, $id:1:2, $season, $episode)"
                assertEquals(setOf("102"), deletedBy(resolved, listing, numbered, parent, "$id:1:2", season, episode), what)
                assertEquals(0, rowsLeft, what)
            }
        }
    }

    /** An episode without numbers cannot be named to Trakt: its row goes here, and nothing is sent. */
    @Test
    fun anEpisodeWithoutNumbersClearsItsRowAndSendsNothing() {
        for ((resolved, listing) in bothWays) for (parent in listOf(resolved, listing)) {
            assertEquals(emptySet(), deletedBy(resolved, listing, numberless, parent, "opaque-x", null, null), "page ($resolved, $listing), row under $parent")
            assertEquals(0, rowsLeft, "page ($resolved, $listing), row under $parent")
        }
    }

    /** The clears by video id (a series mark, Continue Watching) follow the same rule. */
    @Test
    fun aClearByVideoIdNeverReachesTheWholeShow() {
        for (parent in listOf("tt456", null)) {
            val deleted = deletedBy("tt456", "tmdb:123", numbered, "tt456", "tt456:1:2", null, null) {
                WatchProgressRepository.clearProgress("tt456:1:2", parentMetaId = parent)
            }
            assertEquals(emptySet(), deleted, "parent $parent")
            assertEquals(0, rowsLeft, "parent $parent")
        }
    }

    /** The phone's Remove names the title itself, so it still removes all of it. */
    @Test
    fun removingTheTitleStillDeletesEveryEpisode() {
        assertEquals(setOf("102", "103"), deletedBy("tt456", "tmdb:123", numbered, "tt456", "tt456:1:2", null, null) {
            WatchProgressRepository.removeProgress(contentId = "tt456")
        })
    }
}
