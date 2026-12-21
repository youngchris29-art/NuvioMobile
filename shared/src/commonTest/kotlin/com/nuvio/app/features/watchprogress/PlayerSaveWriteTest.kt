package com.nuvio.app.features.watchprogress

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * O2 Stage A, Codex code round 3 (P2 2 and P2 3): [PlayerSaveWrite.decide]'s whole table, every kind × the stored row
 * (none, equal, a changed position, duration or completion) × the clock (the stored stamp in the reading's second,
 * an earlier second, a second or more ahead). Rows and stamps are made up.
 */
class PlayerSaveWriteTest {
    private companion object {
        /** A whole second, as Apple's `time(null) * 1000` reads. */
        const val NOW = 1_700_000_000_000L
        const val DURATION = 3_000_000L
    }

    private fun row(positionMs: Long = 1_200_000L, durationMs: Long = DURATION, completed: Boolean = false, stampMs: Long = NOW) =
        WatchProgressEntry(
            contentType = "movie",
            parentMetaId = "tt-fake-psw",
            parentMetaType = "movie",
            videoId = "tt-fake-psw",
            title = "Fake",
            lastPositionMs = positionMs,
            durationMs = durationMs,
            lastUpdatedEpochMs = stampMs,
            isCompleted = completed,
        )

    private enum class Stored { None, Equal, Position, Duration, Completion }

    /** The clock axis: the stored row's stamp against the reading [NOW]. */
    private enum class Clock(val storedStampMs: Long) {
        /** The stored stamp is the reading itself (one clock second, Apple). */
        SameSecond(NOW),
        /** The stored stamp was already bumped inside the reading's second (an earlier save of that second). */
        SameSecondBumped(NOW + 3),
        /** The stored stamp is a whole second before the reading. */
        LaterSecond(NOW - 1_000),
        /** Another device's stamp, a second ahead of this clock. */
        StoredAhead(NOW + 1_000),
        /** Far ahead. */
        StoredFarAhead(NOW + 60_000),
    }

    private fun stored(shape: Stored, clock: Clock): WatchProgressEntry? = when (shape) {
        Stored.None -> null
        Stored.Equal -> row(stampMs = clock.storedStampMs)
        Stored.Position -> row(positionMs = 1_100_000L, stampMs = clock.storedStampMs)
        Stored.Duration -> row(durationMs = DURATION + 1_000L, stampMs = clock.storedStampMs)
        Stored.Completion -> row(completed = true, stampMs = clock.storedStampMs)
    }

    private fun expected(kind: PlayerSaveKind, shape: Stored, clock: Clock): PlayerSaveWrite = when {
        shape == Stored.None -> PlayerSaveWrite.Write(NOW)
        shape == Stored.Equal && kind == PlayerSaveKind.Periodic -> PlayerSaveWrite.Skip
        clock == Clock.SameSecond || clock == Clock.SameSecondBumped -> PlayerSaveWrite.Write(clock.storedStampMs + 1)
        else -> PlayerSaveWrite.Write(NOW)
    }

    @Test
    fun theWholeTable() {
        val candidate = row(stampMs = NOW)
        for (kind in PlayerSaveKind.entries) for (shape in Stored.entries) for (clock in Clock.entries) {
            assertEquals(
                expected(kind, shape, clock),
                PlayerSaveWrite.decide(kind, stored(shape, clock), candidate, NOW),
                "decide($kind, stored=$shape, clock=$clock)",
            )
        }
    }

    @Test
    fun onlyAnUnchangedPeriodicSkips() {
        val skipping = PlayerSaveKind.entries.filter { PlayerSaveWrite.decide(it, row(), row(), NOW) == PlayerSaveWrite.Skip }
        assertEquals(listOf(PlayerSaveKind.Periodic), skipping, "Cover, Handoff, Replaced and Final always write")
    }

    /** The normalized values are compared: a paused tick past the threshold is stored at the duration, as the final was. */
    @Test
    fun aPausedTickThatNormalizesToTheStoredCompletionIsUnchanged() {
        val final = row(positionMs = DURATION, completed = true)
        val tick = row(positionMs = DURATION - 100, stampMs = NOW + 1_000).copy(
            lastPositionMs = DURATION, isCompleted = true, // what upsert's normalization makes of 2999.9 s
        )
        assertEquals(PlayerSaveWrite.Skip, PlayerSaveWrite.decide(PlayerSaveKind.Periodic, final, tick, NOW + 1_000))
        val raw = row(positionMs = DURATION - 100, completed = true)
        assertEquals(PlayerSaveWrite.Write(NOW + 1_000), PlayerSaveWrite.decide(PlayerSaveKind.Periodic, final, raw, NOW + 1_000),
                     "the raw position differs from the stored one: written")
    }

    /** Saves of one key inside one second are strictly increasing, however many there are. */
    @Test
    fun savesInsideOneSecondAreStrictlyIncreasing() {
        var stored: WatchProgressEntry? = null
        val stamps = (0 until 5).map { i ->
            val candidate = row(positionMs = 1_000_000L + i * 1_000L)
            val write = PlayerSaveWrite.decide(PlayerSaveKind.Final, stored, candidate, NOW) as PlayerSaveWrite.Write
            stored = candidate.copy(lastUpdatedEpochMs = write.stampMs)
            write.stampMs
        }
        assertEquals(listOf(NOW, NOW + 1, NOW + 2, NOW + 3, NOW + 4), stamps)
    }

    /** A millisecond clock (JVM, Android): a stored stamp earlier in the same second is passed by the reading itself. */
    @Test
    fun aMillisecondReadingLaterInTheSameSecondIsUsedAsItIs() {
        val stored = row(positionMs = 1_100_000L, stampMs = NOW + 100)
        assertEquals(PlayerSaveWrite.Write(NOW + 400), PlayerSaveWrite.decide(PlayerSaveKind.Final, stored, row(), NOW + 400))
        assertEquals(PlayerSaveWrite.Write(NOW + 101), PlayerSaveWrite.decide(PlayerSaveKind.Final, stored, row(), NOW + 50),
                     "a reading before the stored stamp in its second: one past it")
    }
}
