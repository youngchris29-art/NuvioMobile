package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.CurrentProfileCredentials
import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.tracking.ProviderLabel
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProgressSnapshot
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceTraktPlayback
import com.nuvio.app.features.watchprogress.buildPlaybackVideoId
import com.nuvio.app.features.watchprogress.shouldUseAsCompletedSeedForContinueWatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Adapter that exposes the fork's existing [TraktProgressRepository] through the provider-neutral
 * [TrackingProgressProvider] port.
 *
 * Per-profile auth isolation: every remote call inside [TraktProgressRepository] goes through
 * `TraktAuthRepository.authorizedHeaders()`, which loads and refreshes the *active* profile's
 * tokens and bails out when the profile changed mid-flight. The adapter adds no profile state of
 * its own, so that isolation is untouched.
 */
object TraktTrackingProgressProvider : TrackingProgressProvider {
    private val log = Logger.withTag("TraktProgressPort")

    override val providerId: TrackingProviderId = TrackingProviderId.TRAKT
    override val changes: Flow<Unit> = TraktProgressRepository.uiState.map { Unit }
    override val providesCompleteMetadata: Boolean = true
    override val ownsCompletedHistoryProjection: Boolean = true
    override fun showIdSiblings() = TraktProgressRepository.getShowIdSiblings()

    override fun continueWatchingCutoffEpochMs(daysCap: Int, nowEpochMs: Long): Long? {
        val normalizedDaysCap = normalizeTraktContinueWatchingDaysCap(daysCap)
        if (normalizedDaysCap == TRAKT_CONTINUE_WATCHING_DAYS_CAP_ALL) return null
        return nowEpochMs - normalizedDaysCap.toLong() * MILLIS_PER_DAY
    }

    /**
     * Upstream moved the "a paused Trakt playback row only seeds next-up above 95%" rule out of
     * [shouldUseAsCompletedSeedForContinueWatching] and into this provider. The fork keeps the rule
     * in the shared predicate (its existing continue-watching callers still read it directly), so
     * re-applying it here is a no-op that keeps this adapter shaped like upstream's without
     * changing what any caller observes.
     */
    override fun shouldUseAsNextUpSeed(entry: WatchProgressEntry, nowEpochMs: Long): Boolean {
        if (!entry.shouldUseAsCompletedSeedForContinueWatching()) return false
        if (entry.source != WatchProgressSourceTraktPlayback) return true

        val explicitPercent = entry.normalizedProgressPercent ?: return false
        if (explicitPercent < TRAKT_PLAYBACK_NEXT_UP_SEED_PERCENT_THRESHOLD) return false

        val ageMs = nowEpochMs - entry.lastUpdatedEpochMs
        return ageMs in 0..OPTIMISTIC_NEXT_UP_SEED_WINDOW_MS
    }

    /** Trakt can only address IMDB/TMDB/Trakt ids; `kitsu:`/`mal:`/`anilist:` rows stay local. */
    override fun canRepresentContentId(contentId: String): Boolean = isTraktCompatibleId(contentId)

    override suspend fun prepareNextUpProgressEntries(
        entries: List<WatchProgressEntry>,
        contentId: String,
    ): List<WatchProgressEntry> = entries.map { entry ->
        if (entry.parentMetaId != contentId) {
            entry
        } else {
            @OptIn(CurrentProfileCredentials::class)
            val mapping = TraktEpisodeMappingService.resolveAddonEpisodeMapping(
                contentId = entry.parentMetaId,
                contentType = entry.contentType,
                season = entry.seasonNumber,
                episode = entry.episodeNumber,
                episodeTitle = entry.episodeTitle,
                credential = TraktAuthRepository.credentialForCurrent().credential,
            )
            if (mapping == null) {
                entry
            } else {
                entry.copy(
                    seasonNumber = mapping.season,
                    episodeNumber = mapping.episode,
                    videoId = buildPlaybackVideoId(
                        parentMetaId = entry.parentMetaId,
                        seasonNumber = mapping.season,
                        episodeNumber = mapping.episode,
                        fallbackVideoId = entry.videoId,
                    ),
                    episodeTitle = mapping.title ?: entry.episodeTitle,
                )
            }
        }
    }

    override fun ensureLoaded() = TraktProgressRepository.ensureLoaded()

    override fun onProfileChanged() = TraktProgressRepository.onProfileChanged()

    override fun clearLocalState() = TraktProgressRepository.clearLocalState()

    override fun onActivated() = TraktProgressRepository.clearLocalState()

    override suspend fun refresh(force: Boolean, sourceChanged: Boolean) {
        if (force || sourceChanged) {
            TraktProgressRepository.invalidateAndRefresh()
        } else {
            TraktProgressRepository.refreshNow()
        }
    }

    override fun snapshot(): TrackingProgressSnapshot {
        val state = TraktProgressRepository.uiState.value
        return TrackingProgressSnapshot(
            entries = state.entries,
            hasLoadedRemoteProgress = state.hasLoadedRemoteProgress,
            errorMessage = state.errorMessage,
        )
    }

    override fun captureLabel(slot: Int): ProviderLabel = ProviderLabel.TraktRequest(TraktProgressRepository.currentRequestId())

    override suspend fun removeProgress(entries: Collection<WatchProgressEntry>) {
        removeEntries(entries, captured = null)
    }

    override suspend fun removeProgress(entries: Collection<WatchProgressEntry>, captured: ProviderLabel?) {
        val id = (captured as? ProviderLabel.TraktRequest)?.id
        if (id == null && IdentityGate.barrierMode) {
            log.i { "[WatchState] Trakt removal dropped: no label captured" }
            return
        }
        removeEntries(entries, id)
    }

    private suspend fun removeEntries(entries: Collection<WatchProgressEntry>, captured: Long?) {
        var sentAny = false
        entries
            .filter { entry -> isTraktCompatibleId(entry.parentMetaId) }
            .distinctBy { entry -> Triple(entry.parentMetaId, entry.seasonNumber, entry.episodeNumber) }
            .forEach { entry ->
                try {
                    val sent = TraktProgressRepository.removeProgress(
                        contentId = entry.parentMetaId,
                        seasonNumber = entry.seasonNumber,
                        episodeNumber = entry.episodeNumber,
                        captured = captured,
                    )
                    if (sent) sentAny = true
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    log.e(error) { "Failed to remove Trakt progress for ${entry.parentMetaId}" }
                }
            }
        // The repository refreshes after each uncaptured removal; a captured batch refreshes once here.
        if (captured != null && sentAny) TraktProgressRepository.refreshNow()
    }

    override fun applyOptimisticRemoval(entries: Collection<WatchProgressEntry>) {
        entries
            .distinctBy { entry -> Triple(entry.parentMetaId, entry.seasonNumber, entry.episodeNumber) }
            .forEach { entry ->
                TraktProgressRepository.applyOptimisticRemoval(
                    contentId = entry.parentMetaId,
                    seasonNumber = entry.seasonNumber,
                    episodeNumber = entry.episodeNumber,
                )
            }
    }

    override fun applyOptimisticRemovalByVideoIds(videoIds: Collection<String>) {
        videoIds.forEach(TraktProgressRepository::applyOptimisticRemoval)
    }

    override fun applyOptimisticProgress(entry: WatchProgressEntry) =
        TraktProgressRepository.applyOptimisticProgress(entry)

    override fun normalizeParentContentId(parentContentId: String, videoId: String?): String =
        resolveEffectiveContentId(parentContentId, videoId)

    override suspend fun refreshEpisodeProgress(contentId: String, forceRefresh: Boolean) =
        TraktProgressRepository.refreshEpisodeProgress(contentId, forceRefresh)

    override fun isHiddenFromProgress(contentId: String): Boolean =
        TraktProgressRepository.isShowHiddenFromProgress(contentId)
}

private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1_000L
private const val OPTIMISTIC_NEXT_UP_SEED_WINDOW_MS = 3L * 60L * 1_000L
private const val TRAKT_PLAYBACK_NEXT_UP_SEED_PERCENT_THRESHOLD = 95f
