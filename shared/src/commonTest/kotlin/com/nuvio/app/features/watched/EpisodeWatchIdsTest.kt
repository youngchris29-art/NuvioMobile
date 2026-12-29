package com.nuvio.app.features.watched

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The ids an episode's watch state is read and cleared under: which metadata proves the listing id, the
 * content ids that follow, and the playback ids looked up under each.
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

    // ==================================================================================== lookups

    @Test
    fun aNumberedEpisodeIsLookedUpUnderEachParentsOwnPlaybackId() {
        assertEquals(
            listOf(EpisodeLookup("tt456", "tt456:1:2"), EpisodeLookup("tmdb:123", "tmdb:123:1:2")),
            both.badgeLookups(1, 2, "opaque"),
        )
        assertEquals(
            listOf(EpisodeLookup("tmdb:123", "tmdb:123:1:2"), EpisodeLookup("tt456", "tt456:1:2")),
            reversed.badgeLookups(1, 2, null),
        )
        assertEquals(listOf(EpisodeLookup("tt456", "tt456:1:2")), resolvedOnly.badgeLookups(1, 2, "opaque"))
    }

    @Test
    fun startOverAddsTheActionsOwnVideoIdUnderEachParent() {
        assertEquals(
            listOf(
                EpisodeLookup("tt456", "tt456:1:2"), EpisodeLookup("tmdb:123", "tmdb:123:1:2"),
                EpisodeLookup("tt456", "opaque"), EpisodeLookup("tmdb:123", "opaque"),
            ),
            both.startOverLookups(1, 2, "opaque"),
        )
        // The action's id is the resolved parent's own playback id: it is not looked up twice there.
        assertEquals(
            listOf(
                EpisodeLookup("tt456", "tt456:1:2"), EpisodeLookup("tmdb:123", "tmdb:123:1:2"),
                EpisodeLookup("tmdb:123", "tt456:1:2"),
            ),
            both.startOverLookups(1, 2, "tt456:1:2"),
        )
        assertEquals(
            listOf(
                EpisodeLookup("tmdb:123", "tmdb:123:1:2"), EpisodeLookup("tt456", "tt456:1:2"),
                EpisodeLookup("tt456", "tmdb:123:1:2"),
            ),
            reversed.startOverLookups(1, 2, "tmdb:123:1:2"),
        )
        assertEquals(both.badgeLookups(1, 2, null), both.startOverLookups(1, 2, " "), "a blank video id adds nothing")
    }

    @Test
    fun withoutBothNumbersTheVideosOwnIdIsLookedUpElseTheTitles() {
        for ((season, episode) in listOf(1 to null, null to 2, null to null)) {
            val opaque = listOf(EpisodeLookup("tt456", "opaque"), EpisodeLookup("tmdb:123", "opaque"))
            assertEquals(opaque, both.badgeLookups(season, episode, "opaque"), "badge $season/$episode")
            assertEquals(opaque, both.startOverLookups(season, episode, "opaque"), "Start Over $season/$episode")
            for (blank in listOf(null, "", " ")) {
                val titles = listOf(EpisodeLookup("tt456", "tt456"), EpisodeLookup("tmdb:123", "tmdb:123"))
                assertEquals(titles, both.badgeLookups(season, episode, blank), "badge $season/$episode, blank video id")
                assertEquals(titles, both.startOverLookups(season, episode, blank), "Start Over $season/$episode, blank video id")
            }
        }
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
