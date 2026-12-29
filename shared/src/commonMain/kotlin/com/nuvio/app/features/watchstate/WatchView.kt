package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.profiles.DisplayedProfile
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.watched.EpisodeLookup
import com.nuvio.app.features.watched.EpisodeWatchIds
import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watched.watchedItemKeys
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
 * rows; O1b adds the watched rows (D8), assigned with the progress part in every install, hold,
 * unload and clear.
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
    val watched: WatchedUiState,
) {
    /** A view with no watched part (the callers that predate O1b, Swift tests included). */
    constructor(ref: ProfileRef?, seq: Long, progress: WatchProgressUiState, baseMode: Boolean) :
        this(ref, seq, progress, baseMode, EMPTY_WATCHED)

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

    /** D8: the watched rows a frame may show beside the header it renders from [displayed], as [progressRows]. */
    fun watchedRows(displayed: DisplayedProfile?): WatchedUiState =
        if (shows(displayed)) watched else EMPTY_WATCHED

    /** `WatchedRepository.isWatched` over [watchedRows] (its keys carry the source's alternate ids). */
    fun isWatched(
        displayed: DisplayedProfile?,
        id: String,
        type: String,
        season: Int? = null,
        episode: Int? = null,
    ): Boolean = watchedRows(displayed).watchedKeys.let { keys ->
        watchedItemKeys(type = type, id = id, season = season, episode = episode).any(keys::contains)
    }

    /** `WatchedRepository.isFullyWatchedSeries` over [watchedRows]. */
    fun isFullyWatchedSeries(displayed: DisplayedProfile?, id: String, type: String): Boolean =
        watchedRows(displayed).fullyWatchedSeriesKeys.let { keys -> watchedItemKeys(type = type, id = id).any(keys::contains) }

    /** The newest progress row of one episode across [lookups]; on a tie the earlier lookup's, so the resolved id's. */
    fun episodeProgress(displayed: DisplayedProfile?, lookups: List<EpisodeLookup>, season: Int?, episode: Int?): WatchProgressEntry? =
        lookups.mapNotNull { progressForVideo(displayed, it.videoId, it.contentId, season, episode) }.maxByOrNull { it.lastUpdatedEpochMs }

    /**
     * Whether an episode reads watched under any of the title's [ids]: marked, else its newest progress row is
     * finished. The newest, so an old finished row under one id cannot hide a rewatch under the other.
     */
    fun isEpisodeWatched(
        displayed: DisplayedProfile?,
        type: String,
        ids: EpisodeWatchIds,
        season: Int?,
        episode: Int?,
        videoId: String?,
    ): Boolean = ids.contentIds.any { id -> isWatched(displayed, id, type, season, episode) } ||
        episodeProgress(displayed, ids.badgeLookups(season, episode, videoId), season, episode)?.isEffectivelyCompleted == true

    /** Whether [displayed] names the profile this view's rows belong to (RowsForDisplay). */
    fun shows(displayed: DisplayedProfile?): Boolean =
        RowsForDisplay.decide(baseMode, ref, displayed?.toIdentity()) == RowsVerdict.Show

    companion object {
        internal val EMPTY_PROGRESS = WatchProgressUiState()
        internal val EMPTY_WATCHED = WatchedUiState()

        internal fun empty(seq: Long, baseMode: Boolean) = WatchView(null, seq, EMPTY_PROGRESS, baseMode, EMPTY_WATCHED)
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

/** The kind of account a stamp or a key names, for logs (O3a-log I3: never the id). */
internal fun AccountKey.logName(): String = toString().lowercase()
