package com.nuvio.app.features.plugins

import com.nuvio.app.core.build.FeaturePolicy
import com.nuvio.app.core.build.FeaturePolicyProvider
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.streams.PluginProviderGroup
import com.nuvio.app.features.streams.ScriptedSearchFetcher
import com.nuvio.app.features.streams.SearchFixtures
import com.nuvio.app.features.streams.StreamLoadCompletion
import com.nuvio.app.features.streams.StreamSearchDebrid
import com.nuvio.app.features.streams.StreamSearchEnvironment
import com.nuvio.app.features.streams.StreamSearchSessionStore
import com.nuvio.app.features.streams.StreamSearchSessions
import com.nuvio.app.features.streams.StreamSearchTargets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Sequences 15 and 29: the search store checks the plugins under its own lock. */
class PluginSearchLockTest {
    private val fetcher = ScriptedSearchFetcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Runs once, under the store's lock, before it reads the plugins again. */
    private var underTheLock: (() -> Unit)? = null
    private val store = StreamSearchSessionStore(fetcher, now = {
        underTheLock?.also { underTheLock = null }?.invoke()
        0L
    }, scope = scope)
    private val policy = FeaturePolicyProvider.policy
    private val host = PluginScraperHostProvider.host

    @BeforeTest
    fun setUp() {
        FeaturePolicyProvider.policy = object : FeaturePolicy by policy {
            override val pluginsEnabled = true
        }
        PluginScraperHostProvider.host = TvOsPluginScraperHost
        StreamSearchSessions.installForTesting(store)
        StreamSearchEnvironment.installedAddons = { emptyList() }
        StreamSearchEnvironment.debrid = { StreamSearchDebrid("none", null) }
        StreamSearchEnvironment.profileId = { 1 }
    }

    @AfterTest
    fun tearDown() {
        FeaturePolicyProvider.policy = policy
        PluginScraperHostProvider.host = host
        StreamSearchSessions.resetForTesting()
        StreamSearchEnvironment.resetForTesting()
        scope.cancel()
    }

    private fun targets(plugins: Boolean = false): StreamSearchTargets {
        val environment = StreamSearchEnvironment.stamp()
        val group = PluginProviderGroup(addonId = "plugin:x", addonName = "X", scrapers = listOf(SearchFixtures.scraper("p")))
        return StreamSearchTargets(
            type = "series", videoId = "tt1:1:1", season = 1, episode = 1,
            streamAddons = listOf(SearchFixtures.target("a", "tt1:1:1")),
            pluginProviderGroups = if (plugins) listOf(group) else emptyList(),
            debrid = StreamSearchDebrid("none", null),
            pluginGeneration = store.pluginGeneration(),
            environment = environment,
        )
    }

    private suspend fun search(targets: StreamSearchTargets, profile: Int = 1): List<StreamLoadCompletion> =
        store.search(profile, targets, forceRefresh = false).toList()

    @Test
    fun aRefreshThatEndsWhileASearchIsAdmittedBlocksNeither() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val targets = targets()
        rig.manifests[X] = "2" to mapOf("p" to true)
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        underTheLock = {
            hold.release()
            runBlocking { rig.eventually("the refresh, under the store's lock") { rig.repository(X).version == "2" } }
        }
        // It ends, with or without its answer: the drop below stops a search that was built before the refresh.
        async(Dispatchers.Default) { search(targets) }.await()
        assertEquals(1, store.startedCount)
        val generation = targets.pluginGeneration
        rig.eventually("the drop") { store.pluginGeneration() > generation }
    }

    @Test
    fun theStoresOwnReadNeverLoadsOrPulls() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        // Nothing loaded yet.
        assertEquals(emptyList(), StreamSearchEnvironment.stamp(loadPlugins = false).plugins.repositories)
        rig.switchTo(2)
        PluginRepository.initialize()
        // Sharing changed: the list in memory is not this profile's any more.
        rig.sharing = setOf(2)
        assertEquals(emptyList(), StreamSearchEnvironment.stamp(loadPlugins = false).plugins.repositories)
        rig.settle()
        assertEquals(emptyList(), rig.reads)
        assertEquals(listOf(Y), rig.urls)
    }

    /** J10. */
    @Test
    fun anAddonSearchBuiltWithPluginsRunsPrivatelyIfTheyAreNotLoadedAnyMore() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val built = targets()
        assertEquals(listOf(X), built.environment!!.plugins.repositories.map { it.manifestUrl })
        PluginRepository.onProfileChanged(1)
        assertEquals(1, search(built).size)
        assertEquals(1, store.startedCount)
        assertEquals(emptyList(), store.heldKeys())
    }

    /** Point 12 as it is: the drop belongs to A's refresh and ends B's search; nothing else of B changes. */
    @Test
    fun aLateDropEndsTheNextProfilesSearchAndNothingElse() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        rig.switchTo(2)
        val running = targets(plugins = true)
        val file = rig.files[2]
        fetcher.hold("a")
        fetcher.scraperAnswer = { group, _ -> StreamLoadCompletion.PluginScraper(group.addonId, emptyList(), null) }
        val first = async(Dispatchers.Default) { search(running, profile = 2) }
        rig.eventually("B's search") { store.heldKeys().size == 1 && fetcher.addonFetches.size == 1 }
        StreamSearchSessions.dropPluginSessions()
        first.await()
        assertEquals(emptyList(), store.heldKeys())
        assertEquals(listOf(Y), rig.urls)
        assertEquals(file, rig.files[2])
        assertEquals(true, search(targets(plugins = true), profile = 2).isNotEmpty())
        assertEquals(2, store.startedCount)
    }
}
