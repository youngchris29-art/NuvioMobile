package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Spec S5 section 7: the subtitle format badge (upstream `6c7386681`). */
class SubtitleFormatBadgeTest {
    @Test
    fun badgeLabelsAreVerbatim() {
        assertEquals("ASS", SubtitleFormatBadge.ASS.label)
        assertEquals("PGS", SubtitleFormatBadge.PGS.label)
        assertEquals("VobSub", SubtitleFormatBadge.VOBSUB.label)
        assertEquals("DVB", SubtitleFormatBadge.DVB.label)
    }

    @Test
    fun upstreamCodecTable() {
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForCodec("ass"))
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForCodec("ssa"))
        assertEquals(SubtitleFormatBadge.PGS, subtitleFormatBadgeForCodec("hdmv_pgs_subtitle"))
        assertEquals(SubtitleFormatBadge.PGS, subtitleFormatBadgeForCodec("pgssub"))
        assertEquals(SubtitleFormatBadge.VOBSUB, subtitleFormatBadgeForCodec("dvd_subtitle"))
        assertEquals(SubtitleFormatBadge.VOBSUB, subtitleFormatBadgeForCodec("dvdsub"))
        assertEquals(SubtitleFormatBadge.DVB, subtitleFormatBadgeForCodec("dvb_subtitle"))
        assertEquals(SubtitleFormatBadge.DVB, subtitleFormatBadgeForCodec("dvbsub"))
    }

    @Test
    fun codecIgnoresCaseAndSurroundingSpace() {
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForCodec(" ASS "))
        assertEquals(SubtitleFormatBadge.PGS, subtitleFormatBadgeForCodec("HDMV_PGS_SUBTITLE"))
        assertEquals(SubtitleFormatBadge.VOBSUB, subtitleFormatBadgeForCodec("DvdSub"))
    }

    @Test
    fun plainTextAndUnknownCodecsHaveNoBadge() {
        assertNull(subtitleFormatBadgeForCodec("subrip"))
        assertNull(subtitleFormatBadgeForCodec("webvtt"))
        assertNull(subtitleFormatBadgeForCodec("mov_text"))
        assertNull(subtitleFormatBadgeForCodec(""))
        assertNull(subtitleFormatBadgeForCodec(null))
    }

    @Test
    fun addonUrlPathsEndingInAssOrSsa() {
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/subs/ep1.ass"))
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/subs/ep1.ssa"))
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/subs/ep1.srt"))
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/subs/ep1.vtt"))
        assertNull(subtitleFormatBadgeForAddonUrl(""))
        assertNull(subtitleFormatBadgeForAddonUrl(null))
    }

    @Test
    fun addonUrlQueryStringsAndFragmentsAreIgnored() {
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/ep1.ass?token=abc&x=1"))
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/ep1.ssa#t=10"))
        // A trailing slash means the path does not end in the extension.
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/ep1.ass/"))
        assertNull(subtitleFormatBadgeForAddonUrl("https://example.com/subtitles.ass/"))
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/ep1.ass/?x=1"))
        // The extension only in the query does not count.
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/download?file=ep1.ass"))
        assertNull(subtitleFormatBadgeForAddonUrl("https://a.example/ep1.srt?fmt=.ass"))
    }

    @Test
    fun addonUrlUpperCase() {
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/EP1.ASS"))
        assertEquals(SubtitleFormatBadge.ASS, subtitleFormatBadgeForAddonUrl("https://a.example/Ep1.Ssa?Q=1"))
    }

    @Test
    fun addonSubtitleBadgeIsDerivedAndOutsideEquality() {
        val ass = AddonSubtitle(id = "1", url = "https://a.example/ep1.ASS?x=1", language = "en", display = "English")
        val srt = ass.copy(url = "https://a.example/ep1.srt")
        assertEquals(SubtitleFormatBadge.ASS, ass.formatBadge)
        assertNull(srt.formatBadge)
        assertEquals(
            AddonSubtitle(id = "1", url = "https://a.example/ep1.ASS?x=1", language = "en", display = "English"),
            ass,
        )
    }

    @Test
    fun addonBadgeReadsTheExtensionFromThePathOnly() {
        val ass = SubtitleFormatBadge.ASS
        val cases = listOf(
            "http://subs.ass?token=x" to null,
            "http://subs.ass" to null,
            "http://subs.ass/" to null,
            "https://h/a/b.ass" to ass,
            "https://h/a/b.ASS?x=1#f" to ass,
            "https://h/a/b.ssa" to ass,
            "https://h/a/b.ass/" to null,
            "https://h/a.ass/b.srt" to null,
            "https://h:8080/b.ass" to ass,
            "https://user:p@h/b.ass" to ass,
            "https://h/b.srt?file=x.ass" to null,
            "https://h/b.srt#x.ass" to null,
            "file.ass" to ass,
            "dir/file.ass?x" to ass,
            "" to null,
            "https://h" to null,
        )
        for ((url, expected) in cases) {
            assertEquals(expected, subtitleFormatBadgeForAddonUrl(url), url)
        }
        assertNull(subtitleFormatBadgeForAddonUrl(null))
    }

    @Test
    fun urlPathIsolatesThePath() {
        assertEquals("/a/b.ass", subtitleUrlPath("https://h/a/b.ass?x=1#f"))
        assertEquals("", subtitleUrlPath("http://subs.ass?token=x"))
        assertEquals("", subtitleUrlPath("https://h"))
        assertEquals("/", subtitleUrlPath("http://subs.ass/"))
        assertEquals("/b.ass", subtitleUrlPath("https://user:p@h:8080/b.ass"))
        assertEquals("dir/file.ass", subtitleUrlPath("dir/file.ass?x"))
        assertEquals("", subtitleUrlPath(""))
    }
}
