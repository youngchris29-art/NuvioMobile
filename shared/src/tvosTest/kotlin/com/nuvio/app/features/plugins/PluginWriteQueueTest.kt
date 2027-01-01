package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.plugins.PluginRig.Companion.X
import com.nuvio.app.features.plugins.PluginRig.Companion.Y
import com.nuvio.app.features.plugins.PluginRig.Companion.Z
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** Sequences 12, 13, 14, 19, 20, 28 and 34: what lands in which file, and when. */
class PluginWriteQueueTest {

    private fun group(on: Boolean) = PluginRepository.setGroupStreamsByRepository(on)
    private fun grouped() = PluginRepository.readUiState(load = true).groupStreamsByRepository
    private suspend fun timed(block: suspend () -> Unit): Long = currentEpochMillis().let { start -> block(); currentEpochMillis() - start }

    @Test
    fun aWriteStillOnItsDataIsDroppedByAWipeWithoutAWait() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val hold = rig.hold(rig.stageHolds)
        group(true)
        hold.reached()
        assertEquals(true, timed { rig.signOut() } < 900)
        rig.signIn(rig.a)
        PluginRepository.initialize()
        hold.release()
        rig.settle()
        assertEquals(emptyList(), rig.writes)
        assertNull(rig.files[1])
        assertEquals(emptyList(), rig.urls)
    }

    /**
     * Real time, and no seam to replace it: the repository's 1 s rename bound. The rename is let go about
     * 50 ms after the wipe began, so a failure here means the machine stalled for about 950 ms, or the bound shrank.
     */
    @Test
    fun aRenameIsWaitedForAndItsFileIsErased() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val hold = rig.hold(rig.renameHolds)
        group(true)
        hold.reached()
        val wipe = async(Dispatchers.Default) { rig.signOut() }
        rig.settle(50)
        assertEquals(true, wipe.isActive)
        hold.release()
        wipe.await()
        rig.settle()
        assertNull(rig.files[1])
    }

    @Test
    fun aRenameIsWaitedForOneSecondAtMost() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val hold = rig.hold(rig.renameHolds)
        group(true)
        hold.reached()
        val waited = timed { rig.signOut() }
        assertEquals(true, waited in 900..2_500, "waited $waited ms")
    }

    /** J2: the late rename puts A's file back; B's own writes and reads are not touched by it. */
    @Test
    fun anotherAccountNeverSeesARenameThatCameTooLate() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        val hold = rig.hold(rig.renameHolds)
        group(true)
        hold.reached()
        rig.signOut()
        rig.signIn(rig.b)
        rig.server[rig.b to 1] = listOf(Y)
        PluginRepository.pullFromServer(1)
        hold.release()
        rig.settle(300)
        rig.reload()
        assertEquals(false, rig.urls.contains(X))
        PluginRepository.pullFromServer(1)
        assertEquals(listOf(Y), rig.urls)
        rig.settle()
        assertEquals(emptyList(), rig.sent)
    }

    /** Point 7 as it is: a guest after a guest sees the first one's list. */
    @Test
    fun aGuestAfterAGuestSeesARenameThatCameTooLate() = pluginTest { rig ->
        rig.signOut()
        rig.signIn(AccountKey.Guest("one"))
        rig.files[1] = rig.file(X, owner = "guest")
        val hold = rig.hold(rig.renameHolds)
        group(true)
        hold.reached()
        rig.signOut()
        hold.release()
        rig.eventually("the late rename") { rig.files[1] != null }
        rig.signIn(AccountKey.Guest("two"))
        PluginRepository.initialize()
        assertEquals(listOf(X), rig.urls)
    }

    @Test
    fun aWriterStartsOnlyOnceTheCommitLockIsFree() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        PluginRepository.initialize()
        val hold = rig.hold(rig.stageHolds)
        IdentityLocks.withCommit {
            group(true)
            runBlocking { delay(300) }
            assertEquals(false, hold.isReached)
        }
        hold.reached()
    }

    @Test
    fun aWriteThatWaitsIsSeenAfterSwitchingAwayAndBack() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        val hold = rig.hold(rig.stageHolds)
        group(true)
        hold.reached()
        rig.switchTo(2)
        assertEquals(false, grouped())
        rig.switchTo(1)
        assertEquals(true, grouped())
        hold.release()
        rig.eventually("the write") { rig.stored(1)?.groupStreamsByRepository == true }
    }

    @Test
    fun eachWriteLandsInItsOwnSlot() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.files[2] = rig.file(Y)
        val hold = rig.hold(rig.stageHolds)
        group(true)
        hold.reached()
        rig.switchTo(2)
        PluginRepository.setPluginsEnabled(false)
        hold.release()
        rig.eventually("both writes") { rig.writes.size == 2 }
        assertEquals(listOf(X) to true, rig.storedUrls(1) to rig.stored(1)!!.groupStreamsByRepository)
        assertEquals(listOf(Y) to false, rig.storedUrls(2) to rig.stored(2)!!.pluginsEnabled)
    }

    /** J1: what a failed write left in the queue goes with the wipe. */
    @Test
    fun aFailedWriteDoesNotComeBackAfterAWipe() = pluginTest { rig ->
        rig.files[1] = rig.file(X)
        rig.writeFails = true
        group(true)
        rig.settle()
        rig.switchTo(1)
        assertEquals(true, grouped()) // kept for this run
        rig.signOut()
        rig.writeFails = false
        rig.signIn(rig.a)
        assertEquals(false, grouped())
        assertEquals(emptyList(), rig.urls)
    }

    // ---- Older files

    @Test
    fun readingAnOldFileWritesNothingAndTheAcceptedLoadWritesOnce() = pluginTest { rig ->
        rig.oldFiles[1] = rig.file(X)
        val hold = rig.hold(rig.stageHolds)
        PluginRepository.initialize()
        assertEquals(listOf(X), rig.urls)
        hold.reached()
        assertEquals(emptyList(), rig.writes)
        hold.release()
        rig.eventually("the write") { rig.writes == listOf(1) }
        assertEquals(listOf(X), rig.storedUrls(1))
        rig.settle()
        assertEquals(listOf(1), rig.writes)
    }

    @Test
    fun anOldFileHeldAcrossAWipeDoesNotComeBack() = pluginTest { rig ->
        rig.oldFiles[1] = rig.file(X, owner = null)
        val hold = rig.hold(rig.stageHolds)
        PluginRepository.initialize()
        hold.reached()
        rig.signOut()
        hold.release()
        rig.signIn(rig.a)
        PluginRepository.initialize()
        rig.settle()
        assertEquals(emptyList(), rig.urls)
        assertNull(rig.files[1])
    }

    @Test
    fun aFileThatCannotBeReadCountsAsEmptyAndIsNotRewritten() = pluginTest { rig ->
        rig.files[1] = "{ not json"
        PluginRepository.initialize()
        rig.settle()
        assertEquals(emptyList(), rig.urls)
        assertEquals("{ not json", rig.files[1])
    }

    /** J9: the load's rewrite is for whoever is signed in at the load. */
    @Test
    fun aRewriteLandsOnceForTheRightOwner() = pluginTest { rig ->
        rig.signOut()
        rig.signIn(rig.a)
        rig.files[1] = rig.file(X, owner = null)
        PluginRepository.initialize()
        rig.eventually("a's rewrite") { rig.stored(1)?.owner == rig.a.storageKey() }
        rig.signOut()
        rig.signIn(rig.b)
        rig.files[1] = rig.file(Z, owner = null)
        PluginRepository.initialize()
        rig.eventually("b's rewrite") { rig.stored(1)?.owner == rig.b.storageKey() }
        rig.settle()
        assertEquals(listOf(Z), rig.storedUrls(1))
        assertEquals(2, rig.writes.size)
    }
}

