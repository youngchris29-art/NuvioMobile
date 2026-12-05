package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Spec S5 sections 6.1 and 7: the one reducer every style press goes through. */
class SubtitleStyleReducerTest {
    /** A style with every field away from its default. */
    private val custom = SubtitleStyleState(
        textColor = SubtitleColor(0xFFFFFF00),
        backgroundColor = SubtitleColor(0x8C111827),
        outlineColor = SubtitleColor(0xFF00FF00),
        outlineEnabled = false,
        outlineWidth = 4,
        bold = true,
        fontSizeSp = 24,
        bottomOffset = 35,
        stripSdh = true,
        useForcedSubtitles = true,
        showOnlyPreferredLanguages = true,
    )

    private fun reduce(style: SubtitleStyleState, edit: SubtitleStyleEdit) =
        SubtitleStyleReducer.reduce(style, edit)

    @Test
    fun sizeStep() {
        assertEquals(custom.copy(fontSizeSp = 25), reduce(custom, SubtitleStyleEdit.SizeStep(1)))
        assertEquals(custom.copy(fontSizeSp = 23), reduce(custom, SubtitleStyleEdit.SizeStep(-1)))
    }

    @Test
    fun sizeStepFollowsTheOutOfRangeRules() {
        val low = custom.copy(fontSizeSp = 6)
        val high = custom.copy(fontSizeSp = 60)
        assertEquals(12, reduce(low, SubtitleStyleEdit.SizeStep(1)).fontSizeSp)
        assertEquals(40, reduce(high, SubtitleStyleEdit.SizeStep(-1)).fontSizeSp)
        assertSame(low, reduce(low, SubtitleStyleEdit.SizeStep(-1)))
        assertSame(high, reduce(high, SubtitleStyleEdit.SizeStep(1)))
    }

    @Test
    fun sizeLimitsReturnAnEqualState() {
        val min = custom.copy(fontSizeSp = 12)
        val max = custom.copy(fontSizeSp = 40)
        assertSame(min, reduce(min, SubtitleStyleEdit.SizeStep(-1)))
        assertSame(max, reduce(max, SubtitleStyleEdit.SizeStep(1)))
    }

    @Test
    fun setSize() {
        assertEquals(custom.copy(fontSizeSp = 20), reduce(custom, SubtitleStyleEdit.SetSize(20)))
        assertEquals(12, reduce(custom, SubtitleStyleEdit.SetSize(6)).fontSizeSp)
        assertEquals(40, reduce(custom, SubtitleStyleEdit.SetSize(60)).fontSizeSp)
        assertSame(custom, reduce(custom, SubtitleStyleEdit.SetSize(24)))
    }

    @Test
    fun opacityStepKeepsRgb() {
        assertEquals(
            custom.copy(backgroundColor = SubtitleColor(0x99111827)),
            reduce(custom, SubtitleStyleEdit.OpacityStep(1)),
        )
        assertEquals(
            custom.copy(backgroundColor = SubtitleColor(0x80111827)),
            reduce(custom, SubtitleStyleEdit.OpacityStep(-1)),
        )
    }

    @Test
    fun opacityLimitsReturnAnEqualState() {
        val off = custom.copy(backgroundColor = SubtitleColor(0x00111827))
        val full = custom.copy(backgroundColor = SubtitleColor(0xFF111827))
        assertSame(off, reduce(off, SubtitleStyleEdit.OpacityStep(-1)))
        assertSame(full, reduce(full, SubtitleStyleEdit.OpacityStep(1)))
    }

    @Test
    fun setOpacityMark() {
        assertEquals(
            custom.copy(backgroundColor = SubtitleColor(0x33111827)),
            reduce(custom, SubtitleStyleEdit.SetOpacityMark(2)),
        )
        assertEquals(
            custom.copy(backgroundColor = SubtitleColor(0x00111827)),
            reduce(custom, SubtitleStyleEdit.SetOpacityMark(0)),
        )
        val semi = custom.copy(backgroundColor = SubtitleColor(0x80000000))
        assertSame(semi, reduce(semi, SubtitleStyleEdit.SetOpacityMark(5)))
    }

    @Test
    fun setTextColorWritesTheFullArgb() {
        assertEquals(
            custom.copy(textColor = SubtitleColor(0xFF00FFFF)),
            reduce(custom, SubtitleStyleEdit.SetTextColor(0xFF00FFFF)),
        )
        assertSame(custom, reduce(custom, SubtitleStyleEdit.SetTextColor(0xFFFFFF00)))
    }

    @Test
    fun setBold() {
        assertEquals(custom.copy(bold = false), reduce(custom, SubtitleStyleEdit.SetBold(false)))
        assertSame(custom, reduce(custom, SubtitleStyleEdit.SetBold(true)))
    }

    @Test
    fun setOutline() {
        assertEquals(custom.copy(outlineEnabled = true), reduce(custom, SubtitleStyleEdit.SetOutline(true)))
        assertSame(custom, reduce(custom, SubtitleStyleEdit.SetOutline(false)))
    }

    @Test
    fun toggleBoldFlipsTheValueItIsAppliedTo() {
        assertEquals(custom.copy(bold = false), reduce(custom, SubtitleStyleEdit.ToggleBold))
        val off = custom.copy(bold = false)
        assertEquals(custom, reduce(off, SubtitleStyleEdit.ToggleBold))
    }

    @Test
    fun toggleOutlineFlipsTheValueItIsAppliedTo() {
        assertEquals(custom.copy(outlineEnabled = true), reduce(custom, SubtitleStyleEdit.ToggleOutline))
        val on = custom.copy(outlineEnabled = true)
        assertEquals(custom, reduce(on, SubtitleStyleEdit.ToggleOutline))
    }

    /** Review r3 P2-2: two presses applied one after the other restore the original value. */
    @Test
    fun twoTogglesInARowRestoreTheOriginal() {
        for (start in listOf(custom, SubtitleStyleState.DEFAULT)) {
            assertEquals(start, reduce(reduce(start, SubtitleStyleEdit.ToggleBold), SubtitleStyleEdit.ToggleBold))
            assertEquals(start, reduce(reduce(start, SubtitleStyleEdit.ToggleOutline), SubtitleStyleEdit.ToggleOutline))
        }
    }

    @Test
    fun togglesTouchOnlyTheirOwnField() {
        assertEquals(custom.copy(bold = !custom.bold), reduce(custom, SubtitleStyleEdit.ToggleBold))
        assertEquals(custom.copy(outlineEnabled = !custom.outlineEnabled), reduce(custom, SubtitleStyleEdit.ToggleOutline))
    }

    @Test
    fun setStripSdh() {
        assertEquals(custom.copy(stripSdh = false), reduce(custom, SubtitleStyleEdit.SetStripSdh(false)))
        assertSame(custom, reduce(custom, SubtitleStyleEdit.SetStripSdh(true)))
    }

    /** The Settings page's Strip SDH switch: a flip of the stored value, two in a row restore it. */
    @Test
    fun toggleStripSdhFlipsOnlyItsOwnField() {
        for (start in listOf(custom, custom.copy(stripSdh = !custom.stripSdh), SubtitleStyleState.DEFAULT)) {
            assertEquals(start.copy(stripSdh = !start.stripSdh), reduce(start, SubtitleStyleEdit.ToggleStripSdh))
            assertEquals(start, reduce(reduce(start, SubtitleStyleEdit.ToggleStripSdh), SubtitleStyleEdit.ToggleStripSdh))
        }
    }

    @Test
    fun resetFiveResetsTheFiveControls() {
        val reset = reduce(custom, SubtitleStyleEdit.ResetFive)
        val d = SubtitleStyleState.DEFAULT
        assertEquals(d.textColor, reset.textColor)
        assertEquals(d.backgroundColor, reset.backgroundColor)
        assertEquals(d.bold, reset.bold)
        assertEquals(d.fontSizeSp, reset.fontSizeSp)
        assertEquals(d.outlineEnabled, reset.outlineEnabled)
    }

    @Test
    fun resetFiveKeepsTheOtherSixFields() {
        val reset = reduce(custom, SubtitleStyleEdit.ResetFive)
        assertEquals(custom.stripSdh, reset.stripSdh)
        assertEquals(custom.useForcedSubtitles, reset.useForcedSubtitles)
        assertEquals(custom.showOnlyPreferredLanguages, reset.showOnlyPreferredLanguages)
        assertEquals(custom.outlineColor, reset.outlineColor)
        assertEquals(custom.outlineWidth, reset.outlineWidth)
        assertEquals(custom.bottomOffset, reset.bottomOffset)
    }

    @Test
    fun resetFiveOnTheDefaultsReturnsAnEqualState() {
        val d = SubtitleStyleState.DEFAULT
        assertSame(d, reduce(d, SubtitleStyleEdit.ResetFive))
    }

    // Signed ARGB inputs (a 32-bit Int widened to Long).

    @Test
    fun signedBackgroundAtFullReturnsTheSameInstanceOnPlus() {
        val full = SubtitleStyleState.DEFAULT.copy(backgroundColor = SubtitleColor(-1L))
        assertSame(full, reduce(full, SubtitleStyleEdit.OpacityStep(1)))
        assertSame(full, reduce(full, SubtitleStyleEdit.SetOpacityMark(10)))
    }

    @Test
    fun signedBackgroundAtOffReturnsTheSameInstanceOnMinus() {
        // Off with a signed tint cannot be negative (alpha 0), so the low limit uses a signed-widened RGB.
        val off = SubtitleStyleState.DEFAULT.copy(backgroundColor = SubtitleColor(0x00111827))
        assertSame(off, reduce(off, SubtitleStyleEdit.OpacityStep(-1)))
        assertSame(off, reduce(off, SubtitleStyleEdit.SetOpacityMark(0)))
    }

    @Test
    fun signedBackgroundStepStoresTheUnsignedForm() {
        val semi = SubtitleStyleState.DEFAULT.copy(backgroundColor = SubtitleColor(0x80000000.toInt().toLong()))
        assertEquals(SubtitleColor(0x66000000L), reduce(semi, SubtitleStyleEdit.OpacityStep(-1)).backgroundColor)
    }

    @Test
    fun signedTextColorNamingTheStoredColourIsANoOp() {
        val white = SubtitleStyleState.DEFAULT
        assertEquals(0xFFFFFFFFL, white.textColor.argb)
        assertSame(white, reduce(white, SubtitleStyleEdit.SetTextColor(-1L)))
        val signedWhite = white.copy(textColor = SubtitleColor(-1L))
        assertSame(signedWhite, reduce(signedWhite, SubtitleStyleEdit.SetTextColor(0xFFFFFFFFL)))
    }

    @Test
    fun signedTextColorChangeStoresTheUnsignedForm() {
        val yellow = 0xFFFFFF00.toInt().toLong()
        assertEquals(SubtitleColor(0xFFFFFF00L), reduce(SubtitleStyleState.DEFAULT, SubtitleStyleEdit.SetTextColor(yellow)).textColor)
    }

    @Test
    fun resetFiveKeepsASignedStoredDefaultTextColor() {
        val signedWhite = SubtitleStyleState.DEFAULT.copy(textColor = SubtitleColor(-1L))
        assertSame(signedWhite, reduce(signedWhite, SubtitleStyleEdit.ResetFive))
    }
}
