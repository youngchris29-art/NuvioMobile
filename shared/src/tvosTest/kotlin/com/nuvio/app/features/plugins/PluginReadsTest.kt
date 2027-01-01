package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Sequences 1 and 24: what a read returns in each phase, through a real switch and sign-out. */
class PluginReadsTest {
    private fun read(load: Boolean) = PluginRepository.readUiState(load).repositories.map { it.manifestUrl }

    @Test
    fun aSnapshotReadNeverLoadsAndALoadingReadDoes() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        assertEquals(emptyList(), read(load = false))
        rig.settle()
        assertEquals(0, rig.reads.size)
        assertEquals(listOf(X), read(load = true))
        assertEquals(listOf(X), read(load = false))
    }

    @Test
    fun aDrainCopiesWhatIsLoadedAndNeverLoads() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        IdentityBarrier.debugHoldMs = { 2_000 }

        val unloaded = async { rig.switchTo(1) }
        rig.eventually("the drain") { IdentityGate.state.value.phase is IdentityPhase.Draining }
        assertEquals(emptyList(), read(load = true))
        unloaded.await()

        assertEquals(listOf(X), read(load = true))
        val loaded = async { rig.switchTo(2) }
        rig.eventually("the drain") { IdentityGate.state.value.phase is IdentityPhase.Draining }
        assertEquals(listOf(X), read(load = true))
        assertEquals(listOf(X), read(load = false))
        loaded.await()
        assertEquals(emptyList(), read(load = false))
        assertEquals(listOf(Y), read(load = true))
    }

    @Test
    fun aSwitchThatIsCalledOffKeepsTheList() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        read(load = true)
        IdentityBarrier.debugHoldMs = { 2_000 }
        val calledOff = async { rig.calledOffSwitch() }
        rig.eventually("the drain") { IdentityGate.state.value.phase is IdentityPhase.Draining }
        PluginRepository.setPluginsEnabled(false) // no stamp during a drain: not applied
        assertEquals(listOf(X), read(load = true))
        calledOff.await()
        assertIs<IdentityPhase.Open>(IdentityGate.state.value.phase)
        assertEquals(listOf(X), read(load = false))
        assertEquals(true, PluginRepository.uiState.value.pluginsEnabled)
    }

    @Test
    fun inAnyOtherPhaseAReadIsEmpty() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        read(load = true)
        val seen = mutableListOf<List<String>>()
        rig.beforeHook = { seen += read(load = true); seen += read(load = false) }
        rig.switchTo(1)
        rig.signOut()
        seen += read(load = true)
        assertEquals(listOf(emptyList(), emptyList(), emptyList<String>()), seen.toList())
    }
}
