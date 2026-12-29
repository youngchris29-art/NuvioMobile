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
     * Over read by it and an unmark clears by it, so none of them sees a row the others miss. A numbered
     * episode's rows are those with its numbers, whatever their video id; a row that lacks a number counts
     * only when its video id names the episode. An episode without both numbers goes by [videoId], and by
     * nothing when that id's rows are several episodes'.
     */
    internal fun episodeRows(rows: List<WatchProgressEntry>, season: Int?, episode: Int?, videoId: String?): List<WatchProgressEntry> =
        contentIds.flatMap { id -> rowsUnder(id, rows, season, episode, videoId) }

    /** The newest of [episodeRows]; on a tie between the ids the resolved one's. */
    internal fun newestEpisodeRow(rows: List<WatchProgressEntry>, season: Int?, episode: Int?, videoId: String?): WatchProgressEntry? =
        contentIds.mapNotNull { id -> rowsUnder(id, rows, season, episode, videoId).maxWithOrNull(watchProgressEntryFreshnessComparator) }
            .maxByOrNull { it.lastUpdatedEpochMs }

    private fun rowsUnder(id: String, rows: List<WatchProgressEntry>, season: Int?, episode: Int?, videoId: String?): List<WatchProgressEntry> {
        // The rule reads the id only; the type plays no part in a playback id.
        val playbackId = buildPlaybackVideoId(WatchingContentRef(type = "", id = id), season, episode, fallbackVideoId = videoId)
        if (season != null && episode != null) {
            return rows.filter { row ->
                row.parentMetaId == id &&
                    if (row.seasonNumber == null || row.episodeNumber == null) row.videoId == playbackId
                    else row.seasonNumber == season && row.episodeNumber == episode
            }
        }
        val named = rows.filter { row ->
            row.parentMetaId == id && row.videoId == playbackId &&
                (season == null || row.seasonNumber == season) && (episode == null || row.episodeNumber == episode)
        }
        return named.takeIf { found -> found.distinctBy { it.seasonNumber to it.episodeNumber }.size <= 1 }.orEmpty()
    }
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
