package com.nuvio.app.features.plugins

import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals

/** Settings > Sources > Plugins "All Providers": one repository on or off in one update and one save. */
class PluginRepositoryScrapersEnabledTest {

    private fun scraper(id: String, url: String, enabled: Boolean, manifestEnabled: Boolean = true) = StoredPluginScraper(
        id = id, repositoryUrl = url, name = id, description = "", version = "1.0.0", filename = "$id.js",
        supportedTypes = listOf("movie"), enabled = enabled, manifestEnabled = manifestEnabled, code = "",
    )

    private fun seed(rig: PluginRig, vararg scrapers: StoredPluginScraper) {
        val state = StoredPluginsState(
            owner = rig.a.storageKey(),
            repositories = listOf(X, Y).map { url ->
                StoredPluginRepository(url, url, scraperCount = scrapers.count { it.repositoryUrl == url }, lastUpdated = currentEpochMillis())
            },
            scrapers = scrapers.toList(),
        )
        rig.files[1] = PluginRepository.json.encodeToString(state)
        PluginRepository.initialize()
    }

    private fun enabledById() = PluginRepository.uiState.value.scrapers.associate { it.id to it.enabled }

    @Test
    fun enablingTurnsOnEveryProviderThatTheManifestAllowsAndLeavesOtherRepositories() = pluginTest { rig ->
        seed(
            rig, scraper("a1", X, enabled = false), scraper("a2", X, enabled = false),
            scraper("a3", X, enabled = false, manifestEnabled = false), scraper("b1", Y, enabled = false),
        )
        PluginRepository.setRepositoryScrapersEnabled(X, enabled = true)
        assertEquals(mapOf("a1" to true, "a2" to true, "a3" to false, "b1" to false), enabledById())
    }

    @Test
    fun disablingTurnsOffEveryProviderOfTheRepository() = pluginTest { rig ->
        seed(rig, scraper("a1", X, enabled = true), scraper("a2", X, enabled = true), scraper("b1", Y, enabled = true))
        PluginRepository.setRepositoryScrapersEnabled(X, enabled = false)
        assertEquals(mapOf("a1" to false, "a2" to false, "b1" to true), enabledById())
    }

    @Test
    fun theWholeRepositoryIsSavedOnceAndTheSavedStateMatches() = pluginTest { rig ->
        seed(rig, scraper("a1", X, enabled = false), scraper("a2", X, enabled = false), scraper("a3", X, enabled = false))
        val savesBefore = PluginRepository.persistCount
        PluginRepository.setRepositoryScrapersEnabled(X, enabled = true)
        assertEquals(1, PluginRepository.persistCount - savesBefore)
        rig.eventually("the write") { rig.writes == listOf(1) }
        assertEquals(listOf(true, true, true), rig.stored(1)!!.scrapers.map { it.enabled })
    }
}
