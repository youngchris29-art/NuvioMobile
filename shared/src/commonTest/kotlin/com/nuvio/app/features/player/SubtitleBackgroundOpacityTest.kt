package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec S5 sections 2.2 and 7: background opacity marks on the alpha byte, RGB always kept. */
class SubtitleBackgroundOpacityTest {
    private val black = 0x00000000L

    private fun argb(alpha: Int, rgb: Long = 0L): Long = (alpha.toLong() shl 24) or rgb

    @Test
    fun theElevenMarks() {
        assertEquals(
            listOf(0x00, 0x1A, 0x33, 0x4D, 0x66, 0x80, 0x99, 0xB3, 0xCC, 0xE6, 0xFF),
            SubtitleBackgroundOpacity.marks,
        )
        assertEquals(listOf(0, 26, 51, 77, 102, 128, 153, 179, 204, 230, 255), SubtitleBackgroundOpacity.marks)
    }

    @Test
    fun marksShowTheirTenPercentSteps() {
        SubtitleBackgroundOpacity.marks.forEachIndexed { k, a ->
            assertEquals(k * 10, SubtitleBackgroundOpacity.percent(argb(a)), "mark $k")
            assertEquals(k, SubtitleBackgroundOpacity.markIndex(argb(a)))
        }
    }

    @Test
    fun plusWalksEveryMarkInOrder() {
        var c = black
        val seen = mutableListOf(SubtitleBackgroundOpacity.alpha(c))
        repeat(10) { c = SubtitleBackgroundOpacity.step(c, 1); seen += SubtitleBackgroundOpacity.alpha(c) }
        assertEquals(SubtitleBackgroundOpacity.marks, seen)
    }

    @Test
    fun minusWalksEveryMarkInOrder() {
        var c = argb(0xFF)
        val seen = mutableListOf(SubtitleBackgroundOpacity.alpha(c))
        repeat(10) { c = SubtitleBackgroundOpacity.step(c, -1); seen += SubtitleBackgroundOpacity.alpha(c) }
        assertEquals(SubtitleBackgroundOpacity.marks.reversed(), seen)
    }

    @Test
    fun offMinusAndFullPlusChangeNothing() {
        assertEquals(black, SubtitleBackgroundOpacity.step(black, -1))
        assertEquals(argb(0xFF), SubtitleBackgroundOpacity.step(argb(0xFF), 1))
        assertFalse(SubtitleBackgroundOpacity.canDecrease(black))
        assertFalse(SubtitleBackgroundOpacity.canIncrease(argb(0xFF)))
        assertTrue(SubtitleBackgroundOpacity.canIncrease(black))
        assertTrue(SubtitleBackgroundOpacity.canDecrease(argb(0xFF)))
    }

    @Test
    fun semiIsFiftyAndSolidIsHundred() {
        assertEquals(50, SubtitleBackgroundOpacity.percent(0x80000000L))
        assertEquals(100, SubtitleBackgroundOpacity.percent(0xFF000000L))
        assertEquals(0x80000000L, SubtitleBackgroundOpacity.withMark(black, 5))
        assertEquals(0xFF000000L, SubtitleBackgroundOpacity.withMark(black, 10))
        // A profile that only used Semi and Solid round-trips byte for byte.
        assertEquals(0x80000000L, SubtitleBackgroundOpacity.step(SubtitleBackgroundOpacity.step(0x80000000L, 1), -1))
        assertEquals(0xFF000000L, SubtitleBackgroundOpacity.step(SubtitleBackgroundOpacity.step(0xFF000000L, -1), 1))
    }

    @Test
    fun foreignAlphasNextToEveryMarkStepToTheNeighbouringMarks() {
        val marks = SubtitleBackgroundOpacity.marks
        for (a in 1..254) {
            if (a in marks) continue
            val up = SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(a), 1))
            val down = SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(a), -1))
            assertEquals(marks.first { it > a }, up, "alpha $a +")
            assertEquals(marks.last { it < a }, down, "alpha $a -")
            assertEquals(-1, SubtitleBackgroundOpacity.markIndex(argb(a)))
        }
        // Each mark's immediate neighbours, named.
        for (m in marks) {
            if (m > 0) {
                val below = m - 1
                assertEquals(m, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(below), 1)), "${below} +")
            }
            if (m < 255) {
                val above = m + 1
                assertEquals(m, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(above), -1)), "${above} -")
            }
        }
    }

    @Test
    fun namedForeignAlphas() {
        // 0x7F and 0x81 sit next to the 50 % mark.
        assertEquals(0x80, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x7F), 1)))
        assertEquals(0x66, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x7F), -1)))
        assertEquals(0x99, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x81), 1)))
        assertEquals(0x80, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x81), -1)))
        // 0x01 shows 1 %: "+" 10 %, "-" Off.
        assertEquals(1, SubtitleBackgroundOpacity.percent(argb(0x01)))
        assertEquals(0x1A, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x01), 1)))
        assertEquals(0x00, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0x01), -1)))
        // 0xFE: "+" 100 %, "-" 90 %.
        assertEquals(100, SubtitleBackgroundOpacity.percent(argb(0xFE)))
        assertEquals(0xFF, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0xFE), 1)))
        assertEquals(0xE6, SubtitleBackgroundOpacity.alpha(SubtitleBackgroundOpacity.step(argb(0xFE), -1)))
    }

    @Test
    fun upstreamFiftyFivePercent() {
        val c = 0x8C000000L
        assertEquals(55, SubtitleBackgroundOpacity.percent(c))
        assertEquals(60, SubtitleBackgroundOpacity.percent(SubtitleBackgroundOpacity.step(c, 1)))
        assertEquals(50, SubtitleBackgroundOpacity.percent(SubtitleBackgroundOpacity.step(c, -1)))
    }

    @Test
    fun offShowsZero() {
        assertEquals(0, SubtitleBackgroundOpacity.percent(black))
        assertTrue(SubtitleBackgroundOpacity.isOff(black))
        assertTrue(SubtitleBackgroundOpacity.isOff(0x00111827L))
        assertFalse(SubtitleBackgroundOpacity.isOff(0x01000000L))
    }

    @Test
    fun tintedRgbIsKeptEveryStep() {
        val rgb = 0x111827L
        var c = 0x00111827L
        c = SubtitleBackgroundOpacity.step(c, 1)
        assertEquals(0x1A111827L, c)
        c = SubtitleBackgroundOpacity.step(c, -1)
        assertEquals(0x00111827L, c)
        c = SubtitleBackgroundOpacity.step(c, 1)
        assertEquals(0x1A111827L, c)
        for (k in 0..10) {
            assertEquals(rgb, SubtitleBackgroundOpacity.withMark(0xB8111827L, k) and 0xFFFFFFL)
        }
        var walk = 0x00111827L
        repeat(10) {
            walk = SubtitleBackgroundOpacity.step(walk, 1)
            assertEquals(rgb, walk and 0xFFFFFFL)
        }
        repeat(10) {
            walk = SubtitleBackgroundOpacity.step(walk, -1)
            assertEquals(rgb, walk and 0xFFFFFFL)
        }
    }

    @Test
    fun withMarkClampsTheIndex() {
        assertEquals(0xFF000000L, SubtitleBackgroundOpacity.withMark(black, 11))
        assertEquals(0x00000000L, SubtitleBackgroundOpacity.withMark(0xFF000000L, -1))
    }

    @Test
    fun multiUnitDeltaStepsMarkByMark() {
        assertEquals(0x33000000L, SubtitleBackgroundOpacity.step(argb(0x01), 2))
        assertEquals(black, SubtitleBackgroundOpacity.step(argb(0x8C), -9))
        assertEquals(argb(0x8C), SubtitleBackgroundOpacity.step(argb(0x8C), 0))
    }

    // Signed ARGB: a 32-bit Int widened to Long (as a Swift Int32 -> Int64 bridge would) means the same colour.

    @Test
    fun signedOpaqueWhitePlusIsANoOpReturningTheInput() {
        val white = -1L
        assertEquals(255, SubtitleBackgroundOpacity.alpha(white))
        assertEquals(100, SubtitleBackgroundOpacity.percent(white))
        assertEquals(10, SubtitleBackgroundOpacity.markIndex(white))
        assertEquals(-1L, SubtitleBackgroundOpacity.step(white, 1))
        assertEquals(-1L, SubtitleBackgroundOpacity.withMark(white, 10))
        assertFalse(SubtitleBackgroundOpacity.canIncrease(white))
        assertTrue(SubtitleBackgroundOpacity.canDecrease(white))
    }

    @Test
    fun signedOpaqueWhiteMinusReturnsTheUnsignedForm() {
        assertEquals(0xE6FFFFFFL, SubtitleBackgroundOpacity.step(-1L, -1))
    }

    @Test
    fun signedSemiBlackShowsFiftyAndStepsDownWithRgbKept() {
        val semi = 0x80000000.toInt().toLong()
        assertTrue(semi < 0)
        assertEquals(50, SubtitleBackgroundOpacity.percent(semi))
        assertEquals(5, SubtitleBackgroundOpacity.markIndex(semi))
        assertEquals(0x66000000L, SubtitleBackgroundOpacity.step(semi, -1))
        assertEquals(semi, SubtitleBackgroundOpacity.withMark(semi, 5))
        assertEquals(0x99000000L, SubtitleBackgroundOpacity.step(semi, 1))
    }

    @Test
    fun signedTintedRoundTripKeepsRgb() {
        val tinted = 0xB3111827.toInt().toLong()
        assertTrue(tinted < 0)
        assertEquals(70, SubtitleBackgroundOpacity.percent(tinted))
        val down = SubtitleBackgroundOpacity.step(tinted, -1)
        assertEquals(0x99111827L, down)
        val up = SubtitleBackgroundOpacity.step(down, 1)
        assertEquals(0xB3111827L, up)
        assertEquals(tinted and 0xFFFFFFFFL, up)
        val off = SubtitleBackgroundOpacity.withMark(tinted, 0)
        assertEquals(0x00111827L, off)
        assertEquals(0x1A111827L, SubtitleBackgroundOpacity.step(off, 1))
    }

    @Test
    fun signedFullAlphaLimitAndUnsignedOffLimitReturnTheInput() {
        val full = 0xFF111827.toInt().toLong()
        assertEquals(full, SubtitleBackgroundOpacity.step(full, 1))
        assertFalse(SubtitleBackgroundOpacity.canIncrease(full))
        assertEquals(0x00111827L, SubtitleBackgroundOpacity.step(0x00111827L, -1))
    }
}
