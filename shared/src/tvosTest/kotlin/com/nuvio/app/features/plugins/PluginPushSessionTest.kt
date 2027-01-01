package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Sequences 3, 22, 26, 30 and 35: what an upload carries, and that its id always goes. */
class PluginPushSessionTest {

    private fun withX(pushClockMs: Long = 120_000L, body: suspend CoroutineScope.(PluginRig) -> Unit) = pluginTest(pushClockMs) { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        IdentityBarrier.drainDeadlineMs = 300
        body(rig)
    }

    private suspend fun addZ() = assertIs<AddPluginRepositoryResult.Success>(PluginRepository.addRepository(Z))

    /** Applies once no upload of this account and slot is noted any more; never, if an id stayed behind. */
    private suspend fun pullApplies(rig: PluginRig) {
        val slot = if (rig.slot in rig.sharing) 1 else rig.slot
        rig.server[IdentityRuntime.snapshot().latestAccount to slot] = listOf(Y, Z, X)
        PluginRepository.pullFromServer(rig.slot)
        rig.eventually("the pull applies") { rig.urls == listOf(Y, Z, X) }
    }

    private fun sentBy(rig: PluginRig, vararg urls: String) = SentList("${rig.a.storageKey()}#1", 1, urls.toList())

    @Test
    fun heldBeforeItsSignInIsTakenItIsNotSent() = Change.entries.forEach { change ->
        withX { rig ->
            val hold = rig.hold(rig.captureHolds)
            addZ()
            hold.reached()
            change.make(rig)
            hold.release()
            rig.settle()
            assertEquals(emptyList(), rig.sent, "$change")
            if (change != Change.SignOut) pullApplies(rig)
            assertEquals(emptyList(), rig.sent, "$change")
        }
    }

    @Test
    fun heldAfterItsSignInWasTakenItCarriesTheEditsListSlotAndSignIn() = Change.entries.forEach { change ->
        withX { rig ->
            val hold = rig.hold(rig.sendHolds)
            addZ()
            hold.reached()
            change.make(rig)
            hold.release()
            rig.eventually("the server has it") { rig.server[rig.a to 1] == listOf(X, Z) }
            assertEquals(listOf(sentBy(rig, X, Z)), rig.sent, "$change")
        }
    }

    @Test
    fun aLaterEditDoesNotChangeAnUploadThatWaits() = withX { rig ->
        val hold = rig.hold(rig.captureHolds)
        addZ()
        hold.reached()
        PluginRepository.removeRepository(X)
        rig.eventually("the second upload") { rig.sent.size == 1 }
        hold.release()
        rig.eventually("the first upload") { rig.sent.size == 2 }
        assertEquals(listOf(sentBy(rig, Z), sentBy(rig, X, Z)), rig.sent)
    }

    @Test
    fun anUploadThatEndsAfterTheIdentityChangedLeavesNothingBehind() = withX { rig ->
        val hold = rig.hold(rig.sendHolds)
        addZ()
        hold.reached()
        rig.signOut()
        hold.release()
        rig.settle()
        rig.signIn(rig.a)
        pullApplies(rig)
    }

    @Test
    fun aFailedUploadIsNotTriedAgainAndItsIdGoes() = withX { rig ->
        rig.sendFailure = { IllegalStateException("server error") }
        addZ()
        rig.eventually("the upload") { rig.sent.size == 1 }
        rig.settle()
        pullApplies(rig)
        assertEquals(1, rig.sent.size)
    }

    // ---- The clock

    @Test
    fun anUploadNotYetSentWhenTheClockEndsIsNotSent() = withX(pushClockMs = 300) { rig ->
        rig.hold(rig.captureHolds)
        addZ()
        rig.settle(600)
        assertEquals(emptyList(), rig.sent)
        pullApplies(rig)
    }

    @Test
    fun anUploadUnderWayIsStoppedWhenTheClockEnds() = withX(pushClockMs = 3_000) { rig ->
        rig.server[rig.a to 1] = listOf(X)
        rig.hold(rig.sendHolds)
        addZ()
        rig.eventually("the upload") { rig.sent.size == 1 }
        PluginRepository.pullFromServer(1) // while it is under way: discarded and owed
        assertEquals(listOf(X, Z), rig.urls)
        rig.eventually("the pull that was owed") { rig.urls == listOf(X) }
        rig.server[rig.a to 1] = listOf(X, Z) // the server had taken it after all
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(X, Z), rig.urls)
    }

    // ---- An expired sign-in

    @Test
    fun anExpiredSignInIsRenewedByOneReadAndTheUploadIsSent() = withX { rig ->
        rig.expired = true
        addZ()
        rig.eventually("the upload") { rig.sent.size == 1 }
        assertEquals(listOf(sentBy(rig, X, Z)), rig.sent)
        assertEquals(listOf(false, true), rig.captures)
        assertEquals(1, rig.reads.size)
        assertEquals(1, rig.feeds)
        assertEquals(listOf(X, Z), rig.urls) // the read's answer changes no list
    }

    @Test
    fun aReadThatFailsAfterTheRenewalStillLetsTheUploadOut() = withX { rig ->
        rig.expired = true
        rig.readFailure = { IllegalStateException("server error") }
        addZ()
        rig.eventually("the upload") { rig.sent.size == 1 }
        assertEquals(1, rig.reads.size)
    }

    @Test
    fun withoutARenewalNothingIsSentAndNothingIsTriedAgain() = withX { rig ->
        rig.expired = true
        rig.readRenews = false
        addZ()
        rig.eventually("the second try") { rig.captures.size == 2 }
        rig.settle()
        assertEquals(listOf(false, false), rig.captures)
        assertEquals(emptyList(), rig.sent)
        assertEquals(1, rig.reads.size)
        pullApplies(rig)
    }

    @Test
    fun theClockEndsTheWaitButNotTheRead() = withX(pushClockMs = 2_000) { rig ->
        rig.expired = true
        val hold = rig.hold(rig.readHolds)
        addZ()
        hold.reached()
        rig.settle(2_300)
        assertEquals(emptyList(), rig.reads)
        pullApplies(rig)
        val before = rig.reads.size
        hold.release()
        rig.eventually("the read goes out, and the lane hears of it") { rig.reads.size == before + 1 && rig.feeds == 1 }
        assertEquals(emptyList(), rig.sent)
        assertEquals(listOf(Y, Z, X), rig.urls)
    }

    @Test
    fun aChangeDuringTheReadSendsNothing() = (Change.entries.map<Change, suspend (PluginRig) -> Unit> { change -> { change.make(it) } } +
        listOf<suspend (PluginRig) -> Unit>({ it.newSerial() })).forEach { change ->
        withX { rig ->
            rig.expired = true
            val hold = rig.hold(rig.readHolds)
            addZ()
            hold.reached()
            change(rig)
            hold.release()
            rig.eventually("the second try") { rig.captures.size == 2 }
            rig.settle()
            assertEquals(listOf(false, false), rig.captures)
            assertEquals(emptyList(), rig.sent)
        }
    }

    /**
     * The sign-in had run out, and a new one comes just before the renewing read: that read is not made.
     * The check before the read takes the commit lock, so the test holds it there and moves the serial.
     */
    @Test
    fun aNewSignInJustBeforeTheReadMakesNoRead() = withX { rig ->
        rig.expired = true
        val capture = rig.hold(rig.captureHolds)
        addZ()
        capture.reached()
        IdentityLocks.withCommit {
            capture.release()
            runBlocking {
                rig.eventually("the refusal") { rig.captures.size == 1 }
                delay(200)
            }
            rig.serial++
        }
        rig.settle()
        assertEquals(listOf(false), rig.captures)
        assertEquals(emptyList(), rig.reads)
        assertEquals(emptyList(), rig.sent)
    }

    @Test
    fun twoEditsEachMakeTheirOwnReadAndUpload() = withX { rig ->
        rig.expired = true
        val first = rig.hold(rig.readHolds)
        val second = rig.hold(rig.readHolds)
        addZ()
        PluginRepository.removeRepository(X)
        first.reached()
        second.reached()
        first.release()
        second.release()
        rig.eventually("both uploads") { rig.sent.size == 2 }
        assertEquals(setOf(listOf(X, Z), listOf(Z)), rig.sent.map { it.urls }.toSet())
        assertEquals(2, rig.reads.size)
    }

    /** Point 9 as it is: refused at the send, which is not repeated. */
    @Test
    fun aSignInThatRunsOutAfterItWasTakenIsNotRenewed() = withX { rig ->
        val hold = rig.hold(rig.sendHolds)
        rig.sendFailure = { IllegalStateException("401") }
        addZ()
        hold.reached()
        rig.expired = true
        hold.release()
        rig.settle()
        assertEquals(1, rig.sent.size)
        assertEquals(emptyList(), rig.reads)
        rig.expired = false
        pullApplies(rig)
    }

    /** Point 6: the switch waits for the sign-in to be read, and no longer than the drain allows. */
    @Test
    fun aSwitchWaitsForTheSignInAndNotForTheUpload() = withX { rig ->
        IdentityBarrier.drainDeadlineMs = 10_000
        val capture = rig.hold(rig.captureHolds)
        val send = rig.hold(rig.sendHolds)
        addZ()
        capture.reached()
        val switch = async { rig.switchTo(2) }
        rig.settle(300)
        assertEquals(true, switch.isActive)
        capture.release()
        switch.await()
        send.reached()
        send.release()
        rig.eventually("the upload of profile 1") { rig.server[rig.a to 1] == listOf(X, Z) }
    }
}
