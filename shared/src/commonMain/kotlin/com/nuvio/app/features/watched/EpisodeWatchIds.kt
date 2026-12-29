package com.nuvio.app.features.watched

import com.nuvio.app.features.details.MetaDetailsUiState
import com.nuvio.app.features.details.MetaRequestResolution
import com.nuvio.app.features.watching.domain.WatchingContentRef
import com.nuvio.app.features.watching.domain.buildPlaybackVideoId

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

    /** Where an episode's progress is looked up: each id's own playback id, as the player writes it. */
    fun badgeLookups(season: Int?, episode: Int?, videoId: String?): List<EpisodeLookup> =
        contentIds.map { id -> lookup(id, season, episode, videoId) }.distinct()

    /** [badgeLookups], then the action's own [videoId] under each id, for a row stored under an opaque one. */
    fun startOverLookups(season: Int?, episode: Int?, videoId: String?): List<EpisodeLookup> {
        val opaque = videoId?.takeIf { it.isNotBlank() } ?: return badgeLookups(season, episode, videoId)
        return (badgeLookups(season, episode, videoId) + contentIds.map { id -> EpisodeLookup(id, opaque) }).distinct()
    }

    /** The playback ids an episode's progress has under [secondId] alone, for a clear bound to that parent. */
    internal fun secondPlaybackIds(season: Int?, episode: Int?, videoId: String?): List<String> =
        badgeLookups(season, episode, videoId).filter { it.contentId == secondId }.map { it.videoId }

    private fun lookup(id: String, season: Int?, episode: Int?, videoId: String?) = EpisodeLookup(
        contentId = id,
        // The rule reads the id only; the type plays no part in a playback id.
        videoId = buildPlaybackVideoId(WatchingContentRef(type = "", id = id), season, episode, fallbackVideoId = videoId),
    )
}

/** One place an episode's progress row can be: the parent it is stored under and its playback id. */
data class EpisodeLookup(val contentId: String, val videoId: String)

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
