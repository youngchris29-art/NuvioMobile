package com.nuvio.app.features.watched

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsUiState
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The ids an episode's watch state is read and cleared under: which metadata proves the listing id, the
 * content ids that follow, and which progress rows are one episode's.
 */
class EpisodeWatchIdsTest {
    private val both = EpisodeWatchIds(resolvedId = "tt456", provenListingId = "tmdb:123")
    private val reversed = EpisodeWatchIds(resolvedId = "tmdb:123", provenListingId = "tt456")
    private val resolvedOnly = EpisodeWatchIds(resolvedId = "tt456", provenListingId = null)

    // ================================================================================ content ids

    @Test
    fun theContentIdsAreTheResolvedIdThenADifferentListingId() {
        assertEquals(listOf("tt456"), resolvedOnly.contentIds, "no listing id")
        assertEquals(listOf("tt456"), EpisodeWatchIds("tt456", " ").contentIds, "a blank listing id")
        assertEquals(listOf("tt456"), EpisodeWatchIds("tt456", " tt456 ").contentIds, "the same id")
        assertEquals(listOf("tt456", "tmdb:123"), both.contentIds)
        assertEquals(listOf("tmdb:123", "tt456"), reversed.contentIds)
    }

    // ============================================================================= an episode's rows

    private fun row(parent: String, videoId: String, season: Int? = 1, episode: Int? = 2, updated: Long = 1) = WatchProgressEntry(
        contentType = "series", parentMetaId = parent, parentMetaType = "series", videoId = videoId, title = "Episode",
        seasonNumber = season, episodeNumber = episode, lastPositionMs = 1_000L, durationMs = 100_000L, lastUpdatedEpochMs = updated,
    )

    @Test
    fun aNumberedEpisodesRowsAreThoseWithItsNumbersUnderEitherId() {
        val own = listOf("tt456", "tmdb:123").flatMap { parent ->
            listOf("tt456:1:2", "tmdb:123:1:2", "opaque").map { row(parent, it) } + row(parent, "$parent:1:2", season = null, episode = null)
        }
        val others = listOf("tt456", "tmdb:123").flatMap { parent ->
            listOf(
                row(parent, "$parent:1:2", episode = 3), row(parent, "$parent:1:2", season = 2), row(parent, "opaque", episode = 3),
                row(parent, "opaque", season = null, episode = null), row(parent, "opaque", season = null),
            )
        } + row("tt999", "tt456:1:2") + row("tt999", "opaque")
        assertEquals(own, both.episodeRows(others + own, 1, 2, "opaque"))
        assertEquals(own.filter { it.parentMetaId == "tt456" }, resolvedOnly.episodeRows(others + own, 1, 2, null))
    }

    @Test
    fun withoutBothNumbersTheVideosOwnIdDecidesElseTheTitles() {
        for ((season, episode) in listOf(1 to null, null to 2, null to null)) {
            val opaque = listOf(row("tt456", "opaque", season, episode), row("tmdb:123", "opaque", season, episode))
            val titles = listOf(row("tt456", "tt456", season, episode), row("tmdb:123", "tmdb:123", season, episode))
            assertEquals(opaque, both.episodeRows(titles + opaque, season, episode, "opaque"), "$season/$episode")
            for (blank in listOf(null, "", " ")) assertEquals(titles, both.episodeRows(titles + opaque, season, episode, blank), "$season/$episode, blank")
        }
        // The one number that is known has to agree.
        assertEquals(emptyList(), both.episodeRows(listOf(row("tt456", "opaque", season = 2, episode = null)), 1, null, "opaque"))
    }

    @Test
    fun aVideoIdSharedByTwoEpisodesNamesNeitherWithoutNumbers() {
        val shared = listOf(row("tt456", "opaque", episode = 2), row("tt456", "opaque", episode = 3))
        assertEquals(emptyList(), both.episodeRows(shared, null, null, "opaque"))
        assertEquals(listOf(shared[1]), both.episodeRows(shared, 1, 3, "opaque"))
    }

    /** The two episodes may be stored under different ids of the title. */
    @Test
    fun aVideoIdSharedAcrossTheTitlesIdsNamesNeitherWithoutNumbers() {
        val shared = listOf(row("tt456", "opaque", episode = 1), row("tmdb:123", "opaque", episode = 2))
        for (season in listOf(1, null)) {
            assertEquals(emptyList(), both.episodeRows(shared, season, null, "opaque"), "season $season")
            assertNull(both.newestEpisodeRow(shared, season, null, "opaque"), "season $season")
        }
        // Under one proven id the other parent's row is another title's: nothing is ambiguous.
        assertEquals(shared.take(1), resolvedOnly.episodeRows(shared, 1, null, "opaque"))
        // A row without the number contradicts nothing.
        val sameEpisode = listOf(shared[0], row("tmdb:123", "opaque", season = null, episode = null))
        assertEquals(sameEpisode, both.episodeRows(sameEpisode, null, null, "opaque"))
    }

    /** A row that lacks a number may carry the video id built from the title's other id. */
    @Test
    fun aRowLackingANumberIsNamedByTheVideoIdOfEitherId() {
        for ((parent, other) in listOf("tt456" to "tmdb:123", "tmdb:123" to "tt456")) {
            val own = listOf(1 to null, null to 2, null to null).map { (season, episode) -> row(parent, "$other:1:2", season, episode) }
            val others = listOf(row(parent, "$other:1:3", episode = null), row(parent, "$other:1:2", season = null, episode = 3), row(parent, "tt999:1:2", episode = null))
            assertEquals(own, both.episodeRows(others + own, 1, 2, null), parent)
        }
        // An unproven id names nothing.
        assertEquals(emptyList(), resolvedOnly.episodeRows(listOf(row("tt456", "tmdb:123:1:2", episode = null)), 1, 2, null))
    }

    /** A row's video id names the episode only while no number on the row says otherwise. */
    @Test
    fun aRowsOneKnownNumberHasToAgree() {
        for (parent in listOf("tt456", "tmdb:123")) {
            val videoId = "$parent:1:2"
            val agreeing = listOf(row(parent, videoId, season = null), row(parent, videoId, episode = null))
            val contradicting = listOf(row(parent, videoId, season = null, episode = 3), row(parent, videoId, season = 2, episode = null))
            assertEquals(agreeing, both.episodeRows(contradicting + agreeing, 1, 2, null), parent)
            assertNull(both.newestEpisodeRow(contradicting, 1, 2, null), parent)
        }
    }

    @Test
    fun theNewestRowWinsAndTheResolvedIdOnATie() {
        val listing = row("tmdb:123", "opaque", updated = 5)
        assertEquals(listing, both.newestEpisodeRow(listOf(row("tt456", "tt456:1:2", updated = 4), listing), 1, 2, null))
        val tie = row("tt456", "tt456:1:2", updated = 5)
        assertEquals(tie, both.newestEpisodeRow(listOf(listing, tie), 1, 2, null))
        assertNull(both.newestEpisodeRow(emptyList(), 1, 2, null))
    }

    // ================================================================================ association

    private fun state(metaId: String, imdbId: String? = null, key: String? = "series:tmdb:123") =
        MetaDetailsUiState(meta = MetaDetails(id = metaId, type = "series", name = "Show", imdbId = imdbId), requestKey = key)

    private fun resolved(id: String) = EpisodeWatchIds(resolvedId = id, provenListingId = null)

    @Test
    fun theListingIdIsProvenOnlyByTheMetadataOfItsOwnRequest() {
        assertNull(MetaDetailsUiState(requestKey = "series:tmdb:123").episodeWatchIds("series", "tmdb:123"), "no metadata")
        assertEquals(resolved("tt456"), state("tt456", key = null).episodeWatchIds("series", "tmdb:123"), "no request key")
        assertEquals(resolved("tt456"), state("tt456", key = "series:tmdb:9").episodeWatchIds("series", "tmdb:123"), "another title's request")
        assertEquals(resolved("tt456"), state("tt456", key = "movie:tmdb:123").episodeWatchIds("series", "tmdb:123"), "another type's request")
        assertEquals(both, state("tt456").episodeWatchIds("series", "tmdb:123"))
    }

    @Test
    fun metadataThatNamesAnotherTitleProvesNothing() {
        assertEquals(resolved("tt999"), state("tt999", key = "series:tt456").episodeWatchIds("series", "tt456"), "two IMDb ids")
        assertEquals(
            resolved("tmdb:123"), state("tmdb:123", imdbId = "tt999", key = "series:tt456").episodeWatchIds("series", "tt456"),
            "the metadata's own IMDb id is another title's",
        )
        assertEquals(resolved("tmdb:9"), state("tmdb:9").episodeWatchIds("series", "tmdb:123"), "two TMDB numbers")
        // Nothing contradicts these.
        assertEquals(reversed, state("tmdb:123", imdbId = "tt456", key = "series:tt456").episodeWatchIds("series", "tt456"))
        assertEquals(reversed, state("tmdb:123", key = "series:tt456").episodeWatchIds("series", "tt456"))
    }

    @Test
    fun anEqualOrBlankListingIdIsNoSecondId() {
        assertEquals(resolved("tt456"), state("tt456", key = "series:tt456").episodeWatchIds("series", "tt456"))
        assertEquals(resolved("tt456"), state("tt456", key = "series: ").episodeWatchIds("series", " "))
    }
}
