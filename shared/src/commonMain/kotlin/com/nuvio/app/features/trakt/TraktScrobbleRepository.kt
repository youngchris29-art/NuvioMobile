@file:OptIn(ExperimentalObjCRefinement::class)

package com.nuvio.app.features.trakt

import co.touchlab.kermit.Logger
import com.nuvio.app.core.build.AppVersionConfig
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.watchstate.OwnerGate
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.tracking.TrackingScrobbler
import com.nuvio.app.features.tracking.TrackingSeekScrobblePolicy
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.nuvio.app.features.profiles.MAX_PROFILES
import kotlin.time.Instant
import kotlin.random.Random

sealed interface TraktScrobbleItem {
    val itemKey: String

    data class Movie(
        val title: String?,
        val year: Int?,
        val ids: TraktExternalIds,
    ) : TraktScrobbleItem {
        override val itemKey: String =
            "movie:${ids.imdb ?: ids.tmdb ?: ids.trakt ?: title.orEmpty()}:${year ?: 0}"
    }

    data class Episode(
        val showTitle: String?,
        val showYear: Int?,
        val showIds: TraktExternalIds,
        val season: Int,
        val number: Int,
        val episodeTitle: String?,
    ) : TraktScrobbleItem {
        override val itemKey: String =
            "episode:${showIds.imdb ?: showIds.tmdb ?: showIds.trakt ?: showTitle.orEmpty()}:$season:$number"
    }
}

// Fork: public (upstream: internal) — shared tests consume these cross-module.
data class TraktEpisodeMappingInput(
    val contentId: String,
    val contentType: String,
    val videoId: String?,
    val season: Int,
    val episode: Int,
    val episodeTitle: String?,
)

fun TrackingMediaReference.toTraktEpisodeMappingInput(): TraktEpisodeMappingInput? {
    val episodeReference = episode ?: return null
    val season = episodeReference.season ?: return null
    val contentId = catalog?.contentId?.takeIf(String::isNotBlank)
        ?: ids.imdb?.takeIf(String::isNotBlank)
        ?: ids.tmdb?.let { value -> "tmdb:$value" }
        ?: ids.trakt?.let { value -> "trakt:$value" }
        ?: return null
    return TraktEpisodeMappingInput(
        contentId = contentId,
        contentType = catalog?.contentType?.takeIf(String::isNotBlank) ?: "series",
        videoId = catalog?.videoId?.takeIf(String::isNotBlank),
        season = season,
        episode = episodeReference.number,
        episodeTitle = episodeReference.title,
    )
}

object TraktScrobbleRepository : TrackingScrobbler {
    override val providerId: TrackingProviderId = TrackingProviderId.TRAKT
    override val seekScrobblePolicy: TrackingSeekScrobblePolicy =
        TrackingSeekScrobblePolicy.STOP_AND_RESTART

    private val log = Logger.withTag("TraktScrobble")

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("TraktScrobbleRepository"),
    )

    /** The request path, write-ahead queue and replay (BUG-220), wired to the real singletons. */
    private val engine = TraktScrobbleEngine(
        activeProfileId = { ActiveProfileProvider.activeProfileId },
        currentCredential = ::replayCredential,
        isAuthenticated = { TraktAuthRepository.isAuthenticated.value },
        authenticatedChanges = { TraktAuthRepository.isAuthenticated },
        accountSlug = ::replayAccountSlug,
        refreshAccount = {
            runCatching { TraktAuthRepository.refreshUserSettings() }
                .onFailure { error -> if (error is CancellationException) throw error }
        },
        http = { method, url, body, credential, extraHeaders ->
            runCatching { httpRequestRaw(method = method, url = url, headers = extraHeaders + credential.headers, body = body) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    log.w(error) { "Trakt $method ${url.substringBefore('?')} transport failure" }
                }
                .getOrNull()
                ?.let { response ->
                    TraktHttpReply(
                        status = response.status,
                        statusText = response.statusText,
                        body = response.body,
                        url = response.url,
                        headers = response.headers,
                    )
                }
        },
        refreshProgress = {
            runCatching { TraktProgressRepository.invalidateAndRefresh() }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    log.w { "Failed to refresh Trakt progress after stop: ${error.message}" }
                }
        },
        port = LivePort,
        replayOwner = ::replayOwner,
        queue = TraktPendingScrobbleStopQueue(
            load = TraktPendingScrobbleStopStorage::load,
            save = TraktPendingScrobbleStopStorage::save,
            clear = TraktPendingScrobbleStopStorage::clear,
            now = TraktPlatformClock::nowEpochMs,
        ),
        now = TraktPlatformClock::nowEpochMs,
        // O2 B1a (2.6.5): a random 128-bit id; the queue refuses a clash.
        newId = { Random.nextBytes(16).joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') } },
        scope = scope,
        appVersion = AppVersionConfig.VERSION_NAME,
        parseIsoMs = TraktPlatformClock::parseIsoDateTimeToEpochMs,
        formatIsoMs = { ms -> Instant.fromEpochMilliseconds(ms).toString() },
        trace = ::trace,
        debug = { message -> log.d { message() } },
        warn = { message -> log.w { message } },
    )

    /** O2 B1a (2.4.4 item 4): the live half, every read and write for a viewing's owner. */
    private object LivePort : TraktOwnerPort {
        override fun holds(owner: PlaybackOwner): Boolean = OwnerGate.holds(owner)

        override fun connection(owner: PlaybackOwner): TraktOwnerConnection? = TraktAuthRepository.connectionFor(owner)

        override suspend fun credential(owner: PlaybackOwner): TraktCredential? = TraktAuthRepository.credentialFor(owner)

        override suspend fun refreshProgress(owner: PlaybackOwner) {
            runCatching { TraktProgressRepository.invalidateAndRefresh(owner) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    log.w { "Failed to refresh Trakt progress after stop: ${error.message}" }
                }
        }

        override suspend fun refreshAccount(owner: PlaybackOwner, signIn: Long) {
            runCatching { TraktAuthRepository.refreshUserSettings(owner, signIn) }
                .onFailure { error -> if (error is CancellationException) throw error }
        }
    }

    /** The replay's longest wait for its slot's owner to load (IZ = A). */
    private const val REPLAY_OWNER_WAIT_MS = 30_000L

    /**
     * O2 B2 (item 1, IZ = A): whom a replay of [profileId] is for. Base mode: the slot (B26). Barrier mode:
     * the owner loaded at [profileId], waited for outside any lock (a launch drain is requested before the
     * load); another slot's owner, or none within the wait, runs nothing. IZ = B is the bare capture.
     */
    private suspend fun replayOwner(profileId: Int): TraktCallOwner? {
        if (!IdentityGate.barrierMode) return TraktCallOwner.Slot(profileId)
        val owner = withTimeoutOrNull(REPLAY_OWNER_WAIT_MS) {
            combine(IdentityGate.state, WatchStateOwner.installedSeq) { _, _ -> PlaybackOwner.capture() }.first { it != null }
        }
        if (owner?.ref?.slot == profileId) return TraktCallOwner.Owned(owner)
        trace("[WatchState] tracker skipped reason=${if (owner == null) "unowned" else "slotChanged"} provider=trakt site=replay slot=$profileId")
        return null
    }

    /** Base mode, B26: the Slot path's current-slot credential; none in barrier mode. */
    @OptIn(CurrentProfileCredentials::class)
    private suspend fun replayCredential(): TraktCredential? =
        if (IdentityGate.barrierMode) null else TraktAuthRepository.credentialForCurrent().credential

    /** Base mode, B26: the Slot path's account slug; none in barrier mode. */
    @OptIn(CurrentProfileCredentials::class)
    private fun replayAccountSlug(): String? = if (IdentityGate.barrierMode) null else TraktAuthRepository.currentAccountSlug()

    /**
     * BUG-220 queue/replay lines. Kermit goes to os_log on Apple, which the device console pipe
     * (`devicectl --console`, scripts/device/console.sh) cannot see, so these are mirrored to
     * stdout (the SubtitleRepository precedent). They carry item keys and progress, never headers.
     */
    private fun trace(message: String) {
        log.i { message }
        println("[TraktScrobble] $message")
    }

    init {
        TrackingProviderRegistry.registerScrobbler(this)
    }

    /** Forces this object's initializer (and therefore its registry registration) to run. */
    fun ensureRegistered() = Unit

    /**
     * Provider-neutral scrobble entry point used by [TrackingScrobbleCoordinator].
     *
     * Phase 1 note: the player still calls [scrobbleStart]/[scrobbleStop] directly, so this path
     * is the registered seam rather than the live one. Both funnel into the same [sendScrobble]
     * dedupe/retry machinery, so wiring the coordinator up later changes no Trakt behaviour.
     */
    override suspend fun scrobble(
        owner: PlaybackOwner,
        action: TrackingScrobbleAction,
        event: TrackingScrobbleEvent,
    ) {
        // O2 B1b (9c item 3): the owner passed in, the external return's saved one, checked by the
        // coordinator. Nothing here captures; the issuer refuses an owner that no longer holds.
        val item = buildItem(event.media, TraktAuthRepository.credentialFor(owner)) ?: return
        engine.send(TraktCallOwner.Owned(owner), action.wireValue, item, event.progressPercent.toFloat())
    }

    private suspend fun buildItem(media: TrackingMediaReference, credential: TraktCredential?): TraktScrobbleItem? {
        val ids = TraktExternalIds(
            trakt = media.ids.trakt?.toTraktIntOrNull(),
            imdb = media.ids.imdb?.takeIf(String::isNotBlank),
            tmdb = media.ids.tmdb?.toTraktIntOrNull(),
        )
        if (!ids.hasAnyId()) return null
        if (media.kind == TrackingMediaKind.MOVIE) {
            return TraktScrobbleItem.Movie(
                title = media.title,
                year = media.year,
                ids = ids,
            )
        }

        val mappingInput = media.toTraktEpisodeMappingInput() ?: return null
        val mappedEpisode = TraktEpisodeMappingService.resolveEpisodeMapping(
            contentId = mappingInput.contentId,
            contentType = mappingInput.contentType,
            videoId = mappingInput.videoId,
            season = mappingInput.season,
            episode = mappingInput.episode,
            episodeTitle = mappingInput.episodeTitle,
            credential = credential,
        )
        return TraktScrobbleItem.Episode(
            showTitle = media.title,
            showYear = media.year,
            showIds = ids,
            season = mappedEpisode?.season ?: mappingInput.season,
            number = mappedEpisode?.episode ?: mappingInput.episode,
            episodeTitle = mappingInput.episodeTitle,
        )
    }

    /** O2 B1a (B4): a viewing's start, for its captured [owner]; refused once it no longer holds. */
    suspend fun scrobbleStart(owner: PlaybackOwner, item: TraktScrobbleItem, progressPercent: Float) =
        engine.send(TraktCallOwner.Owned(owner), "start", item, progressPercent)

    /** O2 B1a (B4, I6): a viewing's stop, queued and sent for [owner] only while it holds. */
    suspend fun scrobbleStop(owner: PlaybackOwner, item: TraktScrobbleItem, progressPercent: Float) =
        engine.send(TraktCallOwner.Owned(owner), "stop", item, progressPercent)

    /** Row IT (B26): composeApp's base-mode start, on beta.30's slot path. Nothing in barrier mode (r9b). */
    @CurrentProfileCredentials
    @HiddenFromObjC
    suspend fun scrobbleStartCurrent(profileId: Int, item: TraktScrobbleItem, progressPercent: Float) {
        if (IdentityGate.barrierMode) return
        engine.send(TraktCallOwner.Slot(profileId), "start", item, progressPercent)
    }

    /** Row IT (B26): composeApp's base-mode stop, on beta.30's slot path. Nothing in barrier mode (r9b). */
    @CurrentProfileCredentials
    @HiddenFromObjC
    suspend fun scrobbleStopCurrent(profileId: Int, item: TraktScrobbleItem, progressPercent: Float) {
        if (IdentityGate.barrierMode) return
        engine.send(TraktCallOwner.Slot(profileId), "stop", item, progressPercent)
    }

    /**
     * BUG-231: the playing session's position, called by the players on their progress tick. With
     * Trakt as the watch progress source the resume position exists only on Trakt, and Trakt
     * learns it from the session's stop; a crash or force-quit never sends one. This keeps the
     * position as a provisional pending stop (throttled in the outbox) that the next launch
     * replays. Nothing is sent to Trakt here.
     */
    suspend fun noteSessionProgress(owner: PlaybackOwner, item: TraktScrobbleItem, progressPercent: Float): Boolean =
        engine.noteSessionProgress(TraktCallOwner.Owned(owner), item, progressPercent)

    /** O2 B1a (R6, T-B17): the item for [owner]'s viewing; the episode mapping carries [owner]'s credential. */
    suspend fun buildItem(
        owner: PlaybackOwner,
        contentType: String,
        parentMetaId: String,
        videoId: String?,
        title: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        releaseInfo: String? = null,
    ): TraktScrobbleItem? = buildItemWith(
        TraktAuthRepository.credentialFor(owner), contentType, parentMetaId, videoId, title, seasonNumber, episodeNumber, episodeTitle, releaseInfo,
    )

    /** Row IT (B26): composeApp's base-mode item, mapped with the current profile's credential. Null in barrier mode (r9b). */
    @CurrentProfileCredentials
    @HiddenFromObjC
    suspend fun buildItemCurrent(
        contentType: String,
        parentMetaId: String,
        videoId: String?,
        title: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        releaseInfo: String? = null,
    ): TraktScrobbleItem? {
        if (IdentityGate.barrierMode) return null
        return buildItemWith(
            TraktAuthRepository.credentialForCurrent().credential, contentType, parentMetaId, videoId, title, seasonNumber, episodeNumber, episodeTitle, releaseInfo,
        )
    }

    private suspend fun buildItemWith(
        credential: TraktCredential?,
        contentType: String,
        parentMetaId: String,
        videoId: String?,
        title: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        releaseInfo: String? = null,
    ): TraktScrobbleItem? {
        val normalizedType = contentType.trim().lowercase()
        var ids = parseTraktContentIds(parentMetaId)

        // Fallback: if parentMetaId doesn't resolve to valid Trakt IDs, try videoId.
        // Some addons use non-standard contentId (e.g. "tun_tt7821582") but set a
        // valid IMDB/TMDB videoId (e.g. "tt7821582:3:7").
        if (!ids.hasAnyId() && !videoId.isNullOrBlank() && videoId != parentMetaId) {
            ids = parseTraktContentIds(videoId)
        }

        // Don't send scrobble if we still have no valid Trakt IDs — would cause
        // title-based fuzzy match on Trakt API resulting in wrong show matched.
        if (!ids.hasAnyId()) return null

        val parsedYear = extractTraktYear(releaseInfo)

        return if (
            normalizedType in listOf("series", "tv", "show", "tvshow") &&
            seasonNumber != null &&
            episodeNumber != null
        ) {
            val mappedEpisode = TraktEpisodeMappingService.resolveEpisodeMapping(
                contentId = parentMetaId,
                contentType = contentType,
                videoId = videoId,
                season = seasonNumber,
                episode = episodeNumber,
                episodeTitle = episodeTitle,
                credential = credential,
            )
            TraktScrobbleItem.Episode(
                showTitle = title,
                showYear = parsedYear,
                showIds = ids,
                season = mappedEpisode?.season ?: seasonNumber,
                number = mappedEpisode?.episode ?: episodeNumber,
                episodeTitle = episodeTitle,
            )
        } else {
            TraktScrobbleItem.Movie(
                title = title,
                year = parsedYear,
                ids = ids,
            )
        }
    }

    // ── BUG-220 pending-stop replay ─────────────────────────────────────────────────────────

    /**
     * Profile-selection hook (tvOS fan-out after `traktAuth`, composeApp's adapter): every launch
     * enters through it, so this is the launch drain. The first call arms the auth watcher, which
     * drains again whenever Trakt auth turns on (device-flow connect, credential sync pull).
     */
    fun onProfileChanged(profileId: Int) = engine.onProfileChanged(profileId)

    fun requestPendingStopReplay(profileId: Int = ActiveProfileProvider.activeProfileId) =
        engine.requestReplay(profileId)

    suspend fun replayPendingStops(profileId: Int = ActiveProfileProvider.activeProfileId): TraktPendingStopDrainResult =
        engine.replay(profileId)

    /** Trakt disconnect: never replay this profile's stops into the next account connected. */
    suspend fun clearPendingStops(profileId: Int) = engine.clearPendingStops(profileId)

    /** O1a r6 (finding 2): clears only if [stillOwned], decided in the clear's own commit section. */
    suspend fun clearPendingStops(profileId: Int, stillOwned: () -> Boolean) = engine.clearPendingStops(profileId, stillOwned)

    /** Profile removal (non-suspending caller). */
    fun clearPendingStopsAsync(profileId: Int) = engine.clearPendingStopsAsync(profileId)

    /** Sign-out: every profile slot's queue (the keys themselves are erased via AccountDataStores). */
    fun clearLocalState() = engine.onAccountDataWiped(1..MAX_PROFILES)
}

private fun Long.toTraktIntOrNull(): Int? = takeIf { value -> value in 1L..Int.MAX_VALUE.toLong() }?.toInt()
