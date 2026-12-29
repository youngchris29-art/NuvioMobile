package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watched.EpisodeWatchIds
import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One episode's badge and saved position, read under both ids a title's state may be stored under. */
class WatchViewEpisodeTest {
    private val account = AccountKey.Account("user-episode")
    private val profile = NuvioProfile(id = "srv-a", profileIndex = 1, name = "A")
    private val displayed = WatchStateOwner.displayedActive(
        ProfileState(profiles = listOf(profile), activeProfile = profile, isLoaded = true, listToken = AccountToken(account, 1)),
    )
    private val ids = EpisodeWatchIds(resolvedId = "tt456", provenListingId = "tmdb:123")

    private fun row(parent: String, updated: Long, completed: Boolean) = WatchProgressEntry(
        contentType = "series", parentMetaId = parent, parentMetaType = "series", videoId = "$parent:1:2", title = "Episode",
        seasonNumber = 1, episodeNumber = 2, lastPositionMs = 1_000L, durationMs = 100_000L, lastUpdatedEpochMs = updated,
        isCompleted = completed,
    )

    private fun view(vararg rows: WatchProgressEntry, marked: String? = null) = WatchView(
        ref = checkNotNull(ProfileRef.of(account, profile)), seq = 1, progress = WatchProgressUiState(entries = rows.toList()), baseMode = false,
        watched = WatchedUiState(watchedKeys = setOfNotNull(marked?.let { watchedItemKey("series", it, 1, 2) })),
    )

    private fun WatchView.watched(ids: EpisodeWatchIds = this@WatchViewEpisodeTest.ids) =
        isEpisodeWatched(displayed, "series", ids, season = 1, episode = 2, videoId = "opaque")

    private fun WatchView.newest() = episodeProgress(displayed, ids, season = 1, episode = 2, videoId = null)

    @Test
    fun aMarkUnderEitherIdIsWatched() {
        assertTrue(view(marked = "tt456").watched(), "marked under the resolved id")
        assertTrue(view(marked = "tmdb:123").watched(), "marked under the listing id")
        // A mark wins over an unfinished row.
        assertTrue(view(row("tt456", 9, completed = false), marked = "tmdb:123").watched())
    }

    @Test
    fun aMarkUnderAnUnprovenListingIdIsNotRead() {
        assertFalse(view(row("tmdb:123", 1, completed = true), marked = "tmdb:123").watched(ids.copy(provenListingId = null)))
    }

    @Test
    fun theNewestProgressRowDecides() {
        for ((resolved, listing) in listOf("tt456" to "tmdb:123", "tmdb:123" to "tt456")) {
            assertTrue(view(row(resolved, 2, completed = true), row(listing, 1, completed = false)).watched(), "$resolved finished last")
            assertFalse(view(row(resolved, 2, completed = false), row(listing, 1, completed = true)).watched(), "a rewatch under $resolved")
        }
        assertTrue(view(row("tt456", 1, completed = true)).watched())
        assertTrue(view(row("tmdb:123", 1, completed = true)).watched())
        assertEquals("tt456", view(row("tmdb:123", 1, completed = true), row("tt456", 2, completed = false)).newest()?.parentMetaId)
    }

    /** A finished row counts whatever video id it was stored with; another episode's row under this one's id does not. */
    @Test
    fun aRowUnderAnotherVideoIdIsRead() {
        for (parent in ids.contentIds) for (videoId in listOf("tt456:1:2", "tmdb:123:1:2", "opaque")) {
            val row = row(parent, 1, completed = true).copy(videoId = videoId)
            assertTrue(view(row).watched(), "($parent, $videoId)")
            assertFalse(view(row.copy(episodeNumber = 3)).watched(), "episode 3's ($parent, $videoId)")
        }
    }

    @Test
    fun onATieTheResolvedIdsRowDecides() {
        assertTrue(view(row("tmdb:123", 5, completed = false), row("tt456", 5, completed = true)).watched())
        assertFalse(view(row("tmdb:123", 5, completed = true), row("tt456", 5, completed = false)).watched())
    }

    @Test
    fun nothingStoredIsNotWatched() {
        assertFalse(view().watched())
        assertNull(view().newest())
    }

    @Test
    fun anotherProfilesHeaderReadsNothing() {
        val v = view(row("tt456", 1, completed = true), marked = "tt456")
        assertFalse(v.isEpisodeWatched(null, "series", ids, season = 1, episode = 2, videoId = null))
        assertNull(v.episodeProgress(null, ids, season = 1, episode = 2, videoId = null))
    }
}
