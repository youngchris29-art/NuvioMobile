package com.nuvio.app.features.watchprogress

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RowClearTest {
    private fun row(season: Int?, episode: Int?, type: String = "series", videoId: String = "v") =
        sweepEntry(videoId, parentMetaId = "tt456", type = type, season = season, episode = episode)

    private fun clears(vararg clears: RowClear) = trackerRowClears(clears.toList(), WatchProgressEntry::isOneTrackerItem)

    /** Every mix of a row's numbers and the press's: what goes out always names one episode, or nothing does. */
    @Test
    fun aSeriesRowIsNeverSentWithoutBothNumbers() {
        val numbers = listOf(null, 1, 2)
        for (season in numbers) for (episode in numbers) for (pressedSeason in numbers) for (pressedEpisode in numbers) {
            val what = "row ($season, $episode), press ($pressedSeason, $pressedEpisode)"
            val row = row(season, episode)
            val result = clears(RowClear(row, pressedSeason, pressedEpisode))
            val expected = when {
                season != null && episode != null -> listOf(row)
                pressedSeason != null && pressedEpisode != null -> listOf(row.copy(seasonNumber = pressedSeason, episodeNumber = pressedEpisode))
                else -> emptyList()
            }
            assertEquals(expected, result.send, what)
            assertEquals(if (expected == listOf(row)) emptyList() else listOf("v"), result.videoIds, what)
        }
    }

    @Test
    fun aFilmNeedsNoNumbersAndAnUnknownTypeIsNotOne() {
        val film = row(null, null, type = "Movie")
        assertEquals(TrackerRowClears(listOf(film), emptyList()), clears(RowClear(film)))
        for (type in listOf("series", "tv", "anime", "channel", "")) assertFalse(row(null, null, type).isOneTrackerItem(), type)
        assertTrue(row(0, 1).isOneTrackerItem())
    }

    /** Two rows of one episode, one without numbers, are one removal per row and neither is dropped here. */
    @Test
    fun eachRowIsDecidedOnItsOwn() {
        val numbered = row(1, 2, videoId = "a")
        val bare = row(null, null, videoId = "b")
        val result = clears(RowClear(numbered, 1, 2), RowClear(bare, 1, 2), RowClear(bare, null, null))
        assertEquals(listOf(numbered, bare.copy(seasonNumber = 1, episodeNumber = 2)), result.send)
        assertEquals(listOf("b"), result.videoIds)
    }
}
