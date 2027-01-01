package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin

/** Sequences 5, 6, 7, 22, 25, 32 and 37: which pull counts, and that one applies in the end. */
class PluginPullOrderTest {

    private fun withX(body: suspend CoroutineScope.(PluginRig) -> Unit) = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        rig.server[rig.a to 1] = listOf(X)
        rig.server[rig.a to 2] = listOf(Y)
        PluginRepository.initialize()
        body(rig)
    }

    private suspend fun add(url: String) = assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(url))

    @Test
    fun anEditDuringAPullIsNotUndone() = withX { rig ->
        val answer = rig.hold(rig.readAnswerHolds)
        val upload = rig.hold(rig.sendHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        add(Z)
        upload.reached()
        answer.release()
        pull.await()
        assertEquals(listOf(X, Z), rig.urls)
        rig.settle()
        assertEquals(1, rig.reads.size) // owed until the upload has ended
        upload.release()
        rig.eventually("one more pull") { rig.reads.size == 2 }
        rig.settle()
        assertEquals(listOf(X, Z), rig.urls)
        assertEquals(2, rig.reads.size)
    }

    @Test
    fun aPullStartedDuringAnUploadIsMadeAgainOnce() = withX { rig ->
        val upload = rig.hold(rig.sendHolds)
        add(Z)
        upload.reached()
        PluginRepository.pullFromServer(1)
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(X, Z), rig.urls)
        upload.release()
        rig.eventually("one more pull") { rig.reads.size == 3 }
        rig.settle()
        assertEquals(3, rig.reads.size)
        assertEquals(listOf(X, Z), rig.urls)
    }

    @Test
    fun anUploadThatEndsWithNothingOwedStartsNoPull() = withX { rig ->
        add(Z)
        rig.eventually("the upload") { rig.server[rig.a to 1] == listOf(X, Z) }
        rig.settle()
        assertEquals(emptyList(), rig.reads)
    }

    @Test
    fun onlyTheNewestOfTwoPullsApplies() = withX { rig ->
        val first = rig.hold(rig.readAnswerHolds)
        rig.server[rig.a to 1] = listOf(Z)
        val old = async { PluginRepository.pullFromServer(1) }
        first.reached()
        rig.server[rig.a to 1] = listOf(Y)
        PluginRepository.pullFromServer(1)
        first.release()
        old.await()
        rig.settle()
        assertEquals(listOf(Y), rig.urls)
        assertEquals(2, rig.reads.size)
    }

    @Test
    fun aFailedPullKeepsTheListAndIsNotRepeated() = withX { rig ->
        rig.readFailure = { IllegalStateException("offline") }
        PluginRepository.pullFromServer(1)
        rig.settle()
        PluginRepository.initialize()
        rig.settle()
        assertEquals(listOf(X), rig.urls)
        assertEquals(1, rig.reads.size)
    }

    @Test
    fun anEditSurvivesASwitchAwayAndBackWhileItUploads() = withX { rig ->
        val upload = rig.hold(rig.sendHolds)
        add(Z)
        upload.reached()
        rig.switchTo(2)
        PluginRepository.initialize()
        rig.switchTo(1)
        PluginRepository.pullFromServer(1) // the server does not have the edit yet
        assertEquals(listOf(X, Z), rig.urls)
        upload.release()
        rig.eventually("the pull that was owed") { rig.reads.size == 2 }
        rig.settle()
        assertEquals(listOf(X, Z), rig.urls)
    }

    @Test
    fun anUploadOfAnotherSlotHoldsNothingBack() = listOf(true, false).forEach { firstEndsFirst ->
        withX { rig ->
            val one = rig.hold(rig.sendHolds)
            add(Z)
            one.reached()
            rig.switchTo(2)
            PluginRepository.pullFromServer(2)
            assertEquals(listOf(Y), rig.urls)
            val two = rig.hold(rig.sendHolds)
            add(X)
            two.reached()
            PluginRepository.pullFromServer(2) // discarded: 2's own upload
            val before = rig.reads.size
            (if (firstEndsFirst) one else two).release()
            rig.settle()
            assertEquals(if (firstEndsFirst) before else before + 1, rig.reads.size)
            (if (firstEndsFirst) two else one).release()
            rig.eventually("one pull for 2") { rig.reads.size == before + 1 }
            rig.settle()
            assertEquals(before + 1, rig.reads.size)
            assertEquals(ServerRead(rig.a, 2), rig.reads.last())
            assertEquals(listOf(Y, X), rig.urls)
        }
    }

    // ---- Sharing and the same profile again

    @Test
    fun aChangeOfSharingLoadsTheOtherListAndPullsOnce() {
        val finders = listOf<suspend () -> Unit>(
            { PluginRepository.initialize() },
            { PluginRepository.setGroupStreamsByRepository(true) },
            { PluginRepository.pullFromServer(2) },
        )
        finders.forEach { find ->
            withX { rig ->
                rig.switchTo(2)
                PluginRepository.initialize()
                assertEquals(listOf(Y), rig.urls)
                rig.server[rig.a to 1] = listOf(X, Z)
                rig.sharing = setOf(2)
                find()
                rig.eventually("one pull of slot 1") { rig.urls == listOf(X, Z) }
                rig.settle()
                assertEquals(listOf(ServerRead(rig.a, 1)), rig.reads)
                assertEquals(listOf(Y), rig.storedUrls(2))
            }
        }
    }

    @Test
    fun aHeldOperationOfTheOldListIsDroppedWhenSharingChanges() = withX { rig ->
        rig.switchTo(2)
        PluginRepository.initialize()
        val download = rig.holdDownload(Z)
        val answer = rig.hold(rig.readAnswerHolds)
        val added = async { PluginRepository.addRepository(Z) }
        val pull = async { PluginRepository.pullFromServer(2) }
        download.reached()
        answer.reached()
        rig.sharing = setOf(2)
        PluginRepository.initialize()
        download.release()
        answer.release()
        assertIs<AddPluginRepositoryResult.Error>(added.await())
        pull.await()
        rig.eventually("one pull of slot 1") { rig.reads.size == 2 }
        rig.settle()
        assertEquals(listOf(X), rig.urls)
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun theSameProfilePickedAgainDuringAPullOwesOneMore() = listOf(1, 2).forEach { times ->
        withX { rig ->
            val answer = rig.hold(rig.readAnswerHolds)
            val pull = async { PluginRepository.pullFromServer(1) }
            answer.reached()
            rig.server[rig.a to 1] = listOf(X, Z)
            repeat(times) { rig.switchTo(1) }
            answer.release()
            pull.await()
            assertEquals(1, rig.reads.size)
            PluginRepository.initialize()
            rig.eventually("the pull that was owed") { rig.urls == listOf(X, Z) }
            rig.settle()
            assertEquals(2, rig.reads.size)
        }
    }

    @Test
    fun aPullThatComesWhileTheGateIsNotOpenIsOwed() = withX { rig ->
        rig.server[rig.a to 1] = listOf(X, Z)
        IdentityBarrier.debugHoldMs = { 2_000 }
        val switch = async { rig.calledOffSwitch() }
        rig.eventually("the drain") { IdentityRuntime.snapshot().phase !is IdentityPhase.Open }
        PluginRepository.pullFromServer(1)
        assertEquals(emptyList(), rig.reads)
        switch.await()
        PluginRepository.initialize()
        rig.eventually("the pull that was owed") { rig.urls == listOf(X, Z) }
    }

    /** The gate lets work from before the switch finish while it drains. */
    @Test
    fun aPullThatEndsWhileASwitchDrainsApplies() = withX { rig ->
        rig.server[rig.a to 1] = listOf(X, Z)
        val answer = rig.hold(rig.readAnswerHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        IdentityBarrier.debugHoldMs = { 2_000 }
        val switch = async { rig.calledOffSwitch() }
        rig.eventually("the drain") { IdentityRuntime.snapshot().phase is IdentityPhase.Draining }
        answer.release()
        pull.await()
        assertEquals(listOf(X, Z), rig.urls)
        assertIs<IdentityPhase.Draining>(IdentityRuntime.snapshot().phase)
        switch.await()
    }

    /** A switch called off at its apply makes the stamp stale and resets nothing: only the refused pull can release its claim. */
    @Test
    fun aPullThatEndsAfterASwitchWasCalledOffIsMadeAgainOnce() = withX { rig ->
        rig.server[rig.a to 1] = listOf(X, Z)
        val answer = rig.hold(rig.readAnswerHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        rig.calledOffSwitch()
        answer.release()
        pull.await()
        rig.settle()
        assertEquals(listOf(X), rig.urls)
        assertEquals(1, rig.reads.size)
        PluginRepository.initialize()
        rig.eventually("the pull that was owed") { rig.urls == listOf(X, Z) }
        rig.settle()
        assertEquals(2, rig.reads.size)
    }

    @Test
    fun aFailedPullAfterASwitchWasCalledOffIsNotMadeAgain() = noAnswerAfterACalledOffSwitch(cancelled = false)

    @Test
    fun aCancelledPullAfterASwitchWasCalledOffIsNotMadeAgain() = noAnswerAfterACalledOffSwitch(cancelled = true)

    /** No answer came, so nothing was refused: not retried, and the claim is free. */
    private fun noAnswerAfterACalledOffSwitch(cancelled: Boolean) = withX { rig ->
        val answer = rig.hold(rig.readAnswerHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        rig.calledOffSwitch()
        rig.readFailure = { IllegalStateException("offline") }
        if (cancelled) pull.cancelAndJoin() else answer.release()
        pull.join()
        rig.settle()
        rig.readFailure = { null }
        PluginRepository.initialize()
        PluginRepository.setGroupStreamsByRepository(true)
        rig.settle()
        assertEquals(1, rig.reads.size, "the pull was made again")
        // The same profile picked again turns a claim that was left behind into a debt.
        rig.switchTo(1)
        PluginRepository.initialize()
        rig.settle()
        assertEquals(1, rig.reads.size, "the claim was not released")
        assertEquals(listOf(X), rig.urls)
    }

    /** The pull's own load is refused before anything was asked: that pull is still owed. */
    @Test
    fun aPullWhoseLoadEndsAfterASwitchWasCalledOffIsMadeAgainOnce() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.server[rig.a to 1] = listOf(X, Z)
        val file = rig.hold(rig.peekHolds)
        val pull = async(Dispatchers.Default) { PluginRepository.pullFromServer(1) }
        file.reached()
        rig.calledOffSwitch()
        file.release()
        pull.await()
        rig.settle()
        assertEquals(emptyList(), rig.reads)
        PluginRepository.initialize()
        rig.eventually("the pull that was owed") { rig.urls == listOf(X, Z) }
        rig.settle()
        assertEquals(1, rig.reads.size)
    }

    /** Stated point 13 as it is. */
    @Test
    fun aSwitchToAnotherListDropsWhatWasOwed() = withX { rig ->
        val answer = rig.hold(rig.readAnswerHolds)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        rig.switchTo(1)
        rig.switchTo(2)
        rig.switchTo(1)
        answer.release()
        pull.await()
        PluginRepository.initialize()
        rig.settle()
        assertEquals(1, rig.reads.size)
    }

    @Test
    fun aNewSignInOfTheSameAccountRefusesThePullAndOwesNothing() = withX { rig ->
        val answer = rig.hold(rig.readAnswerHolds)
        rig.server[rig.a to 1] = listOf(Z)
        val pull = async { PluginRepository.pullFromServer(1) }
        answer.reached()
        rig.newSerial()
        answer.release()
        pull.await()
        PluginRepository.initialize()
        rig.settle()
        assertEquals(1, rig.reads.size)
        assertEquals(listOf(X), rig.urls)
    }

    // ---- Signing out and in again

    @Test
    fun theSameAccountWaitsForItsOldUploadAndAnotherOneDoesNot() = withX { rig ->
        val upload = rig.hold(rig.sendHolds)
        add(Z)
        upload.reached()
        rig.signOut()
        rig.signIn(rig.b)
        rig.server[rig.b to 1] = listOf(Y)
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(Y), rig.urls)
        rig.signOut()
        rig.signIn(rig.a)
        PluginRepository.pullFromServer(1)
        assertEquals(emptyList(), rig.urls) // stated point 10 as it is
        upload.release()
        rig.eventually("the pull that was owed") { rig.urls == listOf(X, Z) }
    }

    // ---- What an accepted pull does

    @Test
    fun anAcceptedPullTakesTheServersListAndKeepsWhatThisTvKnows() = pluginTest { rig ->
        val w = "https://w.test/manifest.json"
        val v = "https://v.test/manifest.json"
        rig.manifests[w] = "1" to mapOf("p" to true)
        rig.manifests[v] = "1" to mapOf("p" to true)
        val fresh = PluginRepository.json.decodeFromString<StoredPluginsState>(rig.file(X, Y, Z, providers = mapOf("p" to false)))
        rig.files[1] = PluginRepository.json.encodeToString(
            StoredPluginsState.serializer(),
            fresh.copy(pluginsEnabled = false, groupStreamsByRepository = true),
        )
        PluginRepository.initialize()
        rig.settle()
        assertEquals(emptyList(), rig.downloads) // none is due
        val running = rig.holdDownload(Y)
        rig.manifests[X] = "2" to mapOf("p" to true)
        PluginRepository.refreshAll()
        running.reached()
        rig.eventually("X and Z refreshed") { !rig.repository(X).isRefreshing && !rig.repository(Z).isRefreshing }
        rig.settle()
        rig.downloads.clear()
        rig.writes.clear()
        val savesBefore = PluginRepository.persistCount
        val newcomer = rig.holdDownload(w)
        rig.server[rig.a to 1] = listOf("https://w.test", Y, X, Y)

        PluginRepository.pullFromServer(1)

        assertEquals(listOf(w, Y, X), rig.urls)
        assertEquals(1, PluginRepository.persistCount - savesBefore)
        assertEquals(listOf(true, true, false), PluginRepository.uiState.value.repositories.map { it.isRefreshing })
        assertEquals("2", rig.repository(X).version)
        assertEquals(setOf(X, Y), PluginRepository.uiState.value.scrapers.map { it.repositoryUrl }.toSet())
        assertEquals(setOf(false), PluginRepository.uiState.value.scrapers.map { it.enabled }.toSet())
        assertEquals(false, PluginRepository.uiState.value.pluginsEnabled)
        assertEquals(true, PluginRepository.uiState.value.groupStreamsByRepository)
        newcomer.reached()
        running.release()
        newcomer.release()
        rig.eventually("both refreshes") { PluginRepository.uiState.value.repositories.none { it.isRefreshing } }
        assertEquals(listOf(w), rig.downloads.filter { it.endsWith("manifest.json") }) // Y's was running already
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun aListThatBecameDueIsRefreshedByTheAcceptedPull() = pluginTest { rig ->
        rig.files[1] = rig.file(X, Y, updated = currentEpochMillis() - 7 * 3_600_000L)
        rig.server[rig.a to 1] = listOf(X)
        PluginRepository.pullFromServer(1)
        rig.eventually("X refreshed") { rig.downloads.contains(X) && !rig.repository(X).isRefreshing }
        assertEquals(false, rig.downloads.contains(Y))
    }
}
