package com.nuvio.app.features.mdblist

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.tracking.TrackingSeekScrobblePolicy
import com.nuvio.app.features.watched.watchedItemKey
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MdbListTrackingAdaptersTest {
    @Test
    fun progressAndWatchedPortsExposeCachedEpisodesAndClearOnProfileChange() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seed(h.snapshot().copy(watched = listOf(mdbListTestEpisode())))
        h.repository.ensureLoaded()
        val scrobble = MdbListScrobbleService(h.http.api, h.repository)
        val progress = MdbListTrackingProgressProvider(h.repository, scrobble, mdbListTestEpisodeMappings(), h.http.store, h.activeProfile, {})
        val watched = MdbListWatchedSyncAdapter(h.repository, MdbListHistoryService(h.http.api, h.repository), mdbListTestEpisodeMappings(), h.http.store, h.activeProfile)
        assertTrue(progress.snapshot().entries.single().isCompleted)
        assertTrue(progress.ownsCompletedHistoryProjection)
        assertEquals(setOf("tt1", "imdb:tt1", "tmdb:1"), progress.showIdSiblings()["tt1"])
        assertEquals("tt1:1:1", watched.pull(1, 100).single().videoId)
        assertTrue(watchedItemKey("series", "tmdb:1", 1, 1) in watched.pullExtraWatchedKeys(1))
        h.switch(2, 99)
        assertTrue(progress.snapshot().entries.isEmpty())
        expectMdbListFailure<CancellationException> { watched.pull(1, 100) }
    }

    @Test
    fun sharedScrobblerUsesSeekPolicyAndRejectsWrongProfileBeforeWriting() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        val writer = MdbListTrackingWrites(h.repository, MdbListHistoryService(h.http.api, h.repository),
            MdbListScrobbleService(h.http.api, h.repository), mdbListTestEpisodeMappings(), { null })
        assertEquals(TrackingSeekScrobblePolicy.STOP_AND_RESTART, writer.seekScrobblePolicy)
        val event = TrackingScrobbleEvent(TrackingMediaReference(TrackingMediaKind.MOVIE, ids = TrackingExternalIds(tmdb = 1)), 50.45989227294922)
        // O2 B1b: the wrong-profile case is a wrong-owner case now, on the real barrier (TrackerBoundReadTest, jvmTest).
        writer.scrobble(PlaybackOwner(ProfileRef(AccountKey.None, 2, Incarnation.Guest)), TrackingScrobbleAction.PAUSE, event)
        assertTrue(h.http.engine.requests.isEmpty(), "an owner with no scope sends nothing")
        h.http.reply(body = """{"action":"pause","progress":50.45,"paused_at":"$MDBLIST_TEST_TIME"}""")
        writer.scrobbleIn(h.repository.currentScope(), {}, TrackingScrobbleAction.PAUSE, event)
        assertEquals("50.45", mdbListResponseElement(h.http.engine.requests.single().body).objectValue().text("progress"))
        assertEquals(50.45f, h.repository.currentProjection().progress.single().progressPercent)
    }

    @Test
    fun libraryTitleOnlyInACustomListIsNotInTheDefaultList() = runTest {
        val provider = defaultListProvider(backgroundScope)
        val item = LibraryItem("tt2", "movie", "Listed", savedAtEpochMs = 0)
        assertTrue(provider.contains("tt2", "movie"), "the fixture holds it in the custom list")
        assertEquals(false, provider.isInDefaultList(item))
    }

    @Test
    fun libraryWatchlistedTitleIsInTheDefaultList() = runTest {
        val provider = defaultListProvider(backgroundScope)
        assertEquals(true, provider.isInDefaultList(LibraryItem("tt1", "movie", "Watchlisted", savedAtEpochMs = 0)))
        // An add-on page: its own id and type name, the IMDb id the press matches by.
        val fromAddonPage = LibraryItem("kitsu:1376", "anime", "Show", imdbId = "tt3", savedAtEpochMs = 0)
        assertEquals(true, provider.isInDefaultList(fromAddonPage))
        assertEquals(false, provider.isInDefaultList(LibraryItem("tt9", "movie", "Absent", savedAtEpochMs = 0)))
    }

    /** Watchlist: movie tt1 and show tt3. Custom list: movie tt2. */
    private suspend fun defaultListProvider(scope: CoroutineScope): MdbListTrackingLibraryProvider {
        val h = MdbListSyncTestHarness(scope)
        fun entry(type: MdbListItemType, imdb: String) =
            MdbListLibraryItem(type, MdbListMedia(MdbListIds(imdb = imdb), imdb))
        h.seedLibrary(
            mdbListLibrarySnapshot(h.http.now).copy(
                itemsByList = mapOf(
                    MDBLIST_WATCHLIST_KEY to listOf(entry(MdbListItemType.MOVIE, "tt1"), entry(MdbListItemType.SHOW, "tt3")),
                    MDBLIST_TEST_LIST_KEY to listOf(entry(MdbListItemType.MOVIE, "tt2")),
                ),
            ),
        )
        h.repository.ensureLoaded()
        return MdbListTrackingLibraryProvider(h.libraryService(scope), h.repository, {})
    }

    @Test
    fun libraryPortRetainsDistinctTabsAndHonorsMembershipProfile() = runTest {
        val h = MdbListSyncTestHarness(backgroundScope)
        h.seedLibrary()
        h.repository.ensureLoaded()
        val provider = MdbListTrackingLibraryProvider(h.libraryService(backgroundScope), h.repository, {})
        assertEquals(listOf(MDBLIST_WATCHLIST_KEY, MDBLIST_TEST_LIST_KEY), provider.snapshot().tabs.map { it.key })
        assertTrue(provider.toggledDefaultMembership(emptyMap())[MDBLIST_WATCHLIST_KEY] == true)
        expectMdbListFailure<CancellationException> {
            provider.applyMembership(2, com.nuvio.app.features.library.LibraryItem("tt1", "movie", "Movie", savedAtEpochMs = 0),
                mapOf(MDBLIST_WATCHLIST_KEY to true), false)
        }
        assertTrue(h.http.engine.requests.isEmpty())
    }
}
