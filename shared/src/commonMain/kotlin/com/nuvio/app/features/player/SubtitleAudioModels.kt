package com.nuvio.app.features.player

data class AudioTrack(
    val index: Int,
    val id: String,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false,
)

data class SubtitleTrack(
    val index: Int,
    val id: String,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false,
    val isForced: Boolean = false,
)

/**
 * The subtitle formats worth a badge next to the track title (upstream `6c7386681`): ASS for styled
 * text, PGS, VobSub and DVB for picture subtitles. [label] is the badge text, shown verbatim.
 */
enum class SubtitleFormatBadge(val label: String) {
    ASS("ASS"),
    PGS("PGS"),
    VOBSUB("VobSub"),
    DVB("DVB"),
}

/** Every codec name that has a badge (libmpv / FFmpeg names, lower case). The badge lookup reads only this. */
internal val subtitleFormatBadgeCodecTable: Map<String, SubtitleFormatBadge> = mapOf(
    "ass" to SubtitleFormatBadge.ASS,
    "ssa" to SubtitleFormatBadge.ASS,
    "hdmv_pgs_subtitle" to SubtitleFormatBadge.PGS,
    "pgssub" to SubtitleFormatBadge.PGS,
    "dvd_subtitle" to SubtitleFormatBadge.VOBSUB,
    "dvdsub" to SubtitleFormatBadge.VOBSUB,
    "dvb_subtitle" to SubtitleFormatBadge.DVB,
    "dvbsub" to SubtitleFormatBadge.DVB,
)

/** The badge for an engine codec name (libmpv / FFmpeg names), case and surrounding space ignored. */
fun subtitleFormatBadgeForCodec(codec: String?): SubtitleFormatBadge? =
    codec?.trim()?.lowercase()?.let { subtitleFormatBadgeCodecTable[it] }

/**
 * Picture (bitmap) subtitle codecs, classified on their own and not through the badge table, which
 * only names the formats worth a badge (stage review r1 P2-1: an XSUB track fell through to text).
 *
 * The FFmpeg names are every subtitle codec whose descriptor carries `AV_CODEC_PROP_BITMAP_SUB`
 * (listed from libavcodec 8.1.2, the FFmpeg both engines build on), plus the aliases libmpv and the
 * Matroska demuxer report for the same streams, plus one decoder-dependent codec:
 * - `hdmv_pgs_subtitle`, `pgssub`: Blu-ray PGS.
 * - `dvd_subtitle`, `dvdsub`: DVD VobSub (also what libmpv's `.idx/.sub` reader reports).
 * - `dvb_subtitle`, `dvbsub`: DVB subtitles.
 * - `xsub`: DivX XSUB.
 * - `dvb_teletext`: no bitmap flag in its descriptor because the output depends on the decoder, but
 *   FFmpeg's only decoder (libzvbi) renders bitmaps by default (`txt_format=bitmap`).
 *
 * Not listed: `arib_caption` (libaribcaption's default output is ASS text) and `ivtv_vbi` (no decoder).
 */
object SubtitleBitmapCodecs {
    val names: Set<String> = setOf(
        "hdmv_pgs_subtitle", "pgssub",
        "dvd_subtitle", "dvdsub",
        "dvb_subtitle", "dvbsub",
        "xsub",
        "dvb_teletext",
    )

    /** True for a picture codec, case and surrounding space ignored. */
    fun isBitmap(codec: String?): Boolean = codec?.trim()?.lowercase() in names
}

/**
 * The path part of [url], and nothing else. Query (`?…`) and fragment (`#…`) are removed first.
 * For `scheme://authority/path` it returns `/path` (empty when there is no `/` after the authority);
 * a string with no `://` (a bare or relative path) is all path. No decoding, no trimming.
 */
internal fun subtitleUrlPath(url: String): String {
    val noSuffix = url.substringBefore('#').substringBefore('?')
    val schemeEnd = noSuffix.indexOf("://")
    if (schemeEnd < 0) return noSuffix
    val afterScheme = noSuffix.substring(schemeEnd + 3)
    val slash = afterScheme.indexOf('/')
    return if (slash < 0) "" else afterScheme.substring(slash)
}

/** ASS when the URL's path ([subtitleUrlPath]) ends in `.ass` or `.ssa`, case ignored, else null. */
fun subtitleFormatBadgeForAddonUrl(url: String?): SubtitleFormatBadge? {
    val path = subtitleUrlPath(url ?: return null).lowercase()
    return if (path.endsWith(".ass") || path.endsWith(".ssa")) SubtitleFormatBadge.ASS else null
}

data class AddonSubtitle(
    val id: String,
    val url: String,
    val language: String,
    val display: String,
    val addonName: String? = null,
    val isSelected: Boolean = false,
) {
    /** Derived from [url]; not part of equality or the constructor. */
    val formatBadge: SubtitleFormatBadge?
        get() = subtitleFormatBadgeForAddonUrl(url)
}

const val SUBTITLE_DELAY_MIN_MS = -60_000
const val SUBTITLE_DELAY_MAX_MS = 60_000
const val SUBTITLE_DELAY_STEP_MS = 100
const val AUDIO_DELAY_MIN_MS = -10_000
const val AUDIO_DELAY_MAX_MS = 10_000
const val SUBTITLE_AUTO_SYNC_REACTION_COMPENSATION_MS = 300L

data class SubtitleSyncCue(
    val startTimeMs: Long,
    val endTimeMs: Long = startTimeMs + 5_000L,
    val text: String,
)

data class SubtitleAutoSyncUiState(
    val capturedPositionMs: Long? = null,
    val cues: List<SubtitleSyncCue> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

internal const val SUBTITLE_OUTLINE_WIDTH_DEFAULT = 2
internal val subtitleOutlineWidthRange: IntRange = 1..5

data class SubtitleStyleState(
    val textColor: SubtitleColor = SubtitleColor.White,
    val backgroundColor: SubtitleColor = SubtitleColor.Transparent,
    val outlineColor: SubtitleColor = SubtitleColor.Black,
    val outlineEnabled: Boolean = true,
    val outlineWidth: Int = SUBTITLE_OUTLINE_WIDTH_DEFAULT,
    val bold: Boolean = false,
    val fontSizeSp: Int = 18,
    val bottomOffset: Int = 20,
    val stripSdh: Boolean = false,
    val useForcedSubtitles: Boolean = false,
    val showOnlyPreferredLanguages: Boolean = false,
) {
    companion object {
        val DEFAULT = SubtitleStyleState()
    }
}

data class SubtitleAudioUiState(
    val audioTracks: List<AudioTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val addonSubtitles: List<AddonSubtitle> = emptyList(),
    val isLoadingAddonSubtitles: Boolean = false,
    val addonSubtitleError: String? = null,
    val selectedAudioIndex: Int = -1,
    val selectedSubtitleIndex: Int = -1,
    val selectedAddonSubtitleId: String? = null,
    val useCustomSubtitles: Boolean = false,
    val subtitleStyle: SubtitleStyleState = SubtitleStyleState.DEFAULT,
    val showAudioModal: Boolean = false,
    val showSubtitleModal: Boolean = false,
)
