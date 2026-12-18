package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.eventually
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.profiles.DisplayedProfile
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watchprogress.WatchProgressCodec
import com.nuvio.app.features.watchprogress.WatchProgressPlaybackSession
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watchstate.rules.PersistOutput
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Ownership spec T12 (OW16): composeApp never sets barrier mode, and every owner entry then runs
 * today's path: sections run the block at once, the view mirrors the base flows and passes rows
 * unfiltered, `capture()` is null, and WatchProgressRepository writes through its own queue.
 */
class ComposeWatchStateUnchangedTest {
    // The slot the repository treats as the active profile (base mode: ProfileRepository's own index).
    private val slot = ProfileRepository.activeProfileId
    private val key = watchProgressPayloadKey(slot)

    @BeforeTest
    fun setUp() {
        resetIdentityForTest()
        WatchStateOwner.resetForTest()
        IdentityGate.barrierMode = false
        WatchProgressStorage.removeKey(key)
    }

    @AfterTest
    fun tearDown() {
        WatchProgressRepository.ownedPersistQueue.onOutput = {}
        WatchProgressRepository.clearLocalState()
        WatchProgressStorage.removeKey(key)
        WatchStateOwner.resetForTest()
        resetIdentityForTest()
    }

    private fun other(): DisplayedProfile {
        val state = ProfileState(profiles = listOf(NuvioProfile(id = "x", profileIndex = 3, name = "other")), activeProfile = null)
        return checkNotNull(state.displayedRow(3))
    }

    @Test
    fun sectionsRunTheBlockAtOnceUnlockedWhateverTheBinding() {
        var depthInBlock = -1
        val order = mutableListOf<String>()
        // A Load binding for a seq nothing is loaded at, and a Profile-less current section: both just run.
        val first = WatchStateOwner.section(Binding.Load(99), "t12") { txn ->
            depthInBlock = IdentityLocks.commitDepth
            order += "block"
            txn.afterUnlock { order += "after" }
            assertNull(txn.ref)
            assertEquals(0L, txn.seq)
            "value"
        }
        assertEquals(SectionResult.Done("value"), first)
        assertEquals(0, depthInBlock, "no commit lock in base mode")
        assertEquals(listOf("block", "after"), order, "after-unlock work runs when the block returns")

        assertEquals(SectionResult.Done(5), WatchStateOwner.sectionCurrent("t12-current") { 5 })
        assertNull(WatchStateOwner.capture())
        assertNotNull(WatchStateOwner.pullTicket("t12"), "a ticket is cut at once in base mode")
        // The owner guard never checks in base mode, even under strict lock order.
        OwnerGuard.check("t12-unowned")
    }

    @Test
    fun publishWatchedMirrorsIntoTheBaseModeViewBesideTheProgressPart() {
        val progress = fakeUi(listOf("r1"))
        val watched = fakeWatched(listOf("w1"))
        WatchStateOwner.publishProgress(null, progress)
        WatchStateOwner.publishWatched(null, watched)
        val view = WatchStateOwner.view.value
        assertTrue(view.baseMode)
        assertNull(view.ref)
        assertSame(progress, view.progress, "O1b D8: the watched mirror keeps the progress part")
        assertSame(watched, view.watchedRows(other()), "O1b D8: base mode passes the watched rows unfiltered")
        assertTrue(view.isWatched(null, "w1", "movie"))
        WatchStateOwner.publishProgress(null, fakeUi(listOf("r2")))
        assertSame(watched, WatchStateOwner.view.value.watched, "O1b D8: the progress mirror keeps the watched part")
        assertNull(WatchStateOwner.view.value.ref, "O1b D8: the base-mode mirror never names a ref")
    }

    @Test
    fun publishProgressMirrorsIntoABaseModeViewThatPassesRowsUnfiltered() {
        val ui = fakeUi(listOf("r1", "r2"))
        WatchStateOwner.publishProgress(null, ui)
        val view = WatchStateOwner.view.value
        assertTrue(view.baseMode)
        assertNull(view.ref)
        assertSame(ui, view.progress)
        // Rows are returned unfiltered, whatever header (or none) the frame renders.
        assertSame(ui, view.progressRows(null))
        assertSame(ui, view.progressRows(other()))
        assertTrue(view.shows(null))
        assertEquals("r1", view.progressForVideo(null, "r1")?.videoId)
        assertEquals(ui, WatchStateOwner.readFor(null, empty = fakeUi(emptyList())) { ui })
    }

    @Test
    fun theRepositoryWritesThroughTodaysQueueWithNoOwnerQueueWritesOrStamp() = runBlocking {
        val outputs = mutableListOf<PersistOutput<Int, *>>()
        WatchProgressRepository.ownedPersistQueue.onOutput = { synchronizedAdd(outputs, it) }

        WatchProgressRepository.onProfileChanged(slot)
        WatchProgressRepository.upsertPlaybackProgress(
            session = WatchProgressPlaybackSession(
                profileId = slot,
                contentType = "movie",
                parentMetaId = "tt-t12",
                parentMetaType = "movie",
                videoId = "tt-t12",
                title = "Title tt-t12",
            ),
            snapshot = PlayerPlaybackSnapshot(isLoading = false, isPlaying = true, durationMs = 1_200_000L, positionMs = 60_000L),
            syncRemote = false,
        )
        assertEquals(listOf("tt-t12"), WatchProgressRepository.uiState.value.entries.map { it.videoId })
        assertEquals(listOf("tt-t12"), WatchStateOwner.view.value.progress.entries.map { it.videoId }, "the base view mirrors the flow")

        eventually(timeoutMs = 10_000) { WatchProgressStorage.loadKey(key) != null }
        val stored = WatchProgressCodec.decodePayload(checkNotNull(WatchProgressStorage.loadKey(key)))
        assertNull(stored.owner, "today's file carries no owner stamp")
        assertEquals(listOf("tt-t12"), stored.entries.map { it.videoId })

        WatchProgressRepository.clearProgress("tt-t12")
        assertTrue(WatchProgressRepository.uiState.value.entries.isEmpty())
        eventually(timeoutMs = 10_000) {
            WatchProgressStorage.loadKey(key)?.let { WatchProgressCodec.decodePayload(it).entries.isEmpty() } == true
        }
        assertFalse(outputs.any(), "the owner's persist queue saw nothing")
        assertTrue(WatchProgressRepository.ownedPersistQueue.accountsWithWork().isEmpty())
    }

    private fun synchronizedAdd(list: MutableList<PersistOutput<Int, *>>, output: PersistOutput<Int, *>) {
        kotlinx.atomicfu.locks.synchronized(listLock) { list += output }
    }

    private val listLock = kotlinx.atomicfu.locks.SynchronizedObject()
}
