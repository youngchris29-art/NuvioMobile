package com.nuvio.app.features.player

import kotlin.math.roundToInt

/*
 * Subtitle style rules shared by the Settings page and the in-player Style view (spec S5,
 * GitHub #37). Pure decisions only: nothing here reads or writes storage, and nothing calls these
 * yet (wave W1). User-visible text (percent labels, "Off", size names, status lines) is formatted
 * on the Swift side from the values returned here.
 */

/** The four named points on the size scale (Settings' old Size menu). */
enum class SubtitleNamedSize(val sp: Int) {
    SMALL(14),
    MEDIUM(18),
    LARGE(24),
    XLARGE(30),
}

/**
 * Subtitle size, stored as `subtitle_font_size_sp`: integers 12…40 sp in steps of 1, shown as a
 * percentage of Medium (18 sp). The band is the one all three players already clamp what they draw to.
 */
object SubtitleSizeScale {
    const val MIN_SP: Int = 12
    const val MAX_SP: Int = 40
    const val MEDIUM_SP: Int = 18

    /** Every selectable size, ascending (29 values). */
    val steps: List<Int> = (MIN_SP..MAX_SP).toList()

    /** `round(sp / 18 × 100)` for the given value, without clamping it. */
    fun percent(sp: Int): Int = (sp * 100.0 / MEDIUM_SP).roundToInt()

    /** The name for [sp] when it is one of the four named sizes, else null. */
    fun namedSize(sp: Int): SubtitleNamedSize? = SubtitleNamedSize.entries.firstOrNull { it.sp == sp }

    /** The size the players draw: [sp] clamped to 12…40. */
    fun effective(sp: Int): Int = sp.coerceIn(MIN_SP, MAX_SP)

    /** The percentage the control shows: that of the clamped effective value. */
    fun shownPercent(sp: Int): Int = percent(effective(sp))

    /** The name the control shows next to [shownPercent], or null. */
    fun shownNamedSize(sp: Int): SubtitleNamedSize? = namedSize(effective(sp))

    /**
     * One "+" (positive [delta]) or "−" (negative [delta]) press.
     * - Inside 12…40: `sp + delta`, clamped to 12…40.
     * - Above 40: "−" goes to 40, "+" changes nothing.
     * - Below 12: "+" goes to 12, "−" changes nothing.
     * A zero delta changes nothing.
     */
    fun step(sp: Int, delta: Int): Int = when {
        delta == 0 -> sp
        sp > MAX_SP -> if (delta < 0) MAX_SP else sp
        sp < MIN_SP -> if (delta > 0) MIN_SP else sp
        else -> (sp + delta).coerceIn(MIN_SP, MAX_SP)
    }

    /** True when "+" would change [sp]. */
    fun canIncrease(sp: Int): Boolean = step(sp, 1) != sp

    /** True when "−" would change [sp]. */
    fun canDecrease(sp: Int): Boolean = step(sp, -1) != sp
}

/**
 * Background opacity, stored as the alpha byte of `subtitle_background_color` (`0xAARRGGBB`).
 * Steps are Off and 10 % … 100 %, each a fixed alpha mark `round(k × 255 / 10)`. No step ever
 * changes the RGB bytes.
 *
 * ARGB inputs: alpha and RGB are read from the low 32 bits whatever the sign, so a signed 32-bit
 * value widened to Long (opaque white as `-1L`) means the same colour as its unsigned form
 * (`0xFFFFFFFFL`). When a step leaves the alpha unchanged the INPUT value is returned unchanged
 * (same number, sign included). When the alpha changes, the result is the non-negative unsigned
 * form `0x00000000L…0xFFFFFFFFL`, the form `subtitleColorFromStorage` parses `#AARRGGBB` into.
 */
object SubtitleBackgroundOpacity {
    const val MARK_COUNT: Int = 11

    /** Alpha marks for k = 0…10: 0, 26, 51, 77, 102, 128, 153, 179, 204, 230, 255. */
    val marks: List<Int> = (0 until MARK_COUNT).map { k -> (k * 255.0 / 10).roundToInt() }

    /** The alpha byte of [argb]. */
    fun alpha(argb: Long): Int = ((argb shr 24) and 0xFFL).toInt()

    /** The alpha of mark [k] (clamped to 0…10). */
    fun markAlpha(k: Int): Int = marks[k.coerceIn(0, MARK_COUNT - 1)]

    /** The mark index (0…10) whose alpha [argb] carries exactly, or -1 when it is between marks. */
    fun markIndex(argb: Long): Int = marks.indexOf(alpha(argb))

    /** True when the background is off (alpha 0). */
    fun isOff(argb: Long): Boolean = alpha(argb) == 0

    /** 0 when off (shown as "Off"), else `max(1, round(alpha × 100 / 255))`. */
    fun percent(argb: Long): Int {
        val a = alpha(argb)
        if (a == 0) return 0
        return maxOf(1, (a * 100.0 / 255).roundToInt())
    }

    /** [argb] with its alpha replaced by mark [k] (clamped to 0…10); RGB kept; [argb] itself when the alpha is already that mark. */
    fun withMark(argb: Long, k: Int): Long = withAlpha(argb, markAlpha(k))

    /**
     * One "+" (positive [delta]) or "−" (negative [delta]) press per unit of [delta]: "+" goes to the
     * smallest mark strictly above the stored alpha, "−" to the largest mark strictly below it.
     * At 255 "+" and at 0 "−" change nothing. RGB is kept.
     */
    fun step(argb: Long, delta: Int): Long {
        var a = alpha(argb)
        repeat(if (delta < 0) -delta else delta) {
            a = if (delta > 0) {
                marks.firstOrNull { it > a } ?: a
            } else {
                marks.lastOrNull { it < a } ?: a
            }
        }
        return withAlpha(argb, a)
    }

    /** True when "+" would change [argb]. */
    fun canIncrease(argb: Long): Boolean = step(argb, 1) != argb

    /** True when "−" would change [argb]. */
    fun canDecrease(argb: Long): Boolean = step(argb, -1) != argb

    /** [argb] itself when its alpha is already [a]; else the unsigned 32-bit form with alpha [a] and RGB kept. */
    private fun withAlpha(argb: Long, a: Int): Long =
        if (alpha(argb) == a) argb else (argb and 0x00FFFFFFL) or (a.toLong() shl 24)
}

/** One press on a style control, from the Settings page or the in-player Style view. */
sealed class SubtitleStyleEdit {
    /** Size "+" / "−" ([SubtitleSizeScale.step]). */
    data class SizeStep(val delta: Int) : SubtitleStyleEdit()

    /** A size picked from the list; clamped to 12…40. */
    data class SetSize(val sp: Int) : SubtitleStyleEdit()

    /** Background "+" / "−" ([SubtitleBackgroundOpacity.step]). */
    data class OpacityStep(val delta: Int) : SubtitleStyleEdit()

    /** A background mark picked from the list (0 = Off … 10 = 100 %); clamped to 0…10. */
    data class SetOpacityMark(val k: Int) : SubtitleStyleEdit()

    /** A text colour swatch: its full `0xAARRGGBB`. */
    data class SetTextColor(val argb: Long) : SubtitleStyleEdit()

    data class SetBold(val enabled: Boolean) : SubtitleStyleEdit()

    data class SetOutline(val enabled: Boolean) : SubtitleStyleEdit()

    /**
     * Bold flipped from the value stored when the press is applied (the in-player Style view's
     * switch). Not `SetBold(!shown)`: two presses before the view redraws would both name the same
     * value, so the second would be lost (S5 W3 B1 review r3 P2-2).
     */
    data object ToggleBold : SubtitleStyleEdit()

    /** Outline flipped from the value stored when the press is applied (see [ToggleBold]). */
    data object ToggleOutline : SubtitleStyleEdit()

    data class SetStripSdh(val enabled: Boolean) : SubtitleStyleEdit()

    /** Strip SDH flipped from the value stored when the press is applied (see [ToggleBold]). */
    data object ToggleStripSdh : SubtitleStyleEdit()

    /**
     * Reset to Default for the five controls (Text Color, Size, Background, Bold, Outline on/off).
     * Strip SDH, forced subtitles, preferred-only, outline colour and width, and bottom offset are kept.
     */
    data object ResetFive : SubtitleStyleEdit()

    /**
     * Reset to Default for Size, Text Color, Bold and Outline; Background is kept (S5-fix F2: the Apple
     * player when the Apple TV's caption style sets the background. The row is dimmed there, and the
     * stored value still applies on mpv and Aether). Everything [ResetFive] keeps is kept too.
     */
    data object ResetKeepingBackground : SubtitleStyleEdit()
}

/** Which reset the Style view's Reset to Default sends (S5-fix F2). Pure. */
object SubtitleStyleResetRule {
    /**
     * @param backgroundSetBySystem the Apple TV's caption style decides the background on the Apple
     *   player (the Background row shows "Set by Apple TV"); false on mpv and Aether.
     */
    fun edit(backgroundSetBySystem: Boolean): SubtitleStyleEdit =
        if (backgroundSetBySystem) SubtitleStyleEdit.ResetKeepingBackground else SubtitleStyleEdit.ResetFive
}

/**
 * The one pure reducer every style press goes through.
 *
 * Colours compare on their low 32 bits (see [SubtitleBackgroundOpacity]): an edit that names the
 * colour already stored, signed or unsigned, keeps the stored value; a changed colour is stored in
 * the unsigned form `0x00000000L…0xFFFFFFFFL`.
 */
object SubtitleStyleReducer {
    /** The style after [edit]; an edit that changes nothing returns [style] itself. */
    fun reduce(style: SubtitleStyleState, edit: SubtitleStyleEdit): SubtitleStyleState {
        val next = when (edit) {
            is SubtitleStyleEdit.SizeStep ->
                style.copy(fontSizeSp = SubtitleSizeScale.step(style.fontSizeSp, edit.delta))
            is SubtitleStyleEdit.SetSize ->
                style.copy(fontSizeSp = SubtitleSizeScale.effective(edit.sp))
            is SubtitleStyleEdit.OpacityStep ->
                style.copy(
                    backgroundColor = SubtitleColor(
                        SubtitleBackgroundOpacity.step(style.backgroundColor.argb, edit.delta),
                    ),
                )
            is SubtitleStyleEdit.SetOpacityMark ->
                style.copy(
                    backgroundColor = SubtitleColor(
                        SubtitleBackgroundOpacity.withMark(style.backgroundColor.argb, edit.k),
                    ),
                )
            is SubtitleStyleEdit.SetTextColor -> style.copy(textColor = keepOrUnsigned(style.textColor, edit.argb))
            is SubtitleStyleEdit.SetBold -> style.copy(bold = edit.enabled)
            is SubtitleStyleEdit.SetOutline -> style.copy(outlineEnabled = edit.enabled)
            SubtitleStyleEdit.ToggleBold -> style.copy(bold = !style.bold)
            SubtitleStyleEdit.ToggleOutline -> style.copy(outlineEnabled = !style.outlineEnabled)
            is SubtitleStyleEdit.SetStripSdh -> style.copy(stripSdh = edit.enabled)
            SubtitleStyleEdit.ToggleStripSdh -> style.copy(stripSdh = !style.stripSdh)
            SubtitleStyleEdit.ResetFive -> {
                val d = SubtitleStyleState.DEFAULT
                style.copy(
                    textColor = keepOrUnsigned(style.textColor, d.textColor.argb),
                    backgroundColor = keepOrUnsigned(style.backgroundColor, d.backgroundColor.argb),
                    bold = d.bold,
                    fontSizeSp = d.fontSizeSp,
                    outlineEnabled = d.outlineEnabled,
                )
            }
            SubtitleStyleEdit.ResetKeepingBackground -> {
                val d = SubtitleStyleState.DEFAULT
                style.copy(
                    textColor = keepOrUnsigned(style.textColor, d.textColor.argb),
                    bold = d.bold,
                    fontSizeSp = d.fontSizeSp,
                    outlineEnabled = d.outlineEnabled,
                )
            }
        }
        return if (next == style) style else next
    }

    /** [current] when [argb] is the same colour on the low 32 bits, else [argb] in unsigned 32-bit form. */
    private fun keepOrUnsigned(current: SubtitleColor, argb: Long): SubtitleColor {
        val low = argb and 0xFFFFFFFFL
        return if ((current.argb and 0xFFFFFFFFL) == low) current else SubtitleColor(low)
    }
}

/** The player drawing the subtitle. */
enum class SubtitlePlayer {
    MPV,
    AETHER,
    APPLE,
}

/** What the selected subtitle track is, as far as styling goes. UNKNOWN is treated as TEXT. */
enum class SubtitleTrackKind {
    /** Subtitles are off (named OFF, not NONE, so Swift does not see an `.none` that clashes with Optional). */
    OFF,
    TEXT,
    ASS,
    IMAGE,
    UNKNOWN,
}

/** Which status line the Style view shows; the Swift side owns the text. */
enum class SubtitleStyleStatus {
    /** "Changes show now and are saved to this profile." (Aether) */
    SHOWS_NOW,

    /** "Changes show on the next subtitle line and are saved to this profile." (mpv, the Apple player) */
    NEXT_LINE,

    /** "No subtitle is on. Changes apply when you pick one." */
    NO_SUBTITLE,

    /** "This subtitle is a picture (%@), so style settings can't change it." */
    PICTURE,

    /** "Styled subtitles (ASS) keep their own colours and outline. Size changes their scale on this Apple TV." */
    ASS_SIZE_ONLY,

    /** "Styled subtitles (ASS) keep their own look. Style applies to plain text subtitles." */
    ASS_KEEPS_LOOK,
}

/** Which Style view controls are enabled, and the status line, for one player and track kind. */
data class SubtitleStyleCapability(
    val sizeEnabled: Boolean,
    val backgroundEnabled: Boolean,
    val textColorEnabled: Boolean,
    val boldEnabled: Boolean,
    val outlineEnabled: Boolean,
    val resetEnabled: Boolean,
    /** True when Size edits the device-wide Styled Subtitle Size (ASS) instead of the profile's size. */
    val sizeEditsAssSize: Boolean,
    val status: SubtitleStyleStatus,
) {
    /** True when every control is disabled. */
    val allDisabled: Boolean
        get() = !sizeEnabled && !backgroundEnabled && !textColorEnabled && !boldEnabled &&
            !outlineEnabled && !resetEnabled
}

object SubtitleStyleCapabilityRule {
    /**
     * The track kind for an engine codec name: null or blank → UNKNOWN; every picture codec in
     * [SubtitleBitmapCodecs] → IMAGE (not through the badge table, review r1 P2-1); `ass`/`ssa` → ASS;
     * anything else → TEXT.
     */
    fun kindForCodec(codec: String?): SubtitleTrackKind {
        if (codec.isNullOrBlank()) return SubtitleTrackKind.UNKNOWN
        if (SubtitleBitmapCodecs.isBitmap(codec)) return SubtitleTrackKind.IMAGE
        return when (codec.trim().lowercase()) {
            "ass", "ssa" -> SubtitleTrackKind.ASS
            else -> SubtitleTrackKind.TEXT
        }
    }

    /**
     * @param player the player whose Style view is open.
     * @param kind the selected subtitle track's kind (UNKNOWN is treated as TEXT).
     * @param routedToMpv for AETHER only: the file was handed to mpv ("Keep styled subtitles on mpv");
     *   it then follows the MPV rules. Ignored for the other players.
     * @param assSizeAvailable wave W5 (Styled Subtitle Size) is built and on.
     */
    fun resolve(
        player: SubtitlePlayer,
        kind: SubtitleTrackKind,
        routedToMpv: Boolean,
        assSizeAvailable: Boolean,
    ): SubtitleStyleCapability {
        val k = if (kind == SubtitleTrackKind.UNKNOWN) SubtitleTrackKind.TEXT else kind
        val engine = if (player == SubtitlePlayer.AETHER && routedToMpv) SubtitlePlayer.MPV else player
        return when (engine) {
            // Only text tracks are listed on the Apple player; every control applies. AVKit applies a
            // changed style from the next cue on, never to the cue on screen (S5-fix F2, C3).
            SubtitlePlayer.APPLE -> all(SubtitleStyleStatus.NEXT_LINE)
            SubtitlePlayer.AETHER -> when (k) {
                SubtitleTrackKind.OFF -> all(SubtitleStyleStatus.NO_SUBTITLE)
                SubtitleTrackKind.IMAGE -> none(SubtitleStyleStatus.PICTURE)
                // ASS on Aether's overlay is drawn as plain text, so it follows the style.
                else -> all(SubtitleStyleStatus.SHOWS_NOW)
            }
            SubtitlePlayer.MPV -> when (k) {
                SubtitleTrackKind.OFF -> all(SubtitleStyleStatus.NO_SUBTITLE)
                SubtitleTrackKind.IMAGE -> none(SubtitleStyleStatus.PICTURE)
                SubtitleTrackKind.ASS ->
                    if (assSizeAvailable) {
                        SubtitleStyleCapability(
                            sizeEnabled = true,
                            backgroundEnabled = false,
                            textColorEnabled = false,
                            boldEnabled = false,
                            outlineEnabled = false,
                            resetEnabled = false,
                            sizeEditsAssSize = true,
                            status = SubtitleStyleStatus.ASS_SIZE_ONLY,
                        )
                    } else {
                        none(SubtitleStyleStatus.ASS_KEEPS_LOOK)
                    }
                else -> all(SubtitleStyleStatus.NEXT_LINE)
            }
        }
    }

    private fun all(status: SubtitleStyleStatus) = SubtitleStyleCapability(
        sizeEnabled = true,
        backgroundEnabled = true,
        textColorEnabled = true,
        boldEnabled = true,
        outlineEnabled = true,
        resetEnabled = true,
        sizeEditsAssSize = false,
        status = status,
    )

    private fun none(status: SubtitleStyleStatus) = SubtitleStyleCapability(
        sizeEnabled = false,
        backgroundEnabled = false,
        textColorEnabled = false,
        boldEnabled = false,
        outlineEnabled = false,
        resetEnabled = false,
        sizeEditsAssSize = false,
        status = status,
    )
}
