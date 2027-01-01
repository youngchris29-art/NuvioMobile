package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** What can happen to the identity while an operation waits, and whose list is there afterwards. */
internal enum class Change(val urls: List<String>) {
    Switch(listOf(Y)),
    SameSlot(listOf(X)),
    AwayAndBack(listOf(X)),
    SignOut(emptyList()),
    OtherAccount(listOf(Y));

    suspend fun make(rig: PluginRig) {
        when (this) {
            Switch -> rig.switchTo(2)
            SameSlot -> { rig.sharing = setOf(3); rig.switchTo(3) }
            AwayAndBack -> { rig.switchTo(2); PluginRepository.initialize(); rig.switchTo(1) }
            SignOut -> rig.signOut()
            OtherAccount -> { rig.signOut(); rig.signIn(rig.b); rig.files[1] = rig.file(Y, owner = rig.b.storageKey()) }
        }
    }
}

/** Sequences 2 and 23. Profile 1 has X, profile 2 has Y; each operation waits while the identity changes. */
class PluginHeldOperationTest {

    private fun eachChange(body: suspend CoroutineScope.(PluginRig, Change) -> Unit) = Change.entries.forEach { change ->
        pluginTest { rig ->
            rig.files[1] = rig.file(X)
            rig.files[2] = rig.file(Y)
            body(rig, change)
        }
    }

    private fun PluginRig.shownAfter(change: Change) {
        assertEquals(change.urls, PluginRepository.readUiState(load = true).repositories.map { it.manifestUrl }, "$change")
    }

    @Test
    fun aLoad() = eachChange { rig, change ->
        val hold = rig.hold(rig.peekHolds)
        val load = launch(Dispatchers.Default) { PluginRepository.initialize() }
        hold.reached()
        change.make(rig)
        hold.release()
        load.join()
        rig.shownAfter(change)
        rig.settle()
        assertEquals(emptyList(), rig.writes, "$change")
    }

    /** Sharing goes on and off again during the file read: only the reset id tells that the text is from before the edit. */
    @Test
    fun aLoadFromBeforeAnEditNeverReplacesIt() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        rig.server[rig.a to 1] = listOf(X)
        rig.server[rig.a to 2] = listOf(Y)
        rig.switchTo(2)
        val file = rig.hold(rig.peekHolds)
        val old = launch(Dispatchers.Default) { PluginRepository.initialize() }
        file.reached()
        PluginRepository.initialize()
        val write = rig.hold(rig.stageHolds)
        PluginRepository.setGroupStreamsByRepository(true)
        write.reached()
        rig.sharing = setOf(2)
        PluginRepository.initialize()
        assertEquals(listOf(X), rig.urls)
        rig.sharing = emptySet()
        file.release()
        old.join()
        val shown = PluginRepository.readUiState(load = true)
        assertEquals(listOf(Y) to true, shown.repositories.map { it.manifestUrl } to shown.groupStreamsByRepository)
    }

    @Test
    fun anAdd() = eachChange { rig, change ->
        val hold = rig.holdDownload(Z)
        val add = async { PluginRepository.addRepository(Z) }
        hold.reached()
        change.make(rig)
        hold.release()
        assertIs<AddPluginRepositoryResult.Error>(add.await(), "$change")
        rig.shownAfter(change)
        rig.settle()
        rig.shownAfter(change)
        assertEquals(emptyList(), rig.sent, "$change")
        assertEquals(emptyList(), rig.writes, "$change")
    }

    @Test
    fun aRefresh() = eachChange { rig, change ->
        PluginRepository.initialize()
        rig.manifests[X] = "2" to mapOf("p" to true, "q" to true)
        val hold = rig.holdDownload(X)
        PluginRepository.refreshAll()
        hold.reached()
        change.make(rig)
        rig.shownAfter(change)
        hold.release()
        rig.settle()
        rig.shownAfter(change)
        assertEquals(List(change.urls.size) { "1" }, PluginRepository.uiState.value.repositories.map { it.version }, "$change")
        assertEquals(emptyList(), rig.writes, "$change")
        assertEquals(false, PluginRepository.uiState.value.repositories.any { it.isRefreshing }, "$change")
    }

    @Test
    fun aPull() = eachChange { rig, change ->
        rig.server[rig.a to 1] = listOf(Z)
        val hold = rig.hold(rig.readAnswerHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        hold.reached()
        // A pull that is made again, and only that one, sees this.
        rig.server[rig.a to 1] = listOf(X, Y)
        change.make(rig)
        hold.release()
        pull.await()
        PluginRepository.initialize()
        if (change == Change.SameSlot) {
            rig.eventually("the pull made again") { rig.urls == listOf(X, Y) }
            assertEquals(2, rig.reads.size)
        } else {
            rig.settle()
            rig.shownAfter(change)
            assertEquals(listOf(ServerRead(rig.a, 1)), rig.reads, "$change")
        }
        assertEquals(emptyList(), rig.sent, "$change")
    }

    /** J4: the request goes out under the sign-in that is live then; the answer counts for nobody else. */
    @Test
    fun aPullThatWaitsBeforeItSendsNeverAppliesToTheNextAccount() = pluginTest { rig ->
        rig.server[rig.b to 1] = listOf(Z)
        val hold = rig.hold(rig.readHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        hold.reached()
        Change.OtherAccount.make(rig)
        hold.release()
        pull.await()
        rig.shownAfter(Change.OtherAccount)
        assertEquals(listOf(ServerRead(rig.b, 1)), rig.reads)
    }

    /** O10: the slot in the request is the one the pull was started for. */
    @Test
    fun aPullAsksForTheSlotItWasStartedFor() = listOf<suspend (PluginRig) -> Unit>({ it.switchTo(2) }, { it.sharing = setOf(2) }).forEach { change ->
        pluginTest { rig ->
            rig.switchTo(2)
            val hold = rig.hold(rig.readHolds)
            val pull = async { PluginRepository.pullFromServer(2) }
            hold.reached()
            change(rig)
            hold.release()
            pull.await()
            assertEquals(ServerRead(rig.a, 2), rig.reads.first())
        }
    }

    @Test
    fun aPullForAnotherProfileOrAGuestAsksNothing() = pluginTest { rig ->
        PluginRepository.pullFromServer(2)
        rig.signOut()
        PluginRepository.pullFromServer(1)
        rig.signIn(AccountKey.Guest("g"))
        PluginRepository.pullFromServer(1)
        assertEquals(emptyList(), rig.reads)
    }

    @Test
    fun aSwitchWaitsForNoDownloadAndNoRead() = pluginTest { rig ->
        IdentityBarrier.drainDeadlineMs = 10_000
        val download = rig.holdDownload(Z)
        val read = rig.hold(rig.readHolds)
        val add = async { PluginRepository.addRepository(Z) }
        val pull = async { PluginRepository.pullFromServer(1) }
        download.reached()
        read.reached()
        val start = currentEpochMillis()
        rig.switchTo(2)
        assertEquals(true, currentEpochMillis() - start < 9_000) // a switch that waited would take the drain's whole 10 s
        download.release()
        read.release()
        add.await()
        pull.await()
    }
}
