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

/** The badge for an engine codec name (libmpv / FFmpeg names), case and surrounding space ignored. */
fun subtitleFormatBadgeForCodec(codec: String?): SubtitleFormatBadge? =
    when (codec?.trim()?.lowercase()) {
        "ass", "ssa" -> SubtitleFormatBadge.ASS
        "hdmv_pgs_subtitle", "pgssub" -> SubtitleFormatBadge.PGS
        "dvd_subtitle", "dvdsub" -> SubtitleFormatBadge.VOBSUB
        "dvb_subtitle", "dvbsub" -> SubtitleFormatBadge.DVB
        else -> null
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
