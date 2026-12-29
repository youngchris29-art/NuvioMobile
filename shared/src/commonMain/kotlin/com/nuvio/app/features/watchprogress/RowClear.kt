package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.tracking.MOVIE_LIKE_WATCHED_TYPES

/** One progress row to clear, with the numbers of the episode the press named (null when it named none). */
internal data class RowClear(val row: WatchProgressEntry, val season: Int? = null, val episode: Int? = null)

/** What a clear of single rows does on the tracker: [send] goes out, [videoIds] only leave the tracker's rows held here. */
internal data class TrackerRowClears(val send: List<WatchProgressEntry>, val videoIds: List<String>)

/**
 * The tracker half of a clear of single rows. A row that lacks a number goes out under the pressed
 * episode's; when that has none either, nothing is sent, because Trakt and MDBList read a title without
 * both numbers as "every episode of it". The tracker may then keep its own entry. Removing a whole title
 * is another call ([WatchProgressRepository.removeProgress]) and does not pass here.
 */
internal fun trackerRowClears(
    clears: Collection<RowClear>,
    namesOneItem: (WatchProgressEntry) -> Boolean,
): TrackerRowClears {
    val send = mutableListOf<WatchProgressEntry>()
    val videoIds = mutableListOf<String>()
    for (clear in clears) {
        val row = clear.row
        val lacksANumber = row.seasonNumber == null || row.episodeNumber == null
        val sent = if (lacksANumber && clear.season != null && clear.episode != null) {
            row.copy(seasonNumber = clear.season, episodeNumber = clear.episode)
        } else {
            row
        }
        val names = namesOneItem(sent)
        if (names) send += sent
        // Sent under other numbers than the row shows, or not at all: the tracker's row is found by its video id.
        if (!names || sent != row) videoIds += row.videoId
    }
    return TrackerRowClears(send.distinct(), videoIds.distinct())
}

/** The rule `WatchedItem.isHistoryRemovable` applies to history: an episode with both numbers, or a film. */
internal fun WatchProgressEntry.isOneTrackerItem(): Boolean =
    (seasonNumber != null && episodeNumber != null) ||
        parentMetaType.trim().lowercase() in MOVIE_LIKE_WATCHED_TYPES
