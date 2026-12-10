package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec S5 sections 2.4, 3.1, 3.2, 5 and 7: enabled controls and the status line per player and track kind. */
class SubtitleStyleCapabilityTest {
    private fun resolve(
        player: SubtitlePlayer,
        kind: SubtitleTrackKind,
        routedToMpv: Boolean = false,
        assSizeAvailable: Boolean = false,
    ) = SubtitleStyleCapabilityRule.resolve(player, kind, routedToMpv, assSizeAvailable)

    private fun assertAllEnabled(c: SubtitleStyleCapability, status: SubtitleStyleStatus, why: String) {
        assertTrue(c.sizeEnabled, why)
        assertTrue(c.backgroundEnabled, why)
        assertTrue(c.textColorEnabled, why)
        assertTrue(c.boldEnabled, why)
        assertTrue(c.outlineEnabled, why)
        assertTrue(c.resetEnabled, why)
        assertFalse(c.sizeEditsAssSize, why)
        assertFalse(c.allDisabled, why)
        assertEquals(status, c.status, why)
    }

    private fun assertAllDisabled(c: SubtitleStyleCapability, status: SubtitleStyleStatus, why: String) {
        assertTrue(c.allDisabled, why)
        assertFalse(c.sizeEditsAssSize, why)
        assertEquals(status, c.status, why)
    }

    private fun assertAssSizeOnly(c: SubtitleStyleCapability, why: String) {
        assertTrue(c.sizeEnabled, why)
        assertTrue(c.sizeEditsAssSize, why)
        assertFalse(c.backgroundEnabled, why)
        assertFalse(c.textColorEnabled, why)
        assertFalse(c.boldEnabled, why)
        assertFalse(c.outlineEnabled, why)
        assertFalse(c.resetEnabled, why)
        assertEquals(SubtitleStyleStatus.ASS_SIZE_ONLY, c.status, why)
    }

    private val w5Variants = listOf(false, true)

    // mpv

    @Test
    fun mpvTextIsAllEnabledWithTheNextLineStatus() {
        for (w5 in w5Variants) {
            assertAllEnabled(resolve(SubtitlePlayer.MPV, SubtitleTrackKind.TEXT, assSizeAvailable = w5), SubtitleStyleStatus.NEXT_LINE, "w5 $w5")
        }
    }

    @Test
    fun mpvUnknownIsTreatedAsText() {
        for (w5 in w5Variants) {
            assertEquals(
                resolve(SubtitlePlayer.MPV, SubtitleTrackKind.TEXT, assSizeAvailable = w5),
                resolve(SubtitlePlayer.MPV, SubtitleTrackKind.UNKNOWN, assSizeAvailable = w5),
            )
        }
    }

    @Test
    fun mpvOffIsAllEnabledWithTheNoSubtitleStatus() {
        for (w5 in w5Variants) {
            assertAllEnabled(resolve(SubtitlePlayer.MPV, SubtitleTrackKind.OFF, assSizeAvailable = w5), SubtitleStyleStatus.NO_SUBTITLE, "w5 $w5")
        }
    }

    @Test
    fun mpvImageIsAllDisabledWithThePictureStatus() {
        for (w5 in w5Variants) {
            assertAllDisabled(resolve(SubtitlePlayer.MPV, SubtitleTrackKind.IMAGE, assSizeAvailable = w5), SubtitleStyleStatus.PICTURE, "w5 $w5")
        }
    }

    @Test
    fun mpvAssWithoutW5IsAllDisabled() {
        assertAllDisabled(resolve(SubtitlePlayer.MPV, SubtitleTrackKind.ASS), SubtitleStyleStatus.ASS_KEEPS_LOOK, "w5 off")
    }

    @Test
    fun mpvAssWithW5EnablesOnlySizeAndItEditsTheAssSize() {
        assertAssSizeOnly(resolve(SubtitlePlayer.MPV, SubtitleTrackKind.ASS, assSizeAvailable = true), "w5 on")
    }

    // Aether overlay

    @Test
    fun aetherTextIsAllEnabledAndShowsNow() {
        for (w5 in w5Variants) {
            assertAllEnabled(resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.TEXT, assSizeAvailable = w5), SubtitleStyleStatus.SHOWS_NOW, "w5 $w5")
            assertAllEnabled(resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.UNKNOWN, assSizeAvailable = w5), SubtitleStyleStatus.SHOWS_NOW, "unknown w5 $w5")
        }
    }

    @Test
    fun aetherAssOnTheOverlayIsAllEnabled() {
        for (w5 in w5Variants) {
            assertAllEnabled(resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.ASS, assSizeAvailable = w5), SubtitleStyleStatus.SHOWS_NOW, "w5 $w5")
        }
    }

    @Test
    fun aetherOffIsAllEnabledWithTheNoSubtitleStatus() {
        for (w5 in w5Variants) {
            assertAllEnabled(resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.OFF, assSizeAvailable = w5), SubtitleStyleStatus.NO_SUBTITLE, "w5 $w5")
        }
    }

    @Test
    fun aetherImageIsAllDisabledWithThePictureStatus() {
        for (w5 in w5Variants) {
            assertAllDisabled(resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.IMAGE, assSizeAvailable = w5), SubtitleStyleStatus.PICTURE, "w5 $w5")
        }
    }

    // Aether file routed to mpv follows mpv

    @Test
    fun aetherFileRoutedToMpvFollowsMpvForEveryKind() {
        for (w5 in w5Variants) {
            for (kind in SubtitleTrackKind.entries) {
                assertEquals(
                    resolve(SubtitlePlayer.MPV, kind, assSizeAvailable = w5),
                    resolve(SubtitlePlayer.AETHER, kind, routedToMpv = true, assSizeAvailable = w5),
                    "$kind w5 $w5",
                )
            }
        }
        assertAllDisabled(
            resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.ASS, routedToMpv = true),
            SubtitleStyleStatus.ASS_KEEPS_LOOK,
            "routed ASS w5 off",
        )
        assertAssSizeOnly(
            resolve(SubtitlePlayer.AETHER, SubtitleTrackKind.ASS, routedToMpv = true, assSizeAvailable = true),
            "routed ASS w5 on",
        )
    }

    @Test
    fun routedFlagIsIgnoredForMpvAndApple() {
        for (w5 in w5Variants) {
            for (kind in SubtitleTrackKind.entries) {
                assertEquals(
                    resolve(SubtitlePlayer.MPV, kind, assSizeAvailable = w5),
                    resolve(SubtitlePlayer.MPV, kind, routedToMpv = true, assSizeAvailable = w5),
                )
                assertEquals(
                    resolve(SubtitlePlayer.APPLE, kind, assSizeAvailable = w5),
                    resolve(SubtitlePlayer.APPLE, kind, routedToMpv = true, assSizeAvailable = w5),
                )
            }
        }
    }

    // Apple player

    @Test
    fun applePlayerIsAlwaysAllEnabledAndShowsOnTheNextLine() {
        // S5-fix F2 (C3): AVKit applies a changed style from the next cue on.
        for (w5 in w5Variants) {
            for (kind in SubtitleTrackKind.entries) {
                assertAllEnabled(resolve(SubtitlePlayer.APPLE, kind, assSizeAvailable = w5), SubtitleStyleStatus.NEXT_LINE, "$kind w5 $w5")
            }
        }
    }

    // W5 changes only the mpv ASS cell

    @Test
    fun w5ChangesOnlyTheMpvAssCells() {
        for (player in SubtitlePlayer.entries) {
            for (routed in listOf(false, true)) {
                for (kind in SubtitleTrackKind.entries) {
                    val off = resolve(player, kind, routed, assSizeAvailable = false)
                    val on = resolve(player, kind, routed, assSizeAvailable = true)
                    val onMpv = player == SubtitlePlayer.MPV || (player == SubtitlePlayer.AETHER && routed)
                    if (onMpv && kind == SubtitleTrackKind.ASS) {
                        assertTrue(off != on, "$player routed $routed $kind")
                    } else {
                        assertEquals(off, on, "$player routed $routed $kind")
                    }
                }
            }
        }
    }

    // Codec to kind

    @Test
    fun kindForCodec() {
        assertEquals(SubtitleTrackKind.ASS, SubtitleStyleCapabilityRule.kindForCodec("ass"))
        assertEquals(SubtitleTrackKind.ASS, SubtitleStyleCapabilityRule.kindForCodec("SSA"))
        for (codec in listOf("hdmv_pgs_subtitle", "pgssub", "dvd_subtitle", "dvdsub", "dvb_subtitle", "dvbsub")) {
            assertEquals(SubtitleTrackKind.IMAGE, SubtitleStyleCapabilityRule.kindForCodec(codec), codec)
        }
        assertEquals(SubtitleTrackKind.TEXT, SubtitleStyleCapabilityRule.kindForCodec("subrip"))
        assertEquals(SubtitleTrackKind.TEXT, SubtitleStyleCapabilityRule.kindForCodec("webvtt"))
        assertEquals(SubtitleTrackKind.UNKNOWN, SubtitleStyleCapabilityRule.kindForCodec(""))
        assertEquals(SubtitleTrackKind.UNKNOWN, SubtitleStyleCapabilityRule.kindForCodec("  "))
        assertEquals(SubtitleTrackKind.UNKNOWN, SubtitleStyleCapabilityRule.kindForCodec(null))
    }

    // Stage review r1 P2-1: picture codecs are classified on their own, not through the badge table.

    /** Every picture codec id the engines can report, with case and space variants. */
    private val pictureCodecs = listOf(
        "hdmv_pgs_subtitle", "pgssub", "dvd_subtitle", "dvdsub", "dvb_subtitle", "dvbsub", "xsub", "dvb_teletext",
    )

    @Test
    fun everyPictureCodecIsImageThroughToTheStyleCapability() {
        for (raw in pictureCodecs) {
            for (codec in listOf(raw, raw.uppercase(), " $raw ")) {
                assertEquals(SubtitleTrackKind.IMAGE, SubtitleStyleCapabilityRule.kindForCodec(codec), codec)
                val kind = SubtitleStyleCapabilityRule.kindForCodec(codec)
                for (assSize in listOf(false, true)) {
                    assertAllDisabled(resolve(SubtitlePlayer.MPV, kind, assSizeAvailable = assSize),
                        SubtitleStyleStatus.PICTURE, "mpv $codec")
                    assertAllDisabled(resolve(SubtitlePlayer.AETHER, kind, assSizeAvailable = assSize),
                        SubtitleStyleStatus.PICTURE, "aether $codec")
                    assertAllDisabled(resolve(SubtitlePlayer.AETHER, kind, routedToMpv = true, assSizeAvailable = assSize),
                        SubtitleStyleStatus.PICTURE, "aether routed $codec")
                }
            }
        }
    }

    @Test
    fun xsubIsAPictureNotText() {
        assertEquals(SubtitleTrackKind.IMAGE, SubtitleStyleCapabilityRule.kindForCodec("xsub"))
        assertAllDisabled(resolve(SubtitlePlayer.MPV, SubtitleStyleCapabilityRule.kindForCodec("xsub")),
            SubtitleStyleStatus.PICTURE, "mpv xsub")
    }

    @Test
    fun unknownAndEmptyCodecsFollowTheTextRules() {
        for (codec in listOf("some_future_sub", "eia_608", "arib_caption", "mov_text", "ttml")) {
            val kind = SubtitleStyleCapabilityRule.kindForCodec(codec)
            assertEquals(SubtitleTrackKind.TEXT, kind, codec)
            for (player in SubtitlePlayer.entries) {
                assertEquals(resolve(player, SubtitleTrackKind.TEXT), resolve(player, kind), "$player $codec")
            }
        }
        for (codec in listOf(null, "", "   ")) {
            val kind = SubtitleStyleCapabilityRule.kindForCodec(codec)
            assertEquals(SubtitleTrackKind.UNKNOWN, kind, "<$codec>")
            for (player in SubtitlePlayer.entries) {
                assertEquals(resolve(player, SubtitleTrackKind.TEXT), resolve(player, kind), "$player <$codec>")
            }
        }
    }

    @Test
    fun theBadgeTableAndThePictureClassifierCannotDrift() {
        val pictureBadges = setOf(SubtitleFormatBadge.PGS, SubtitleFormatBadge.VOBSUB, SubtitleFormatBadge.DVB)
        // Every badge is either the one text badge or a picture family; a new badge must be placed here.
        assertEquals(SubtitleFormatBadge.entries.toSet(), pictureBadges + SubtitleFormatBadge.ASS)
        for ((codec, badge) in subtitleFormatBadgeCodecTable) {
            if (badge in pictureBadges) {
                assertTrue(SubtitleBitmapCodecs.isBitmap(codec), "badge table codec $codec ($badge) is not classified as a picture")
                assertEquals(SubtitleTrackKind.IMAGE, SubtitleStyleCapabilityRule.kindForCodec(codec), codec)
            } else {
                assertFalse(SubtitleBitmapCodecs.isBitmap(codec), "$codec ($badge) is classified as a picture")
            }
        }
        for (badge in pictureBadges) {
            assertTrue(subtitleFormatBadgeCodecTable.any { it.value == badge && SubtitleBitmapCodecs.isBitmap(it.key) }, "$badge")
        }
    }
}
