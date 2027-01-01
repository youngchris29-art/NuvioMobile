package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Sequences 8, 17 and 18: what a cancellation leaves behind, and who waits for whom. */
class PluginCancellationTest {

    @Test
    fun aCancelledAddLeavesTheAddressFree() = pluginTest { rig ->
        val hold = rig.holdDownload(Z)
        val add = async(Dispatchers.Default) { PluginRepository.addRepository(Z) }
        hold.reached()
        add.cancelAndJoin()
        rig.settle()
        assertEquals(emptyList(), rig.urls)
        assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(Z))
    }

    @Test
    fun aCancelledPullRecordsNothingAndTheNextOneApplies() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val hold = rig.hold(rig.readAnswerHolds)
        val pull = async(Dispatchers.Default) { PluginRepository.pullFromServer(1) }
        hold.reached()
        pull.cancelAndJoin()
        rig.settle()
        assertEquals(listOf(X), rig.urls)
        assertEquals(1, rig.reads.size)
        rig.server[rig.a to 1] = listOf(Y)
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(Y), rig.urls)
    }

    @Test
    fun aTimeoutInsideAWorkingJobIsAnOrdinaryFailure() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        rig.manifests[Z] = "1" to mapOf("p" to true, "slow" to true)
        rig.downloadFailure = { url -> if (url == X || url == Y || url.endsWith("slow.js")) CancellationException("timed out") else null }
        rig.readFailure = { CancellationException("timed out") }

        assertEquals(AddPluginRepositoryResult.Error("timed out"), PluginRepository.addRepository(Y))
        PluginRepository.refreshAll()
        rig.eventually("the error") { rig.repository(X).errorMessage == "timed out" }
        assertEquals(false, rig.repository(X).isRefreshing)
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(X), rig.urls)
        assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(Z))
        assertEquals(listOf("p"), PluginRepository.uiState.value.scrapers.filter { it.repositoryUrl == Z }.map { it.name })
    }

    @Test
    fun aPluginThatFailsIsAFailedRun() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val scraper = PluginRepository.readUiState(load = true).scrapers.single().copy(code = "this is not a plugin")
        assertTrue(PluginRepository.executeScraper(scraper, "603", "movie", null, null).isFailure)
    }

    /**
     * H11: handlers that run on the cancelling thread and need the commit and the apply lock, with a
     * write held on its data. The hook may neither run them nor wait for them.
     */
    @OptIn(InternalCoroutinesApi::class)
    @Test
    fun aSwitchAndAWipeNeverWaitForACompletionHandler() {
        val changes = listOf<suspend (PluginRig) -> Unit>({ it.switchTo(2) }, { it.signOut() })
        changes.forEach { change ->
            listOf(false, true).forEach { takesApplyLock ->
                pluginTest { rig ->
                    rig.files[1] = rig.file(X)
                    PluginRepository.initialize()
                    val write = rig.hold(rig.stageHolds)
                    PluginRepository.setGroupStreamsByRepository(true)
                    write.reached()
                    val handled = CompletableDeferred<Int>()
                    rig.onDownload = {
                        currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) {
                            val depth = IdentityLocks.commitDepth
                            if (takesApplyLock) {
                                IdentityLocks.withApply { handled.complete(depth) }
                            } else {
                                IdentityLocks.withCommit { handled.complete(depth) }
                            }
                        }
                    }
                    val download = rig.holdDownload(X)
                    PluginRepository.refreshAll()
                    download.reached()
                    var handledInTheHook = false
                    var hookStart = 0L
                    var hookMs = -1L
                    val started = { hookStart = currentEpochMillis() }
                    rig.beforeHook = started
                    rig.onWipe = started
                    rig.afterHook = { hookMs = currentEpochMillis() - hookStart; handledInTheHook = handled.isCompleted }
                    change(rig)
                    assertTrue(hookMs in 0..999, "the hook took $hookMs ms")
                    // The hook still holds the apply lock here; the commit lock is free once its section is over.
                    if (takesApplyLock) assertEquals(false, handledInTheHook)
                    rig.eventually("the handler") { handled.isCompleted }
                    assertEquals(0, handled.await())
                }
            }
        }
    }

    @Test
    fun aRefreshThatIsCancelledShowsNoRefreshAfterwards() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        var job: Job? = null
        rig.onDownload = { job = currentCoroutineContext().job }
        val download = rig.holdDownload(X)
        PluginRepository.refreshAll()
        download.reached()
        assertEquals(true, rig.repository(X).isRefreshing)
        rig.switchTo(1)
        PluginRepository.initialize()
        rig.eventually("the download is cancelled") { job!!.isCancelled }
        assertEquals(false, rig.repository(X).isRefreshing)
        rig.onDownload = {}
        PluginRepository.refreshAll()
        rig.eventually("a later refresh") { rig.downloads.count { it == X } == 2 && !rig.repository(X).isRefreshing }
    }
}
