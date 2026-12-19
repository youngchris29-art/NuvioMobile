package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.NextUpBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Ownership spec 2.15 (Codex O1a round 3 #1): the engine's state is bound to the profile and load
 * that built it. A is a profile on slot 1; A2 is the same slot on a newer incarnation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NextUpEngineBindingTest {
    private val t0 = 1_700_000_000_000L
    private val aired = "2020-01-01"
    private val account = AccountKey.Account("a")
    private val refA = ProfileRef(account, 1, Incarnation.Server("a"))
    private val refA2 = ProfileRef(account, 1, Incarnation.Server("a2"))

    private fun a(seq: Long) = NextUpBinding(refA, seq)
    private fun a2(seq: Long) = NextUpBinding(refA2, seq)

    private class Fakes {
        var fetches = 0
        val metaById = mutableMapOf<String, MetaDetails>()
        var gate: CompletableDeferred<Unit>? = null
    }

    private fun engine(fakes: Fakes, scope: CoroutineScope) = NextUpEngine(
        fetchMeta = { _, id ->
            fakes.fetches += 1
            fakes.gate?.await()
            fakes.metaById[id]
        },
        prepareEntries = { entries, _ -> entries },
        isDroppedShow = { false },
        recencyCutoffEpochMs = { null },
        refetchEpisodeProgress = { },
        refetchScope = scope,
    )

    private fun series(id: String) = MetaDetails(
        id = id,
        type = "series",
        name = id,
        videos = (1..5).map { MetaVideo(id = "$id:1:$it", title = "E$it", released = aired, season = 1, episode = it) },
    )

    private fun progress(id: String, episode: Int, completed: Boolean) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = id,
        parentMetaType = "series",
        videoId = "$id:1:$episode",
        title = id,
        seasonNumber = 1,
        episodeNumber = episode,
        lastPositionMs = if (completed) 3_000_000L else 600_000L,
        durationMs = 3_000_000L,
        lastUpdatedEpochMs = t0,
        isCompleted = completed,
    )

    private fun traktInputs(entries: List<WatchProgressEntry> = emptyList(), now: Long = t0 + 1_000L) = NextUpInputs(
        profileId = 1,
        source = WatchProgressSource.TRAKT,
        preferFurthestEpisode = true,
        showUnairedNextUp = true,
        dismissedNextUpKeys = emptySet(),
        nowEpochMs = now,
        todayIsoDate = "2026-10-23",
        entries = entries,
        historyItems = emptyList<WatchedItem>(),
        isProgressSeed = { entry, _ -> entry.shouldUseAsCompletedSeedForContinueWatching() },
    )

    /** Records a Trakt mark of E4 of [id] (so Up Next is E5), under [call]. */
    private fun NextUpEngine.mark(id: String, call: NextUpBinding?): Boolean {
        val card = progress(id, 4, completed = false).copy(source = WatchProgressSourceNextUp)
        return noteMarkedWatched(card, WatchProgressSource.TRAKT, 1, t0, { true }, call)
    }

    @Test
    fun aResolveInTheGapDoesNotSeeTheOutgoingProfilesMark() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a(1)))
        // The same slot on a newer incarnation, with no progress at all: A's mark must not seed it.
        assertTrue(engine.resolve({ traktInputs() }, 20, a2(2)).isEmpty())
        assertEquals(0, fakes.fetches)
        assertTrue(engine.dismissKeysSnapshot().isEmpty())
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun anInFlightResolveForAWritesNothingBackAfterA2sRebuild() = runTest {
        val fakes = Fakes().apply {
            metaById["tt1"] = series("tt1")
            metaById["tt2"] = series("tt2")
            gate = CompletableDeferred()
        }
        val engine = engine(fakes, this)
        val tt1Entries = listOf(progress("tt1", 3, completed = true))

        // A's resolve is held inside its meta fetch (the fake awaits the CompletableDeferred).
        val inFlight = async { engine.resolve({ traktInputs(tt1Entries) }, 20, a(1)) }
        runCurrent()
        assertEquals(1, fakes.fetches)
        // noteMarkedWatched takes only the state lock, not the resolve mutex, so it runs while A is held:
        // A2's mark rebuilds the state (generation bump), then records A2's mark.
        assertTrue(engine.mark("tt2", a2(2)))
        fakes.gate!!.complete(Unit)

        assertTrue(inFlight.await().isEmpty(), "A's late result is dropped")
        assertTrue(engine.dismissKeysSnapshot().isEmpty(), "A's keys never landed")

        // A2's next resolve: A2's mark seeds it, and A's outcome was not cached (tt1 is fetched again).
        val cards = engine.resolve({ traktInputs(tt1Entries) }, 20, a2(2))
        assertEquals(setOf("tt1:1:4", "tt2:1:5"), cards.map { it.videoId }.toSet())
        assertEquals(3, fakes.fetches, "A's tt1 outcome was not reused: 1 (A, dropped) + tt1 again + tt2")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun anOlderCallForAAfterA2IsRefusedAndLeavesA2sStateIntact() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a2(2)))
        val first = engine.resolve({ traktInputs() }, 20, a2(2))
        assertEquals(listOf("tt1:1:5"), first.map { it.videoId })
        assertEquals(1, fakes.fetches)
        val keysBefore = engine.dismissKeysSnapshot()

        var inputsRead = false
        assertTrue(engine.resolve({ inputsRead = true; traktInputs() }, 20, a(1)).isEmpty())
        assertFalse(inputsRead, "a refused call does not even read its inputs")
        assertFalse(engine.mark("tt1", a(1)), "a refused mark records nothing")
        assertEquals(keysBefore, engine.dismissKeysSnapshot())

        // A2's mark still seeds, and its cached outcome is reused (no new fetch).
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs() }, 20, a2(2)).map { it.videoId })
        assertEquals(1, fakes.fetches)
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun theSameProfileOnANewerLoadKeepsItsMarks() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a(1)))
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs() }, 20, a(2)).map { it.videoId })
        assertEquals(1, fakes.fetches)
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    private fun markedItem(id: String) =
        WatchedItem(id = id, type = "series", name = id, season = 1, episode = 4, markedAtEpochMs = 0L)

    private val refB = ProfileRef(account, 2, Incarnation.Server("a"))

    @Test
    fun anUnmarkBoundToTheSameProfileRemovesTheMark() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a(1)))
        engine.onUnmarkedWatched(listOf(markedItem("tt1")), a(1))
        assertTrue(engine.resolve({ traktInputs() }, 20, a(1)).isEmpty(), "the unmarked episode no longer seeds")
        assertEquals(0, fakes.fetches)
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun anUnmarkBoundToAnotherProfileIsDroppedAndTheMarkStillSeeds() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a(1)))
        engine.onUnmarkedWatched(listOf(markedItem("tt1")), a2(2))
        engine.onUnmarkedWatched(listOf(markedItem("tt1")), NextUpBinding(refB, 3))
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs() }, 20, a(1)).map { it.videoId })
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun anUnmarkNeverRebuildsOrBinds() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.mark("tt1", a(1)))
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs() }, 20, a(1)).map { it.videoId })
        assertEquals(1, fakes.fetches)
        val keys = engine.dismissKeysSnapshot()

        // B on a newer seq: were it bound or rebuilt, A's cache and mark would be gone.
        engine.onUnmarkedWatched(listOf(markedItem("tt2")), NextUpBinding(refB, 9))
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs() }, 20, a(1)).map { it.videoId })
        assertEquals(1, fakes.fetches, "A's cached outcome is reused: still Proceed, no rebuild")
        assertEquals(keys, engine.dismissKeysSnapshot())
        assertTrue(engine.mark("tt1", a(1)), "A is still the bound profile")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    private fun b(seq: Long) = NextUpBinding(refB, seq)

    @Test
    fun aLateCallFromTheServedLoadIsRefusedAfterTheReset() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.resolve({ traktInputs() }, 20, a(5)).isEmpty())
        engine.reset(servedSeq = 5)

        var inputsReads = 0
        assertTrue(engine.resolve({ inputsReads += 1; traktInputs() }, 20, a(5)).isEmpty())
        assertEquals(0, inputsReads, "a refused call does not read its inputs")

        assertTrue(engine.mark("tt1", b(6)))
        assertEquals(listOf("tt1:1:5"), engine.resolve({ inputsReads += 1; traktInputs() }, 20, b(6)).map { it.videoId })
        assertEquals(1, inputsReads, "B's call is admitted and reads its inputs")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun theFloorIsTheNewestOfTheBindingAndTheServedLoad() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }

        // A bound at 5, served load 7: the served load is the floor.
        val low = engine(fakes, this)
        assertTrue(low.resolve({ traktInputs() }, 20, a(5)).isEmpty())
        low.reset(servedSeq = 7)
        var reads = 0
        assertTrue(low.resolve({ reads += 1; traktInputs() }, 20, a(7)).isEmpty())
        assertEquals(0, reads, "A seq 7 is refused")
        assertTrue(low.mark("tt1", b(8)))
        assertEquals(listOf("tt1:1:5"), low.resolve({ reads += 1; traktInputs() }, 20, b(8)).map { it.videoId })
        assertEquals(1, reads, "B seq 8 is admitted")

        // A bound at 9, served load 7: the binding is the floor.
        val high = engine(fakes, this)
        assertTrue(high.resolve({ traktInputs() }, 20, a(9)).isEmpty())
        high.reset(servedSeq = 7)
        reads = 0
        assertTrue(high.resolve({ reads += 1; traktInputs() }, 20, a(8)).isEmpty())
        assertEquals(0, reads, "A seq 8 is refused")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    @Test
    fun aResetWithNoServedSeqKeepsTheBindingAsFloor() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.resolve({ traktInputs() }, 20, a(5)).isEmpty())
        engine.reset()

        var reads = 0
        assertTrue(engine.resolve({ reads += 1; traktInputs() }, 20, a(5)).isEmpty())
        assertEquals(0, reads, "A seq 5 is refused")
        assertTrue(engine.resolve({ reads += 1; traktInputs() }, 20, a(6)).isEmpty())
        assertEquals(1, reads, "A seq 6 is admitted")
    }

    @Test
    fun aLateMarkAfterTheResetIsDropped() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)

        assertTrue(engine.resolve({ traktInputs() }, 20, a(5)).isEmpty())
        engine.reset(servedSeq = 5)

        assertFalse(engine.mark("tt1", a(5)), "the late mark records nothing")
        assertTrue(engine.resolve({ traktInputs() }, 20, b(6)).isEmpty(), "nothing seeds B's resolve")
        assertEquals(0, fakes.fetches)
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    /**
     * O1b whole-stage W8 (P22, M65): an Up Next card's Remove uses a dismiss key only when the resolve that wrote the
     * key map was bound to the Remove's own load. Here, rather than through ContinueWatchingNextUp: the production
     * engine has no metadata seam, so no test can resolve a card through it.
     */
    @Test
    fun anUpNextCardRemoveUsesOnlyKeysBuiltForTheCapturedLoad() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1") }
        val engine = engine(fakes, this)
        val entries = listOf(progress("tt1", 4, completed = true))
        val card = engine.resolve({ traktInputs(entries) }, 20, a(1)).single()
        assertEquals("tt1:1:5", card.videoId)
        val dismissed = mutableListOf<String>()
        val remove = { seq: Long ->
            engine.removeFromContinueWatching(card, { traktInputs(entries) }, { dismissed += it }, { error("an Up Next card's Remove cleared progress") }, seq)
        }
        // A2 of the same ref (load 2) with no new resolve: the key map is still load 1's.
        remove(2)
        assertTrue(dismissed.isEmpty(), "a Remove on load 2 used keys resolved for load 1")
        // After load 2's own resolve, the same Remove dismisses.
        assertEquals(listOf("tt1:1:5"), engine.resolve({ traktInputs(entries) }, 20, a(2)).map { it.videoId })
        remove(2)
        assertEquals(listOf(nextUpDismissKey("tt1", 1, 4)), dismissed, "a Remove on load 2 did not dismiss after load 2's resolve")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }

    /**
     * R-keys (4.26, Codex R2): resolves of one ref run one after another and are all admitted, so load 1's late call can
     * reach the write block after load 2's. Its cards return as before, but it never replaces load 2's key map or seq;
     * a newer load's resolve does (the control).
     */
    @Test
    fun anOlderResolveAfterANewerOneDoesNotReplaceTheKeyMap() = runTest {
        val fakes = Fakes().apply { metaById["tt1"] = series("tt1"); metaById["tt2"] = series("tt2") }
        val engine = engine(fakes, this)
        val load2 = listOf(progress("tt1", 4, completed = true))
        val load1 = listOf(progress("tt2", 2, completed = true))
        val card2 = engine.resolve({ traktInputs(load2) }, 20, a(2)).single()
        assertEquals("tt1:1:5", card2.videoId)
        assertEquals(listOf("tt2:1:3"), engine.resolve({ traktInputs(load1) }, 20, a(1)).map { it.videoId }, "load 1's late resolve returned its cards")
        val dismissed = mutableListOf<String>()
        val remove = { card: WatchProgressEntry, seq: Long ->
            engine.removeFromContinueWatching(card, { traktInputs(load2) }, { dismissed += it }, { error("an Up Next card's Remove cleared progress") }, seq)
        }
        remove(card2, 2)
        assertEquals(listOf(nextUpDismissKey("tt1", 1, 4)), dismissed, "load 1's late resolve replaced load 2's key map")
        // The control: load 3's resolve replaces the map; load 2's card is then refused and load 3's dismisses.
        val card3 = engine.resolve({ traktInputs(load1) }, 20, a(3)).single()
        dismissed.clear()
        remove(card2, 2)
        assertTrue(dismissed.isEmpty(), "a Remove on load 2 used keys after load 3's resolve")
        remove(card3, 3)
        assertEquals(listOf(nextUpDismissKey("tt2", 1, 2)), dismissed, "a newer load's resolve did not replace the key map")
        advanceTimeBy(ContinueWatchingNextUpTraktRefetchDelayMs + 1)
    }
}
