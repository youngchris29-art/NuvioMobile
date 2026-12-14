package com.nuvio.app.features.player.skip

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 6a (upstream 1f94fa45a0 `PlayerNextEpisodeRulesTest`): `postCreditsSkipStartMs`, plus the fork's
 *  usable-interval filter on both candidates and scenes. */
class PostCreditsSkipStartTest {

    private fun interval(start: Double, end: Double, type: String) = SkipInterval(start, end, type, "test")

    private val duration = 2_600_000L

    @Test
    fun outroFollowedByAnExplicitSceneReturnsTheOutroStart() {
        val intervals = listOf(interval(2400.0, 2520.0, "outro"), interval(2525.0, 2580.0, "post-credits"))
        assertEquals(2_400_000L, postCreditsSkipStartMs(intervals, duration))
    }

    @Test
    fun outroWithALongTailAndNoSceneReturnsTheOutroStart() {
        assertEquals(2_400_000L, postCreditsSkipStartMs(listOf(interval(2400.0, 2520.0, "outro")), duration))
    }

    @Test
    fun outroEndingWithinFiveSecondsOfTheEndIsNotCounted() {
        assertNull(postCreditsSkipStartMs(listOf(interval(2400.0, 2598.0, "outro")), duration))
    }

    @Test
    fun introOnlyIsNull() {
        assertNull(postCreditsSkipStartMs(listOf(interval(0.0, 90.0, "intro")), duration))
        assertNull(postCreditsSkipStartMs(listOf(interval(0.0, 60.0, "recap"), interval(10.0, 20.0, "other")), duration))
    }

    @Test
    fun twoOutrosWithTailsReturnTheEarlierStart() {
        val intervals = listOf(interval(2300.0, 2350.0, "ed"), interval(2000.0, 2100.0, "outro"))
        assertEquals(2_000_000L, postCreditsSkipStartMs(intervals, duration))
    }

    @Test
    fun outroStartingPastTheEndOfTheFileIsNull() {
        assertNull(postCreditsSkipStartMs(listOf(interval(2700.0, 2760.0, "outro")), duration))
    }

    @Test
    fun invertedOutroBeforeAValidSceneIsNull() {
        // Round 1 #3: today's internalSkipAction alone reads only the outro's end, so this would give 2 700 000.
        val intervals = listOf(interval(2700.0, 2500.0, "outro"), interval(2525.0, 2580.0, "post-credits"))
        assertNull(postCreditsSkipStartMs(intervals, duration))
    }

    @Test
    fun usableOutroWhoseOnlySceneIsUnusableFallsToTheTailRule() {
        val inverted = listOf(interval(2400.0, 2520.0, "outro"), interval(2580.0, 2525.0, "post-credits"))
        assertEquals(2_400_000L, postCreditsSkipStartMs(inverted, duration))
        val pastEnd = listOf(interval(2400.0, 2520.0, "outro"), interval(2650.0, 2700.0, "post-credits"))
        assertEquals(2_400_000L, postCreditsSkipStartMs(pastEnd, duration))
        // No tail either: the scene is unusable and the outro ends within 5 s of the end.
        val noTail = listOf(interval(2400.0, 2597.0, "outro"), interval(2650.0, 2700.0, "post-credits"))
        assertNull(postCreditsSkipStartMs(noTail, duration))
    }

    @Test
    fun nonFiniteOrNegativeStartIsNull() {
        assertNull(postCreditsSkipStartMs(listOf(interval(Double.NaN, 2520.0, "outro")), duration))
        assertNull(postCreditsSkipStartMs(listOf(interval(Double.NEGATIVE_INFINITY, 2520.0, "outro")), duration))
        assertNull(postCreditsSkipStartMs(listOf(interval(-5.0, 2520.0, "outro")), duration))
        assertNull(postCreditsSkipStartMs(listOf(interval(2400.0, Double.POSITIVE_INFINITY, "outro")), duration))
    }

    @Test
    fun placeholderDurationIsNull() {
        val intervals = listOf(interval(10.0, 20.0, "outro"), interval(25.0, 30.0, "post-credits"))
        assertNull(postCreditsSkipStartMs(intervals, 60_000L))
    }

    @Test
    fun postCreditsIntervalItselfIsNotCounted() {
        assertNull(postCreditsSkipStartMs(listOf(interval(2525.0, 2580.0, "post-credits")), duration))
    }

    @Test
    fun movieCreditsFollowedByASceneReturnsItsStart() {
        val intervals = listOf(interval(2300.0, 2500.0, "movie-credits"), interval(2510.0, 2590.0, "post-credits"))
        assertEquals(2_300_000L, postCreditsSkipStartMs(intervals, duration))
    }

    @Test
    fun noIntervalsIsNull() {
        assertNull(postCreditsSkipStartMs(emptyList(), duration))
    }
}
