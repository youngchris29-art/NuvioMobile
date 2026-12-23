package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** BUG-220 review round 1: the repository's request path, replay and triggers (via [TraktScrobbleEngine]). */
class TraktScrobbleEngineTest {

    private data class Call(val method: String, val url: String, val body: String)

    private class Harness(scope: CoroutineScope) {
        var nowMs = 1_800_000_000_000L
        var activeProfile = 1
        val auth = MutableStateFlow(true)
        var slug: String? = null
        val storage = mutableMapOf<Int, String>()
        val calls = mutableListOf<Call>()
        /** O2 B1a: the bearer each request carried (made-up markers). */
        val bearers = mutableListOf<String?>()
        val sleeps = mutableListOf<Long>()
        var refreshes = 0
        private var nextId = 0

        /** POST /scrobble replies, consumed in order; the last one repeats. null = transport failure. */
        var postReplies: MutableList<TraktHttpReply?> = mutableListOf(TraktHttpReply(201))
        var playbackJson = "[]"
        var historyJson = "[]"
        var onPost: (suspend () -> Unit)? = null
        var throwOnNextCall = false

        /** O2 B1a: the owned path's port (the Slot path above ignores it). */
        val port = FakeTraktOwnerPort()

        /** O2 B2: whom a replay is for (base mode's Slot unless a test says otherwise). */
        var ownerOfReplay: suspend (Int) -> TraktCallOwner? = { TraktCallOwner.Slot(it) }
        val traces = mutableListOf<String>()

        val queue = TraktPendingScrobbleStopQueue(
            load = { storage[it] },
            save = { profileId, payload -> storage[profileId] = payload },
            clear = { storage.remove(it) },
            now = { nowMs },
        )

        val engine = TraktScrobbleEngine(
            activeProfileId = { activeProfile },
            currentCredential = { if (auth.value) TraktCredentialFixture.credential(mapOf("Authorization" to "Bearer abcdefghijkl")) else null },
            isAuthenticated = { auth.value },
            authenticatedChanges = { auth },
            accountSlug = { slug },
            refreshAccount = {},
            http = { method, url, body, credential, _ ->
                bearers += credential.headers["Authorization"]
                if (throwOnNextCall) {
                    throwOnNextCall = false
                    throw IllegalStateException("boom")
                }
                calls += Call(method, url, body)
                when {
                    method == "POST" -> {
                        onPost?.let { hook -> onPost = null; hook() }
                        if (postReplies.size > 1) postReplies.removeAt(0) else postReplies.firstOrNull()
                    }
                    "/sync/playback/" in url -> TraktHttpReply(200, body = playbackJson)
                    "/sync/history/" in url -> TraktHttpReply(200, body = historyJson)
                    else -> TraktHttpReply(404)
                }
            },
            refreshProgress = { refreshes += 1 },
            port = port,
            replayOwner = { ownerOfReplay(it) },
            queue = queue,
            now = { nowMs },
            newId = { "id-${nextId++}" },
            scope = scope,
            appVersion = "test",
            parseIsoMs = ::parseTraktIsoDateTimeToEpochMs,
            formatIsoMs = { ms -> Instant.fromEpochMilliseconds(ms).toString() },
            sleep = { sleeps += it },
            trace = { traces += it },
        )

        val posts get() = calls.filter { it.method == "POST" }
        suspend fun pending() = queue.pending(1, TraktPendingScrobbleStopQueue.UNGATED)
    }

    private fun TestScope.harness() = Harness(backgroundScope)

    private val film = TraktScrobbleItem.Movie(title = "Film", year = 1994, ids = TraktExternalIds(imdb = "tt0111161"))

    /** Leaves a stop behind as a killed app would: one transport failure on every attempt. */
    private suspend fun Harness.leaveStopBehind(progress: Float = 40f) {
        postReplies = mutableListOf(null)
        engine.send(TraktCallOwner.Slot(1), "stop", film, progress)
        postReplies = mutableListOf(TraktHttpReply(201))
        calls.clear()
        sleeps.clear()
    }

    // ── Status → delivery mapping ─────────────────────────────────────────────────────────

    @Test
    fun conflictIsSentAndTransportFailuresToTheEndAreOffline() = runTest {
        val sleeps = mutableListOf<Long>()
        suspend fun run(attempts: Int, vararg replies: TraktHttpReply?): Pair<TraktScrobbleDelivery, Int> {
            var sent = 0
            val queued = replies.toMutableList()
            val result = runTraktScrobbleAttempts(attempts, 1_500, 5_000, { sleeps += it }) {
                sent += 1
                if (queued.size > 1) queued.removeAt(0) else queued.first()
            }
            return result to sent
        }
        assertEquals(TraktScrobbleDelivery.SENT to 1, run(3, TraktHttpReply(409)))
        assertEquals(TraktScrobbleDelivery.OFFLINE to 3, run(3, null))
        assertEquals(listOf(1_500L, 3_000L), sleeps)
        assertEquals(TraktScrobbleDelivery.SENT to 2, run(3, TraktHttpReply(503), TraktHttpReply(201)))
        assertEquals(5_000L, sleeps.last())
        assertEquals(TraktScrobbleDelivery.RETRYABLE to 3, run(3, TraktHttpReply(500)))
        assertEquals(TraktScrobbleDelivery.REJECTED to 1, run(3, TraktHttpReply(422)))
        assertEquals(TraktScrobbleDelivery.OFFLINE to 1, run(1, null))
    }

    @Test
    fun liveStopIsQueuedThenRemovedAndRefreshes() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Slot(1), "stop", film, 40f)
        assertEquals(1, h.posts.size)
        assertTrue(h.pending().isEmpty())
        assertEquals(1, h.refreshes)
    }

    @Test
    fun liveStopRetriesInPlaceAndStaysQueuedWhenItNeverLands() = runTest {
        val h = harness()
        h.postReplies = mutableListOf(null)
        h.engine.send(TraktCallOwner.Slot(1), "stop", film, 40f)
        assertEquals(3, h.posts.size)
        assertEquals(1, h.pending().size)
        assertEquals(0, h.refreshes)
    }

    // ── Replay ────────────────────────────────────────────────────────────────────────────

    @Test
    fun replaySendsOnceAndRefreshesOnlyWhenSomethingWasSent() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.postReplies = mutableListOf(null)
        h.engine.replay(1)
        assertEquals(1, h.posts.size, "a replay never retries in place")
        assertTrue(h.sleeps.isEmpty())
        assertEquals(0, h.refreshes)
        assertEquals(1, h.pending().size)

        h.postReplies = mutableListOf(TraktHttpReply(422))
        h.engine.replay(1)
        assertEquals(0, h.refreshes, "a rejected replay sends nothing to refresh")
        assertTrue(h.pending().isEmpty())

        h.leaveStopBehind()
        h.engine.replay(1)
        assertEquals(1, h.refreshes)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun replayIgnoresTheLiveDedupe() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Slot(1), "stop", film, 40f) // delivered: the 8 s dedupe stamp now covers film at 40 %
        h.calls.clear()
        h.queue.enqueue(
            TraktPendingScrobbleStop(
                id = "left",
                profileId = 1,
                itemKey = film.itemKey,
                item = TraktPendingScrobbleItem.from(film),
                progress = 40f,
                createdAtMs = h.nowMs,
            ), TraktPendingScrobbleStopQueue.UNGATED
        )
        h.engine.replay(1)
        assertEquals(1, h.posts.size, "a replay is never deduped away")
    }

    @Test
    fun replayChecksTraktHistoryBeforeAWatchedStop() = runTest {
        val h = harness()
        h.leaveStopBehind(progress = 95f)
        val landedAt = Instant.fromEpochMilliseconds(h.nowMs + 3_000).toString()
        h.historyJson = """[{"watched_at":"$landedAt","movie":{"ids":{"imdb":"tt0111161","trakt":1}}}]"""
        h.nowMs += 60 * 60 * 1000
        val result = h.engine.replay(1)
        assertEquals(0, h.posts.size)
        assertEquals(1, result.superseded)
        assertTrue(h.pending().isEmpty())
        val historyCall = h.calls.single { it.method == "GET" }
        assertTrue("/sync/history/movies?start_at=" in historyCall.url, historyCall.url)
    }

    @Test
    fun replayChecksTraktPlaybackBeforeAPausedStop() = runTest {
        val h = harness()
        h.leaveStopBehind(progress = 30f)
        val newer = Instant.fromEpochMilliseconds(h.nowMs + 600_000).toString()
        h.playbackJson = """[{"paused_at":"$newer","progress":55.0,"movie":{"ids":{"imdb":"tt0111161"}}}]"""
        h.engine.replay(1)
        assertEquals(0, h.posts.size, "newer progress from another device wins")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aLiveStopRacingADrainIsSentOnce() = runTest {
        val h = harness()
        h.postReplies = mutableListOf(null, TraktHttpReply(201))
        // While the live stop waits between attempts, a drain runs (auth watcher, profile selection).
        h.onPost = { h.engine.replay(1) }
        h.engine.send(TraktCallOwner.Slot(1), "stop", film, 40f)
        assertEquals(2, h.posts.size, "attempt 1 and its retry, no replay of the in-flight entry")
        assertTrue(h.pending().isEmpty())
    }

    // ── Triggers ──────────────────────────────────────────────────────────────────────────

    @Test
    fun authWatcherReplaysWhenTraktAuthTurnsOn() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.auth.value = false
        h.engine.onProfileChanged(1)
        runCurrent()
        assertEquals(0, h.posts.size, "no auth yet: nothing sent")
        assertEquals(1, h.pending().size)

        h.auth.value = true
        runCurrent()
        assertEquals(1, h.posts.size)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun firstProfileSelectionWithAuthReplaysOnceAndLaterSelectionsReplayAgain() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.engine.onProfileChanged(1)
        runCurrent()
        assertEquals(1, h.posts.size, "the watcher's first emission covers the first selection")

        h.nowMs += 60_000 // past the live 8 s dedupe window, or the second stop is SKIPPED (already sent)
        h.leaveStopBehind()
        h.engine.onProfileChanged(1) // auth stays true: the explicit request drains
        runCurrent()
        assertEquals(1, h.posts.size)
        assertTrue(h.pending().isEmpty())
    }

    // ── Clearing ──────────────────────────────────────────────────────────────────────────

    @Test
    fun disconnectClearIsNotWrittenBackByAnInFlightReplay() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.postReplies = mutableListOf(TraktHttpReply(500))
        h.onPost = { h.engine.clearPendingStops(1) } // disconnect lands while the replay is in flight
        h.engine.replay(1)
        assertNull(h.storage[1])
    }

    @Test
    fun signOutWipeClearsEveryProfileSlot() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.activeProfile = 3
        h.postReplies = mutableListOf(null)
        h.engine.send(TraktCallOwner.Slot(3), "stop", film.copy(ids = TraktExternalIds(imdb = "tt2")), 30f)
        h.engine.onAccountDataWiped(1..6)
        runCurrent()
        assertTrue(h.storage.isEmpty())
    }

    @Test
    fun removalClearRunsUnderTheLock() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.engine.clearPendingStopsAsync(1)
        runCurrent()
        assertNull(h.storage[1])
    }

    // ── Review round 2 (P3-d, re-run after a busy drain) ──────────────────────────────────

    @Test
    fun theReplayWorkerSurvivesAThrownReplay() = runTest {
        val h = harness()
        h.leaveStopBehind()
        h.throwOnNextCall = true
        h.engine.requestReplay(1)
        runCurrent()
        assertEquals(0, h.posts.size)
        assertEquals(1, h.pending().size, "the failed drain keeps the entry")

        h.engine.requestReplay(1)
        runCurrent()
        assertEquals(1, h.posts.size, "the worker is still alive")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aRequestDuringABusyDrainRunsAnotherDrain() = runTest {
        val h = harness()
        h.leaveStopBehind()
        val other = TraktScrobbleItem.Movie(title = "Other", year = 2001, ids = TraktExternalIds(imdb = "tt2"))
        h.onPost = {
            // While the worker's drain is sending, another stop is left behind and a drain requested.
            h.queue.enqueue(
                TraktPendingScrobbleStop(
                    id = "late",
                    profileId = 1,
                    itemKey = other.itemKey,
                    item = TraktPendingScrobbleItem.from(other),
                    progress = 30f,
                    createdAtMs = h.nowMs,
                ), TraktPendingScrobbleStopQueue.UNGATED
            )
            h.engine.requestReplay(1)
        }
        h.engine.requestReplay(1)
        runCurrent()
        assertEquals(2, h.posts.size, "the second request is not lost while the first drain runs")
        assertTrue(h.pending().isEmpty())
    }

    // ── O2 B1a: the owned send (docs/batch-open-reports-spec-o2.md 2.4.8, 2.5.4, 2.6.9) ──────────
    // Refs and bearer markers are made up; the port's `holds` stands in for OwnerGate.

    private fun ref(slot: Int, row: String) =
        ProfileRef(AccountKey.Account("user-fake-$row"), slot, Incarnation.Server("srv-fake-$row"))

    private val ownerA = PlaybackOwner(ref(1, "a"))
    private val ownerA2 = PlaybackOwner(ref(1, "a2")) // slot 1's signed-in row, replaced
    private fun bearerOf(owner: PlaybackOwner) = TraktCredentialFixture.headersOf(owner)["Authorization"]

    @Test
    fun anOwnedStopCarriesItsOwnersCredentialAndRefreshesForItsOwner() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertEquals(listOf(bearerOf(ownerA)), h.bearers, "I7: the owner's credential, not the current slot's")
        assertTrue(h.pending().isEmpty())
        // T-B14: the post-stop refresh is the owner's (TPR checks the hold), never the unbound one.
        assertEquals(listOf(ownerA), h.port.refreshed)
        assertEquals(0, h.refreshes)
    }

    @Test
    fun tB6Live_aSwitchJustBeforeTheCredentialReadSendsNothingAndKeepsTheEntry() = runTest {
        val h = harness()
        h.port.holds = { it == ownerA }
        h.port.beforeCredential = { h.port.holds = { it == ownerA2 } }
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertTrue(h.posts.isEmpty(), "refused: nothing is sent")
        assertEquals(listOf(ownerA.ref.queueStamp()), h.pending().map { it.ownerStamp }, "kept for A")
        assertTrue(h.port.refreshed.isEmpty())
    }

    @Test
    fun r1_aReconnectBeforeTheCredentialReadSendsNothingAndKeepsTheEntry() = runTest {
        val h = harness()
        // The profile reconnects (another sign-in, maybe another Trakt account) after the stop was queued.
        h.port.beforeCredential = { h.port.signIn = 9 }
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertTrue(h.posts.isEmpty(), "never sent with the new sign-in's credential")
        assertEquals(listOf(ownerA.ref.queueStamp()), h.pending().map { it.ownerStamp }, "kept, for the replay's slug check")
    }

    @Test
    fun r4_aSwitchDuringARetrySendsNoFurtherAttemptAndKeepsTheEntry() = runTest {
        val h = harness()
        h.postReplies = mutableListOf(null) // a transport failure: the stop retries in place
        h.onPost = { h.port.holds = { false } } // the profile switches before the retry
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertEquals(1, h.posts.size, "no retry once the owner stops holding")
        assertEquals(1, h.pending().size, "kept for the owner's replay")
    }

    @Test
    fun r2_aConnectionMadeAfterTheEnginesReadNeitherQueuesNorSends() = runTest {
        val h = harness()
        h.port.connected = false
        // Trakt connects between the engine's read (nothing bound) and the outbox's write.
        h.port.afterConnection = { h.port.connected = true; h.port.afterConnection = null }
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertTrue(h.posts.isEmpty())
        assertTrue(h.pending().isEmpty(), "never queued under a sign-in the stop was not bound to")
    }

    @Test
    fun r1_controlTheSameSignInSends() = runTest {
        val h = harness()
        h.port.signIn = 9
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertEquals(1, h.posts.size)
    }

    @Test
    fun tB6Live_theSlotPathIsNotAskedForAnOwnedSend() = runTest {
        val h = harness()
        h.activeProfile = 2 // the current slot moved on: an owned send does not read it
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        assertEquals(1, h.posts.size)
        assertEquals(listOf(bearerOf(ownerA)), h.bearers)
    }

    @Test
    fun tB22_aReplacedRowsIdenticalStopIsSentNotSkipped() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        h.nowMs += 4_000
        h.engine.send(TraktCallOwner.Owned(ownerA2), "stop", film, 40f)
        assertEquals(2, h.posts.size, "the dedupe is keyed by owner, not by slot")
        assertEquals(bearerOf(ownerA2), h.bearers.last())
        assertTrue(h.pending().isEmpty(), "removed once Trakt answered")
    }

    @Test
    fun tB28Live_thesameOwnersNearStopIsSkippedAndStaysQueued() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        h.nowMs += 7_999
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 41.5f)
        assertEquals(1, h.posts.size, "1.5 points within 8 s is skipped")
        assertEquals(listOf(41.5f), h.pending().map { it.progress }, "a skipped stop stays queued (B24)")
    }

    @Test
    fun tB28Live_1Point6PointsAwayIsSent() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        h.nowMs += 7_999
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 41.6f)
        assertEquals(2, h.posts.size)
    }

    @Test
    fun tB28Live_theSameStop8SecondsLaterIsSent() = runTest {
        val h = harness()
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 40f)
        h.nowMs += 8_000
        h.engine.send(TraktCallOwner.Owned(ownerA), "stop", film, 41.5f)
        assertEquals(2, h.posts.size)
    }

    @Test
    fun anOwnedStartRefusedForItsOwnerSendsNothing() = runTest {
        val h = harness()
        h.port.holds = { false }
        h.engine.send(TraktCallOwner.Owned(ownerA), "start", film, 5f)
        assertTrue(h.posts.isEmpty())
    }

    // ── O2 B2: the owned drain's two hold checks (T-B35) ─────────────────────────────────────────
    // The slot's row is replaced in place: the port stops holding ownerA while activeProfileId() is still 1.

    private suspend fun Harness.queueOwned(id: String, item: TraktScrobbleItem, createdAtMs: Long = nowMs) {
        queue.enqueue(
            TraktPendingScrobbleStop(
                id = id,
                profileId = 1,
                itemKey = item.itemKey,
                item = TraktPendingScrobbleItem.from(item),
                progress = 40f,
                createdAtMs = createdAtMs,
                ownerStamp = ownerA.ref.queueStamp(),
            ), TraktPendingScrobbleStopQueue.UNGATED
        )
    }

    @Test
    fun tB35_aRowReplacedBeforeTheDrainsEntryCheckMakesNoReadNoRequestAndNoWrite() = runTest {
        val h = harness()
        h.ownerOfReplay = { TraktCallOwner.Owned(ownerA) }
        h.queueOwned("a", film)
        val stored = h.storage.toMap()
        h.port.credentialFor = { owner ->
            h.port.holds = { false } // replaced right after the replay's credential was issued
            TraktCredentialFixture.credential(headers = TraktCredentialFixture.headersOf(owner), slot = 1, account = owner.ref.account)
        }
        h.engine.replay(1)
        assertEquals(1, h.activeProfile, "the slot still names 1")
        assertEquals(0, h.port.connectionAsks, "no connection read")
        assertEquals(listOf(ownerA), h.port.credentialAsks, "no credential read after the issue")
        assertTrue(h.port.accountRefreshes.isEmpty())
        assertTrue(h.calls.isEmpty(), "no remote call")
        assertTrue(h.traces.none { "pending for profile" in it }, "the drain never started: ${h.traces}")
        assertEquals(stored, h.storage.toMap(), "no queue write")
    }

    @Test
    fun tB35_aRowReplacedBetweenTwoEntriesStopsAtTheLoopHead() = runTest {
        val h = harness()
        h.ownerOfReplay = { TraktCallOwner.Owned(ownerA) }
        val second = TraktScrobbleItem.Movie(title = "Second", year = 2001, ids = TraktExternalIds(imdb = "tt0000002"))
        h.queueOwned("a", film, createdAtMs = h.nowMs - 2)
        h.queueOwned("b", second, createdAtMs = h.nowMs - 1)
        var asksAtFlip = -1
        var callsAtFlip = -1
        var refreshesAtFlip = -1
        h.onPost = {
            h.port.holds = { false }
            asksAtFlip = h.port.connectionAsks + h.port.credentialAsks.size
            refreshesAtFlip = h.port.accountRefreshes.size
            callsAtFlip = h.calls.size
        }
        h.engine.replay(1)
        assertEquals(1, h.posts.size, "the first entry was sent, the second never reached")
        assertEquals(asksAtFlip, h.port.connectionAsks + h.port.credentialAsks.size, "no connection or credential read after the switch")
        assertEquals(refreshesAtFlip, h.port.accountRefreshes.size)
        assertEquals(callsAtFlip, h.calls.size, "no remote call after the switch")
        assertEquals(listOf("b"), h.pending().map { it.id }, "the second entry is kept, untouched")
        assertEquals(0, h.pending().single().attempts)
    }
}
