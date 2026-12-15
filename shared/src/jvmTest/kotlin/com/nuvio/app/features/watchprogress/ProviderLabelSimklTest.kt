package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.simkl.SimklAuthRepository
import com.nuvio.app.features.simkl.SimklBarrierFixture
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.simkl.SimklMedia
import com.nuvio.app.features.simkl.SimklPlaybackSession
import com.nuvio.app.features.simkl.SimklSyncRepository
import com.nuvio.app.features.simkl.SimklTrackingProgressProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.WatchView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 1, fixes 1 and 2 for Simkl: the removal is bound to the stamp
 * captured in the requesting owner section, and the owner reads Simkl rows only under the stamp of
 * the loaded slot.
 *
 * Profile A (slot 1, credential X) holds playback session 11, profile B (slot 2, credential Y) holds
 * session 21. The real Simkl provider is wrapped in [GatedProgressProvider], which holds the removal
 * job (launched after the outermost unlock) so the test moves the identity before the send.
 */
class ProviderLabelSimklTest {
    private val fx = SimklBarrierFixture()
    private val rig = ProviderOwnerRig()
    private val release = CountDownLatch(1)

    private fun session(id: Long, imdb: String) = SimklPlaybackSession(
        id = id,
        progress = 40.0,
        pausedAt = "2026-12-01T00:00:00.000Z",
        type = "movie",
        movie = SimklMedia(title = "Fake $imdb", runtime = 100, ids = mapOf("simkl" to JsonPrimitive(id + 1_000), "imdb" to JsonPrimitive(imdb))),
    )

    @BeforeTest
    fun setUp() {
        fx.setUp()
        fx.engine.respond = { ok("", status = 204) }
        fx.connect(A, TOKEN_X)
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(A, seeded(showId = 101, playback = listOf(session(11L, "tt9000011"))))
        fx.storeSnapshot(B, seeded(showId = 202, playback = listOf(session(21L, "tt9000021"))))
        rig.enter()
        SimklAuthRepository.onProfileChanged(A)
        SimklSyncRepository.onProfileChanged()
        assertTrue(rig.activate(WatchProgressSource.SIMKL))
    }

    @AfterTest
    fun tearDown() {
        try {
            release.countDown()
            rig.exit()
        } finally {
            fx.tearDown()
        }
    }

    private fun progressKeys(): Set<String?> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.progressKey }

    private fun switchSimklTo(slot: Int) {
        rig.selectProfileRepository(slot)
        SimklAuthRepository.onProfileChanged(slot)
        SimklSyncRepository.onProfileChanged()
    }

    private fun awaitView(predicate: (WatchView) -> Boolean): WatchView = runBlocking {
        withContext(Dispatchers.Default) { withTimeout(10_000) { WatchStateOwner.view.first(predicate) } }
    }

    /**
     * Requests A's removal on a worker thread and holds its job: the request runs inside an outer
     * commit section whose first after-unlock action parks the thread on [release]; the removal's own
     * launch is queued behind it, so it starts only after the test releases (the provider registry
     * cannot be wrapped here: every WatchProgressRepository entry re-registers the real Simkl provider).
     * Returns once the requesting section has ended (the label is captured, the lock is free).
     */
    private fun requestRemovalOfA() {
        assertEquals(setOf<String?>("simkl-playback:11"), progressKeys(), "A's row is published under A's load")
        val videoId = WatchStateOwner.view.value.progress.entries.single().videoId
        val requested = CountDownLatch(1)
        thread(name = "removal-request", isDaemon = true) {
            IdentityLocks.withCommit {
                IdentityLocks.afterCommitUnlock {
                    requested.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
                WatchProgressRepository.clearProgress(videoId)
            }
        }
        assertTrue(requested.await(10, TimeUnit.SECONDS), "the requesting section ended")
    }

    private fun awaitCalls(): List<String> {
        val deadline = System.currentTimeMillis() + 10_000
        while (fx.engine.calls.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" }
    }

    // ------------------------------------------------------------------ fix 1: the removal's label

    @Test
    fun aSimklRemovalRequestedUnderAAndReleasedAfterASwitchSendsNothing() {
        requestRemovalOfA()
        rig.loadOwner(2)
        switchSimklTo(2)
        val bFileBefore = fx.snapshotFile(B)
        assertEquals(listOf<Long?>(21L), fx.syncState().snapshot.playback.map { it.id }, "Simkl now holds B's state")

        release.countDown()
        // A negative claim: nothing observable ends a refused job, so wait a bounded 500 ms of real
        // time for a send that must not come. The same-profile test shows the same job does send.
        Thread.sleep(500)

        assertEquals(emptyList(), fx.engine.calls.toList(), "no DELETE went out under B's credential, or under A's")
        assertEquals(listOf<Long?>(21L), fx.syncState().snapshot.playback.map { it.id }, "B's provider state is unchanged")
        assertEquals(bFileBefore, fx.snapshotFile(B), "B's file is unchanged")
    }

    @Test
    fun aSimklRemovalForTheSameProfileGoesOutOnAsCredential() {
        requestRemovalOfA()
        release.countDown()

        assertEquals(listOf("DELETE /sync/playback/11 Bearer $TOKEN_X"), awaitCalls())
    }

    private val entryOfA = WatchProgressEntry(
        contentType = "movie", parentMetaId = "tt9000011", parentMetaType = "movie", videoId = "tt9000011",
        title = "Fake", lastPositionMs = 1L, durationMs = 2L, lastUpdatedEpochMs = 1L, progressKey = "simkl-playback:11",
    )

    /**
     * The decision point, without timing: the removal call itself returns having refused A's stale
     * stamp (the refusal is taken before any transport call), so zero requests once it returns.
     */
    @Test
    fun aRemovalCarryingAsStampCapturedBeforeASwitchIsRefusedBeforeAnyRequest() {
        val label = SimklTrackingProgressProvider.captureLabel(A)
        assertTrue(label != null, "A's stamp is captured under A's load")
        rig.loadOwner(2)
        switchSimklTo(2)

        runBlocking { SimklTrackingProgressProvider.removeProgress(listOf(entryOfA), label) }

        assertEquals(emptyList(), fx.engine.calls.toList(), "refused before any transport call")
        assertEquals(listOf<Long?>(21L), fx.syncState().snapshot.playback.map { it.id }, "B's provider state is unchanged")
    }

    /** The control for the test above: the same call with a live label sends, synchronously. */
    @Test
    fun aRemovalCarryingTheLiveStampSendsBeforeItReturns() {
        val label = SimklTrackingProgressProvider.captureLabel(A)
        runBlocking { SimklTrackingProgressProvider.removeProgress(listOf(entryOfA), label) }
        assertEquals(listOf("DELETE /sync/playback/11 Bearer $TOKEN_X"), fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" })
    }

    @Test
    fun aSimklRemovalWithNoLabelSendsNothingInBarrierMode() {
        runBlocking {
            SimklTrackingProgressProvider.removeProgress(
                listOf(
                    WatchProgressEntry(
                        contentType = "movie", parentMetaId = "tt9000011", parentMetaType = "movie", videoId = "tt9000011",
                        title = "Fake", lastPositionMs = 1L, durationMs = 2L, lastUpdatedEpochMs = 1L, progressKey = "simkl-playback:11",
                    ),
                ),
                null,
            )
        }
        assertEquals(emptyList(), fx.engine.calls.toList())
    }

    // ------------------------------------------------------------------ fix 2: rows at publish

    @Test
    fun aSimklCacheStillHoldingAsRowsPublishesNoneUnderBsLoad() {
        assertEquals(setOf<String?>("simkl-playback:11"), progressKeys())

        // The owner loads B; Simkl's own state has not moved yet and still holds A's session.
        rig.loadOwner(2)
        assertTrue(rig.activate(WatchProgressSource.SIMKL))
        assertEquals(listOf<Long?>(11L), fx.syncState().snapshot.playback.map { it.id }, "Simkl still holds A's rows")
        assertEquals(emptySet(), progressKeys(), "none of A's rows is published under B's load")

        // Once Simkl's state is B's and live, its change publishes B's rows.
        switchSimklTo(2)
        val view = awaitView { v -> v.progress.entries.any { it.progressKey == "simkl-playback:21" } }
        assertEquals(setOf<String?>("simkl-playback:21"), view.progress.entries.mapTo(mutableSetOf()) { it.progressKey })
    }
}
