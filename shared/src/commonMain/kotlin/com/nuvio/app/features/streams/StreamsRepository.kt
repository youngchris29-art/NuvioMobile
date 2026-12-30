package com.nuvio.app.features.streams

import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import co.touchlab.kermit.Logger
import com.nuvio.app.features.debrid.DirectDebridStreamPreparer
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.plugins.PluginsUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import com.nuvio.app.core.profile.ActiveProfileProvider
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

object StreamsRepository {
    private val log = Logger.withTag("StreamsRepo")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("StreamsRepository"))
    /**
     * W4 (review r1): the state, the load that owns it and that load's generation, swapped as one
     * value. Every new load, [cancelLoading] and [clear] take it over; a load writes, and continues
     * itself, only with the generation it took, so a superseded load can neither commit nor come
     * back (see [GenerationalStreamsState]).
     */
    private val state = GenerationalStreamsState()
    val uiState: StateFlow<StreamsUiState> = state.view

    fun requestToken(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        manualSelection: Boolean = false,
    ): String =
        "$type::$videoId::$season::$episode::$manualSelection"

    fun load(type: String, videoId: String, parentMetaId: String? = null, season: Int? = null, episode: Int? = null, manualSelection: Boolean = false) {
        load(
            type = type,
            videoId = videoId,
            parentMetaId = parentMetaId,
            season = season,
            episode = episode,
            manualSelection = manualSelection,
            forceRefresh = false,
        )
    }

    fun reload(type: String, videoId: String, parentMetaId: String? = null, season: Int? = null, episode: Int? = null, manualSelection: Boolean = false) {
        load(
            type = type,
            videoId = videoId,
            parentMetaId = parentMetaId,
            season = season,
            episode = episode,
            manualSelection = manualSelection,
            forceRefresh = true,
        )
    }

    /**
     * [imdbVideoId] is BUG-74's resolved alternate id: non-null only on the second pass, after the
     * suspend TMDB lookup below has turned a `tmdb:` request into the `tt` one that most stream
     * addons are keyed on. Addons are then matched against whichever of the two they accept.
     * [reentry] is the generation of the load that continues itself here; null for a caller's request.
     */
    private fun load(type: String, videoId: String, parentMetaId: String?, season: Int?, episode: Int?, manualSelection: Boolean, forceRefresh: Boolean, imdbVideoId: String? = null, remapAttempted: Boolean = false, searchGeneration: Long? = null, worldRetries: Int = 0, reentry: Long? = null) {
        // Review r10 findings: the store generation before any other input; the BUG-74 second pass
        // keeps the first pass's, so a wipe during the lookup still refuses it.
        val pluginGeneration = searchGeneration ?: StreamSearchSessions.pluginGeneration()
        val environment = StreamSearchEnvironment.stamp()                // review r10: before anything else
        val pluginUiState = StreamSearchRequests.pluginUiState()
        val requestToken = requestToken(
            type = type,
            videoId = videoId,
            season = season,
            episode = episode,
            manualSelection = manualSelection,
        )
        val requestKey = "$requestToken::pluginsGrouped=${pluginUiState.groupStreamsByRepository}"
        val generation = state.claim(
            claim = reentry?.let(StreamClaim::Reentry) ?: StreamClaim.Request(environment.profileTransition),
            requestKey = requestKey,
            forceRefresh = forceRefresh,
            observe = { load -> load.isStillServed(type, videoId, season, episode, pluginUiState) },
            // Stream picker A, P0.1: the per-add-on chip survives a refresh of the same title (tvOS
            // only, see StreamFilterRetention) and resets on a new one. Every state published below
            // keeps the current one, and the fan-out drops it if the add-on is no longer asked.
            fresh = { current ->
                StreamsUiState(
                    requestToken = requestToken,
                    selectedFilter = StreamFilterRetention.carriedFilter(current, requestToken),
                    isAnyLoading = reentry != null,         // a restarted search never looks finished
                )
            },
        )
        if (generation == null) {
            log.d { "Stream load not started (unchanged request, or superseded) type=$type id=$videoId" }
            return
        }

        PlayerSettingsRepository.ensureLoaded()
        val playerSettings = PlayerSettingsRepository.uiState.value
        val debridSettings = DebridSettingsRepository.snapshot()
        val streamBadgeRules = StreamBadgeSettingsRepository.snapshot()
        val autoPlayMode = playerSettings.streamAutoPlayMode
        val isAutoPlayEnabled = !manualSelection && autoPlayMode != StreamAutoPlayMode.MANUAL &&
            !(autoPlayMode == StreamAutoPlayMode.REGEX_MATCH &&
                !StreamAutoPlayPolicy.isRegexSelectionConfigured(playerSettings.streamAutoPlayRegex))

        // Look up persisted binge group when both settings are enabled
        val persistedBingeGroup = if (
            playerSettings.streamAutoPlayPreferBingeGroup &&
            playerSettings.streamAutoPlayReuseBingeGroup
        ) {
            parentMetaId?.let { BingeGroupCacheRepository.get(it) }
        } else null

        // Enable direct auto-play flow if normal auto-play is enabled,
        // OR if we have a persisted binge group in MANUAL mode
        val bingeGroupDirectFlow = !manualSelection &&
            persistedBingeGroup != null &&
            autoPlayMode == StreamAutoPlayMode.MANUAL
        val isDirectAutoPlayFlow = isAutoPlayEnabled || bingeGroupDirectFlow

        if (isDirectAutoPlayFlow) {
            // On top of what the claim left: a restarted search stays marked as loading.
            state.updateIfCurrent(generation) { it.copy(isDirectAutoPlayFlow = true, showDirectAutoPlayOverlay = true) }
        }

        val embeddedStreams = MetaDetailsRepository.findEmbeddedStreams(videoId)
        if (embeddedStreams.isNotEmpty()) {
            log.d { "Using ${embeddedStreams.size} embedded streams for type=$type id=$videoId" }
            val group = AddonStreamGroup(
                addonName = embeddedStreams.first().addonName,
                addonId = "embedded",
                streams = embeddedStreams,
                isLoading = false,
            )
            val presentedGroup = StreamBadgePresentation.apply(
                groups = listOf(group),
                rules = streamBadgeRules,
            ).firstOrNull() ?: group
            state.publish(generation, StreamsUiState(
                requestToken = requestToken,
                groups = listOf(presentedGroup),
                activeAddonIds = setOf("embedded"),
                // Embedded streams come from the (installed) meta addon, so they classify as an
                // installed-addon source for the auto-play scope (Codex r2 on the 58864ec1 port).
                installedAddonIds = setOf("embedded"),
                isAnyLoading = false,
            ))
            return
        }

        val installedAddons = StreamSearchEnvironment.installedAddons()
        val pluginProviderGroups = StreamSearchRequests.pluginProviderGroups(type, pluginUiState)

        if (installedAddons.isEmpty() && pluginProviderGroups.isEmpty()) {
            state.publish(generation, StreamsUiState(
                requestToken = requestToken,
                isAnyLoading = false,
                emptyStateReason = StreamsEmptyStateReason.NoAddonsInstalled,
            ))
            return
        }

        // BUG-74: per-addon request id selection lives in streamAddonTargets().
        val streamAddons = streamAddonTargets(installedAddons, type, videoId, imdbVideoId)

        log.d { "Found ${streamAddons.size} addons for stream type=$type id=$videoId" }
        // Name BOTH ids on the second pass. The first version of this line printed only the
        // original, so a photographed log showed "id=tmdb:550" twice with different addon counts
        // and no visible reason — the remap is the reason, and the line has to say so.
        StreamDiagnostics.log(
            "match type=$type id=$videoId" +
                (imdbVideoId?.let { " +$it" } ?: "") +
                " → addons=${streamAddons.size}/${installedAddons.size} plugins=${pluginProviderGroups.size}"
        )

        // BUG-74: if a `tmdb:` request is leaving some of the user's stream addons unasked, resolve
        // the IMDb id and run the match again with BOTH ids available, so each addon can be asked
        // with the one it accepts. Gated on `remapAttempted`, not on the result, so a title with no
        // IMDb id on TMDB resolves once and then proceeds normally instead of looping.
        val typeStreamIdPrefixes = StreamSearchRequests.typeStreamIdPrefixes(installedAddons, type)
        val tmdbId = StreamVideoIdRemap.parseTmdbId(videoId)
        if (
            !remapAttempted &&
            tmdbId != null &&
            StreamVideoIdRemap.wouldReachMoreAddons(videoId, typeStreamIdPrefixes)
        ) {
            state.publish(generation, StreamsUiState(requestToken = requestToken, isAnyLoading = true))
            // LAZY + attach + start, not a bare launch: the body must not be able to run before the
            // state holds the job, or `clear()` could miss it.
            val remapJob = scope.launch(start = CoroutineStart.LAZY) {
                val imdbId = StreamSearchEnvironment.imdbIdFor(tmdbId, type)
                val remapped = imdbId?.let { StreamVideoIdRemap.withImdbId(videoId, it) }
                if (remapped != null) {
                    log.d { "Remapped tmdb id for streams: $videoId -> $remapped" }
                    StreamDiagnostics.log("remap $videoId → $remapped")
                } else {
                    log.w { "No IMDb id for tmdb:$tmdbId ($type) — tt-only stream addons stay unreachable" }
                    StreamDiagnostics.log("remap FAILED $videoId → no imdb id on tmdb")
                }
                // Re-enter either way. On failure `imdbVideoId` stays null and the second pass
                // matches exactly as the first did, so whatever addons DID accept the tmdb id are
                // still fetched — the resolution failing must not cost the user a working source.
                // `videoId` stays the ORIGINAL — the second pass needs both ids. parentMetaId passes
                // through untouched; it keys the binge-group cache, not an addon request.
                // W4: a lookup that returned after a newer load (or clear) took over is refused by
                // its claim; cancellation alone misses a lookup that ignores it.
                load(
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    season = season,
                    episode = episode,
                    manualSelection = manualSelection,
                    forceRefresh = forceRefresh,
                    imdbVideoId = remapped,
                    remapAttempted = true,
                    searchGeneration = pluginGeneration,
                    worldRetries = worldRetries,
                    reentry = generation,
                )
            }
            if (state.attach(generation, remapJob)) remapJob.start()
            return
        }

        if (streamAddons.isEmpty() && pluginProviderGroups.isEmpty()) {
            state.publish(generation, StreamsUiState(
                requestToken = requestToken,
                isAnyLoading = false,
                // BUG-74: a `tmdb:` id that reached here either had no IMDb equivalent or found no
                // addon willing to take either form. Either way the id — not the user's addon
                // list — is why nothing was asked, and saying so is the whole point of the split.
                emptyStateReason = if (tmdbId != null) {
                    StreamsEmptyStateReason.IncompatibleContentId
                } else {
                    StreamsEmptyStateReason.NoCompatibleAddons
                },
            ))
            return
        }

        // Initialise loading placeholders
        val installedAddonOrder = streamAddons.map { it.addonName }
        val initialGroups = StreamAutoPlaySelector.orderAddonStreams(streamAddons.map { addon ->
            AddonStreamGroup(
                addonName = addon.addonName,
                addonId = addon.addonId,
                streams = emptyList(),
                isLoading = true,
            )
        } + pluginProviderGroups.map { providerGroup ->
            AddonStreamGroup(
                addonName = providerGroup.addonName,
                addonId = providerGroup.addonId,
                streams = emptyList(),
                isLoading = true,
            )
        }, installedAddonOrder)
        val isInitiallyLoading = initialGroups.any { it.isLoading }
        state.publish(generation, StreamsUiState(
            requestToken = requestToken,
            groups = initialGroups,
            activeAddonIds = initialGroups.map { it.addonId }.toSet(),
            installedAddonIds = streamAddons.map { it.addonId }.toSet(),
            isAnyLoading = isInitiallyLoading,
            emptyStateReason = null,
            isDirectAutoPlayFlow = isDirectAutoPlayFlow,
            showDirectAutoPlayOverlay = isDirectAutoPlayFlow,
        ))

        val searchTargets = StreamSearchTargets(
            type = type,
            videoId = videoId,
            season = season,
            episode = episode,
            streamAddons = streamAddons,
            pluginProviderGroups = pluginProviderGroups,
            debrid = StreamSearchEnvironment.debrid(),
            pluginGeneration = pluginGeneration,
            environment = environment,
        )
        val searchProfileId = StreamSearchEnvironment.profileId()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val installedAddonNames = installedAddonOrder.toSet()
            val installedAddonIds = streamAddons.map { it.addonId }.toSet()
            var autoSelectTriggered = false
            var timeoutElapsed = false

            // W4: every write of this load goes through here, so a superseded load (a newer load,
            // clear, cancelLoading) cannot land a late write on the state that replaced it, even
            // from a write already in flight on another thread when the job was cancelled.
            fun updateIfCurrent(transform: (StreamsUiState) -> StreamsUiState) {
                state.updateIfCurrent(generation, transform)
            }

            fun evaluateAutoPlay(bingeGroupOnly: Boolean = false): StreamAutoPlayEvaluation =
                StreamAutoPlaySelector.evaluateAutoPlayStream(
                    streams = state.value.groups.flatMap { it.streams },
                    mode = autoPlayMode,
                    regexPattern = playerSettings.streamAutoPlayRegex,
                    source = playerSettings.streamAutoPlaySource,
                    installedAddonNames = installedAddonNames,
                    selectedAddons = playerSettings.streamAutoPlaySelectedAddons,
                    selectedPlugins = playerSettings.streamAutoPlaySelectedPlugins,
                    preferredBingeGroup = persistedBingeGroup,
                    preferBingeGroupInSelection = persistedBingeGroup != null,
                    bingeGroupOnly = bingeGroupOnly,
                    debridEnabled = debridSettings.canResolvePlayableLinks,
                    activeResolverProviderId = debridSettings.activeResolverProviderId,
                    // beta.19-rc1 verdict (A, BUG-136): tvOS ranks FIRST_STREAM by quality;
                    // mobile stays on list order (StreamAutoPlayPlatform).
                    ranking = StreamAutoPlayPlatform.firstStreamRanking,
                )

            fun settleAutoPlay(evaluation: StreamAutoPlayEvaluation) {
                if (autoSelectTriggered) return
                autoSelectTriggered = true
                updateIfCurrent { current ->
                    if (evaluation.stream == null) {
                        current.copy(
                            autoPlayStream = null,
                            autoPlayCandidates = emptyList(),
                            isDirectAutoPlayFlow = false,
                            showDirectAutoPlayOverlay = false,
                        )
                    } else {
                        current.copy(
                            autoPlayStream = evaluation.stream,
                            autoPlayCandidates = evaluation.readyStreams,
                        )
                    }
                }
            }

            fun updateAutoPlayAfterStreamsChanged() {
                if (!isDirectAutoPlayFlow || autoSelectTriggered) return

                val earlyEvaluation = when {
                    timeoutElapsed -> evaluateAutoPlay()
                    persistedBingeGroup != null -> evaluateAutoPlay(bingeGroupOnly = true)
                    else -> null
                }
                if (earlyEvaluation?.stream != null) {
                    settleAutoPlay(earlyEvaluation)
                    return
                }

                if (
                    state.value.groups.areAutoPlaySourcesLoaded(
                        source = playerSettings.streamAutoPlaySource,
                        installedAddonIds = installedAddonIds,
                    )
                ) {
                    settleAutoPlay(evaluateAutoPlay())
                }
            }

            updateAutoPlayAfterStreamsChanged()

            val timeoutJob = if (isDirectAutoPlayFlow) {
                val timeoutSeconds = playerSettings.streamAutoPlayTimeoutSeconds
                val isUnlimitedTimeout = timeoutSeconds == Int.MAX_VALUE
                // Timeout semantics:
                // - 0 (instant): timeoutElapsed immediately, full select on each response
                // - 1-30 (bounded): wait the configured delay, then full select
                // - unlimited (Int.MAX_VALUE): timeoutElapsed immediately, full select on each response,
                //   with 60s hard fallback to stream picker
                if (timeoutSeconds <= 0 || isUnlimitedTimeout) {
                    timeoutElapsed = true
                    // For unlimited: launch a hard 60s fallback to dismiss overlay
                    if (isUnlimitedTimeout) {
                        launch {
                            delay(60_000L)
                            if (!autoSelectTriggered) {
                                settleAutoPlay(evaluateAutoPlay())
                            }
                        }
                    } else {
                        null
                    }
                } else {
                    // Bounded timeout (1-30s)
                    launch {
                        delay(timeoutSeconds * 1_000L)
                        timeoutElapsed = true
                        if (!autoSelectTriggered) {
                            val allStreams = state.value.groups.flatMap { it.streams }
                            if (allStreams.isNotEmpty()) {
                                val evaluation = evaluateAutoPlay()
                                if (evaluation.stream != null || !evaluation.hasPendingDebridCandidate) {
                                    settleAutoPlay(evaluation)
                                }
                            }
                        }
                    }
                }
            } else {
                null
            }

            // W4 (upstream 8fba6c71e / 4c414a5f4): the fan-out and the debrid cache check run once
            // in the shared search session, joined here; this load only presents what arrives.
            val accumulator = StreamSearchAccumulator(
                installedAddonOrder = installedAddonOrder,
                pluginProviderGroups = pluginProviderGroups,
                present = { group -> presentSearchGroup(group, streamBadgeRules, debridSettings) },
                debridSettings = debridSettings,
            )
            var rebuild = false
            StreamSearchSessions.search(
                profileId = searchProfileId,
                targets = searchTargets,
                forceRefresh = forceRefresh,
                onRebuild = { rebuild = true },
            ).collect { completion ->
                updateIfCurrent(accumulator.record(completion))
                updateAutoPlayAfterStreamsChanged()
            }
            // Review r10 findings: built for another profile or account, so nothing ran. The load is
            // rebuilt in the current world (after a profile change in progress has finished) instead
            // of settling on an empty list; its claim is refused if a newer load or a clear took over.
            if (rebuild && worldRetries < STREAM_SEARCH_MAX_WORLD_RETRIES) {
                ActiveProfileProvider.transition.first { !it.changing }
                load(
                    type = type,
                    videoId = videoId,
                    parentMetaId = parentMetaId,
                    season = season,
                    episode = episode,
                    manualSelection = manualSelection,
                    forceRefresh = forceRefresh,
                    imdbVideoId = imdbVideoId,
                    remapAttempted = remapAttempted,
                    worldRetries = worldRetries + 1,
                    reentry = generation,
                )
                return@launch
            }
            // A search dropped before it finished (a forced refresh elsewhere, eviction, a wipe)
            // leaves its remaining sources without a result.
            updateIfCurrent { it.withoutPendingGroups() }

            launch {
                DirectDebridStreamPreparer.prepare(
                    streams = state.value.groups
                        .filter { it.addonId in installedAddonIds }
                        .flatMap { it.streams },
                    season = season,
                    episode = episode,
                    playerSettings = playerSettings,
                    installedAddonNames = installedAddonNames,
                ) { original, prepared ->
                    updateIfCurrent { current ->
                        current.copy(
                            groups = DirectDebridStreamPreparer.replacePreparedStream(
                                groups = current.groups,
                                original = original,
                                prepared = prepared,
                                eligibleGroupIds = installedAddonIds,
                            ),
                        )
                    }
                    updateAutoPlayAfterStreamsChanged()
                }
            }

            if (isDirectAutoPlayFlow && !autoSelectTriggered) {
                settleAutoPlay(evaluateAutoPlay())
            }
            timeoutJob?.cancel()
        }
        if (state.attach(generation, job, searchTargets.key(searchProfileId), imdbVideoId)) job.start()
    }

    /**
     * W4 (review r1): a repeated request may keep the current state only while the session store
     * still serves the very search it came from: same key now (profile, add-ons and the ids they
     * are asked with, plugin groups, debrid account) and held (running, or finished and within its
     * reuse time). States that are no session's keep the old rule.
     */
    private fun StreamLoadRecord.isStillServed(type: String, videoId: String, season: Int?, episode: Int?, pluginUiState: PluginsUiState): Boolean {
        val key = searchKey ?: return true
        return StreamSearchRequests.currentKey(type, videoId, season, episode, imdbVideoId, pluginUiState) == key &&
            StreamSearchSessions.isHeld(key)
    }

    fun selectFilter(addonId: String?) {
        state.update { it.copy(selectedFilter = addonId) }
    }

    fun consumeAutoPlay() {
        state.forgetRequest {
            it.copy(
                autoPlayStream = null,
                autoPlayCandidates = emptyList(),
                isDirectAutoPlayFlow = false,
                showDirectAutoPlayOverlay = false,
            )
        }
    }

    fun skipAutoPlayStream(stream: StreamItem): Boolean {
        var hasNext = false
        state.update { current ->
            val failedIndex = current.autoPlayCandidates.indexOf(stream)
            val remaining = if (failedIndex >= 0) {
                current.autoPlayCandidates.drop(failedIndex + 1)
            } else {
                current.autoPlayCandidates.drop(1)
            }
            hasNext = remaining.isNotEmpty()
            current.copy(
                autoPlayStream = remaining.firstOrNull(),
                autoPlayCandidates = remaining,
                isDirectAutoPlayFlow = remaining.isNotEmpty(),
                showDirectAutoPlayOverlay = remaining.isNotEmpty(),
            )
        }
        return hasNext
    }

    fun cancelLoading() {
        // W4 (review r1): the state stops following its search here, so the next identical load
        // replays the search (cheap while it is held) instead of keeping this settled snapshot.
        state.release { current ->
            if (!current.isAnyLoading && current.groups.none { it.isLoading }) {
                current
            } else {
                val updatedGroups = current.groups.map { it.settledUnanswered() }
                current.copy(
                    groups = updatedGroups,
                    isAnyLoading = false,
                    emptyStateReason = if (updatedGroups.isEmpty()) {
                        current.emptyStateReason
                    } else {
                        updatedGroups.toEmptyStateReason(anyLoading = false)
                    },
                )
            }
        }
    }

    fun clear() {
        state.release { StreamsUiState() }
    }

    fun setOverlayVisible(visible: Boolean, message: String? = null) {
        state.update { it.copy(showDirectAutoPlayOverlay = visible, overlayMessage = message) }
    }

    /** Tests: the jobs of this repository's loads that have not ended yet. */
    internal fun liveJobs(): List<Job> = scope.coroutineContext.job.children.toList()
}

