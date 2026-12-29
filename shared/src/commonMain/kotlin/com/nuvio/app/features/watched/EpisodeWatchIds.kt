package com.nuvio.app.features.watched

import com.nuvio.app.features.details.MetaDetailsUiState
import com.nuvio.app.features.details.MetaRequestResolution
import com.nuvio.app.features.watching.domain.WatchingContentRef
import com.nuvio.app.features.watching.domain.buildPlaybackVideoId
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.watchProgressEntryFreshnessComparator

/**
 * The ids one title's episode state may be stored under: [resolvedId], the loaded metadata's own id,
 * which every mark is written under, and [provenListingId], the id the page was opened with, when that
 * metadata is known to answer it (see [episodeWatchIds]). Trackers are asked for progress under the
 * listing id when the page opens, so both are read, and an unmark clears both.
 */
data class EpisodeWatchIds(val resolvedId: String, val provenListingId: String?) {
    /** The listing id when it is a second id: not blank and not the resolved one. */
    internal val secondId: String?
        get() = provenListingId?.takeIf { it.isNotBlank() && it.trim() != resolvedId.trim() }

    /** The resolved id first: on a tie its row wins. */
    val contentIds: List<String>
        get() = listOfNotNull(resolvedId, secondId)

    /**
     * One episode's progress among [rows], under each id in turn. The one rule for it: the badge and Start
     * Over read by it and an unmark clears by it, so none of them sees a row the others miss. No number on a
     * row may contradict the episode's. A row with both numbers then counts whatever its video id; a row that
     * lacks one counts only when its video id names the episode, as built from either id. An episode without
     * both numbers goes by [videoId], and by nothing when the numbers on that id's rows, across the title,
     * are several episodes'.
     */
    internal fun episodeRows(rows: List<WatchProgressEntry>, season: Int?, episode: Int?, videoId: String?): List<WatchProgressEntry> {
        val numbered = season != null && episode != null
        // The rule reads the id only; the type plays no part in a playback id.
        val playbackIds = contentIds.map { id ->
            buildPlaybackVideoId(WatchingContentRef(type = "", id = id), season, episode, fallbackVideoId = videoId)
        }
        val found = contentIds.flatMap { id ->
            rows.filter { row ->
                val complete = row.seasonNumber != null && row.episodeNumber != null
                row.parentMetaId == id && ((numbered && complete) || row.videoId in playbackIds) &&
                    agree(season, row.seasonNumber) && agree(episode, row.episodeNumber)
            }
        }
        val oneEpisode = numbered ||
            (found.mapNotNull { it.seasonNumber }.distinct().size <= 1 && found.mapNotNull { it.episodeNumber }.distinct().size <= 1)
        return if (oneEpisode) found else emptyList()
    }

    /** The newest of [episodeRows]; on a tie between the ids the resolved one's. */
    internal fun newestEpisodeRow(rows: List<WatchProgressEntry>, season: Int?, episode: Int?, videoId: String?): WatchProgressEntry? =
        episodeRows(rows, season, episode, videoId).groupBy { it.parentMetaId }.values
            .mapNotNull { it.maxWithOrNull(watchProgressEntryFreshnessComparator) }
            .maxByOrNull { it.lastUpdatedEpochMs }

    private fun agree(wanted: Int?, stored: Int?): Boolean = wanted == null || stored == null || wanted == stored
}

/**
 * The ids of the metadata in this one emission, for a page opened as [type] and [listingId]; null without
 * metadata. The listing id is taken only when the emission's own request key names it, and never when the
 * metadata visibly names another title: an unmark deletes under it, so a guess could delete another
 * title's rows.
 */
fun MetaDetailsUiState.episodeWatchIds(type: String, listingId: String): EpisodeWatchIds? {
    val meta = meta ?: return null
    val resolvedOnly = EpisodeWatchIds(resolvedId = meta.id, provenListingId = null)
    if (requestKey != MetaRequestResolution.requestKey(type, listingId)) return resolvedOnly
    if (listingId.isBlank() || listingId.trim() == meta.id.trim()) return resolvedOnly
    if (contradicts(listingId, meta.id, meta.imdbId)) return resolvedOnly
    return EpisodeWatchIds(resolvedId = meta.id, provenListingId = listingId)
}

/** Whether two ids of one kind name different titles: two IMDb ids, or two TMDB numbers. */
private fun contradicts(listingId: String, metaId: String, metaImdbId: String?): Boolean {
    val listingImdb = listingId.imdbIdOrNull()
    val metaImdb = metaId.imdbIdOrNull() ?: metaImdbId?.imdbIdOrNull()
    if (listingImdb != null && metaImdb != null) return listingImdb != metaImdb
    val listingTmdb = MetaRequestResolution.parseTmdbId(listingId.trim()) ?: return false
    val metaTmdb = MetaRequestResolution.parseTmdbId(metaId.trim()) ?: return false
    return listingTmdb != metaTmdb
}

private fun String.imdbIdOrNull(): String? = trim().lowercase().takeIf { it.startsWith("tt") }
