package com.nuvio.app.features.streams

import com.nuvio.app.core.build.DefaultFeaturePolicy
import com.nuvio.app.core.build.FeaturePolicy
import com.nuvio.app.core.build.FeaturePolicyProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.PlayerStreamsRepository
import com.nuvio.app.features.plugins.PluginRuntimeResult
import com.nuvio.app.features.plugins.PluginScraper
import com.nuvio.app.features.plugins.PluginScraperHost
import com.nuvio.app.features.plugins.PluginScraperHostProvider
import com.nuvio.app.features.plugins.PluginsUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A load that re-enters itself (after the TMDB lookup, or after a refused search) against
 * whatever took the state over meanwhile, on the real repositories. The other side of each race
 * runs synchronously inside a hook: the Nth read of the add-ons, or the store's clock read.
 *
 * Add-on reads of one pass: 1 = the load's stamp, 2 = the builder, 3 = the store's own check. So a
 * rebuild's stamp is read 4, and a lookup re-entry's is read 3 (its first pass reached no store).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamReentryRaceTest {
    private val fetcher = ScriptedSearchFetcher()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    /** Runs once, at the store's next clock read, before it answers. */
    private var atNextClockRead: (() -> Unit)? = null
    private val store = StreamSearchSessionStore(fetcher, now = {
        atNextClockRead?.also { atNextClockRead = null }?.invoke()
        0L
    }, scope = storeScope)

    private var addons: List<ManagedAddon> = listOf(SearchFixtures.managedAddon("a"), SearchFixtures.managedAddon("b"))
    private var addonReads = 0
    /** Runs once, at the given add-on read (1-based), before that read answers. */
    private var atAddonRead: Pair<Int, () -> Unit>? = null
    private var debridConfiguration = "none"
    private var debridReads = 0
    private var accountChangesAtDebridRead = 0
    private val originalPolicy = FeaturePolicyProvider.policy
    private val originalHost = PluginScraperHostProvider.host

    /** One of the two repositories, as the screen that uses it sees it. */
    private class Surface(
        val state: StateFlow<StreamsUiState>,
        val load: (videoId: String) -> Unit,
        val clear: () -> Unit,
        val pick: (addonId: String) -> Unit,
    )

    private val picker = Surface(
        state = StreamsRepository.uiState,
        load = { StreamsRepository.load(type = "series", videoId = it, season = 1, episode = 1) },
        clear = { StreamsRepository.clear() },
        pick = { StreamsRepository.selectFilter(it) },
    )
    private val episodeList = Surface(
        state = PlayerStreamsRepository.episodeStreamsState,
        load = { PlayerStreamsRepository.loadEpisodeStreams(type = "series", videoId = it, season = 1, episode = 1) },
        clear = { PlayerStreamsRepository.clearEpisodeStreams() },
        pick = { PlayerStreamsRepository.selectEpisodeStreamsFilter(it) },
    )

    @BeforeTest
    fun setUp() {
        resetRepositories()
        StreamSearchSessions.installForTesting(store)
        StreamSearchEnvironment.installedAddons = {
            addonReads++
            atAddonRead?.let { (at, action) -> if (addonReads == at) { atAddonRead = null; action() } }
            addons
        }
        StreamSearchEnvironment.debrid = {
            debridReads++
            if (debridReads == accountChangesAtDebridRead) debridConfiguration = "torbox:2"
            StreamSearchDebrid(debridConfiguration, null)
        }
        StreamSearchEnvironment.profileId = { 1 }
        StreamSearchEnvironment.imdbIdFor = { tmdbId, _ -> "tt$tmdbId" }
    }

    @AfterTest
    fun tearDown() {
        resetRepositories()
        StreamSearchSessions.resetForTesting()
        StreamSearchEnvironment.resetForTesting()
        FeaturePolicyProvider.policy = originalPolicy
        PluginScraperHostProvider.host = originalHost
        storeScope.cancel()
    }

    private fun resetRepositories() {
        StreamsRepository.clear()
        PlayerStreamsRepository.clearAll()
        liveJobs().forEach { it.cancel() }
        PlayerSettingsStorage.replaceFromSyncPayload(buildJsonObject {})
        PlayerSettingsRepository.clearLocalState()
    }

    private fun liveJobs(): List<Job> = StreamsRepository.liveJobs() + PlayerStreamsRepository.liveJobs()

    /** Every load ended, the ones they started included: nothing can write any more. */
    private suspend fun awaitIdle() {
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                while (true) liveJobs().ifEmpty { return@withTimeout }.joinAll()
            }
        }
        assertNull(atAddonRead, "the race's hook ran")
        assertNull(atNextClockRead, "the race's hook ran")
    }

    private suspend fun awaitThat(what: () -> Boolean) {
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (!what()) delay(5) } }
    }

    private fun StreamsUiState.labels(): List<String> = groups.flatMap { group -> group.streams.map { it.name.orEmpty() } }

    /** The first search is refused (the account moves after the load's stamp), so the load rebuilds. */
    private fun refuseTheFirstSearch() { accountChangesAtDebridRead = 2 }

    /** Add-on a only takes IMDb ids, so a `tmdb:` load resolves the other id first. */
    private fun requireTheLookup() {
        addons = listOf(SearchFixtures.managedAddon("a", idPrefixes = listOf("tt")), SearchFixtures.managedAddon("b"))
    }

    private fun assertTitle2Owns(surface: Surface) {
        assertEquals(listOf("a-$TITLE_2", "b-$TITLE_2"), surface.state.value.labels(), "the newer load's title is shown")
        assertTrue(surface.state.value.groups.none { it.isLoading }, "and it finished")
    }

    // MARK: against a rebuild after a refused search

    private fun aNewerLoadSurvivesARebuild(surface: Surface) = runTest {
        refuseTheFirstSearch()
        atAddonRead = 4 to { surface.load(TITLE_2) }
        surface.load(TITLE_1)
        awaitIdle()
        assertTitle2Owns(surface)
    }

    @Test
    fun thePickersNewerLoadSurvivesTheOlderOnesRebuild() = aNewerLoadSurvivesARebuild(picker)

    @Test
    fun theEpisodeListsNewerLoadSurvivesTheOlderOnesRebuild() = aNewerLoadSurvivesARebuild(episodeList)

    private fun aClearedStateSurvivesARebuild(surface: Surface) = runTest {
        refuseTheFirstSearch()
        atAddonRead = 4 to { surface.clear() }
        surface.load(TITLE_1)
        awaitIdle()
        assertEquals(StreamsUiState(), surface.state.value)
        assertEquals(emptyList(), fetcher.addonFetches, "the old load searches nothing")
    }

    @Test
    fun theClearedPickerStaysClearedWhenAnOldLoadRebuilds() = aClearedStateSurvivesARebuild(picker)

    @Test
    fun theClearedEpisodeListStaysClearedWhenAnOldLoadRebuilds() = aClearedStateSurvivesARebuild(episodeList)

    /** [cancelLoading] at add-on read [read]; the state it settled is the one that stays. */
    private suspend fun assertACancelledPickerStaysSettled(read: Int, videoId: String) {
        var settled: StreamsUiState? = null
        atAddonRead = read to {
            StreamsRepository.cancelLoading()
            settled = StreamsRepository.uiState.value
        }
        picker.load(videoId)
        awaitIdle()
        assertEquals(settled, StreamsRepository.uiState.value)
        assertEquals(emptyList(), fetcher.addonFetches, "the old load searches nothing")
    }

    @Test
    fun theCancelledPickerStaysSettledWhenAnOldLoadRebuilds() = runTest {
        refuseTheFirstSearch()
        assertACancelledPickerStaysSettled(read = 4, videoId = TITLE_1)
    }

    // MARK: against the second pass after the id lookup

    private fun aNewerLoadSurvivesALookup(surface: Surface) = runTest {
        requireTheLookup()
        atAddonRead = 3 to { surface.load(TITLE_2) }
        surface.load(TMDB_TITLE)
        awaitIdle()
        assertTitle2Owns(surface)
    }

    @Test
    fun thePickersNewerLoadSurvivesTheOlderOnesLookup() = aNewerLoadSurvivesALookup(picker)

    @Test
    fun theEpisodeListsNewerLoadSurvivesTheOlderOnesLookup() = aNewerLoadSurvivesALookup(episodeList)

    private fun aClearedStateSurvivesALookup(surface: Surface) = runTest {
        requireTheLookup()
        atAddonRead = 3 to { surface.clear() }
        surface.load(TMDB_TITLE)
        awaitIdle()
        assertEquals(StreamsUiState(), surface.state.value)
        assertEquals(emptyList(), fetcher.addonFetches, "the old load searches nothing")
    }

    @Test
    fun theClearedPickerStaysClearedWhenAnOldLookupReturns() = aClearedStateSurvivesALookup(picker)

    @Test
    fun theClearedEpisodeListStaysClearedWhenAnOldLookupReturns() = aClearedStateSurvivesALookup(episodeList)

    @Test
    fun theCancelledPickerStaysSettledWhenAnOldLookupReturns() = runTest {
        requireTheLookup()
        assertACancelledPickerStaysSettled(read = 3, videoId = TMDB_TITLE)
    }

    private fun aFailedLookupStillSearches(surface: Surface) = runTest {
        requireTheLookup()
        StreamSearchEnvironment.imdbIdFor = { _, _ -> null }
        surface.load(TMDB_TITLE)
        awaitIdle()
        assertEquals(listOf("b@$TMDB_TITLE"), fetcher.addonFetches, "the add-on that takes the original id is asked with it")
        assertEquals(listOf("b-$TMDB_TITLE"), surface.state.value.labels())
    }

    @Test
    fun thePickersFailedLookupStillSearchesWithTheOriginalId() = aFailedLookupStillSearches(picker)

    @Test
    fun theEpisodeListsFailedLookupStillSearchesWithTheOriginalId() = aFailedLookupStillSearches(episodeList)

    // MARK: against a profile or account change

    /** The early outcome (no add-ons) publishes without any search, so only the claim can refuse it. */
    private fun aLoadBegunBeforeAChangePublishesNothing(surface: Surface) = runTest {
        addons = emptyList()
        atAddonRead = 1 to { ActiveProfileProvider.changing { surface.clear() } }
        surface.load(TITLE_1)
        awaitIdle()
        assertEquals(StreamsUiState(), surface.state.value, "the change's clear stands")
    }

    @Test
    fun aPickerLoadBegunBeforeAProfileChangePublishesNothingAfterIt() = aLoadBegunBeforeAChangePublishesNothing(picker)

    @Test
    fun anEpisodeListLoadBegunBeforeAProfileChangePublishesNothingAfterIt() = aLoadBegunBeforeAChangePublishesNothing(episodeList)

    // MARK: between the takeover and the placeholders

    /**
     * A load that continues itself is still loading: an empty state that is not would read as a
     * finished search (Up Next ends on it). [builderRead] is the re-entry's own builder, after its claim.
     */
    private suspend fun assertStillLoadingAt(builderRead: Int, surface: Surface, videoId: String) {
        var between: StreamsUiState? = null
        atAddonRead = builderRead to { between = surface.state.value }
        surface.load(videoId)
        awaitIdle()
        assertEquals(emptyList(), between?.groups, "taken over, no placeholders yet")
        assertEquals(true, between?.isAnyLoading)
        assertEquals(listOf("a-", "b-"), surface.state.value.labels().map { it.take(2) }, "and it ended on its sources")
    }

    @Test
    fun aRebuildingPickerIsStillLoading() = runTest {
        refuseTheFirstSearch()
        assertStillLoadingAt(builderRead = 5, picker, TITLE_1)
    }

    @Test
    fun aRebuildingEpisodeListIsStillLoading() = runTest {
        refuseTheFirstSearch()
        assertStillLoadingAt(builderRead = 5, episodeList, TITLE_1)
    }

    @Test
    fun aPickerWhoseLookupReturnedIsStillLoading() = runTest {
        requireTheLookup()
        assertStillLoadingAt(builderRead = 4, picker, TMDB_TITLE)
    }

    @Test
    fun anEpisodeListWhoseLookupReturnedIsStillLoading() = runTest {
        requireTheLookup()
        assertStillLoadingAt(builderRead = 4, episodeList, TMDB_TITLE)
    }

    /**
     * With auto-play on the picker raises its overlay before the placeholders. That write keeps the
     * load as the claim left it, so the same request made right then is still a repeat.
     */
    private suspend fun assertARepeatUnderTheOverlayIsSkipped(builderRead: Int, videoId: String) {
        PlayerSettingsRepository.setStreamAutoPlayMode(StreamAutoPlayMode.FIRST_STREAM)
        var before: StreamsUiState? = null
        var after: StreamsUiState? = null
        atAddonRead = builderRead to {
            before = picker.state.value
            picker.load(videoId)
            after = picker.state.value
        }
        picker.load(videoId)
        awaitIdle()
        assertEquals(true, before?.showDirectAutoPlayOverlay, "the overlay is up")
        assertEquals(emptyList(), before?.groups, "no placeholders yet")
        assertEquals(true, before?.isAnyLoading)
        assertEquals(before, after, "the repeat took nothing over")
        assertEquals(listOf("a-", "b-"), picker.state.value.labels().map { it.take(2) }, "and the load ended on its sources")
    }

    @Test
    fun aRepeatWhileAnAutoPlayingPickerRebuildsIsSkipped() = runTest {
        refuseTheFirstSearch()
        assertARepeatUnderTheOverlayIsSkipped(builderRead = 5, TITLE_1)
    }

    @Test
    fun aRepeatWhenAnAutoPlayingPickersLookupReturnedIsSkipped() = runTest {
        requireTheLookup()
        assertARepeatUnderTheOverlayIsSkipped(builderRead = 4, TMDB_TITLE)
    }

    // MARK: the chip

    private fun aChipPickedDuringTheSetUpStays(surface: Surface) = runTest {
        val gates = listOf(fetcher.hold("a"), fetcher.hold("b"))
        val chip = SearchFixtures.target("a").addonId
        atAddonRead = 2 to { surface.pick(chip) }
        surface.load(TITLE_1)
        val placeholders = surface.state.value
        assertEquals(2, placeholders.groups.size)
        assertTrue(placeholders.groups.all { it.isLoading })
        assertEquals(chip, placeholders.selectedFilter, "with the placeholders")
        gates.forEach { it.complete(Result.success(emptyList())) }
        awaitIdle()
        assertEquals(chip, surface.state.value.selectedFilter, "and once every source answered")
    }

    @Test
    fun aChipPickedWhileThePickersLoadSetsUpStays() = aChipPickedDuringTheSetUpStays(picker)

    @Test
    fun aChipPickedWhileTheEpisodeListsLoadSetsUpStays() = aChipPickedDuringTheSetUpStays(episodeList)

    // MARK: the repeat check

    private fun aRefreshDuringTheRepeatCheckSearchesAgain(surface: Surface) = runTest {
        installAScraper()
        surface.load(TITLE_1)
        awaitIdle()
        assertEquals(1, store.startedCount)
        val settled = surface.state.value
        surface.load(TITLE_1)
        awaitIdle()
        assertEquals(1, store.startedCount, "a held search: the repeat is skipped")
        assertSame(settled, surface.state.value, "not taken over and joined again")
        atNextClockRead = { store.dropPluginSessions() }            // inside isHeld, before it answers
        surface.load(TITLE_1)
        awaitIdle()
        assertEquals(2, store.startedCount, "the store no longer serves it: searched again")
        assertEquals(2, fetcher.scraperRuns)
    }

    @Test
    fun aPluginRefreshDuringThePickersRepeatCheckSearchesAgain() = aRefreshDuringTheRepeatCheckSearchesAgain(picker)

    @Test
    fun aPluginRefreshDuringTheEpisodeListsRepeatCheckSearchesAgain() = aRefreshDuringTheRepeatCheckSearchesAgain(episodeList)

    private fun installAScraper() {
        val scraper = SearchFixtures.scraper("s")
        FeaturePolicyProvider.policy = object : FeaturePolicy by DefaultFeaturePolicy {
            override val pluginsEnabled: Boolean = true
        }
        PluginScraperHostProvider.host = object : PluginScraperHost {
            override val uiState: StateFlow<PluginsUiState> = MutableStateFlow(PluginsUiState(scrapers = listOf(scraper)))
            override fun initialize() {}
            override fun getEnabledScrapersForType(type: String): List<PluginScraper> = listOf(scraper)
            override suspend fun executeScraper(
                scraper: PluginScraper, tmdbId: String, mediaType: String, season: Int?, episode: Int?,
            ): Result<List<PluginRuntimeResult>> = Result.success(emptyList())
        }
    }

    // MARK: what a rebuilt load leaves behind

    /** With an unlimited wait the first pass starts a 60 s timer, which used to outlive the rebuild. */
    @Test
    fun aRebuiltLoadThatIsClearedLeavesNoActiveJob() = runTest {
        PlayerSettingsRepository.setStreamAutoPlayMode(StreamAutoPlayMode.FIRST_STREAM)
        PlayerSettingsRepository.setStreamAutoPlayTimeoutSeconds(Int.MAX_VALUE)
        fetcher.hold("a")
        fetcher.hold("b")
        refuseTheFirstSearch()
        picker.load(TITLE_1)
        awaitThat { store.startedCount == 1 }                       // the rebuilt load is searching
        StreamsRepository.clear()
        assertEquals(0, StreamsRepository.liveJobs().count { it.isActive })
    }

    private companion object {
        const val TITLE_1 = "tt1:1:1"
        const val TITLE_2 = "tt2:1:1"
        const val TMDB_TITLE = "tmdb:1:1:1"
    }
}
