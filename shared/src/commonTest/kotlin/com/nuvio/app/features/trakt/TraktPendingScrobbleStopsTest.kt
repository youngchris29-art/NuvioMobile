package com.nuvio.app.features.trakt

import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.account.AppleKeySpec
import com.nuvio.app.core.account.TRAKT_PENDING_SCROBBLE_STOPS_KEY
import com.nuvio.app.core.account.TRAKT_PENDING_SCROBBLE_STOPS_PREFERENCES
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** BUG-220: the write-ahead Trakt `/scrobble/stop` queue and its replay. */
class TraktPendingScrobbleStopsTest {

    private class FakeRemote(
        var slug: String? = null,
        var playback: List<TraktRemoteProgress>? = emptyList(),
        var plays: List<TraktRemoteProgress>? = emptyList(),
    ) : TraktReplayRemote {
        var playbackCalls = 0
        val playsCalls = mutableListOf<Pair<String, Long>>()
        var failPlaysFor: String? = null
        var refreshes = 0
        var slugAfterRefresh: String? = null

        override fun accountSlug(): String? = slug

        override suspend fun refreshAccount() {
            refreshes += 1
            slugAfterRefresh?.let { slug = it }
        }

        /** Runs while the drain is reading `/sync/playback`: what happens on the device meanwhile. */
        var onPlayback: (suspend () -> Unit)? = null

        override suspend fun playback(): List<TraktRemoteProgress>? {
            playbackCalls += 1
            onPlayback?.invoke()
            return playback
        }

        override suspend fun playsSince(kind: String, sinceMs: Long): List<TraktRemoteProgress>? {
            playsCalls += kind to sinceMs
            if (kind == failPlaysFor) return null
            return plays?.filter { it.kind == kind && it.atMs >= sinceMs }
        }
    }

    private class Harness(
        var nowMs: Long = 1_000_000_000L,
        var activeProfile: Int = 1,
        var connected: Boolean = true,
        var slug: String? = null,
        val storage: MutableMap<Int, String> = mutableMapOf(),
    ) {
        private var nextId = 0
        val logs = mutableListOf<String>()
        var onLoad: (() -> Unit)? = null
        val remote = FakeRemote()

        val queue = TraktPendingScrobbleStopQueue(
            load = { profileId -> storage[profileId].also { onLoad?.invoke() } },
            save = { profileId, payload -> storage[profileId] = payload },
            clear = { storage.remove(it) },
            now = { nowMs },
        )

        /** A fresh outbox over the same storage: what the next app launch sees. */
        fun outbox() = TraktScrobbleStopOutbox(
            queue = queue,
            activeProfileId = { activeProfile },
            isConnected = { connected },
            accountSlug = { slug },
            now = { nowMs },
            newId = { "id-${nextId++}" },
            log = { logs += it },
            port = port,
        )

        /** O2 B1a: the owned path's port (the Slot path above ignores it). */
        val port = FakeTraktOwnerPort()

        suspend fun pending(profileId: Int = 1) = queue.pending(profileId, TraktPendingScrobbleStopQueue.UNGATED)
    }

    private suspend fun Harness.drain(
        outbox: TraktScrobbleStopOutbox,
        profileId: Int = 1,
        deliver: suspend (TraktScrobbleItem, Float) -> TraktScrobbleDelivery,
    ) = outbox.drain(TraktCallOwner.Slot(profileId), remote, signIn = null, deliver = deliver)

    private fun movie(imdb: String = "tt0111161") =
        TraktScrobbleItem.Movie(title = "Film", year = 1994, ids = TraktExternalIds(imdb = imdb))

    private fun episode(season: Int = 1, number: Int = 2) = TraktScrobbleItem.Episode(
        showTitle = "Show",
        showYear = 2020,
        showIds = TraktExternalIds(imdb = "tt0903747", tmdb = 1396),
        season = season,
        number = number,
        episodeTitle = "Pilot",
    )

    // ── Write-ahead send ──────────────────────────────────────────────────────────────────

    @Test
    fun stopIsPersistedBeforeItIsSent() = runTest {
        val h = Harness()
        var pendingDuringSend: List<TraktPendingScrobbleStop>? = null
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 2.4f) { _, _ ->
            pendingDuringSend = h.pending()
            TraktScrobbleDelivery.SENT
        }
        val seen = pendingDuringSend!!
        assertEquals(1, seen.size)
        assertEquals(movie().itemKey, seen.single().itemKey)
        assertEquals(2.4f, seen.single().progress)
        assertEquals(1, seen.single().profileId)
        assertEquals(h.nowMs, seen.single().createdAtMs)
    }

    @Test
    fun sentStopIsDeleted() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.SENT }
        assertTrue(h.pending().isEmpty())
        assertNull(h.storage[1], "an empty queue removes the key")
    }

    @Test
    fun aDedupedStopIsKeptForTheReplay() = runTest {
        // O2 B1a (I10, B24): SKIPPED is not Trakt's answer, so the entry stays (beta.30 deleted it).
        // 409 is folded into SENT by the engine's deliver (same branch as 2xx): sentStopIsDeleted.
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.SKIPPED }
        assertEquals(listOf(movie().itemKey), h.pending().map { it.itemKey })
    }

    @Test
    fun serverErrorKeepsTheEntryAndCountsAnAttempt() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.RETRYABLE }
        assertEquals(1, h.pending().single().attempts)
    }

    @Test
    fun offlineAndNoAuthKeepTheEntryWithoutCountingAnAttempt() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt2"), 40f) { _, _ -> TraktScrobbleDelivery.NOT_READY }
        val pending = h.pending()
        assertEquals(2, pending.size)
        assertTrue(pending.all { it.attempts == 0 })
    }

    @Test
    fun rejectedStopIsDropped() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.REJECTED }
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun httpFailureClassification() {
        listOf(500, 502, 503, 504, 401, 403, 408, 420, 423, 429).forEach {
            assertEquals(TraktScrobbleDelivery.RETRYABLE, classifyTraktScrobbleFailure(it), "HTTP $it")
        }
        listOf(400, 404, 405, 422).forEach {
            assertEquals(TraktScrobbleDelivery.REJECTED, classifyTraktScrobbleFailure(it), "HTTP $it")
        }
    }

    @Test
    fun noConnectedAccountOrBelowOnePercentIsSentButNeverQueued() = runTest {
        val h = Harness(connected = false)
        var sends = 0
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 40f) { _, _ -> sends++; TraktScrobbleDelivery.NOT_READY }
        h.connected = true
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt2"), 0.5f) { _, _ -> sends++; TraktScrobbleDelivery.OFFLINE }
        assertEquals(2, sends)
        assertTrue(h.pending().isEmpty())
    }

    // ── Replay ────────────────────────────────────────────────────────────────────────────

    @Test
    fun drainAtLaunchReplaysWhatTheLastRunLeftBehind() = runTest {
        val h = Harness()
        // Run 1: the app is killed before the request lands (OFFLINE stands in for "never answered").
        h.outbox().sendStop(TraktCallOwner.Slot(1), episode(), 2.4f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals(1, h.pending().size)

        // Run 2: a fresh outbox over the same storage drains at profile selection.
        val replayed = mutableListOf<Pair<TraktScrobbleItem, Float>>()
        val result = h.drain(h.outbox(), 1) { item, progress ->
            replayed += item to progress
            TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf<Pair<TraktScrobbleItem, Float>>(episode() to 2.4f), replayed)
        assertEquals(TraktPendingStopDrainResult(sent = 1, kept = 0, dropped = 0, superseded = 0), result)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun drainStopsAtTheFirstOfflineEntryAndKeepsTheRest() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.nowMs += 1
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt2"), 20f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        var calls = 0
        val result = h.drain(h.outbox(), 1) { _, _ -> calls++; TraktScrobbleDelivery.OFFLINE }
        assertEquals(1, calls, "offline: no point sending the rest")
        assertEquals(2, result.kept)
        assertTrue(h.pending().all { it.attempts == 0 })
    }

    @Test
    fun drainDropsAnEntryAfterTheMaximumHttpFailures() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.RETRYABLE } // attempt 1
        repeat(outbox.maxReplayAttempts - 2) {
            h.drain(outbox, 1) { _, _ -> TraktScrobbleDelivery.RETRYABLE }
        }
        assertEquals(outbox.maxReplayAttempts - 1, h.pending().single().attempts)
        val last = h.drain(outbox, 1) { _, _ -> TraktScrobbleDelivery.RETRYABLE }
        assertEquals(1, last.dropped)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun drainLeavesTheItemOfTheOpenSessionAlone() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        var calls = 0
        h.drain(outbox, 1) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls, "a replay must not end the session that is playing")
        assertEquals(1, h.pending().size)
    }

    @Test
    fun newerStopSupersedesTheOlderEntryForTheSameItem() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.nowMs += 60_000
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 35f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals(listOf(35f), h.pending().map { it.progress })
    }

    @Test
    fun drainSkipsAnEntrySupersededWhileItRan() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.nowMs += 1
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt2"), 20f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val outbox = h.outbox()
        val sent = mutableListOf<String>()
        h.drain(outbox, 1) { item, _ ->
            sent += item.itemKey
            // While the first replay is in flight, a live stop for tt2 supersedes its old entry.
            if (item.itemKey == movie("tt1").itemKey) {
                h.queue.enqueue(
                    TraktPendingScrobbleStop(
                        id = "live",
                        profileId = 1,
                        itemKey = movie("tt2").itemKey,
                        item = TraktPendingScrobbleItem.from(movie("tt2")),
                        progress = 50f,
                        createdAtMs = h.nowMs + 1,
                    ), TraktPendingScrobbleStopQueue.UNGATED
                )
            }
            TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf(movie("tt1").itemKey), sent, "the stale 20 % stop must not be replayed")
        assertEquals(listOf("live"), h.pending().map { it.id })
    }

    // ── Bounds ────────────────────────────────────────────────────────────────────────────

    @Test
    fun queueKeepsOnlyTheNewestEntriesPerProfile() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        val total = h.queue.maxPerProfile + 3
        for (index in 0 until total) {
            h.nowMs += 1
            outbox.sendStop(TraktCallOwner.Slot(1), movie("tt$index"), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        }
        val pending = h.pending()
        assertEquals(h.queue.maxPerProfile, pending.size)
        assertEquals(movie("tt3").itemKey, pending.first().itemKey, "the oldest three were dropped")
        assertEquals(movie("tt${total - 1}").itemKey, pending.last().itemKey)
    }

    @Test
    fun pausedEntriesOlderThan48HoursAreNeverReplayed() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.nowMs += h.queue.maxPausedAgeMs + 1
        var calls = 0
        h.drain(h.outbox(), 1) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertNull(h.storage[1], "the expired entry is pruned from storage")
    }

    @Test
    fun undecodablePayloadReadsEmptyAndTheNextBoundWriteReplacesIt() = runTest {
        // O2 B1a (R5, I11): the read is pure; beta.30 erased the payload on read.
        val h = Harness()
        h.storage[1] = "{not json"
        assertTrue(h.pending().isEmpty())
        assertEquals("{not json", h.storage[1], "a read never writes")
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals(listOf(movie().itemKey), h.pending().map { it.itemKey })
    }

    // ── Profile scoping ───────────────────────────────────────────────────────────────────

    @Test
    fun stopsAreKeptUnderTheProfileThatPlayedThem() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.activeProfile = 2
        h.outbox().sendStop(TraktCallOwner.Slot(2), movie("tt2"), 20f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals(listOf(movie("tt1").itemKey), h.pending(1).map { it.itemKey })
        assertEquals(listOf(movie("tt2").itemKey), h.pending(2).map { it.itemKey })
    }

    @Test
    fun drainOnlyRunsForTheActiveProfile() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.activeProfile = 2
        var calls = 0
        h.drain(h.outbox(), 1) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        h.drain(h.outbox(), 2) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertEquals(1, h.pending(1).size)
    }

    @Test
    fun drainStopsWhenTheProfileChangesMidway() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt1"), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.nowMs += 1
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie("tt2"), 20f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        var calls = 0
        h.drain(h.outbox(), 1) { _, _ ->
            calls++
            h.activeProfile = 2
            TraktScrobbleDelivery.SENT
        }
        assertEquals(1, calls)
        assertEquals(listOf(movie("tt2").itemKey), h.pending(1).map { it.itemKey })
    }

    // ── Sign-out wipe / disconnect ────────────────────────────────────────────────────────

    @Test
    fun accountWipeRegistryListsThePendingStopStore() {
        val store = AccountDataStores.all.single { it.name == "TraktPendingScrobbleStopStorage" }
        assertEquals(TRAKT_PENDING_SCROBBLE_STOPS_PREFERENCES, store.androidPreferences)
        assertTrue(AppleKeySpec.ProfileScoped(TRAKT_PENDING_SCROBBLE_STOPS_KEY) in store.appleKeys)
        assertTrue(TRAKT_PENDING_SCROBBLE_STOPS_KEY in AccountDataStores.appleProfileScopedBases())
        assertTrue(TRAKT_PENDING_SCROBBLE_STOPS_PREFERENCES in AccountDataStores.androidPreferenceNames())
    }

    @Test
    fun wipedStorageIsNotWrittenBackByAnInFlightDrain() = runTest {
        val h = Harness()
        h.outbox().sendStop(TraktCallOwner.Slot(1), movie(), 10f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.drain(h.outbox(), 1) { _, _ ->
            h.storage.clear() // the sign-out wipe lands while the replay is in flight
            TraktScrobbleDelivery.RETRYABLE
        }
        assertTrue(h.storage.isEmpty(), "recording the failed attempt must not resurrect the entry")
    }

    @Test
    fun platformStorageIsAddressedPerProfileAndClears() {
        val profileA = 7
        val profileB = 8
        try {
            TraktPendingScrobbleStopStorage.save(profileA, "a")
            TraktPendingScrobbleStopStorage.save(profileB, "b")
            assertEquals("a", TraktPendingScrobbleStopStorage.load(profileA))
            assertEquals("b", TraktPendingScrobbleStopStorage.load(profileB))
            TraktPendingScrobbleStopStorage.clear(profileA)
            assertNull(TraktPendingScrobbleStopStorage.load(profileA))
            assertEquals("b", TraktPendingScrobbleStopStorage.load(profileB))
        } finally {
            TraktPendingScrobbleStopStorage.clear(profileA)
            TraktPendingScrobbleStopStorage.clear(profileB)
        }
    }

    @Test
    fun itemSnapshotRoundTripsBothKinds() {
        assertEquals(movie(), TraktPendingScrobbleItem.from(movie()).toScrobbleItem())
        assertEquals(episode(3, 4), TraktPendingScrobbleItem.from(episode(3, 4)).toScrobbleItem())
        assertNull(TraktPendingScrobbleItem(kind = "movie").toScrobbleItem(), "no ids, never replayed")
    }

    // ── Review round 1 (P2-1, P2-2, P3-3..P3-6) ───────────────────────────────────────────

    private fun moviePlay(imdb: String, atMs: Long) =
        TraktRemoteProgress(kind = "movie", ids = TraktExternalIds(imdb = imdb, tmdb = 999), atMs = atMs)

    private fun episodePlay(season: Int, number: Int, atMs: Long) = TraktRemoteProgress(
        kind = "episode",
        ids = TraktExternalIds(tmdb = 1396),
        season = season,
        number = number,
        atMs = atMs,
    )

    private suspend fun Harness.queueOffline(item: TraktScrobbleItem, progress: Float, outbox: TraktScrobbleStopOutbox = outbox()) {
        outbox.sendStop(TraktCallOwner.Slot(1), item, progress) { _, _ -> TraktScrobbleDelivery.OFFLINE }
    }

    @Test
    fun watchedReplayIsSkippedWhenTraktAlreadyHasAPlaySinceItWasQueued() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 92f)
        val queuedAt = h.nowMs
        h.nowMs += 60 * 60 * 1000
        h.remote.plays = listOf(moviePlay("tt0111161", atMs = queuedAt + 2_000)) // the lost live stop landed
        var calls = 0
        val result = h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls, "a second play must never be added")
        assertEquals(1, result.superseded)
        assertTrue(h.pending().isEmpty())
        assertEquals("movie", h.remote.playsCalls.single().first)
        assertEquals(0, h.remote.playbackCalls, "a watched entry only needs the history")
    }

    @Test
    fun watchedReplayGoesAheadWhenTheOnlyPlayIsOlder() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 92f)
        h.remote.plays = listOf(moviePlay("tt0111161", atMs = h.nowMs - 3L * 24 * 60 * 60 * 1000))
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(1, calls)
    }

    @Test
    fun watchedEntriesExpireAfter24HoursPausedAfter48() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 85f)
        h.queueOffline(movie("tt2"), 40f)
        h.nowMs += 24L * 60 * 60 * 1000 + 1
        assertEquals(listOf(movie("tt2").itemKey), h.pending().map { it.itemKey })
        h.nowMs += 24L * 60 * 60 * 1000
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun pausedReplayIsSkippedWhenTraktHoldsNewerProgress() = runTest {
        val h = Harness()
        h.queueOffline(episode(1, 2), 30f)
        h.remote.playback = listOf(episodePlay(1, 2, atMs = h.nowMs + 3_600_000)) // another device, later
        var calls = 0
        val result = h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertEquals(1, result.superseded)
    }

    @Test
    fun pausedReplayOverwritesOnlyOlderTraktProgress() = runTest {
        val h = Harness()
        h.queueOffline(episode(1, 2), 30f)
        h.remote.playback = listOf(
            episodePlay(1, 2, atMs = h.nowMs - 5L * 60 * 60 * 1000),
            episodePlay(1, 3, atMs = h.nowMs + 3_600_000), // a different episode does not count
        )
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(1, calls)
    }

    @Test
    fun pausedReplayIsSkippedWhenTheItemWasFinishedElsewhereSince() = runTest {
        val h = Harness()
        h.queueOffline(episode(1, 2), 30f)
        h.remote.playback = emptyList()
        h.remote.plays = listOf(episodePlay(1, 2, atMs = h.nowMs + 600_000))
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun pausedReplayGoesAheadWhenTraktHasNothing() = runTest {
        val h = Harness()
        h.queueOffline(episode(1, 2), 30f)
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(1, calls)
        assertEquals("episode", h.remote.playsCalls.single().first)
    }

    // ── BUG-231: provisional stops (a session killed before it could send its stop) ────────

    @Test
    fun aKilledSessionLeavesItsLastPositionForTheNextLaunch() = runTest {
        val h = Harness()
        // Run 1: the session starts, plays, and the app is killed. No stop is ever sent.
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), episode().itemKey)
        assertTrue(run1.noteSessionProgress(TraktCallOwner.Slot(1), episode(), 4f))
        h.nowMs += 60_000
        assertTrue(run1.noteSessionProgress(TraktCallOwner.Slot(1), episode(), 9.5f))
        val left = h.pending().single()
        assertEquals(9.5f, left.progress)
        assertTrue(left.provisional)
        assertEquals(h.nowMs, left.createdAtMs)

        // Run 2: the launch drain sends it like any other pending stop.
        val replayed = mutableListOf<Pair<TraktScrobbleItem, Float>>()
        val result = h.drain(h.outbox()) { item, progress ->
            replayed += item to progress
            TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf<Pair<TraktScrobbleItem, Float>>(episode() to 9.5f), replayed)
        assertEquals(1, result.sent)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun provisionalWritesAreThrottledPerSession() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        assertTrue(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 5f))
        h.nowMs += TraktScrobbleStopOutbox.DEFAULT_PROVISIONAL_INTERVAL_MS - 1
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 6f))
        assertEquals(5f, h.pending().single().progress)
        h.nowMs += 1
        assertTrue(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 6.5f))
        assertEquals(6.5f, h.pending().single().progress, "one entry per item, the newest position")
    }

    @Test
    fun provisionalWritesNeedAnOpenSessionAConnectedAccountAndOnePercent() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 20f), "no session was started")
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie("tt2"), 20f), "another item than the open session")
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(2), movie(), 20f), "another profile than the open session")
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 0.5f), "Trakt rejects a stop below 1 %")
        h.connected = false
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 20f), "no Trakt account connected")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun theCleanStopReplacesTheProvisionalEntry() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 30f)
        h.nowMs += 5_000
        var pendingDuringSend: List<TraktPendingScrobbleStop>? = null
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 31f) { _, _ ->
            pendingDuringSend = h.pending()
            TraktScrobbleDelivery.SENT
        }
        val during = pendingDuringSend!!.single()
        assertEquals(31f, during.progress)
        assertFalse(during.provisional)
        assertTrue(h.pending().isEmpty(), "a stop that landed leaves nothing to replay")
        // The session is closed: a late progress tick writes nothing.
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 31f))
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aStopBelowOnePercentDropsTheProvisionalEntryButKeepsARealPendingStop() = runTest {
        val h = Harness()
        // A real stop for another item is waiting (it failed offline earlier).
        h.queueOffline(movie("tt-older"), 40f)
        val outbox = h.outbox()
        // A stream that turned out to be live or a placeholder: it closes at 0 %.
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 12f)
        assertEquals(2, h.pending().size)
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 0f) { _, _ -> TraktScrobbleDelivery.REJECTED }
        val left = h.pending().single()
        assertEquals(movie("tt-older").itemKey, left.itemKey)
        assertFalse(left.provisional)
    }

    @Test
    fun aStopBelowOnePercentKeepsAnEarlierKilledSessionsEntry() = runTest {
        // Review r1 P3-2. Run 1 is killed at 50 %; its entry waits (the launch drain was deferred).
        val h = Harness()
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        run1.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 50f)
        // Run 2: the viewer opens the same film (it starts at 0, Trakt never got the 50 %) and
        // backs out at once.
        val run2 = h.outbox()
        run2.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        assertFalse(run2.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 0.2f))
        run2.sendStop(TraktCallOwner.Slot(1), movie(), 0.2f) { _, _ -> TraktScrobbleDelivery.REJECTED }
        val left = h.pending().single()
        assertEquals(50f, left.progress, "the killed session's position is not run 2's to drop")
        var replayed = 0f
        h.drain(run2) { _, progress -> replayed = progress; TraktScrobbleDelivery.SENT }
        assertEquals(50f, replayed)
    }

    @Test
    fun aSessionThatTurnsOutLiveDropsWhatItWrote() = runTest {
        // Review r1 P3-4: the players report 0 once a stream reads live or as a placeholder clip.
        val h = Harness()
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        assertTrue(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 3f))
        assertEquals(1, h.pending().size)
        assertFalse(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 0f))
        assertTrue(h.pending().isEmpty(), "a crash from here must leave nothing to replay")
        // If it reads as a film again, the next position is written at once (no throttle carry-over).
        assertTrue(outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 4f))
        assertEquals(4f, h.pending().single().progress)
    }

    @Test
    fun aNewSessionOfTheSameItemSupersedesTheKilledSessionsEntry() = runTest {
        val h = Harness()
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        run1.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 50f)
        val run2 = h.outbox()
        run2.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        h.nowMs += 120_000
        assertTrue(run2.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 12f))
        assertEquals(12f, h.pending().single().progress, "one entry per item, the newer session's")
    }

    @Test
    fun aDrainThatReadTraktWhileTheSessionStoppedDoesNotSendTheProvisionalEntry() = runTest {
        // Review r1 P3-3: the clean stop supersedes the provisional entry while the drain is
        // reading Trakt for it.
        val h = Harness()
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        run1.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 30f)
        // Next launch: the same film is opened again and stopped while the drain reads Trakt.
        val run2 = h.outbox()
        var replays = 0
        h.remote.onPlayback = {
            run2.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
            run2.sendStop(TraktCallOwner.Slot(1), movie(), 35f) { _, _ -> TraktScrobbleDelivery.SENT }
        }
        h.drain(run2) { _, _ -> replays++; TraktScrobbleDelivery.SENT }
        assertEquals(0, replays, "the 30 % entry was superseded by the 35 % stop that landed")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun theDrainLeavesThePlayingSessionsProvisionalEntryAlone() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        outbox.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 25f)
        var calls = 0
        h.drain(outbox) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls, "a replay must not end the session that is playing")
        assertEquals(1, h.pending().size)
    }

    @Test
    fun aKilledSessionFinishedElsewhereSinceIsNotReplayed() = runTest {
        val h = Harness()
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), episode(1, 2).itemKey)
        run1.noteSessionProgress(TraktCallOwner.Slot(1), episode(1, 2), 30f)
        // Before the next launch the episode is finished on another device.
        h.remote.playback = emptyList()
        h.remote.plays = listOf(episodePlay(1, 2, atMs = h.nowMs + 600_000))
        var calls = 0
        val result = h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertEquals(1, result.superseded)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aKilledSessionResumedElsewhereSinceIsNotReplayed() = runTest {
        val h = Harness()
        val run1 = h.outbox()
        run1.onSessionStarted(TraktCallOwner.Slot(1), movie().itemKey)
        run1.noteSessionProgress(TraktCallOwner.Slot(1), movie(), 30f)
        // Another device paused the film further in, after the kill.
        h.remote.playback = listOf(
            TraktRemoteProgress(
                kind = "movie",
                ids = TraktExternalIds(imdb = "tt0111161"),
                atMs = h.nowMs + 3_600_000,
                progress = 55f,
            ),
        )
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aProvisionalEntryFromBeforeTheFieldExistedDecodesAsARealStop() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 40f)
        assertFalse(h.pending().single().provisional)
        assertFalse(h.storage[1]!!.contains("provisional"), "the default is not written, so older builds read the payload")
    }

    @Test
    fun anUnreadableTraktStateKeepsEverything() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.remote.playback = null
        var calls = 0
        val result = h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertEquals(1, result.kept)
        assertEquals(0, h.pending().single().attempts)
    }

    @Test
    fun traktStateIsReadOncePerDrain() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.nowMs += 1
        h.queueOffline(movie("tt2"), 30f)
        h.drain(h.outbox()) { _, _ -> TraktScrobbleDelivery.SENT }
        assertEquals(1, h.remote.playbackCalls)
        assertEquals(1, h.remote.playsCalls.size)
        assertEquals(h.pending().size, 0)
    }

    @Test
    fun aStopQueuedForAnotherTraktAccountIsDropped() = runTest {
        val h = Harness(slug = "alice")
        h.queueOffline(movie(), 30f)
        assertEquals("alice", h.pending().single().accountSlug)
        h.remote.slug = "bob"
        var calls = 0
        val result = h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls)
        assertEquals(1, result.dropped)
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun theSameAccountReplaysAndAnUnknownAccountWaits() = runTest {
        val h = Harness(slug = "alice")
        h.queueOffline(movie(), 30f)
        h.remote.slug = null
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(0, calls, "user settings not fetched yet: wait")
        assertEquals(1, h.pending().size)
        h.remote.slug = "Alice"
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        assertEquals(1, calls)
    }

    @Test
    fun aDrainDuringALiveSendLeavesTheInFlightEntryAlone() = runTest {
        val h = Harness()
        val outbox = h.outbox()
        var replayed = 0
        outbox.sendStop(TraktCallOwner.Slot(1), movie(), 40f) { _, _ ->
            // The live send is mid-retry when a drain runs (auth flip, profile re-selection).
            h.drain(outbox) { _, _ -> replayed++; TraktScrobbleDelivery.SENT }
            TraktScrobbleDelivery.SENT
        }
        assertEquals(0, replayed, "the same stop must not be sent twice")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aRetryableFailureDoesNotBlockTheNextEntry() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.nowMs += 1
        h.queueOffline(movie("tt2"), 30f)
        val sent = mutableListOf<String>()
        val result = h.drain(h.outbox()) { item, _ ->
            sent += item.itemKey
            if (item.itemKey == movie("tt1").itemKey) TraktScrobbleDelivery.RETRYABLE else TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf(movie("tt1").itemKey, movie("tt2").itemKey), sent)
        assertEquals(1, result.sent)
        assertEquals(listOf(movie("tt1").itemKey), h.pending().map { it.itemKey })
    }

    @Test
    fun noAuthStopsTheDrain() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.nowMs += 1
        h.queueOffline(movie("tt2"), 30f)
        var calls = 0
        h.drain(h.outbox()) { _, _ -> calls++; TraktScrobbleDelivery.NOT_READY }
        assertEquals(1, calls)
        assertEquals(2, h.pending().size)
    }

    @Test
    fun aWipeDuringAMutationIsNotWrittenBack() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        val key = h.pending().single().key
        // The platform sign-out wipe lands while recordFailedAttempt is between read and write.
        h.onLoad = {
            h.onLoad = null
            h.queue.invalidate()
            h.storage.clear()
        }
        h.queue.recordFailedAttempt(1, key, maxAttempts = 5, gate = TraktPendingScrobbleStopQueue.UNGATED)
        assertTrue(h.storage.isEmpty())
    }

    @Test
    fun clearProfileAndWipeAllEraseUnderTheLock() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.activeProfile = 2
        h.outbox().sendStop(TraktCallOwner.Slot(2), movie("tt2"), 30f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.queue.clearProfile(1)
        assertNull(h.storage[1])
        assertEquals(1, h.pending(2).size)
        h.queue.wipeAll(1..6)
        assertTrue(h.storage.isEmpty())
    }

    @Test
    fun remoteRowsMatchByAnySharedIdAndEpisodeNumber() {
        val m = TraktPendingScrobbleItem.from(movie("tt0111161"))
        assertTrue(m.matches(moviePlay("TT0111161", 0)))
        assertTrue(!m.matches(moviePlay("tt9", 0)))
        val e = TraktPendingScrobbleItem.from(episode(2, 5))
        assertTrue(e.matches(episodePlay(2, 5, 0)))
        assertTrue(!e.matches(episodePlay(2, 6, 0)))
        assertTrue(!e.matches(moviePlay("tt0903747", 0)), "kind must match")
    }

    // ── Review round 2 (P3-a, P3-b, P3-c, P3-f) ───────────────────────────────────────────

    private fun pausedRow(progress: Float?, atMs: Long) = TraktRemoteProgress(
        kind = "movie",
        ids = TraktExternalIds(imdb = "tt0111161"),
        atMs = atMs,
        progress = progress,
    )

    private suspend fun Harness.replayCount(): Int {
        var calls = 0
        drain(outbox()) { _, _ -> calls++; TraktScrobbleDelivery.SENT }
        return calls
    }

    @Test
    fun anEarlierOwnStopOnTraktDoesNotHideTheFinalOne() = runTest {
        val h = Harness()
        val firstStopLandedAt = h.nowMs
        h.nowMs += 8 * 60 * 1000 // the final 30 % stop fails 8 min after a 20 % stop landed
        h.queueOffline(movie(), 30f)
        h.remote.playback = listOf(pausedRow(progress = 20f, atMs = firstStopLandedAt))
        assertEquals(1, h.replayCount(), "inside the old 10-min slack, but older and at another position")
    }

    @Test
    fun aPausedRowAtTheSamePositionIsOurOwnStop() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        // The live stop landed (answer lost); Trakt's paused_at may even read earlier (clock skew).
        h.remote.playback = listOf(pausedRow(progress = 30.6f, atMs = h.nowMs - 120_000))
        assertEquals(0, h.replayCount())
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aLaterPausedRowAtAnotherPositionIsNewer() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        h.remote.playback = listOf(pausedRow(progress = 55f, atMs = h.nowMs + 1))
        assertEquals(0, h.replayCount())
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aRowPausedJustBeforeTheEntryIsNotNewer() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        h.remote.playback = listOf(pausedRow(progress = 55f, atMs = h.nowMs - 5 * 60 * 1000))
        assertEquals(1, h.replayCount(), "no slack on the paused comparison")
    }

    @Test
    fun aStalePausedRowWithALaterPlayDoesNotBringResumeBack() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        h.remote.playback = listOf(pausedRow(progress = 10f, atMs = h.nowMs - 60 * 60 * 1000))
        h.remote.plays = listOf(moviePlay("tt0111161", atMs = h.nowMs + 30 * 60 * 1000))
        assertEquals(0, h.replayCount())
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun aSendFollowedByAReadFailureKeepsTheRest() = runTest {
        val h = Harness()
        h.queueOffline(movie(), 30f)
        h.nowMs += 1
        h.queueOffline(episode(1, 2), 30f)
        h.remote.failPlaysFor = "episode"
        val sent = mutableListOf<String>()
        val result = h.drain(h.outbox()) { item, _ -> sent += item.itemKey; TraktScrobbleDelivery.SENT }
        assertEquals(listOf(movie().itemKey), sent, "the movie was checked and sent before the episode read failed")
        assertEquals(1, result.sent)
        assertEquals(1, result.kept)
        assertEquals(listOf(episode(1, 2).itemKey), h.pending().map { it.itemKey })
    }

    @Test
    fun anUnknownAccountIsFetchedOnceBeforeWaiting() = runTest {
        val h = Harness(slug = "alice")
        h.queueOffline(movie("tt1"), 30f)
        h.nowMs += 1
        h.queueOffline(movie("tt2"), 30f)
        h.remote.slug = null
        h.remote.slugAfterRefresh = "alice"
        assertEquals(2, h.replayCount())
        assertEquals(1, h.remote.refreshes)

        h.queueOffline(movie("tt3"), 30f)
        h.remote.slug = null
        h.remote.slugAfterRefresh = null
        assertEquals(0, h.replayCount(), "still unknown after the fetch: wait")
        assertEquals(2, h.remote.refreshes)
        assertEquals(1, h.pending().size)
    }

    @Test
    fun clearingOneProfileKeepsAnotherProfilesQueue() = runTest {
        val h = Harness()
        h.queueOffline(movie("tt1"), 30f)
        h.activeProfile = 2
        h.outbox().sendStop(TraktCallOwner.Slot(2), movie("tt2"), 30f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        h.queue.clearProfile(2)
        h.activeProfile = 1
        h.nowMs += 1
        h.queueOffline(movie("tt3"), 30f)
        assertEquals(2, h.pending(1).size, "profile 1 writes are not discarded by profile 2's clear")
        assertTrue(h.pending(2).isEmpty())
    }

    // ── O2 B1a: the owned live path (docs/batch-open-reports-spec-o2.md 2.4.8, 2.6.6, 2.6.9) ─────────
    // The port's `holds` stands in for OwnerGate; the queue asks it inside its commit section, so a
    // flip in a hook is a switch at that point. Refs and markers are made up.

    private fun ref(slot: Int, row: String) =
        ProfileRef(AccountKey.Account("user-fake-$row"), slot, Incarnation.Server("srv-fake-$row"))

    private val ownerA = PlaybackOwner(ref(1, "a"))
    private val ownerA2 = PlaybackOwner(ref(1, "a2")) // slot 1's signed-in row, replaced
    private val callA = TraktCallOwner.Owned(ownerA)
    private val callA2 = TraktCallOwner.Owned(ownerA2)

    private fun Harness.holdOnly(owner: PlaybackOwner?) {
        port.holds = { it == owner }
    }

    private fun legacy(id: String, item: TraktScrobbleItem, createdAtMs: Long, progress: Float = 40f, stamp: String? = null) =
        TraktPendingScrobbleStop(
            id = id,
            profileId = 1,
            itemKey = item.itemKey,
            item = TraktPendingScrobbleItem.from(item),
            progress = progress,
            createdAtMs = createdAtMs,
            ownerStamp = stamp,
        )

    private fun Harness.seed(vararg entries: TraktPendingScrobbleStop) {
        storage[1] = PendingStopCodec.encode(entries.toList())
    }

    @Test
    fun tB1_aSwitchBetweenTheConnectionAndTheEnqueueQueuesAndSendsNothing() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.port.afterConnection = { h.holdOnly(ownerA2) }
        var delivered = 0
        val result = h.outbox().sendStop(callA, movie(), 40f) { _, _ -> delivered++; TraktScrobbleDelivery.SENT }
        assertEquals(TraktScrobbleDelivery.NOT_READY, result)
        assertEquals(0, delivered, "a refused write is neither queued nor sent (B6)")
        assertNull(h.storage[1])
        assertTrue(h.logs.any { "tracker skipped provider=trakt reason=owner site=stopQueue slot=1" in it })
    }

    @Test
    fun tB1_controlTheHeldOwnersStopIsQueuedWithItsStampAndSlug() = runTest {
        val h = Harness(slug = "slug-current-slot")
        h.port.slug = "slug-owner-a"
        h.holdOnly(ownerA)
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val entry = h.pending().single()
        assertEquals(ownerA.ref.queueStamp(), entry.ownerStamp)
        // T-B19: the entry's slug is the owner's connection's, not the current slot's.
        assertEquals("slug-owner-a", entry.accountSlug)
    }

    @Test
    fun r1_aReconnectBetweenTheConnectionAndTheEnqueueQueuesAndSendsNothing() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        // The owner still holds; its Trakt sign-in changes between the read and the bound write.
        h.port.afterConnection = { h.port.signIn = 7; h.port.afterConnection = null }
        var delivered = 0
        val result = h.outbox().sendStop(callA, movie(), 40f) { _, _ -> delivered++; TraktScrobbleDelivery.SENT }
        assertEquals(TraktScrobbleDelivery.NOT_READY, result)
        assertEquals(0, delivered)
        assertNull(h.storage[1])
    }

    @Test
    fun r3_aSlugRefreshBetweenTheBindingAndTheEnqueueQueuesTheStopWithTheCurrentSlug() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.port.slug = "slug-before"
        // The same sign-in; only its slug is refreshed between the read and the bound write.
        h.port.afterConnection = { h.port.slug = "slug-after"; h.port.afterConnection = null }
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals("slug-after", h.pending().single().accountSlug, "the slug read in the commit section")
    }

    @Test
    fun r1_aStaleOwnersStartNeverReplacesTheHeldOwnersSession() = runTest {
        val h = Harness()
        h.holdOnly(ownerA2)
        val outbox = h.outbox()
        outbox.onSessionStarted(callA2, movie().itemKey)
        outbox.onSessionStarted(callA, movie().itemKey) // A's start, delayed past the switch
        assertTrue(outbox.noteSessionProgress(callA2, movie(), 30f), "A2's session is still the open one")
    }

    @Test
    fun r1_aStaleOwnersStopLeavesTheHeldOwnersProvisionalBookkeeping() = runTest {
        val h = Harness()
        h.holdOnly(ownerA2)
        val outbox = h.outbox()
        outbox.onSessionStarted(callA2, movie().itemKey)
        assertTrue(outbox.noteSessionProgress(callA2, movie(), 30f))
        outbox.sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.SENT } // A's, refused
        // A2's session ends below 1 %: its own provisional entry is still known, so it is removed.
        outbox.sendStop(callA2, movie(), 0.5f) { _, _ -> TraktScrobbleDelivery.SENT }
        assertTrue(h.pending().isEmpty(), "A2's provisional entry was dropped by its own stop")
    }

    @Test
    fun tB3_aProvisionalWriteAndItsRemovalAcrossASwitchAreRefused() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        val outbox = h.outbox()
        outbox.onSessionStarted(callA, movie().itemKey)
        assertTrue(outbox.noteSessionProgress(callA, movie(), 30f))
        val written = h.storage[1]
        h.holdOnly(ownerA2)
        h.nowMs += 60_000
        assertFalse(outbox.noteSessionProgress(callA, movie(), 45f), "a newer provisional is refused")
        outbox.noteSessionProgress(callA, movie(), 0f) // the removal is refused too
        assertEquals(written, h.storage[1], "A's provisional entry is left as it was")
        assertEquals(ownerA.ref.queueStamp(), h.pending().single().ownerStamp)
    }

    @Test
    fun tB4_aStaleOwnersRefusedEnqueueNeverRemovesTheCurrentOwnersEntry() = runTest {
        val h = Harness()
        h.holdOnly(ownerA2)
        h.outbox().sendStop(callA2, movie(), 55f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val before = h.storage[1]
        h.outbox().sendStop(callA, movie(), 20f) { _, _ -> TraktScrobbleDelivery.SENT }
        assertEquals(before, h.storage[1])
        assertEquals(ownerA2.ref.queueStamp(), h.pending().single().ownerStamp)
    }

    @Test
    fun tB15_anAnswerAfterASwitchStillRemovesTheAnsweredEntryOnly() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.seed(legacy("other", movie("tt2"), h.nowMs - 1, stamp = ownerA2.ref.queueStamp()))
        h.outbox().sendStop(callA, movie(), 40f) { _, _ ->
            h.holdOnly(ownerA2) // the profile switches before Trakt's answer is resolved
            TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf("other"), h.pending().map { it.id }, "A's entry is acknowledged; the other owner's stays")
        var replayed = 0
        h.drain(h.outbox()) { item, _ -> if (item.itemKey == movie().itemKey) replayed++; TraktScrobbleDelivery.SENT }
        assertEquals(0, replayed, "a later drain has nothing of A's to send")
    }

    @Test
    fun tB15_anAcknowledgementMatchesTheStampAsWellAsTheKey() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.outbox().sendStop(callA, movie(), 40f) { _, _ ->
            // The stored entry's stamp changes before the answer: it is no longer the answered entry.
            val stored = PendingStopCodec.decode(h.storage[1], 1) as PendingStopRead.Decoded
            h.storage[1] = PendingStopCodec.encode(stored.entries.map { it.copy(ownerStamp = "stamp-fake-changed") })
            TraktScrobbleDelivery.SENT
        }
        assertEquals(listOf("stamp-fake-changed"), h.pending().map { it.ownerStamp })
    }

    @Test
    fun tB15_anAcknowledgementRacingTheWipeWritesNothing() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.seed(legacy("other", movie("tt2"), h.nowMs - 1)) // the acknowledgement's write would keep it
        h.outbox().sendStop(callA, movie(), 40f) { _, _ ->
            h.onLoad = {
                h.onLoad = null
                h.queue.invalidate()
                h.storage.clear()
            }
            TraktScrobbleDelivery.SENT
        }
        assertTrue(h.storage.isEmpty(), "the wipe's generation refuses the acknowledgement's write")
    }

    @Test
    fun tB16_aCorruptPayloadIsReadWithoutWritingAndOnlyABoundWriteReplacesIt() = runTest {
        val h = Harness()
        h.storage[1] = "{not json"
        assertTrue(h.pending().isEmpty())
        assertFalse(h.queue.contains(1, PendingStopKey("x", movie().itemKey, 1L)))
        assertEquals("{not json", h.storage[1], "pending() and contains() write nothing")
        h.holdOnly(null)
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals("{not json", h.storage[1], "a refused write leaves it")
        h.holdOnly(ownerA)
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        assertEquals(listOf(movie().itemKey), h.pending().map { it.itemKey }, "the owner's next bound write erases it")
    }

    @Test
    fun tB21_aLegacyEntryIsSupersededAndTheCapAppliesAcrossStamps() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        val olds = (1..10).map { legacy("legacy-$it", movie("tt$it"), h.nowMs - 100 + it) }
        h.seed(*(olds + legacy("legacy-film", movie(), h.nowMs - 200)).toTypedArray())
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val pending = h.pending()
        assertEquals(10, pending.size)
        assertFalse("legacy-1" in pending.map { it.id }, "the cap evicts the oldest legacy entry")
        assertEquals(1, pending.count { it.itemKey == movie().itemKey })
        assertEquals(ownerA.ref.queueStamp(), pending.single { it.itemKey == movie().itemKey }.ownerStamp)
    }

    @Test
    fun tB21_anotherStampsEntryAtTheCapIsEvicted() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        val others = (1..10).map { legacy("other-$it", movie("tt$it"), h.nowMs - 100 + it, stamp = "stamp-fake-other") }
        h.seed(*others.toTypedArray())
        h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.OFFLINE }
        val ids = h.pending().map { it.id }
        assertEquals(10, ids.size)
        assertFalse("other-1" in ids, "the oldest, another stamp's, is evicted")
    }

    @Test
    fun tB21_aRefusedNewerStopLeavesTheOldEntryQueued() = runTest {
        val h = Harness()
        h.seed(legacy("old", movie(), h.nowMs - 1_000))
        val before = h.storage[1]
        h.holdOnly(null)
        h.outbox().sendStop(callA, movie(), 60f) { _, _ -> TraktScrobbleDelivery.SENT }
        assertEquals(before, h.storage[1], "nothing is written")
        assertEquals(listOf("old"), h.pending().map { it.id })
    }

    @Test
    fun tB21_twoUnstampedEntriesSharingAnIdAreRemovedByKey() = runTest {
        val h = Harness()
        h.seed(legacy("same", movie("tt1"), h.nowMs - 2), legacy("same", movie("tt2"), h.nowMs - 1))
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie("tt1").itemKey) // tt1 is playing now
        val sent = mutableListOf<String>()
        h.drain(outbox) { item, _ -> sent += item.itemKey; TraktScrobbleDelivery.SENT }
        assertEquals(listOf(movie("tt2").itemKey), sent)
        assertEquals(listOf(movie("tt1").itemKey), h.pending().map { it.itemKey }, "the first is still queued")
        sent.clear()
        h.drain(h.outbox()) { item, _ -> sent += item.itemKey; TraktScrobbleDelivery.SENT }
        assertEquals(listOf(movie("tt1").itemKey), sent, "the next replay sends it")
    }

    @Test
    fun tB21_twoEntriesEqualInAllThreeKeyFieldsReadAsOne() = runTest {
        val h = Harness()
        h.seed(legacy("same", movie(), h.nowMs - 1, progress = 30f), legacy("same", movie(), h.nowMs - 1, progress = 50f))
        assertEquals(listOf(30f), h.pending().map { it.progress }, "the first of two equal keys")
    }

    @Test
    fun tB27_twoEntriesSharingAnIdAndAStampTheSecondIsAcknowledged() = runTest {
        val h = Harness()
        val stamp = "stamp-fake-shared"
        h.seed(legacy("same", movie("tt1"), h.nowMs - 2, stamp = stamp), legacy("same", movie("tt2"), h.nowMs - 1, stamp = stamp))
        val outbox = h.outbox()
        outbox.onSessionStarted(TraktCallOwner.Slot(1), movie("tt1").itemKey)
        val sent = mutableListOf<String>()
        h.drain(outbox) { item, _ -> sent += item.itemKey; TraktScrobbleDelivery.SENT }
        assertEquals(listOf(movie("tt2").itemKey), sent)
        val left = h.pending().single()
        assertEquals(movie("tt1").itemKey, left.itemKey, "the first is the one left")
        assertEquals(stamp, left.ownerStamp)
    }

    @Test
    fun tB28_aSkippedStopLeavesItsEntryQueued() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        val result = h.outbox().sendStop(callA, movie(), 40f) { _, _ -> TraktScrobbleDelivery.SKIPPED }
        assertEquals(TraktScrobbleDelivery.SKIPPED, result)
        assertEquals(listOf(movie().itemKey), h.pending().map { it.itemKey })
    }

    private suspend fun Harness.skippedThenReplayed(entryProgress: Float, pausedProgress: Float?): Int {
        holdOnly(ownerA)
        outbox().sendStop(callA, movie(), entryProgress) { _, _ -> TraktScrobbleDelivery.SKIPPED }
        if (pausedProgress != null) remote.playback = listOf(pausedRow(progress = pausedProgress, atMs = nowMs - 60_000))
        return replayCount()
    }

    @Test
    fun tB28_theReplayDropsASkippedStopOnePointFromTraktsPausedRow() = runTest {
        val h = Harness()
        assertEquals(0, h.skippedThenReplayed(30f, pausedProgress = 31f))
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun tB28_theReplaySendsASkippedStop1Point4FromTraktsPausedRow() = runTest {
        assertEquals(1, Harness().skippedThenReplayed(30f, pausedProgress = 31.4f))
    }

    @Test
    fun tB28_aSkipped80Point5AfterADelivered79Point5IsReplayedAsWatched() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.outbox().sendStop(callA, movie(), 79.5f) { _, _ -> TraktScrobbleDelivery.SENT }
        h.outbox().sendStop(callA, movie(), 80.5f) { _, _ -> TraktScrobbleDelivery.SKIPPED }
        val sent = mutableListOf<Float>()
        h.drain(h.outbox()) { _, progress -> sent += progress; TraktScrobbleDelivery.SENT }
        assertEquals(listOf(80.5f), sent, "sent at 80.5 %, which marks the title watched")
        assertEquals("movie", h.remote.playsCalls.single().first, "checked as a watched stop")
        assertTrue(h.pending().isEmpty())
    }

    @Test
    fun tB28_aSkippedWatchedStopWhosePlayIsInHistoryIsDropped() = runTest {
        val h = Harness()
        h.holdOnly(ownerA)
        h.outbox().sendStop(callA, movie(), 92f) { _, _ -> TraktScrobbleDelivery.SKIPPED }
        h.remote.plays = listOf(moviePlay("tt0111161", atMs = h.nowMs + 2_000))
        assertEquals(0, h.replayCount())
        assertTrue(h.pending().isEmpty())
    }
}
