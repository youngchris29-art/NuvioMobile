package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.profiles.DisplayedProfile
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingRowScanLimit
import com.nuvio.app.features.watchprogress.WatchProgressClock
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.buildContinueWatchingRowEntries
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchprogress.resolveProgressForVideo
import com.nuvio.app.features.watchstate.rules.DisplayedIdentity
import com.nuvio.app.features.watchstate.rules.RowsForDisplay
import com.nuvio.app.features.watchstate.rules.RowsVerdict

/*
 * Ownership spec rev 7, section 2.15 (I2): the owner's one publication of rows, assigned only under
 * the commit lock (barrier mode), and the only way a screen reaches them. O1a carries the progress
 * rows; O1b adds the watched rows.
 */

/**
 * [ref] names the profile the rows belong to; [baseMode] is true only in composeApp, where the view
 * mirrors the base flows with a null ref and [rows] returns them unfiltered (OW16).
 */
data class WatchView(
    val ref: ProfileRef?,
    val seq: Long,
    val progress: WatchProgressUiState,
    val baseMode: Boolean,
) {
    /**
     * The progress rows a frame may show beside the header it renders from [displayed] (one value
     * of `ProfileRepository.state`): this view's rows when [displayed] names the same profile, empty
     * rows otherwise. Null [displayed] (no active profile shown) gets empty rows in barrier mode.
     */
    fun progressRows(displayed: DisplayedProfile?): WatchProgressUiState =
        if (shows(displayed)) progress else EMPTY_PROGRESS

    /** `WatchProgressRepository.progressForVideo` over [progressRows] (the screens' per-title read). */
    fun progressForVideo(
        displayed: DisplayedProfile?,
        videoId: String,
        parentMetaId: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ): WatchProgressEntry? = progressRows(displayed).entries.resolveProgressForVideo(
        videoId = videoId,
        parentMetaId = parentMetaId,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
    )

    /**
     * `WatchProgressRepository.continueWatchingRow` over [progressRows]: the Continue Watching row a
     * frame may show beside the header it renders from [displayed]. [limit] has no Swift default;
     * pass `ContinueWatchingRowKt.ContinueWatchingRowScanLimit`. The provider gates (dropped shows,
     * recency window) are the active provider's, read live as the repository's own builder does.
     */
    fun continueWatchingRow(displayed: DisplayedProfile?, limit: Int = ContinueWatchingRowScanLimit): List<WatchProgressEntry> =
        if (shows(displayed)) ownContinueWatchingRow(limit) else emptyList()

    /** The row from this view's own rows, for a consumer that tags it with [ref] (Library, round 4 #1). */
    internal fun ownContinueWatchingRow(limit: Int = ContinueWatchingRowScanLimit): List<WatchProgressEntry> {
        TraktSettingsRepository.ensureLoaded()
        val cutoffEpochMs = WatchProgressRepository.activeProviderContinueWatchingCutoffEpochMs(
            daysCap = TraktSettingsRepository.uiState.value.continueWatchingDaysCap,
            nowEpochMs = WatchProgressClock.nowEpochMs(),
        )
        return buildContinueWatchingRowEntries(
            entries = progress.entries,
            isDroppedShow = WatchProgressRepository::isDroppedShow,
            recencyCutoffEpochMs = cutoffEpochMs,
            limit = limit,
        )
    }

    /** Whether [displayed] names the profile this view's rows belong to (RowsForDisplay). */
    fun shows(displayed: DisplayedProfile?): Boolean =
        RowsForDisplay.decide(baseMode, ref, displayed?.toIdentity()) == RowsVerdict.Show

    companion object {
        internal val EMPTY_PROGRESS = WatchProgressUiState()

        internal fun empty(seq: Long, baseMode: Boolean) = WatchView(null, seq, EMPTY_PROGRESS, baseMode)
    }
}

/** The identity a displayed row names: its list's account, its slot and its incarnation. */
fun DisplayedProfile.toIdentity(): DisplayedIdentity {
    val account = listToken?.account
    val incarnation = when {
        account != null -> Incarnation.of(account, profile)
        profile.id.isNotBlank() -> Incarnation.Server(profile.id)
        else -> null
    }
    return DisplayedIdentity(account, profile.profileIndex, incarnation)
}

/** The account a stamp or a key names, for logs. */
internal fun AccountKey.logName(): String = storageKey() ?: "none"
