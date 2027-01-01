package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.sync.ProfileSyncRequestGate
import com.nuvio.app.core.sync.ProfileSyncRequestResult
import com.nuvio.app.core.sync.SyncManager
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Sequences 11, 32 (T1) and 39. The full sync is the real request gate with the real plugin step; its
 * other steps would reach a server and are left out. The wipe's own two lines are pinned in
 * `SignOutSyncOrderTest`.
 */
class SignOutStopsSyncTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = ProfileSyncRequestGate()

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun fullSync(slot: Int, before: suspend () -> Unit = {}) = gate.launch(scope, slot) {
        before()
        PluginRepository.pullFromServer(slot)
    }

    /** Also point 12's late step as it is: the sync of profile 1 skips the plugins, and coming back starts none. */
    @Test
    fun aPluginStepReachedDuringOrAfterASwitchAsksNothing() = listOf(true, false).forEach { during ->
        pluginTest { rig ->
            rig.files[1] = rig.file(X)
            rig.files[2] = rig.file(Y)
            rig.server[rig.a to 1] = listOf(X, Y)
            val hold = Hold()
            val passed = CompletableDeferred<Unit>()
            gate.launch(scope, 1) {
                hold.pass()
                PluginRepository.pullFromServer(1)
                passed.complete(Unit)
            }
            hold.reached()
            if (during) rig.beforeHook = { hold.release(); runBlocking { rig.eventually("the step") { passed.isCompleted } } }
            rig.switchTo(2)
            rig.beforeHook = {}
            hold.release()
            rig.eventually("the step") { passed.isCompleted }
            assertEquals(listOf(Y), PluginRepository.readUiState(load = true).repositories.map { it.manifestUrl })
            rig.switchTo(1)
            PluginRepository.initialize()
            rig.settle()
            assertEquals(listOf(X), rig.urls)
            assertEquals(emptyList(), rig.reads)
        }
    }

    @Test
    fun aSignOutEndsTheOldSyncSoTheNextOneRuns() = listOf(true, false).forEach { sameAccount ->
        pluginTest { rig ->
            val next = if (sameAccount) rig.a else rig.b
            rig.server[rig.a to 1] = listOf(X)
            val hold = rig.hold(rig.readAnswerHolds)
            fullSync(1)
            hold.reached()
            rig.onWipe = { gate.cancel() }
            rig.signOut()
            rig.signIn(next)
            rig.server[next to 1] = listOf(Y)
            assertEquals(ProfileSyncRequestResult.Started, fullSync(1))
            rig.eventually("the new sync's pull") { rig.urls == listOf(Y) }
            hold.release()
            rig.settle()
            assertEquals(listOf(Y), rig.urls)
        }
    }

    /** A step reports a deleted account: the wipe runs on the very job it cancels. */
    @Test
    fun aWipeOnTheSyncItCancelsFinishes() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        val done = CompletableDeferred<Unit>()
        rig.onWipe = {
            WatchProgressSourceCoordinator.clearLocalState()
            SyncManager.cancelAccountSync()
            gate.cancel()
        }
        gate.launch(scope, 1) {
            rig.signOut()
            done.complete(Unit)
        }
        rig.eventually("the wipe") { done.isCompleted }
        rig.signIn(rig.b)
        assertIs<IdentityPhase.Open>(IdentityGate.state.value.phase)
        rig.server[rig.b to 1] = listOf(Y)
        assertEquals(ProfileSyncRequestResult.Started, fullSync(1))
        rig.eventually("the next sync") { rig.urls == listOf(Y) }
    }

    /** Z1: the old sync paused the coordinator before its clear; its end finds nothing to replay. */
    @Test
    fun theOldSyncsEndReplaysNothing() = pluginTest {
        WatchProgressSourceCoordinator.pauseAutomaticTransitions()
        WatchProgressSourceCoordinator.clearLocalState()
        val before = WatchProgressSourceCoordinator.uiState.value
        WatchProgressSourceCoordinator.resumeAutomaticTransitions()
        it.settle()
        assertEquals(before, WatchProgressSourceCoordinator.uiState.value)
    }
}
