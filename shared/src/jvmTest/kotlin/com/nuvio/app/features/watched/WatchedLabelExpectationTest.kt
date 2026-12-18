package com.nuvio.app.features.watched

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * E1 (code round 1): the two NuvioTV toggles that decide mark or unmark from the live state carry the
 * watched state their pressed label showed ([WatchingActions.togglePosterWatchedAsync] with
 * `expectWatched`, the hold menu's series item; [WatchedRepository.toggleWatched] with
 * `expectWatched`, Detail's Watched button). A change of that state between the press and the
 * section drops the toggle and logs it by site; a matching state acts as before.
 */
class WatchedLabelExpectationTest {
    private class NoSends : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val episode1 = MetaVideo("show:1:1", "Episode 1", released = "2020-01-01", season = 1, episode = 1)
    private val episode2 = MetaVideo("show:1:2", "Episode 2", released = "2020-01-08", season = 1, episode = 2)
    private val meta = MetaDetails(id = "show", type = "series", name = "Show", videos = listOf(episode1, episode2))
    private val seriesPreview = MetaPreview(id = "show", type = "series", name = "Show")
    private val movie = WatchedItem(id = "tt-movie", type = "movie", name = "Movie", markedAtEpochMs = 0L)
    private val progressRow = sweepEntry("show:1:1", parentMetaId = "show", type = "series", season = 1, episode = 1)

    private lateinit var refA: ProfileRef
    private lateinit var savedWatchedAdapter: WatchedSyncAdapter
    private lateinit var savedProgressAdapter: ProgressSyncAdapter
    private lateinit var savedFetch: suspend (String, String) -> MetaDetails?
    private lateinit var savedLaunch: (suspend () -> Unit) -> Unit
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()
    private val pending = mutableListOf<suspend () -> Unit>()

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchedLabelExpectationTest")
        savedWatchedAdapter = WatchedRepository.syncAdapter
        savedProgressAdapter = WatchProgressRepository.syncAdapter
        savedFetch = WatchingActions.fetchMeta
        savedLaunch = WatchingActions.launchAction
        WatchedRepository.syncAdapter = NoSends()
        WatchProgressRepository.syncAdapter = RecordingSyncAdapter()
        WatchingActions.fetchMeta = { _, _ -> meta }
        WatchingActions.launchAction = { pending += it }
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        refA = OwnerFixture.enter(slot = 1, entries = listOf(progressRow))
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if ("[WatchState]" in message) lines += message
            }
        })
    }

    @AfterTest
    fun tearDown() {
        try {
            Logger.setLogWriters(savedWriters)
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
        } finally {
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            WatchingActions.fetchMeta = savedFetch
            WatchingActions.launchAction = savedLaunch
            WatchedRepository.syncAdapter = savedWatchedAdapter
            WatchProgressRepository.syncAdapter = savedProgressAdapter
            PersistedSignInKeys.blank("WatchedLabelExpectationTest")
        }
    }

    private fun watched(id: String, season: Int? = null, episode: Int? = null): Boolean =
        WatchStateOwner.view.value.watched.items.any { it.id == id && it.season == season && it.episode == episode }

    private fun episodeMarks(): Set<Int?> = WatchStateOwner.view.value.watched.items.filter { it.id == "show" }.mapTo(mutableSetOf()) { it.episode }

    private fun assertDroppedAndLogged(site: String) =
        assertTrue(lines.any { it == "[WatchState] watched action dropped op=$site: the state no longer matches its label" }, "$site not dropped and logged: $lines")

    /** The press: the hold menu's series item, dispatched with its label's state, then launched. */
    private fun pressSeriesToggle(labelIsWatched: Boolean) {
        WatchingActions.togglePosterWatchedAsync(seriesPreview, refA, expectWatched = labelIsWatched)
        assertEquals(1, pending.size, "the action was not dispatched")
        runBlocking { pending.removeAt(0)() }
    }

    @Test
    fun aSeriesMarkedBetweenThePressAndTheReadIsNotUnmarkedByMarkAsWatched() {
        WatchedRepository.markWatched(WatchedItem(id = "show", type = "series", name = "Show", markedAtEpochMs = 0L), refA)
        assertTrue(watched("show"))

        pressSeriesToggle(labelIsWatched = false)

        assertTrue(watched("show"), "\"Mark as Watched\" unmarked the series")
        assertDroppedAndLogged("togglePoster.read")
    }

    /** The read before the fetch decides: a change during the fetch cannot turn "Mark as Watched" into an unmark. */
    @Test
    fun aSeriesMarkedDuringTheFetchIsStillMarkedByMarkAsWatched() {
        WatchingActions.fetchMeta = { _, _ ->
            WatchedRepository.markWatched(WatchedItem(id = "show", type = "series", name = "Show", markedAtEpochMs = 0L), refA)
            meta
        }

        pressSeriesToggle(labelIsWatched = false)

        assertEquals(setOf(null, 1, 2), episodeMarks(), "\"Mark as Watched\" did not mark the series and both episodes")
        assertFalse(lines.any { "watched action dropped" in it }, "the read matched the label, yet the toggle was dropped: $lines")
    }

    @Test
    fun aSeriesToggleWhoseLabelStillMatchesMarksTheSeries() {
        pressSeriesToggle(labelIsWatched = false)

        assertEquals(setOf(null, 1, 2), episodeMarks(), "the series and both episodes are marked")
        assertFalse(lines.any { "watched action dropped" in it }, "a matching toggle was dropped: $lines")
    }

    @Test
    fun detailsToggleDoesNotUnmarkATitleMarkedAfterThePress() {
        WatchedRepository.markWatched(movie, refA)

        WatchedRepository.toggleWatched(movie, refA, expectWatched = false)

        assertTrue(watched("tt-movie"), "\"Mark Watched\" unmarked the title")
        assertDroppedAndLogged("watched.toggle")
    }

    @Test
    fun detailsToggleWhoseLabelStillMatchesActs() {
        WatchedRepository.toggleWatched(movie, refA, expectWatched = false)
        assertTrue(watched("tt-movie"), "the toggle did not mark the title")
        WatchedRepository.toggleWatched(movie, refA, expectWatched = true)
        assertFalse(watched("tt-movie"), "the toggle did not unmark the title")
        assertFalse(lines.any { "watched action dropped" in it }, "a matching toggle was dropped: $lines")
    }
}
