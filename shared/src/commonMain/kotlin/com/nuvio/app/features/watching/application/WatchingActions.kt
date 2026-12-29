package com.nuvio.app.features.watching.application

import com.nuvio.app.core.media.isEpisodicType
import co.touchlab.kermit.Logger
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.features.cloud.CloudLibraryContentType
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.watched.EpisodeWatchIds
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedScopeToken
import com.nuvio.app.features.watched.episodePlaybackId
import com.nuvio.app.features.watched.releasedMainSeasonEpisodes
import com.nuvio.app.features.watched.toEpisodeWatchedItem
import com.nuvio.app.features.watched.toSeriesWatchedItem
import com.nuvio.app.features.watched.toWatchedItem
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.watchprogress.ContinueWatchingNextUp
import com.nuvio.app.features.watchprogress.CurrentDateProvider
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.isContinueWatchingNextUp
import com.nuvio.app.features.watchstate.OwnerTxn
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.NextUpBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object WatchingActions {
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("WatchingActions"))
    private val log = Logger.withTag("WatchingActions")

    /** Tests: the meta fetch the poster action and the series reconcile wait on. */
    internal var fetchMeta: suspend (type: String, id: String) -> MetaDetails? = { type, id -> MetaDetailsRepository.fetch(type = type, id = id) }

    /** Tests: how an asynchronous action body is launched (B-T6 runs one after a switch). */
    internal var launchAction: (suspend () -> Unit) -> Unit = { body -> actionScope.launch { body() } }

    /** Tests (O1b flake isolation, reading 2026-12-18, D4): cancels every launch on [actionScope] and returns them to join. */
    internal fun cancelActionsForTest(): List<Job> =
        actionScope.coroutineContext[Job]?.children.orEmpty().toList().onEach { it.cancel() }

    /**
     * Fork (tvOS): fire-and-forget [togglePosterWatched] for Swift, launched on [actionScope].
     * Failures are logged, never thrown.
     */
    fun togglePosterWatchedAsync(preview: MetaPreview) = togglePosterWatchedAsync(preview, ref = null)

    /** O1b D5: [ref], the frame's the user acted on, is captured at dispatch, before the launch. */
    fun togglePosterWatchedAsync(preview: MetaPreview, ref: ProfileRef?) = launchPosterToggle(preview, ref, expectWatched = null)

    /**
     * E1 (code round 1): [expectWatched], the watched state the pressed button's label showed. The
     * toggle acts only if the state read in its section still matches it (a movie: the toggle's own
     * section; a series: the read before the fetch, which decides the write); otherwise it is
     * dropped and logged, so it never does the opposite of its label.
     */
    fun togglePosterWatchedAsync(preview: MetaPreview, ref: ProfileRef?, expectWatched: Boolean) = launchPosterToggle(preview, ref, expectWatched)

    private fun launchPosterToggle(preview: MetaPreview, ref: ProfileRef?, expectWatched: Boolean?) {
        launchAction {
            try {
                togglePosterWatched(preview, ref, expectWatched)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Toggling watched state for ${preview.type}:${preview.id} failed" }
            }
        }
    }

    suspend fun togglePosterWatched(preview: MetaPreview) = togglePosterWatched(preview, ref = null)

    /**
     * O1b D5 (barrier mode): the state is read in a section bound to [ref] before the fetch, and every
     * write after it runs in one section bound to [ref] (the series toggle writes both stores there).
     * A refused section drops the action, logged (OW15). Base mode: the tip's.
     */
    internal suspend fun togglePosterWatched(preview: MetaPreview, ref: ProfileRef?, expectWatched: Boolean? = null) {
        if (!preview.type.isSeriesLikeType()) {
            WatchedRepository.inActionSection("togglePoster", ref) {
                if (labelStillMatches("togglePoster", expectWatched) { posterWatched(preview) }) {
                    WatchedRepository.toggleWatched(preview.toWatchedItem(markedAtEpochMs = 0L))
                }
            }
            return
        }

        val isCurrentlyWatched = WatchedRepository.inActionSection("togglePoster.read", ref) { posterWatched(preview) } ?: return
        if (!labelStillMatches("togglePoster.read", expectWatched) { isCurrentlyWatched }) return
        val meta = fetchMeta(preview.type, preview.id)
        // E1: the read matched the label, so this acts in the label's direction even if the state moves during the fetch.
        WatchedRepository.inActionSection("togglePoster", ref) { togglePosterWatched(preview, meta, isCurrentlyWatched) }
    }

    private fun posterWatched(preview: MetaPreview): Boolean =
        WatchedRepository.isWatched(id = preview.id, type = preview.type) ||
            WatchedRepository.isFullyWatchedSeries(id = preview.id, type = preview.type)

    /** E1: true without an expectation; else whether [current] equals it, a mismatch logged by its site only. */
    private fun labelStillMatches(site: String, expectWatched: Boolean?, current: () -> Boolean): Boolean {
        if (expectWatched == null || current() == expectWatched) return true
        log.i { "[WatchState] watched action dropped op=$site: the state no longer matches its label" }
        return false
    }

    private fun togglePosterWatched(preview: MetaPreview, meta: MetaDetails?, isCurrentlyWatched: Boolean) {
        if (meta == null) {
            if (isCurrentlyWatched) {
                WatchedRepository.unmarkWatched(preview.toWatchedItem(markedAtEpochMs = 0L))
                WatchedRepository.updateFullyWatchedSeries(
                    id = preview.id,
                    type = preview.type,
                    isFullyWatched = false,
                )
            }
            return
        }

        val todayIsoDate = CurrentDateProvider.todayIsoDate()
        val releasedMainEpisodes = meta.releasedMainSeasonEpisodes(todayIsoDate)
        if (releasedMainEpisodes.isEmpty()) {
            if (isCurrentlyWatched) {
                WatchedRepository.unmarkWatched(meta.toSeriesWatchedItem())
                WatchedRepository.updateFullyWatchedSeries(
                    id = meta.id,
                    type = meta.type,
                    isFullyWatched = false,
                )
            }
            return
        }
        val seriesItems = buildList {
            add(meta.toSeriesWatchedItem())
            addAll(releasedMainEpisodes.map(meta::toEpisodeWatchedItem))
        }

        if (isCurrentlyWatched) {
            WatchedRepository.unmarkWatched(seriesItems)
            WatchProgressRepository.clearProgress(
                videoIds = releasedMainEpisodes.map(meta::episodePlaybackId),
                parentMetaId = meta.id,
            )
            WatchedRepository.updateFullyWatchedSeries(
                id = meta.id,
                type = meta.type,
                isFullyWatched = false,
            )
        } else {
            WatchedRepository.markWatched(seriesItems)
            WatchedRepository.updateFullyWatchedSeries(
                id = meta.id,
                type = meta.type,
                isFullyWatched = true,
            )
            WatchProgressRepository.clearProgress(
                videoIds = releasedMainEpisodes.map(meta::episodePlaybackId),
                parentMetaId = meta.id,
            )
        }
    }

    fun toggleEpisodeWatched(
        meta: MetaDetails,
        episode: MetaVideo,
        isCurrentlyWatched: Boolean,
    ) = toggleEpisodeWatched(meta, episode, isCurrentlyWatched, ref = null)

    /** O1b D5: both stores and the series reconcile in one section bound to [ref] (barrier mode). */
    fun toggleEpisodeWatched(meta: MetaDetails, episode: MetaVideo, isCurrentlyWatched: Boolean, ref: ProfileRef?) =
        toggleEpisodeWatched(meta, episode, isCurrentlyWatched, ref, ids = null)

    /**
     * [ids]: the ids the pressed label was read under. An unmark then clears the title's second id too, but only
     * when they are [meta]'s own (see [secondIdOf]); a mark is written under [meta]'s id alone.
     */
    fun toggleEpisodeWatched(meta: MetaDetails, episode: MetaVideo, isCurrentlyWatched: Boolean, ref: ProfileRef?, ids: EpisodeWatchIds?) {
        WatchedRepository.inActionSection("toggleEpisode", ref) { toggleEpisodes(meta, listOf(episode), isCurrentlyWatched, ids) }
    }

    fun togglePreviousEpisodesWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
    ) = togglePreviousEpisodesWatched(meta, episodes, areCurrentlyWatched, ref = null)

    fun togglePreviousEpisodesWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ref: ProfileRef?,
    ) = togglePreviousEpisodesWatched(meta, episodes, areCurrentlyWatched, ref, ids = null)

    /** [ids] as in [toggleEpisodeWatched]. */
    fun togglePreviousEpisodesWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ref: ProfileRef?,
        ids: EpisodeWatchIds?,
    ) {
        toggleEpisodesWatched(
            meta = meta,
            episodes = episodes,
            areCurrentlyWatched = areCurrentlyWatched,
            ref = ref,
            ids = ids,
        )
    }

    fun toggleSeasonWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
    ) = toggleSeasonWatched(meta, episodes, areCurrentlyWatched, ref = null)

    fun toggleSeasonWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ref: ProfileRef?,
    ) = toggleSeasonWatched(meta, episodes, areCurrentlyWatched, ref, ids = null)

    /** [ids] as in [toggleEpisodeWatched]. */
    fun toggleSeasonWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ref: ProfileRef?,
        ids: EpisodeWatchIds?,
    ) {
        toggleEpisodesWatched(
            meta = meta,
            episodes = episodes,
            areCurrentlyWatched = areCurrentlyWatched,
            ref = ref,
            ids = ids,
        )
    }

    fun reconcileSeriesWatchedState(
        meta: MetaDetails,
        todayIsoDate: String = CurrentDateProvider.todayIsoDate(),
    ) {
        if (!meta.type.isEpisodicType(includeAnime = false)) return

        WatchedRepository.reconcileSeriesWatchedState(
            meta = meta,
            todayIsoDate = todayIsoDate,
            isEpisodeCompleted = { episode ->
                WatchProgressRepository.progressForVideo(
                    videoId = meta.episodePlaybackId(episode),
                    parentMetaId = meta.id,
                    seasonNumber = episode.season,
                    episodeNumber = episode.episode,
                )?.isCompleted == true
            },
        )
    }

    /** The completion cascade in base mode; barrier mode runs [onProgressEntryCompletedLocked] in the upsert's section. */
    fun onProgressEntryUpdated(entry: WatchProgressEntry, syncRemote: Boolean = true) {
        if (!entry.isCompleted) return

        // Seeds the stamp from the entry; WatchedRepository restamps the mark time on write (review r2 #6).
        val watchedItem = watchedItemFromProgress(entry, markedAtEpochMs = entry.lastUpdatedEpochMs)
        WatchedRepository.markWatchedFromPlaybackCompletion(watchedItem, syncRemote = syncRemote)

        if (!syncRemote || !entry.isEpisode) return
        reconcileSeriesAfterMetaFetch(entry)
    }

    /**
     * O1b D5 (spec 2.7), barrier mode: the completion cascade inside the upsert's owner section [txn],
     * after its progress leaf returned. The watched write is a sibling leaf; the push and the series
     * reconcile run after the outermost unlock, the reconcile bound to [txn]'s ref.
     */
    internal fun onProgressEntryCompletedLocked(entry: WatchProgressEntry, syncRemote: Boolean, txn: OwnerTxn) {
        if (!entry.isCompleted) return
        WatchedRepository.markFromCompletionLocked(txn, watchedItemFromProgress(entry, markedAtEpochMs = entry.lastUpdatedEpochMs), syncRemote)
        if (!syncRemote || !entry.isEpisode) return
        // 4.13: the token of the section that made the mark, checked again in the reconcile's section.
        val markedFor = WatchedRepository.scopeToken()
        txn.afterUnlock { reconcileSeriesAfterMetaFetch(entry, txn.ref, markedFor) }
    }

    /**
     * Review r1 (mark as watched): the series reconcile that follows an episode mark fetches the
     * meta on [actionScope]; the profile or the tracker source can change while that fetch is
     * pending, and the reconcile must then be dropped rather than read and write the other
     * profile's (or source's) watched state. Shared by playback completion and the manual mark.
     * O1b D5: barrier mode writes in one section bound to [ref], captured where the action started
     * (refused: dropped, logged). 4.13: the ref is added to the tip's scope token, not in its place.
     * [startedFor] is read in the section that made the mark (the cascade leaf or the manual mark's
     * section) and compared again inside the reconcile's own section, so a source change during the
     * meta fetch drops it in both modes, as at the tip.
     */
    private fun reconcileSeriesAfterMetaFetch(
        entry: WatchProgressEntry,
        ref: ProfileRef? = null,
        startedFor: WatchedScopeToken = WatchedRepository.scopeToken(),
    ) {
        launchAction {
            val meta = try {
                fetchMeta(entry.parentMetaType, entry.parentMetaId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Fetching meta to reconcile ${entry.parentMetaType}:${entry.parentMetaId} failed" }
                null
            } ?: return@launchAction
            WatchedRepository.inActionSection("reconcileSeries", ref) {
                if (!reconcileScopeStillCurrent(startedFor, WatchedRepository.scopeToken())) {
                    log.w { "Series reconcile for ${entry.parentMetaId} dropped: profile or watched source changed while the meta loaded" }
                    return@inActionSection
                }
                reconcileSeriesWatchedState(meta = meta)
            }
        }
    }

    /**
     * Continue Watching > Mark as Watched (upstream NuvioMobile 7c57f775e, re-expressed on
     * [WatchProgressEntry]). Marks the entry watched, clears its progress unless it is an Up Next
     * card (no progress row), and for a series episode reconciles series watched state the way
     * playback completion does. Safe to call from Swift; the meta fetch runs on [actionScope].
     * O1b D5: the mark and the progress clear in one section bound to [ref]; the reconcile bound to it too.
     * 4b-1 (P21): Up Next is seeded only after that section ran, bound to its own load. Returns whether it ran.
     */
    fun markProgressEntryWatched(entry: WatchProgressEntry, nowEpochMs: Long, ref: ProfileRef?): Boolean {
        val plan = continueWatchingMarkWatchedPlan(entry, nowEpochMs)
        // 4.13: the scope token read in the mark's own section, for the reconcile's check.
        val markedFor = WatchedRepository.inActionSection("markProgressEntry", ref) { txn ->
            WatchedRepository.markWatched(plan.item)
            if (plan.clearProgress) {
                WatchProgressRepository.clearProgress(videoId = entry.videoId, parentMetaId = entry.parentMetaId)
            }
            // 4b-1 (P21): the seed, with the (ref, seq) this section ran in, after the outermost release (as the unmark's).
            txn?.let { t -> t.ref?.let { r -> t.afterUnlock { ContinueWatchingNextUp.noteMarkedWatched(entry, NextUpBinding(r, t.seq)) } } }
            WatchedRepository.scopeToken()
        } ?: return false
        if (!IdentityGate.barrierMode) ContinueWatchingNextUp.noteMarkedWatched(entry, null)
        if (plan.reconcileSeries) reconcileSeriesAfterMetaFetch(entry, ref, markedFor)
        return true
    }

    private fun toggleEpisodesWatched(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ref: ProfileRef?,
        ids: EpisodeWatchIds?,
    ) {
        WatchedRepository.inActionSection("toggleEpisodes", ref) { toggleEpisodes(meta, episodes, areCurrentlyWatched, ids) }
    }

    private fun toggleEpisodes(
        meta: MetaDetails,
        episodes: Collection<MetaVideo>,
        areCurrentlyWatched: Boolean,
        ids: EpisodeWatchIds?,
    ) {
        if (episodes.isEmpty()) return
        val secondId = secondIdOf(ids, meta)
        val watchedItems = episodes.map(meta::toEpisodeWatchedItem)
        if (areCurrentlyWatched) {
            // Read before the unmark: only what is marked under the second id is sent for deletion there.
            val underSecondId = secondId?.let { id ->
                watchedItems.filter { WatchedRepository.isWatched(id, it.type, it.season, it.episode) }.map { it.copy(id = id) }
            }.orEmpty()
            WatchedRepository.unmarkWatched(watchedItems + underSecondId)
        } else {
            WatchedRepository.markWatched(watchedItems)
        }
        WatchProgressRepository.clearProgress(
            videoIds = episodes.map(meta::episodePlaybackId),
            parentMetaId = meta.id,
        )
        // Its own call: a clear touches one parent's rows only.
        if (ids != null && secondId != null) {
            WatchProgressRepository.clearProgress(
                videoIds = episodes.flatMap { ids.secondPlaybackIds(it.season, it.episode, it.id) },
                parentMetaId = secondId,
            )
        }
        // Start Over reads an episode's row by parent and numbers whatever its video id, so what is left
        // under either id goes by those numbers; the calls above cover an episode without them.
        if (ids != null) {
            WatchProgressRepository.removeEpisodesProgress(
                contentIds = listOfNotNull(meta.id, secondId),
                episodes = episodes.mapNotNullTo(mutableSetOf()) { video ->
                    video.season?.let { season -> video.episode?.let { episode -> season to episode } }
                },
            )
        }
        reconcileSeriesWatchedState(meta)
    }

    /**
     * The title's second id, when [ids] were read for the [meta] being pressed. Otherwise (the metadata was
     * replaced after the label was drawn) it may be another title's, so it is dropped and nothing under it is
     * touched; the press still acts under [meta]'s own id.
     */
    private fun secondIdOf(ids: EpisodeWatchIds?, meta: MetaDetails): String? {
        val secondId = ids?.secondId ?: return null
        if (ids.resolvedId == meta.id) return secondId
        log.w { "Episode toggle: the label's ids are not the pressed title's, listing id dropped" }
        return null
    }
}

/**
 * The watched-history item a progress [entry] stands for (movie, or one episode when the entry
 * carries season/episode), stamped [markedAtEpochMs]. The caller chooses the stamp: playback
 * completion passes the entry's own `lastUpdatedEpochMs`; a manual "Mark Watched" from the
 * Continue Watching menu passes the current time. There is deliberately no default.
 */
fun watchedItemFromProgress(entry: WatchProgressEntry, markedAtEpochMs: Long): WatchedItem =
    WatchedItem(
        id = entry.parentMetaId,
        type = entry.parentMetaType,
        name = entry.title,
        poster = entry.poster,
        season = entry.seasonNumber,
        episode = entry.episodeNumber,
        videoId = entry.videoId,
        markedAtEpochMs = markedAtEpochMs,
    )

/** What a manual Continue Watching mark does; pure so it can be unit-tested without repositories. */
data class ContinueWatchingMarkWatchedPlan(
    val item: WatchedItem,
    val clearProgress: Boolean,
    val reconcileSeries: Boolean,
)

fun continueWatchingMarkWatchedPlan(entry: WatchProgressEntry, nowEpochMs: Long): ContinueWatchingMarkWatchedPlan =
    ContinueWatchingMarkWatchedPlan(
        item = watchedItemFromProgress(entry, markedAtEpochMs = nowEpochMs),
        // An Up Next card has no progress row to clear.
        clearProgress = !entry.isContinueWatchingNextUp,
        reconcileSeries = entry.isEpisode && entry.parentMetaType.isEpisodicType(includeAnime = false),
    )

/**
 * Whether the Continue Watching menu offers "Mark as Watched" for [entry]: not a cloud-library
 * item, and not an Up Next card whose episode has not aired. [releaseAtEpochMs] is that episode's
 * release instant when known. Under today's `UnairedNextUpPolicy.Drop` no unaired card is ever
 * built, so callers can omit it; it matters once the `LabelAirDate` policy is flipped on.
 */
fun canMarkWatched(entry: WatchProgressEntry, nowEpochMs: Long, releaseAtEpochMs: Long? = null): Boolean {
    if (entry.contentType.equals(CloudLibraryContentType, ignoreCase = true) ||
        entry.parentMetaType.equals(CloudLibraryContentType, ignoreCase = true)
    ) return false
    // Review r2/r3: without both episode coordinates only a movie can be marked. A series entry
    // that is not a full episode (Simkl can carry an episode number with no season) would be
    // marked under a partial key the real episode never matches, with no series reconcile and no
    // tracker write; an add-on type such as `anime` without coordinates is dropped by the
    // tracker-history guard (an anime film cannot be told from an anime series), so the mark
    // would only clear the resume point. Neither gets the action.
    if (!entry.isEpisode && !entry.parentMetaType.isMovieLikeType()) return false
    if (entry.isContinueWatchingNextUp && releaseAtEpochMs != null && releaseAtEpochMs > nowEpochMs) return false
    return true
}

// Fork: watched marks keep `anime` out for now (upstream `f3d46f86fc` puts it in everywhere). An
// `anime` title can be a film, absolute-numbered episodes never count as a main season, and the
// tvOS hold menu mirrors this list (`TitleHoldMenuPolicy.isSeries`); anime as a series for watched
// marks needs those three solved together (batch upstream-ports-2026-12-13, Stage 2).
private fun String.isSeriesLikeType(): Boolean = isEpisodicType(includeAnime = false)

/** The types the tracker adapters treat as a film (`TraktWatchedSyncAdapter`, `MdbListMutationTarget`). */
private fun String.isMovieLikeType(): Boolean =
    trim().lowercase() in setOf("movie", "film")

/** Review r1: a deferred watched write applies only to the profile and source it was started for. */
internal fun reconcileScopeStillCurrent(startedFor: WatchedScopeToken, now: WatchedScopeToken): Boolean =
    startedFor == now
