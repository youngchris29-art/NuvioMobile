package com.nuvio.app.features.watched

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsUiState
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitWatchedPersisted
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1b W5 B-T6 (D5, OW15): every barrier-mode action takes the ref of the frame the user acted on, and
 * its section binds `Profile(ref)`. A profile switch before the dispatch, between the dispatch and the
 * launch, or during the poster action's metadata fetch refuses the write and logs it; neither profile
 * changes. The series toggle writes both stores in one section; an action without a ref is refused.
 *
 * Production lines: WatchedRepository.kt `inActionSection` and the ref overloads; WatchingActions.kt
 * the ref overloads, `togglePosterWatched(preview, ref)` (the read section, the fetch, the write
 * section) and `launchAction` / `fetchMeta` (test seams).
 */
class WatchedActionsCaptureTest {
    private class NoSends : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val episode1 = MetaVideo("show:1:1", "Episode 1", released = "2020-01-01", season = 1, episode = 1)
    private val episode2 = MetaVideo("show:1:2", "Episode 2", released = "2020-01-08", season = 1, episode = 2)
    private val meta = MetaDetails(id = "show", type = "series", name = "Show", videos = listOf(episode1, episode2))
    private val seriesPreview = MetaPreview(id = "show", type = "series", name = "Show")
    private val moviePreview = MetaPreview(id = "tt-movie", type = "movie", name = "Movie")
    private val progressRow = sweepEntry("show:1:1", parentMetaId = "show", type = "series", season = 1, episode = 1)

    /** A series whose only episode is [episode1]: marking it makes the reconcile mark the series. */
    private val oneEpisodeMeta = MetaDetails(id = "show", type = "series", name = "Show", videos = listOf(episode1))
    private val reconcileDrops = CopyOnWriteArrayList<String>()

    /** The id the page was opened with, and the pair its metadata ([meta]) proves. */
    private val listingId = "tmdb:9"
    private val ids = EpisodeWatchIds(resolvedId = "show", provenListingId = listingId)
    private val listingRow = sweepEntry("$listingId:1:1", parentMetaId = listingId, type = "series", season = 1, episode = 1)
    private val listingDrops = CopyOnWriteArrayList<String>()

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
        PersistedSignInKeys.blank("WatchedActionsCaptureTest")
        savedWatchedAdapter = WatchedRepository.syncAdapter
        savedProgressAdapter = WatchProgressRepository.syncAdapter
        savedFetch = WatchingActions.fetchMeta
        savedLaunch = WatchingActions.launchAction
        WatchedRepository.syncAdapter = NoSends()
        WatchProgressRepository.syncAdapter = RecordingSyncAdapter()
        WatchingActions.fetchMeta = { _, _ -> meta }
        WatchingActions.launchAction = { pending += it }
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        refA = OwnerFixture.enter(slot = 1, entries = listOf(progressRow), rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if ("[WatchState]" in message) lines += message
                if ("Series reconcile for show dropped" in message) reconcileDrops += message
                if ("listing id dropped" in message) listingDrops += message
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
            WatchProgressStorage.removeKey(watchProgressPayloadKey(2))
            WatchingActions.fetchMeta = savedFetch
            WatchingActions.launchAction = savedLaunch
            WatchedRepository.syncAdapter = savedWatchedAdapter
            WatchProgressRepository.syncAdapter = savedProgressAdapter
            PersistedSignInKeys.blank("WatchedActionsCaptureTest")
        }
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** The fan-out's switch to slot 2: the owner loads slot 2 (both stores); slot 1's ref no longer holds. */
    private fun switchToSlotTwo() {
        IdentityRuntime.setForTest(
            BarrierState.initial(2).copy(scope = IdentityScope(OwnerFixture.account, 2), latestAccount = OwnerFixture.account, epoch = IdentityEpoch(2)),
        )
        IdentityRuntime.activeSlot = { 2 }
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.profiles.profiles.first { it.profileIndex == 2 })
        OwnerFixture.loadInApply(2, transitionId = 2, open = IdentityRuntime.snapshot())
        assertEquals(2, (WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref.slot)
    }

    /** Nothing of [ids] in the view, nor in either slot's watched file. */
    private fun assertWatchedUntouched(vararg ids: String) {
        awaitWatchedPersisted("WatchedActionsCaptureTest.assertWatchedUntouched")
        for (id in ids) {
            assertFalse(WatchStateOwner.view.value.watched.items.any { it.id == id }, "$id in the view")
            for (slot in 1..2) assertFalse(WatchedStorage.loadPayload(slot).orEmpty().contains("\"$id\""), "$id in slot $slot's file")
        }
    }

    /**
     * Slot 1's progress file still holds the episode. G3 (2026-12-18): read only once the progress
     * store's owned queue has nothing pending or in flight, so a clear that was queued is on disk
     * ([assertWatchedUntouched]'s wait covers only the watched queue).
     */
    private fun slotOneProgressHoldsTheEpisode(): Boolean {
        awaitProgressPersisted("WatchedActionsCaptureTest.slotOneProgressHoldsTheEpisode")
        return WatchProgressStorage.loadKey(watchProgressPayloadKey(1)).orEmpty().contains("show:1:1")
    }

    /** The progress store's owned persist queue idle, as [awaitWatchedPersisted] waits for the watched one. */
    private fun awaitProgressPersisted(what: String, timeoutMs: Long = 5_000) {
        val until = System.currentTimeMillis() + timeoutMs
        while (WatchProgressRepository.ownedPersistQueue.accountsWithWork().isNotEmpty()) {
            check(System.currentTimeMillis() < until) { "progress persist still queued after $timeoutMs ms ($what)" }
            Thread.sleep(5)
        }
    }

    private fun assertRefusedAndLogged(site: String) =
        assertTrue(lines.any { it.startsWith("[WatchState] section $site: Refused(") }, "$site not refused and logged: $lines")

    @Test
    fun aSwitchBeforeTheDispatchRefusesTheActionAndChangesNeitherProfile() {
        switchToSlotTwo()

        WatchedRepository.markWatched(item("tt-movie"), refA)
        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = false, ref = refA)

        assertRefusedAndLogged("watched.mark")
        assertRefusedAndLogged("toggleEpisode")
        assertWatchedUntouched("tt-movie", "show")
        assertTrue(slotOneProgressHoldsTheEpisode(), "slot 1's progress was cleared")
    }

    @Test
    fun aSwitchBetweenTheDispatchAndTheLaunchDropsThePosterAction() {
        WatchingActions.togglePosterWatchedAsync(moviePreview, refA)
        assertEquals(1, pending.size, "the action was not dispatched")
        switchToSlotTwo()

        runBlocking { pending.single()() }

        assertRefusedAndLogged("togglePoster")
        assertWatchedUntouched("tt-movie")
    }

    @Test
    fun aSwitchDuringTheMetadataFetchDropsTheSeriesToggle() {
        WatchingActions.fetchMeta = { _, _ ->
            switchToSlotTwo()
            meta
        }

        runBlocking { WatchingActions.togglePosterWatched(seriesPreview, refA) }

        assertRefusedAndLogged("togglePoster")
        assertWatchedUntouched("show")
        assertTrue(slotOneProgressHoldsTheEpisode(), "slot 1's progress was cleared")
    }

    @Test
    fun theSeriesToggleWritesBothStoresInOneSection() {
        val trace = LockTrace()
        trace.record { runBlocking { WatchingActions.togglePosterWatched(seriesPreview, refA) } }

        val marked = WatchStateOwner.view.value.watched.items.filter { it.id == "show" }
        assertEquals(setOf(null, 1, 2), marked.map { it.episode }.toSet(), "the series and both episodes are marked")
        assertFalse(WatchStateOwner.view.value.progress.entries.any { it.videoId == "show:1:1" }, "the episode's progress was not cleared")
        assertTrue(trace.events.any { it.progressLeaf }, "no progress leaf was traced: ${trace.events}")
        trace.assertLockOrder("series toggle")
        trace.assertOneSection("series toggle")
    }

    // ================================================ 4.13 (B-T7 (4)): the reconcile's scope token

    private fun seriesMarked(): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == "show" && it.season == null && it.episode == null }

    /** The manual mark of the episode (Continue Watching > Mark as Watched), bound to slot 1's ref. */
    private fun markTheEpisodeManually() = WatchingActions.markProgressEntryWatched(progressRow, nowEpochMs = 1_700_000_000_000L, ref = refA)

    /** The completion cascade of the episode inside an upsert's section (what the player's completed save runs). */
    private fun completeTheEpisodeThroughTheCascade() = assertIs<SectionResult.Done<Unit>>(
        WatchStateOwner.sectionCurrent("test.cascade") { txn ->
            WatchingActions.onProgressEntryCompletedLocked(progressRow.copy(isCompleted = true), syncRemote = true, txn = txn)
        },
    )

    /** The meta fetch, during which the watched source changes to Simkl (the ref still holds). */
    private fun aSourceChangeDuringTheFetch() {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        WatchingActions.fetchMeta = { _, _ ->
            assertTrue(WatchedRepository.activateSourceFor(seq, WatchProgressSource.SIMKL), "the source did not change")
            oneEpisodeMeta
        }
    }

    /** Control: with nothing changed the manual mark's reconcile runs and marks the series. */
    @Test
    fun theManualMarksReconcileMarksTheSeriesWhenNothingChanged() {
        WatchingActions.fetchMeta = { _, _ -> oneEpisodeMeta }
        markTheEpisodeManually()
        runBlocking { pending.single()() }
        assertTrue(seriesMarked(), "the reconcile did not mark the series")
        assertTrue(reconcileDrops.isEmpty(), reconcileDrops.toString())
    }

    /** 4.13: a source change during the manual mark's meta fetch drops the reconcile, as at the tip (the ref still holds). */
    @Test
    fun aSourceChangeDuringTheManualMarksMetaFetchDropsTheReconcile() {
        aSourceChangeDuringTheFetch()
        markTheEpisodeManually()
        runBlocking { pending.single()() }
        assertEquals(1, reconcileDrops.size, "the reconcile was not dropped: $reconcileDrops")
        assertFalse(seriesMarked(), "the reconcile wrote")
    }

    /** 4.13: the same for the completion cascade; its token is read in the upsert's section. */
    @Test
    fun aSourceChangeDuringTheCascadesMetaFetchDropsTheReconcile() {
        aSourceChangeDuringTheFetch()
        completeTheEpisodeThroughTheCascade()
        runBlocking { pending.single()() }
        assertEquals(1, reconcileDrops.size, "the reconcile was not dropped: $reconcileDrops")
        assertFalse(seriesMarked(), "the reconcile wrote")
    }

    /**
     * O1b round 3 (3b1-1): the manual mark says whether its section ran, and Home seeds Up Next only on
     * true. Refused in a profile apply window (the gate closed, the load in place) it returns false and
     * changes nothing; on the same load after the return it returns true. Swift's side, the order:
     * LibraryProviderRowsFrameTests.testARefusedMarkRecordsNoSeed.
     */
    @Test
    fun theManualMarkSaysWhetherItsSectionRan() {
        OwnerFixture.applying()
        assertFalse(markTheEpisodeManually(), "a mark refused in the apply window returned true")
        assertTrue(lines.any { it.startsWith("[WatchState] section markProgressEntry: PhaseRejected(") }, "the refusal was not logged: $lines")
        assertWatchedUntouched("show")

        OwnerFixture.reopen()
        assertTrue(markTheEpisodeManually(), "an admitted mark returned false")
        assertTrue(WatchStateOwner.view.value.watched.items.any { it.id == "show" && it.episode == 1 }, "the admitted mark did not write")
    }

    @Test
    fun anActionWithoutARefIsRefusedInBarrierMode() {
        WatchedRepository.markWatched(item("tt-noref"))
        WatchedRepository.toggleWatched(item("tt-noref"))
        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = false)
        WatchingActions.markProgressEntryWatched(progressRow, nowEpochMs = 1_700_000_000_000L, ref = null)
        WatchingActions.togglePosterWatchedAsync(moviePreview)
        runBlocking { pending.single()() }

        for (op in listOf("watched.mark", "toggleEpisode", "markProgressEntry", "togglePoster")) {
            assertTrue(lines.any { it.startsWith("[WatchState] watched action refused op=$op ref=none") }, "$op without a ref not refused: $lines")
        }
        assertWatchedUntouched("tt-noref", "tt-movie", "show")
        assertTrue(WatchStateOwner.view.value.progress.entries.any { it.videoId == "show:1:1" }, "the progress row was cleared")
    }

    // ================================================ the episode toggles under a title's two ids

    private fun marksOf(id: String): Set<Int?> =
        WatchStateOwner.view.value.watched.items.filter { it.id == id && it.season != null }.map { it.episode }.toSet()

    private fun hasProgress(id: String): Boolean = WatchStateOwner.view.value.progress.entries.any { it.parentMetaId == id }

    /** Slot 1 with progress of episode 1 and marks of [episodes] under both the resolved and the listing id. */
    private fun enterWithBothIds(vararg episodes: MetaVideo = arrayOf(episode1)) {
        refA = OwnerFixture.enter(slot = 1, entries = listOf(progressRow, listingRow), rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
        markBothIds(refA, *episodes)
        assertTrue(hasProgress("show") && hasProgress(listingId), "the fixture's progress rows did not load")
    }

    private fun markBothIds(ref: ProfileRef, vararg episodes: MetaVideo) {
        val items = episodes.map(meta::toEpisodeWatchedItem)
        // Joined: the mark's push acknowledges into the slot's file, which a test then compares.
        joinWatchedLaunches("the fixture's marks") { WatchedRepository.markWatched(items + items.map { it.copy(id = listingId) }, ref) }
        for (id in listOf("show", listingId)) assertEquals(episodes.map { it.episode }.toSet(), marksOf(id), "marks under $id")
    }

    @Test
    fun unmarkingClearsBothIds() {
        enterWithBothIds()
        val trace = LockTrace()
        trace.record { WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = ids) }

        for (id in listOf("show", listingId)) {
            assertEquals(emptySet(), marksOf(id), "a mark is left under $id")
            assertFalse(hasProgress(id), "progress is left under $id")
        }
        trace.assertLockOrder("episode toggle")
        trace.assertOneSection("episode toggle")
    }

    /** What Start Over reads of an episode, given the video id its action carries. */
    private fun startOverReads(episode: MetaVideo, videoId: String) = WatchStateOwner.view.value.episodeProgress(
        WatchStateOwner.displayedActive(), ids, episode.season, episode.episode, videoId,
    )

    /**
     * Rows stored under another video id than the one built from their parent: whatever Start Over reads
     * of the episode is gone after the unmark. Episode 2 shares that video id and keeps its rows.
     */
    @Test
    fun unmarkingClearsEveryRowStartOverReads() {
        for (videoId in listOf("show:1:1", "$listingId:1:1", "opaque")) {
            for (parent in listOf("show", listingId)) {
                val what = "row ($parent, $videoId)"
                val row = sweepEntry(videoId, parentMetaId = parent, type = "series", season = 1, episode = 1)
                refA = OwnerFixture.enter(
                    slot = 1, entries = listOf(row, row.copy(episodeNumber = 2)), rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)),
                )
                assertTrue(startOverReads(episode1, videoId) != null, "Start Over does not read the $what")

                WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = ids)

                assertEquals(null, startOverReads(episode1, videoId), "Start Over still reads the $what")
                assertTrue(startOverReads(episode2, videoId) != null, "episode 2 lost its $what")
            }
        }
    }

    /** The same for a row that lacks a number: the video id of either id of the title names the episode. */
    @Test
    fun unmarkingClearsARowThatLacksANumber() {
        for ((parent, other) in listOf("show" to listingId, listingId to "show")) {
            for ((season, episode) in listOf(1 to null, null to 1, null to null)) {
                val what = "row ($parent, $other:1:1, $season, $episode)"
                val row = sweepEntry("$other:1:1", parentMetaId = parent, type = "series", season = season, episode = episode)
                refA = OwnerFixture.enter(slot = 1, entries = listOf(row), rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
                assertTrue(startOverReads(episode1, "show:1:1") != null, "Start Over does not read the $what")
                assertEquals(null, startOverReads(episode2, "show:1:2"), "episode 2 reads the $what")

                WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = ids)
                assertFalse(hasProgress(parent), "the $what is left")
            }
        }
    }

    /** The two episode-list toggles, for each episode; an episode outside the list keeps its marks. */
    @Test
    fun unmarkingAListClearsBothIdsOfItsEpisodesOnly() {
        val episode3 = MetaVideo("show:1:3", "Episode 3", released = "2020-01-15", season = 1, episode = 3)
        val toggles = listOf<(List<MetaVideo>) -> Unit>(
            { WatchingActions.toggleSeasonWatched(meta, it, areCurrentlyWatched = true, ref = refA, ids = ids) },
            { WatchingActions.togglePreviousEpisodesWatched(meta, it, areCurrentlyWatched = true, ref = refA, ids = ids) },
        )
        for (toggle in toggles) {
            enterWithBothIds(episode1, episode2, episode3)
            toggle(listOf(episode1, episode2))
            for (id in listOf("show", listingId)) {
                assertEquals(setOf<Int?>(3), marksOf(id), "marks under $id")
                assertFalse(hasProgress(id), "progress is left under $id")
            }
        }
    }

    /** The mark goes under one id; the progress it replaces is cleared under both. */
    @Test
    fun markingWritesOnlyTheResolvedId() {
        refA = OwnerFixture.enter(slot = 1, entries = listOf(progressRow, listingRow), rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
        assertTrue(hasProgress("show") && hasProgress(listingId), "the fixture's progress rows did not load")
        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = false, ref = refA, ids = ids)

        assertEquals(setOf<Int?>(1), marksOf("show"))
        assertEquals(emptySet(), marksOf(listingId), "a mark was written under the listing id")
        for (id in listOf("show", listingId)) assertFalse(hasProgress(id), "progress is left under $id")
    }

    /** The phone's calls, which carry no ids. */
    @Test
    fun withoutIdsTheToggleIsUnchanged() {
        enterWithBothIds()
        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA)

        assertEquals(emptySet(), marksOf("show"))
        assertFalse(hasProgress("show"))
        assertEquals(setOf<Int?>(1), marksOf(listingId))
        assertTrue(hasProgress(listingId))
        assertTrue(listingDrops.isEmpty(), listingDrops.toString())
    }

    /** The page's metadata was replaced after the label was drawn: the label's ids name another title. */
    @Test
    fun mismatchedIdsRefuseTheListingDeleteAndStillUnmarkTheResolvedId() {
        enterWithBothIds()
        WatchingActions.toggleEpisodeWatched(
            meta, episode1, isCurrentlyWatched = true, ref = refA, ids = EpisodeWatchIds(resolvedId = "another", provenListingId = listingId),
        )

        assertEquals(emptySet(), marksOf("show"), "the pressed title was not unmarked")
        assertFalse(hasProgress("show"), "the pressed title's progress was not cleared")
        assertEquals(setOf<Int?>(1), marksOf(listingId), "the other title's mark was removed")
        assertTrue(hasProgress(listingId), "the other title's progress was cleared")
        val line = listingDrops.single()
        assertFalse(listOf("show", "another", listingId).any { it in line }, "the line names an id: $line")
    }

    /** Metadata that answers another request proves nothing, so the other title's row under that id stays. */
    @Test
    fun anUnprovenListingLeavesTheOtherTitlesRow() {
        enterWithBothIds()
        val unproven = MetaDetailsUiState(meta = meta, requestKey = "series:tmdb:10").episodeWatchIds("series", listingId)
        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = unproven)

        assertEquals(emptySet(), marksOf("show"))
        assertEquals(setOf<Int?>(1), marksOf(listingId), "the other title's mark was removed")
        assertTrue(hasProgress(listingId), "the other title's progress was cleared")
    }

    /** Both profiles hold both ids: the old frame's press changes neither profile, under neither id. */
    @Test
    fun aSwitchBeforeThePressRefusesBothIds() {
        enterWithBothIds()
        awaitWatchedPersisted("aSwitchBeforeThePressRefusesBothIds")
        awaitProgressPersisted("aSwitchBeforeThePressRefusesBothIds")
        val slotOneMarks = WatchedStorage.loadPayload(1)
        val slotOneProgress = WatchProgressStorage.loadKey(watchProgressPayloadKey(1))
        switchToSlotTwo()
        markBothIds((WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref, episode1)

        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = ids)

        assertRefusedAndLogged("toggleEpisode")
        for (id in listOf("show", listingId)) assertEquals(setOf<Int?>(1), marksOf(id), "slot 2's mark under $id")
        awaitWatchedPersisted("aSwitchBeforeThePressRefusesBothIds, after the press")
        awaitProgressPersisted("aSwitchBeforeThePressRefusesBothIds, after the press")
        assertTrue(listOf("show", listingId).all { "\"$it\"" in slotOneMarks.orEmpty() }, "slot 1's file never held both marks")
        assertEquals(slotOneMarks, WatchedStorage.loadPayload(1), "slot 1's marks changed")
        assertEquals(slotOneProgress, WatchProgressStorage.loadKey(watchProgressPayloadKey(1)), "slot 1's progress changed")
    }

    /** The header moved on while slot 1 is still loaded: the whole press is refused, so no id is half cleared. */
    @Test
    fun aPressAfterTheHeaderMovedChangesNeitherId() {
        enterWithBothIds()
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.row(2))
        assertEquals(refA, (WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref, "slot 1 is no longer loaded")
        assertFalse(WatchStateOwner.view.value.shows(WatchStateOwner.displayedActive()), "the header did not move")

        WatchingActions.toggleEpisodeWatched(meta, episode1, isCurrentlyWatched = true, ref = refA, ids = ids)

        assertRefusedAndLogged("toggleEpisode")
        for (id in listOf("show", listingId)) {
            assertEquals(setOf<Int?>(1), marksOf(id), "the mark under $id")
            assertTrue(hasProgress(id), "the progress under $id was cleared")
        }
    }
}
