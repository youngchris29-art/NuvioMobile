package com.nuvio.app.features.plugins

import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlin.test.Test
import kotlin.test.assertEquals

/** Sequence 9 (H6): adds and removes upload; nothing else does. */
class PluginUploadTriggerTest {

    @Test
    fun settingsAndRefreshesStayOnThisTv() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        rig.server[rig.a to 1] = listOf(Y) // changed on another device
        PluginRepository.toggleScraper("$X:p", enabled = false)
        PluginRepository.setRepositoryScrapersEnabled(X, enabled = false)
        PluginRepository.setPluginsEnabled(false)
        PluginRepository.setGroupStreamsByRepository(true)
        PluginRepository.refreshAll()
        rig.eventually("X refreshed") { rig.downloads.isNotEmpty() && !rig.repository(X).isRefreshing }
        rig.settle()
        assertEquals(emptyList(), rig.captures)
        assertEquals(emptyList(), rig.sent)
        val saved = rig.stored(1)!!
        assertEquals(listOf(false, true, false), listOf(saved.pluginsEnabled, saved.groupStreamsByRepository, saved.scrapers.single().enabled))
    }

    @Test
    fun anAddAndARemoveUploadTheWholeList() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.addRepository(Z)
        rig.eventually("the add") { rig.server[rig.a to 1] == listOf(X, Z) }
        PluginRepository.removeRepository(X)
        rig.eventually("the remove") { rig.server[rig.a to 1] == listOf(Z) }
        assertEquals(2, rig.sent.size)
        assertEquals(setOf(Z), PluginRepository.uiState.value.scrapers.map { it.repositoryUrl }.toSet())
    }

    @Test
    fun anEditWithNobodySignedInChangesNothing() = pluginTest { rig ->
        rig.signOut()
        PluginRepository.setPluginsEnabled(false)
        PluginRepository.removeRepository(X)
        assertEquals(AddPluginRepositoryResult.Error("Couldn't install the repository."), PluginRepository.addRepository(Z))
        rig.settle()
        assertEquals(PluginsUiState(), PluginRepository.uiState.value)
        assertEquals(emptyList(), rig.writes)
        assertEquals(emptyList(), rig.downloads)
    }
}
