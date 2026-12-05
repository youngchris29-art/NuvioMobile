package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec S5 sections 2.1 and 7: the 12…40 sp size scale. */
class SubtitleSizeScaleTest {
    @Test
    fun stepsAreTwelveToFortyByOne() {
        assertEquals((12..40).toList(), SubtitleSizeScale.steps)
        assertEquals(29, SubtitleSizeScale.steps.size)
    }

    @Test
    fun everyStepHasADistinctMonotonicPercent() {
        val percents = SubtitleSizeScale.steps.map(SubtitleSizeScale::percent)
        assertEquals(percents.distinct().size, percents.size)
        percents.zipWithNext().forEach { (a, b) -> assertTrue(b > a, "$a then $b") }
    }

    @Test
    fun percentsMatchTheSpecTable() {
        val expected = mapOf(
            12 to 67, 13 to 72, 14 to 78, 15 to 83, 16 to 89, 17 to 94, 18 to 100,
            19 to 106, 20 to 111, 21 to 117, 22 to 122, 23 to 128, 24 to 133, 30 to 167, 40 to 222,
        )
        expected.forEach { (sp, pct) -> assertEquals(pct, SubtitleSizeScale.percent(sp), "sp $sp") }
    }

    @Test
    fun namedSizesAreFourteenEighteenTwentyFourThirty() {
        assertEquals(SubtitleNamedSize.SMALL, SubtitleSizeScale.namedSize(14))
        assertEquals(SubtitleNamedSize.MEDIUM, SubtitleSizeScale.namedSize(18))
        assertEquals(SubtitleNamedSize.LARGE, SubtitleSizeScale.namedSize(24))
        assertEquals(SubtitleNamedSize.XLARGE, SubtitleSizeScale.namedSize(30))
        val named = SubtitleSizeScale.steps.filter { SubtitleSizeScale.namedSize(it) != null }
        assertEquals(listOf(14, 18, 24, 30), named)
        assertEquals(78, SubtitleSizeScale.percent(SubtitleNamedSize.SMALL.sp))
        assertEquals(100, SubtitleSizeScale.percent(SubtitleNamedSize.MEDIUM.sp))
        assertEquals(133, SubtitleSizeScale.percent(SubtitleNamedSize.LARGE.sp))
        assertEquals(167, SubtitleSizeScale.percent(SubtitleNamedSize.XLARGE.sp))
    }

    @Test
    fun effectiveClampsToTheBand() {
        assertEquals(12, SubtitleSizeScale.effective(6))
        assertEquals(40, SubtitleSizeScale.effective(60))
        assertEquals(18, SubtitleSizeScale.effective(18))
    }

    @Test
    fun shownValueIsTheClampedEffectiveValue() {
        assertEquals(67, SubtitleSizeScale.shownPercent(6))
        assertEquals(222, SubtitleSizeScale.shownPercent(60))
        assertNull(SubtitleSizeScale.shownNamedSize(60))
        assertEquals(SubtitleNamedSize.MEDIUM, SubtitleSizeScale.shownNamedSize(18))
    }

    @Test
    fun plusFromBelowRangeGoesToTwelve() {
        assertEquals(12, SubtitleSizeScale.step(6, 1))
    }

    @Test
    fun minusFromBelowRangeChangesNothing() {
        assertEquals(6, SubtitleSizeScale.step(6, -1))
        assertFalse(SubtitleSizeScale.canDecrease(6))
    }

    @Test
    fun minusFromAboveRangeGoesToForty() {
        assertEquals(40, SubtitleSizeScale.step(60, -1))
    }

    @Test
    fun plusFromAboveRangeChangesNothing() {
        assertEquals(60, SubtitleSizeScale.step(60, 1))
        assertFalse(SubtitleSizeScale.canIncrease(60))
    }

    @Test
    fun insideTheRangeStepsByOne() {
        assertEquals(19, SubtitleSizeScale.step(18, 1))
        assertEquals(17, SubtitleSizeScale.step(18, -1))
    }

    @Test
    fun limitsDoNotMove() {
        assertEquals(12, SubtitleSizeScale.step(12, -1))
        assertEquals(40, SubtitleSizeScale.step(40, 1))
        assertFalse(SubtitleSizeScale.canDecrease(12))
        assertFalse(SubtitleSizeScale.canIncrease(40))
        assertTrue(SubtitleSizeScale.canIncrease(12))
        assertTrue(SubtitleSizeScale.canDecrease(40))
    }

    @Test
    fun zeroDeltaChangesNothing() {
        assertEquals(18, SubtitleSizeScale.step(18, 0))
        assertEquals(60, SubtitleSizeScale.step(60, 0))
    }

    @Test
    fun walkingUpAndDownCoversEveryStep() {
        var sp = 12
        val up = mutableListOf(sp)
        repeat(30) { sp = SubtitleSizeScale.step(sp, 1); up += sp }
        assertEquals(SubtitleSizeScale.steps, up.distinct())
        val down = mutableListOf(sp)
        repeat(30) { sp = SubtitleSizeScale.step(sp, -1); down += sp }
        assertEquals(SubtitleSizeScale.steps.reversed(), down.distinct())
    }
}
