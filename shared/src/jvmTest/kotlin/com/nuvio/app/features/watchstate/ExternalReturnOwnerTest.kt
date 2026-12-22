package com.nuvio.app.features.watchstate

import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.player.external.ExternalPlaybackCallbacks
import com.nuvio.app.features.player.external.ExternalPlaybackReturn
import com.nuvio.app.features.player.external.ExternalPlaybackSession
import com.nuvio.app.features.player.external.ExternalPlaybackSessionStorage
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.simkl.SimklAuthRepository
import com.nuvio.app.features.simkl.SimklAuthStorage
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingScrobbleCoordinator
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressPlaybackSession
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O2 B1b, T-B29 (a) to (c) and T-B20 (brief section 5; spec 2.6.9, 2.6.12): the external player's
 * return through the real handler (`ExternalPlaybackReturn.prepare` / `handleUrl`), the real
 * `upsertPlaybackProgress` and the real fan-out, in barrier mode ([B1bTrackerRig]). The stop is
 * observed at each tracker's engine; the position at the progress store.
 *
 * IY = A: the position is written through the saved owner's bound save, so (a), (c) and the unowned
 * hand-off write and sync nothing; (b) writes for A.
 */
class ExternalReturnOwnerTest {
    private val rig = B1bTrackerRig("ExternalReturnOwnerTest")
    private val source = "https://example.invalid/fake-film.mkv"
    private val progress = RecordingSyncAdapter()
    private lateinit var originalAdapter: ProgressSyncAdapter
    private var chosen = CompletableDeferred<Int>()

    @BeforeTest
    fun enter() {
        rig.enter()
        rig.acceptStops()
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = progress
        WatchProgressRepository.nuvioSignedInForTest = { true }
        ExternalPlaybackSessionStorage.clear()
        TrackingScrobbleCoordinator.afterRecipientsForTest = { chosen.complete(it.size) }
    }

    @AfterTest
    fun leave() {
        try {
            ExternalPlaybackSessionStorage.clear()
            WatchProgressRepository.syncAdapter = originalAdapter
        } finally {
            rig.leave()
        }
    }

    private fun playback(title: String = "Fake Film", id: String = "tt1") = WatchProgressPlaybackSession(
        profileId = 1, contentType = "movie", parentMetaId = id, parentMetaType = "movie",
        videoId = id, title = title, lastSourceUrl = source,
    )

    private fun handOff(owner: PlaybackOwner?, durationMs: Long? = 3_600_000L, playback: WatchProgressPlaybackSession = playback()) =
        ExternalPlaybackReturn.prepare(playerId = "infuse", sourceUrl = source, playbackSession = playback, durationMs = durationMs, owner = owner)

    private fun returnAt(session: ExternalPlaybackSession, seconds: String = "1800") {
        val (success, _) = ExternalPlaybackCallbacks.build("nuvio", session.playerId, session.id)
        assertTrue(ExternalPlaybackReturn.handleUrl("$success?lastPlayedUrl=${source.encodeURLParameter()}&position=$seconds", "nuvio"))
    }

    private fun storedPosition(id: String = "tt1"): Long? =
        WatchProgressRepository.progressForVideo(videoId = id, parentMetaId = id, seasonNumber = null, episodeNumber = null)?.lastPositionMs

    /** The fan-out was entered and chose no recipient, or was never entered; then nothing reached any tracker. */
    private fun assertNoTrackerSend(case: String) = runBlocking {
        val recipients = withTimeoutOrNull(2_000) { chosen.await() }
        assertTrue(recipients == null || recipients == 0, "$case: the fan-out chose $recipients recipients")
        delay(300)
        assertEquals(emptyList(), rig.scrobbleSends(), "$case: no tracker was sent a stop")
    }

    private fun awaitSends(count: Int): List<String> = runBlocking {
        withTimeout(20_000) {
            while (rig.scrobbleSends().size < count) delay(50)
            rig.scrobbleSends()
        }
    }

    // ── (a) a same-slot replacement between the hand-off and the return ───────────────────────

    private fun replacedBeforeTheReturn(otherAccount: Boolean) {
        val session = handOff(rig.ownerA)
        rig.replaceSlotOne(otherAccount)
        // A completing position (3500 of 3600 s): a write would also bring the completion's watched mark.
        returnAt(session, seconds = "3500")
        assertNoTrackerSend(if (otherAccount) "(a2)" else "(a1)")
        assertNothingWritten(if (otherAccount) "(a2)" else "(a1)")
    }

    /** IY = A: no entry on the replacing profile (the loaded slot), and nothing pushed to the sync. */
    private fun assertNothingWritten(case: String) {
        assertNull(storedPosition(), "$case: nothing is written to the progress store")
        assertTrue(progress.pushes.tryReceive().isFailure, "$case: nothing is synced")
    }

    @Test
    fun tB29a1_aReplacedRowOfTheSameAccountGetsNoTrackerStop() = replacedBeforeTheReturn(otherAccount = false)

    @Test
    fun tB29a2_anotherAccountsProfileAtTheSlotGetsNoTrackerStop() = replacedBeforeTheReturn(otherAccount = true)

    // ── (b) A still holds ──────────────────────────────────────────────────────────────────

    @Test
    fun tB29b_aHoldingOwnersReturnStopsEachTrackerWithItsOwnCredential() {
        returnAt(handOff(rig.ownerA))
        assertEquals(
            setOf("trakt /scrobble/stop access-1", "simkl /scrobble/stop simkl-1", "mdblist /scrobble/stop mdb-1"),
            awaitSends(3).toSet(),
        )
        assertEquals(1_800_000L, storedPosition(), "the position is written for A")
    }

    @Test
    fun tB29b_noValidPositionSendsNothing() {
        returnAt(handOff(rig.ownerA), seconds = "0")
        assertNoTrackerSend("no valid position")
        assertNull(storedPosition())
    }

    @Test
    fun tB29b_anUnknownDurationSendsNothing() {
        returnAt(handOff(rig.ownerA, durationMs = null))
        assertNoTrackerSend("unknown duration")
        assertEquals(1_800_000L, storedPosition(), "the position is still written")
    }

    @Test
    fun tB29b_noResolvableIdentitySendsNothing() {
        returnAt(handOff(rig.ownerA, playback = playback(title = "", id = "")))
        assertNoTrackerSend("no resolvable identity")
    }

    @Test
    fun tB29b_noTrackerConnectedSendsNothing() {
        // Signed out of all three for slot 1, on disk too (the registry's ensureLoaded reads it back).
        TraktAuthStorage.savePayload(1, "")
        SimklAuthStorage.removeProfile(1)
        PlatformMdbListAuthPersistence.write(1, null)
        TraktAuthRepository.clearLocalState()
        SimklAuthRepository.clearLocalState()
        MdbListTracker.clearLocalState()
        assertEquals(emptySet(), TrackingProviderRegistry.connectedProviderIdsSnapshot(), "no tracker is connected")
        returnAt(handOff(rig.ownerA))
        assertNoTrackerSend("no tracker connected")
        assertEquals(1_800_000L, storedPosition())
    }

    // ── (c) a session saved without an owner (beta.30's format) ───────────────────────────────

    @Test
    fun tB29c_aSessionSavedWithoutAnOwnerDecodesAndStopsNoTracker() {
        val saved = handOff(owner = null)
        assertNull(saved.owner)
        val beta30 = Json { encodeDefaults = false }.encodeToString(saved)
        assertFalse("\"owner\"" in beta30, "beta.30's format has no owner key")
        ExternalPlaybackSessionStorage.save(beta30)
        returnAt(saved)
        assertNoTrackerSend("(c)")
        assertNothingWritten("(c)")
    }

    // ── T-B20: an unowned viewing sends nothing (IK = A) ────────────────────────────────────

    @Test
    fun tB20_anUnownedHandOffStopsNoTrackerWhileASlotIsLoaded() {
        val session = handOff(owner = null)
        assertNotNull(PlaybackOwner.capture(), "A is loaded: only the saved owner is missing")
        returnAt(session)
        assertNoTrackerSend("unowned")
        assertNothingWritten("unowned")
    }
}
