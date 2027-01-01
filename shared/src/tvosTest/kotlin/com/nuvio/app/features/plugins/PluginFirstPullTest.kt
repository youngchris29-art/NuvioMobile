package com.nuvio.app.features.plugins

import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals

/** Sequences 5 and 10: an empty answer uploads this TV's list once, until a pull has been applied. */
class PluginFirstPullTest {

    private fun withLists(pushClockMs: Long = 120_000L, body: suspend (PluginRig) -> Unit) = pluginTest(pushClockMs) { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        body(rig)
    }

    private fun PluginRig.uploads() = sent.map { it.slot to it.urls }

    @Test
    fun theFirstEmptyAnswerUploadsAndNoPullFollows() = withLists { rig ->
        PluginRepository.pullFromServer(1)
        rig.eventually("the upload") { rig.server[rig.a to 1] == listOf(X) }
        rig.settle()
        assertEquals(listOf(1 to listOf(X)), rig.uploads())
        assertEquals(1, rig.reads.size)
        assertEquals(listOf(X), rig.urls)
    }

    @Test
    fun aLaterEmptyAnswerClearsTheList() = withLists { rig ->
        rig.server[rig.a to 1] = listOf(X)
        PluginRepository.pullFromServer(1)
        rig.server[rig.a to 1] = emptyList()
        PluginRepository.pullFromServer(1)
        assertEquals(emptyList(), rig.urls)
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun anEditDuringTheFirstPullComesBeforeTheRule() = withLists { rig ->
        val answer = rig.hold(rig.readAnswerHolds)
        val pull = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async { PluginRepository.pullFromServer(1) }
        answer.reached()
        PluginRepository.addRepository(Z)
        answer.release()
        pull.await()
        rig.eventually("the list with the edit on the server") { rig.server[rig.a to 1] == listOf(X, Z) }
        rig.settle()
        assertEquals(listOf(1 to listOf(X, Z)), rig.uploads())
        assertEquals(listOf(X, Z), rig.urls)
    }

    @Test
    fun profilesThatShareAListShareTheRule() = withLists { rig ->
        rig.sharing = setOf(2)
        rig.server[rig.a to 1] = listOf(X)
        PluginRepository.pullFromServer(1)
        rig.switchTo(2)
        rig.server[rig.a to 1] = emptyList()
        PluginRepository.pullFromServer(2)
        assertEquals(emptyList(), rig.urls)
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun aProfileWithItsOwnListStartsFresh() = listOf(1, 2).forEach { picks ->
        withLists { rig ->
            rig.server[rig.a to 1] = listOf(X)
            PluginRepository.pullFromServer(1)
            repeat(picks - 1) { rig.switchTo(1) }
            rig.switchTo(2)
            PluginRepository.pullFromServer(2)
            rig.eventually("2's list on the server") { rig.server[rig.a to 2] == listOf(Y) }
            assertEquals(listOf(2 to listOf(Y)), rig.uploads())
        }
    }

    @Test
    fun sharingTurnedOffBeforeAnyReadStartsFresh() = withLists { rig ->
        rig.sharing = setOf(2)
        rig.server[rig.a to 1] = listOf(X)
        PluginRepository.pullFromServer(1)
        rig.switchTo(2)
        rig.sharing = emptySet()
        PluginRepository.pullFromServer(2)
        rig.eventually("2's list on the server") { rig.server[rig.a to 2] == listOf(Y) }
        assertEquals(listOf(Y), rig.urls)
    }

    /**
     * Points 1, 2, 3 and 9 as they are: the one upload is lost, and the next empty answer clears the list.
     * If that pull finds the upload not over yet, it is made again after it; the outcome is the same.
     */
    @Test
    fun aFirstUploadThatIsLostIsNotMadeAgain() {
        val losses = listOf<(PluginRig) -> Unit>(
            { it.sendFailure = { IllegalStateException("server error") } },
            { it.hold(it.sendHolds) },
            { it.expired = true; it.readRenews = false },
        )
        losses.forEach { lose ->
            listOf(false, true).forEach { pickedAgain ->
                withLists(pushClockMs = 300) { rig ->
                    lose(rig)
                    PluginRepository.pullFromServer(1)
                    rig.settle(600)
                    if (pickedAgain) rig.switchTo(1)
                    PluginRepository.pullFromServer(1)
                    rig.eventually("the list is cleared") { rig.storedUrls(1) == emptyList<String>() }
                    rig.settle()
                    assertEquals(emptyList(), rig.urls)
                    assertEquals(true, rig.sent.size <= 1)
                }
            }
        }
    }

    /** The same with the next pull held inside the first upload: it changes nothing, and one more follows the upload. */
    @Test
    fun aPullDuringTheLostFirstUploadIsMadeAgainAfterIt() = listOf(false, true).forEach { pickedAgain ->
        withLists { rig ->
            val upload = rig.hold(rig.sendHolds)
            rig.sendFailure = { IllegalStateException("server error") }
            PluginRepository.pullFromServer(1)
            upload.reached()
            if (pickedAgain) rig.switchTo(1)
            PluginRepository.pullFromServer(1)
            assertEquals(listOf(X), rig.urls)
            rig.settle()
            assertEquals(2, rig.reads.size)
            upload.release()
            rig.eventually("the list is cleared") { rig.storedUrls(1) == emptyList<String>() }
            rig.settle()
            assertEquals(emptyList(), rig.urls)
            assertEquals(3, rig.reads.size)
            assertEquals(1, rig.sent.size)
        }
    }
}
