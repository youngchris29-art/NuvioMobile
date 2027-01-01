package com.nuvio.app.features.plugins

import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import com.nuvio.app.features.streams.StreamSearchSessions
import kotlinx.coroutines.async
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** Sequence 38: when a refresh runs and what it changes. Sequence 4's removal and re-add during one. */
class PluginRefreshTest {
    private val old get() = currentEpochMillis() - 7 * 3_600_000L

    @Test
    fun aReadAndAnEditStartTheDueRefreshes() = listOf<() -> Unit>(
        { PluginRepository.initialize() },
        { PluginRepository.setPluginsEnabled(true) },
    ).forEach { load ->
        pluginTest { rig ->
            rig.files[1] = rig.file(X, updated = old)
            load()
            rig.eventually("X refreshed") { rig.downloads.contains(X) && !rig.repository(X).isRefreshing }
            rig.settle()
            assertEquals(1, rig.downloads.count { it == X })
        }
    }

    @Test
    fun aPullsOwnLoadStartsNoneIfThePullFailsOrUploads() = listOf(true, false).forEach { fails ->
        pluginTest { rig ->
            rig.files[1] = rig.file(X, updated = old)
            if (fails) rig.readFailure = { IllegalStateException("offline") }
            PluginRepository.pullFromServer(1)
            rig.settle()
            assertEquals(emptyList(), rig.downloads)
            assertEquals(listOf(X), rig.urls)
            assertEquals(if (fails) 0 else 1, rig.sent.size)
        }
    }

    @Test
    fun anAddReplacesLeftoversOfItsAddressAndKeepsTheirSwitches() = pluginTest { rig ->
        val leftovers = PluginRepository.json.decodeFromString<StoredPluginsState>(rig.file(X, providers = mapOf("p" to false, "gone" to true)))
        rig.files[1] = PluginRepository.json.encodeToString(leftovers.copy(repositories = emptyList()))
        rig.manifests[X] = "2" to mapOf("p" to true, "new" to true)
        assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(X))
        assertEquals(mapOf("p" to false, "new" to true), rig.switches())
    }

    @Test
    fun oneRefreshRunsPerRepository() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        PluginRepository.refreshAll()
        hold.release()
        rig.eventually("X refreshed") { !rig.repository(X).isRefreshing }
        rig.settle()
        assertEquals(1, rig.downloads.count { it == X })
        PluginRepository.refreshAll()
        rig.eventually("a later one") { rig.downloads.count { it == X } == 2 }
    }

    @Test
    fun aFailedRefreshKeepsTheProvidersAndTheTimeAndShowsTheError() = pluginTest { rig ->
        val time = currentEpochMillis() - 1_000
        rig.files[1] = rig.file(X, updated = time)
        PluginRepository.initialize()
        rig.downloadFailure = { IllegalStateException("no such host") }
        PluginRepository.refreshAll()
        rig.eventually("the error") { rig.repository(X).errorMessage == "no such host" }
        assertEquals(time, rig.repository(X).lastUpdated)
        assertEquals(false, rig.repository(X).isRefreshing)
        assertEquals(mapOf("p" to true), rig.switches())
        rig.eventually("one write") { rig.writes == listOf(1) }
        rig.downloadFailure = { null }
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        assertEquals(null, rig.repository(X).errorMessage)
        hold.release()
    }

    @Test
    fun searchesAreDroppedOnlyIfTheProvidersChanged() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        PluginRepository.refreshAll() // the same providers, but for the file's own fields
        rig.eventually("X refreshed") { rig.writes.size == 1 }
        rig.settle()
        val before = StreamSearchSessions.pluginGeneration()
        PluginRepository.refreshAll()
        rig.eventually("the same again") { rig.writes.size == 2 }
        rig.settle()
        assertEquals(before, StreamSearchSessions.pluginGeneration())
        rig.manifests[X] = "2" to mapOf("p" to true)
        PluginRepository.refreshAll()
        rig.eventually("another version") { rig.writes.size == 3 }
        rig.settle()
        assertNotEquals(before, StreamSearchSessions.pluginGeneration())
    }

    @Test
    fun aToggleDuringARefreshIsKept() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        rig.manifests[X] = "2" to mapOf("p" to true, "off" to false)
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        PluginRepository.toggleScraper("$X:p", enabled = false)
        hold.release()
        rig.eventually("X refreshed") { rig.repository(X).version == "2" }
        assertEquals(mapOf("p" to false, "off" to false), rig.switches())
    }

    @Test
    fun aRefreshNeverLandsOnARepositoryThatWasRemovedAndAddedAgain() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        rig.manifests[X] = "stale" to mapOf("stale" to true)
        val code = rig.holdDownload(X.replace("manifest.json", "stale.js"))
        PluginRepository.refreshAll()
        code.reached()
        PluginRepository.removeRepository(X)
        rig.manifests[X] = "3" to mapOf("p" to true)
        assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(X))
        code.release()
        rig.settle()
        assertEquals("3", rig.repository(X).version)
        assertEquals(mapOf("p" to true), rig.switches())
        assertEquals(false, rig.repository(X).isRefreshing)
    }

    @Test
    fun aRefreshThatEndsAfterTheRemovalBringsNothingBack() = pluginTest { rig ->
        rig.files[1] = rig.file(X, Y)
        PluginRepository.initialize()
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        PluginRepository.removeRepository(X)
        hold.release()
        rig.settle()
        assertEquals(listOf(Y), rig.urls)
        assertEquals(setOf(Y), PluginRepository.uiState.value.scrapers.map { it.repositoryUrl }.toSet())
    }

    @Test
    fun theSecondAddOfAnAddressIsRefusedAtOnce() = pluginTest { rig ->
        val hold = rig.holdDownload(Z)
        val first = async { PluginRepository.addRepository("z.test") }
        hold.reached()
        val second = assertIs<AddPluginRepositoryResult.Error>(PluginRepository.addRepository(Z))
        assertEquals("This repository is already installed.", second.message)
        hold.release()
        assertIs<AddPluginRepositoryResult.Success>(first.await())
        assertEquals(listOf(Z), rig.urls)
        assertIs<AddPluginRepositoryResult.Error>(PluginRepository.addRepository(Z))
        rig.eventually("one upload") { rig.sent.size == 1 }
    }
}
