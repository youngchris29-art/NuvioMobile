@file:OptIn(ExperimentalObjCRefinement::class)

package com.nuvio.app.features.trakt

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.tracking.AddonEpisodeListService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.time.TimeSource

private const val BASE_URL = "https://api.trakt.tv"

private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")
private val COLLAPSED_SPACES = Regex("\\s+")
private val titleMutex = Mutex()
private val normalizedTitleCache = mutableMapOf<String, String>()

/**
 * Handles episode number remapping between addon metadata (which may use multi-season
 * numbering for anime) and Trakt (which often uses absolute/single-season numbering).
 *
 * Example: An addon lists "Attack on Titan" as S1E1–S1E25, S2E1–S2E12, etc.
 * Trakt may list it as S1E1–S1E87 (absolute numbering).
 *
 * This service detects the mismatch and provides bidirectional mapping.
 */
object TraktEpisodeMappingService {
    private val log = Logger.withTag("TraktEpMapSvc")
    private val json = Json { ignoreUnknownKeys = true }

    private val cacheMutex = Mutex()
    private val mappingCache = mutableMapOf<String, EpisodeMappingEntry>()
    private val reverseMappingCache = mutableMapOf<String, EpisodeMappingEntry>()
    // Add-on episode lists live in AddonEpisodeListService (upstream facf25ec3), shared with the
    // MDBList remap so both trackers fetch each show once.
    private val traktEpisodesCache = mutableMapOf<String, List<EpisodeMappingEntry>>()
    // In-flight dedup: prevents multiple concurrent coroutines from fetching
    // the same show's Trakt seasons simultaneously.
    private val traktEpisodesInFlight = mutableMapOf<String, CompletableDeferred<List<EpisodeMappingEntry>>>()

    var normalizeTitleCount = 0L
    var normalizeTitleTimeNs = 0L
    var resolveAddonCalls = 0L
    var resolveAddonTimeMs = 0L
    var resolveForwardCalls = 0L
    var resolveForwardTimeMs = 0L
    val getAddonCalls: Long get() = AddonEpisodeListService.fetchCalls
    val getAddonMisses: Long get() = AddonEpisodeListService.fetchMisses
    var getAddonTimeMs = 0L
    var getTraktCalls = 0L
    var getTraktMisses = 0L
    var getTraktTimeMs = 0L

    fun logAndResetStats() {
        log.i {
            """
            [TraktMappingStats]
            - resolveAddonEpisodeMapping: ${resolveAddonCalls} calls, ${resolveAddonTimeMs}ms total
            - resolveEpisodeMapping: ${resolveForwardCalls} calls, ${resolveForwardTimeMs}ms total
            - getAddonEpisodes: ${getAddonCalls} calls (${getAddonMisses} misses), ${getAddonTimeMs}ms total
            - getTraktEpisodes: ${getTraktCalls} calls (${getTraktMisses} misses), ${getTraktTimeMs}ms total
            - normalizeEpisodeTitle: ${normalizeTitleCount} calls, ${normalizeTitleTimeNs / 1_000_000.0}ms total
            """.trimIndent()
        }
        normalizeTitleCount = 0L
        normalizeTitleTimeNs = 0L
        resolveAddonCalls = 0L
        resolveAddonTimeMs = 0L
        resolveForwardCalls = 0L
        resolveForwardTimeMs = 0L
        AddonEpisodeListService.fetchCalls = 0L
        AddonEpisodeListService.fetchMisses = 0L
        getAddonTimeMs = 0L
        getTraktCalls = 0L
        getTraktMisses = 0L
        getTraktTimeMs = 0L
    }

    // ── Public API ────────────────────────────────────────────────────────

    /**
     * Pre-fetches both addon and Trakt episode data for [contentIds] in parallel so that
     * subsequent mapping calls hit caches. Limits concurrency to [concurrency].
     */
    @HiddenFromObjC
    suspend fun prefetchEpisodes(
        contentIds: List<String>,
        concurrency: Int = 8,
        credential: TraktCredential?,
    ) {
        val unique = contentIds.distinct()
        if (unique.isEmpty()) return
        val semaphore = Semaphore(concurrency)
        coroutineScope {
            unique.forEach { contentId ->
                launch {
                    semaphore.withPermit {
                        getAddonEpisodes(contentId, "series")
                    }
                }
                val showLookupId = resolveShowLookupId(contentId, null)
                if (showLookupId != null) {
                    launch {
                        semaphore.withPermit {
                            getTraktEpisodes(showLookupId, credential)
                        }
                    }
                }
            }
        }
    }

    /**
     * Resolves the Trakt-side season/episode for a given addon season/episode.
     * Used when pushing watched status TO Trakt (forward mapping: addon → Trakt).
     *
     * Returns null if no remapping is needed (same structure) or if mapping fails.
     */
    @HiddenFromObjC
    suspend fun resolveEpisodeMapping(
        contentId: String?,
        contentType: String?,
        videoId: String?,
        season: Int?,
        episode: Int?,
        episodeTitle: String? = null,
        credential: TraktCredential?,
    ): EpisodeMappingEntry? {
        val startTime = TimeSource.Monotonic.markNow()
        resolveForwardCalls++
        try {
            val key = cacheKey(contentId, contentType, videoId, season, episode) ?: return null
            cacheMutex.withLock {
                mappingCache[key]?.let { return it }
            }

            val requestedSeason = season ?: return null
            val requestedEpisode = episode ?: return null
            val resolvedContentId = contentId?.takeIf { it.isNotBlank() } ?: return null
            val resolvedContentType = contentType?.takeIf { it.isNotBlank() } ?: return null

            val addonEpisodes = getAddonEpisodes(resolvedContentId, resolvedContentType)
            if (addonEpisodes.isEmpty()) return null

            val showLookupId = resolveShowLookupId(contentId = resolvedContentId, videoId = videoId) ?: return null
            val traktEpisodes = getTraktEpisodes(showLookupId, credential)
            if (traktEpisodes.isEmpty()) return null

            if (hasSameSeasonStructure(addonEpisodes, traktEpisodes)) {
                return null
            }

            val mapped = remapEpisodeByTitleOrIndex(
                requestedSeason = requestedSeason,
                requestedEpisode = requestedEpisode,
                requestedVideoId = videoId,
                requestedTitle = episodeTitle,
                addonEpisodes = addonEpisodes,
                traktEpisodes = traktEpisodes,
            ) ?: return null

            cacheMutex.withLock {
                mappingCache[key] = mapped
            }
            return mapped
        } finally {
            resolveForwardTimeMs += startTime.elapsedNow().inWholeMilliseconds
        }
    }

    /**
     * Resolves the addon-side season/episode for a given Trakt season/episode.
     * Used when reading progress FROM Trakt to find the correct addon episode
     * (reverse mapping: Trakt → addon).
     *
     * Returns null if no remapping is needed or if mapping fails.
     */
    @HiddenFromObjC
    suspend fun resolveAddonEpisodeMapping(
        contentId: String?,
        contentType: String?,
        season: Int?,
        episode: Int?,
        episodeTitle: String? = null,
        credential: TraktCredential?,
    ): EpisodeMappingEntry? {
        val startTime = TimeSource.Monotonic.markNow()
        resolveAddonCalls++
        try {
            val requestedSeason = season ?: return null
            val requestedEpisode = episode ?: return null
            val resolvedContentId = contentId?.takeIf { it.isNotBlank() } ?: return null
            val resolvedContentType = contentType?.takeIf { it.isNotBlank() } ?: return null

            val reverseKey = reverseCacheKey(
                contentId = resolvedContentId,
                contentType = resolvedContentType,
                season = requestedSeason,
                episode = requestedEpisode,
                title = episodeTitle,
            )
            cacheMutex.withLock {
                reverseMappingCache[reverseKey]?.let { return it }
            }

            val addonEpisodes = getAddonEpisodes(resolvedContentId, resolvedContentType)
            if (addonEpisodes.isEmpty()) return null

            val showLookupId = resolveShowLookupId(contentId = resolvedContentId, videoId = null) ?: return null
            val traktEpisodes = getTraktEpisodes(showLookupId, credential)
            if (traktEpisodes.isEmpty()) return null

            val addonHasEpisode = addonEpisodes.any {
                it.season == requestedSeason && it.episode == requestedEpisode
            }
            if (addonHasEpisode && hasSameSeasonStructure(addonEpisodes, traktEpisodes)) {
                return null
            }

            val mapped = reverseRemapEpisodeByTitleOrIndex(
                requestedSeason = requestedSeason,
                requestedEpisode = requestedEpisode,
                requestedTitle = episodeTitle,
                addonEpisodes = addonEpisodes,
                traktEpisodes = traktEpisodes,
            ) ?: return null

            cacheMutex.withLock {
                reverseMappingCache[reverseKey] = mapped
            }
            return mapped
        } finally {
            resolveAddonTimeMs += startTime.elapsedNow().inWholeMilliseconds
        }
    }

    suspend fun getCachedEpisodeMapping(
        contentId: String?,
        contentType: String?,
        videoId: String?,
        season: Int?,
        episode: Int?,
    ): EpisodeMappingEntry? {
        val key = cacheKey(contentId, contentType, videoId, season, episode) ?: return null
        return cacheMutex.withLock { mappingCache[key] }
    }

    @HiddenFromObjC
    suspend fun prefetchEpisodeMapping(
        contentId: String?,
        contentType: String?,
        videoId: String?,
        season: Int?,
        episode: Int?,
        credential: TraktCredential?,
    ): EpisodeMappingEntry? {
        return resolveEpisodeMapping(contentId, contentType, videoId, season, episode, credential = credential)
    }

    fun clearCache() {
        mappingCache.clear()
        reverseMappingCache.clear()
        AddonEpisodeListService.clearCache()
        traktEpisodesCache.clear()
    }

    // ── Season structure comparison ───────────────────────────────────────

    fun hasSameSeasonStructure(
        addonEpisodes: List<EpisodeMappingEntry>,
        traktEpisodes: List<EpisodeMappingEntry>,
    ): Boolean {
        val addonPerSeason = addonEpisodes.groupBy { it.season }.mapValues { it.value.size }
        val traktPerSeason = traktEpisodes.groupBy { it.season }.mapValues { it.value.size }
        return addonPerSeason == traktPerSeason
    }

    // ── Forward mapping: addon → Trakt ──────────────────────────────────

    suspend fun remapEpisodeByTitleOrIndex(
        requestedSeason: Int,
        requestedEpisode: Int,
        requestedVideoId: String?,
        requestedTitle: String?,
        addonEpisodes: List<EpisodeMappingEntry>,
        traktEpisodes: List<EpisodeMappingEntry>,
    ): EpisodeMappingEntry? {
        return remapEpisodeBetweenLists(
            requestedSeason = requestedSeason,
            requestedEpisode = requestedEpisode,
            requestedVideoId = requestedVideoId,
            requestedTitle = requestedTitle,
            sourceEpisodes = addonEpisodes,
            targetEpisodes = traktEpisodes,
        )
    }

    // ── Reverse mapping: Trakt → addon ──────────────────────────────────

    suspend fun reverseRemapEpisodeByTitleOrIndex(
        requestedSeason: Int,
        requestedEpisode: Int,
        requestedTitle: String?,
        addonEpisodes: List<EpisodeMappingEntry>,
        traktEpisodes: List<EpisodeMappingEntry>,
    ): EpisodeMappingEntry? {
        return remapEpisodeBetweenLists(
            requestedSeason = requestedSeason,
            requestedEpisode = requestedEpisode,
            requestedVideoId = null,
            requestedTitle = requestedTitle,
            sourceEpisodes = traktEpisodes,
            targetEpisodes = addonEpisodes,
        )
    }

    private suspend fun remapEpisodeBetweenLists(
        requestedSeason: Int,
        requestedEpisode: Int,
        requestedVideoId: String?,
        requestedTitle: String?,
        sourceEpisodes: List<EpisodeMappingEntry>,
        targetEpisodes: List<EpisodeMappingEntry>,
    ): EpisodeMappingEntry? {
        if (sourceEpisodes.isEmpty() || targetEpisodes.isEmpty()) return null

        val orderedSourceEpisodes = sourceEpisodes
            .sortedWith(compareBy(EpisodeMappingEntry::season, EpisodeMappingEntry::episode))
        val orderedTargetEpisodes = targetEpisodes
            .sortedWith(compareBy(EpisodeMappingEntry::season, EpisodeMappingEntry::episode))

        val currentSourceEpisode = requestedVideoId
            ?.takeIf { it.isNotBlank() }
            ?.let { videoId -> orderedSourceEpisodes.firstOrNull { it.videoId == videoId } }
            ?: orderedSourceEpisodes.firstOrNull {
                it.season == requestedSeason && it.episode == requestedEpisode
            }
            ?: return null

        val normalizedTitle = normalizeEpisodeTitle(requestedTitle ?: currentSourceEpisode.title)
        if (isUsefulEpisodeTitle(normalizedTitle)) {
            val titleMatches = mutableListOf<EpisodeMappingEntry>()
            for (episode in orderedTargetEpisodes) {
                if (normalizeEpisodeTitle(episode.title) == normalizedTitle) {
                    titleMatches.add(episode)
                }
            }
            if (titleMatches.size == 1) {
                return titleMatches.first()
            }
        }

        val sourceIndex = orderedSourceEpisodes.indexOf(currentSourceEpisode)
        if (sourceIndex !in orderedTargetEpisodes.indices) return null

        return orderedTargetEpisodes[sourceIndex]
    }

    // ── Addon episodes (shared with the MDBList remap) ──────────────────

    private suspend fun getAddonEpisodes(
        contentId: String,
        contentType: String,
    ): List<EpisodeMappingEntry> {
        val startTime = TimeSource.Monotonic.markNow()
        try {
            return AddonEpisodeListService.episodes(contentId, contentType)
        } finally {
            getAddonTimeMs += startTime.elapsedNow().inWholeMilliseconds
        }
    }

    // ── Trakt episodes fetching ─────────────────────────────────────────

    /**
     * O2 B1a (R6, 2.5.2): the seasons GET carries the [credential] its caller was issued; with none,
     * no request (the caller uses the raw numbers). Joining another caller's in-flight lookup is B16.
     */
    private suspend fun getTraktEpisodes(showLookupId: String, credential: TraktCredential?): List<EpisodeMappingEntry> {
        getTraktCalls++
        cacheMutex.withLock {
            traktEpisodesCache[showLookupId]?.let { return it }
        }

        val existingDeferred = cacheMutex.withLock { traktEpisodesInFlight[showLookupId] }
        if (existingDeferred != null) {
            return try { existingDeferred.await() } catch (_: Exception) { emptyList() }
        }

        val deferred = CompletableDeferred<List<EpisodeMappingEntry>>()
        val weOwn = cacheMutex.withLock {
            traktEpisodesCache[showLookupId]?.let { return it }
            // Codex r2 P2: no credential, no flight of our own: a later caller with one is never left joined to it.
            if (credential == null) return emptyList()
            if (traktEpisodesInFlight.containsKey(showLookupId)) {
                false
            } else {
                traktEpisodesInFlight[showLookupId] = deferred
                true
            }
        }
        if (!weOwn) {
            val other = cacheMutex.withLock { traktEpisodesInFlight[showLookupId] }
            return try { other?.await() ?: emptyList() } catch (_: Exception) { emptyList() }
        }

        getTraktMisses++
        val startTime = TimeSource.Monotonic.markNow()
        val headers = credential?.headers ?: run {
            cleanupTraktFlight(showLookupId, deferred)
            return emptyList()
        }

        // Trakt API: GET /shows/{id}/seasons?extended=episodes
        val url = "$BASE_URL/shows/$showLookupId/seasons?extended=episodes"
        val payload = try {
            httpGetTextWithHeaders(url = url, headers = headers)
        } catch (e: CancellationException) {
            // Codex r3 P2: a cancelled flight is completed and removed too, so no joined caller waits forever.
            cleanupTraktFlight(showLookupId, deferred)
            throw e
        } catch (e: Exception) {
            log.w { "getTraktEpisodes: seasons request failed id=$showLookupId: ${e.message}" }
            null
        } ?: run {
            getTraktTimeMs += startTime.elapsedNow().inWholeMilliseconds
            cleanupTraktFlight(showLookupId, deferred)
            return emptyList()
        }

        val traktEpisodes = parseTraktSeasonsPayload(payload)
        withContext(NonCancellable) { cacheMutex.withLock {
            traktEpisodesCache[showLookupId] = traktEpisodes
        } }
        deferred.complete(traktEpisodes)
        cleanupTraktFlight(showLookupId, deferred)
        getTraktTimeMs += startTime.elapsedNow().inWholeMilliseconds
        return traktEpisodes
    }

    /** Codex r2 P2: a flight always completes (empty on a failure) before it is removed, so no joined caller waits forever. */
    // Codex r4 P2: cancellation-safe for every caller; it waits only on cacheMutex, whose holders never suspend.
    private suspend fun cleanupTraktFlight(showLookupId: String, deferred: CompletableDeferred<List<EpisodeMappingEntry>>) = withContext(NonCancellable) {
        deferred.complete(emptyList())
        cacheMutex.withLock { traktEpisodesInFlight.remove(showLookupId) }
    }

    private fun parseTraktSeasonsPayload(payload: String): List<EpisodeMappingEntry> {
        val seasons = runCatching {
            json.decodeFromString<List<TraktSeasonDto>>(payload)
        }.getOrNull() ?: return emptyList()

        return seasons
            .asSequence()
            .filter { (it.number ?: 0) > 0 } // Skip specials (season 0)
            .sortedBy { it.number }
            .flatMap { seasonDto ->
                seasonDto.episodes.orEmpty().asSequence().mapNotNull { episodeDto ->
                    val seasonNumber = episodeDto.season ?: seasonDto.number ?: return@mapNotNull null
                    val episodeNumber = episodeDto.number ?: return@mapNotNull null
                    EpisodeMappingEntry(
                        season = seasonNumber,
                        episode = episodeNumber,
                        title = episodeDto.title,
                    )
                }
            }
            .toList()
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun resolveShowLookupId(contentId: String?, videoId: String?): String? {
        val contentIds = parseTraktContentIds(contentId)
        if (contentIds.hasAnyId()) {
            return when {
                !contentIds.imdb.isNullOrBlank() -> contentIds.imdb
                contentIds.trakt != null -> contentIds.trakt.toString()
                !contentIds.slug.isNullOrBlank() -> contentIds.slug
                else -> null
            }
        }

        val videoIds = parseTraktContentIds(videoId)
        return when {
            !videoIds.imdb.isNullOrBlank() -> videoIds.imdb
            videoIds.trakt != null -> videoIds.trakt.toString()
            !videoIds.slug.isNullOrBlank() -> videoIds.slug
            else -> null
        }
    }

    private fun TraktExternalIds.hasAnyId(): Boolean =
        !imdb.isNullOrBlank() || trakt != null || !slug.isNullOrBlank()

    private fun cacheKey(
        contentId: String?,
        contentType: String?,
        videoId: String?,
        season: Int?,
        episode: Int?,
    ): String? {
        val resolvedContentId = contentId?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val resolvedContentType = contentType?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val resolvedSeason = season ?: return null
        val resolvedEpisode = episode ?: return null
        val resolvedVideoId = videoId?.trim().orEmpty()
        return "$resolvedContentType|$resolvedContentId|$resolvedVideoId|$resolvedSeason|$resolvedEpisode"
    }

    private fun reverseCacheKey(
        contentId: String,
        contentType: String,
        season: Int,
        episode: Int,
        title: String?,
    ): String {
        val normalizedTitle = title?.trim()?.lowercase().orEmpty()
        return "reverse|${contentType.trim().lowercase()}|${contentId.trim()}|$season|$episode|$normalizedTitle"
    }

    private suspend fun normalizeEpisodeTitle(title: String?): String {
        val startTime = TimeSource.Monotonic.markNow()
        normalizeTitleCount++
        try {
            if (title == null) return ""
            return titleMutex.withLock {
                normalizedTitleCache.getOrPut(title) {
                    title.lowercase()
                        .replace(NON_ALPHANUMERIC, " ")
                        .trim()
                        .replace(COLLAPSED_SPACES, " ")
                }
            }
        } finally {
            normalizeTitleTimeNs += startTime.elapsedNow().inWholeNanoseconds
        }
    }

    private fun isUsefulEpisodeTitle(normalizedTitle: String): Boolean {
        if (normalizedTitle.isBlank()) return false
        if (normalizedTitle.matches(Regex("episode \\d+"))) return false
        if (normalizedTitle.matches(Regex("ep \\d+"))) return false
        if (normalizedTitle.matches(Regex("e \\d+"))) return false
        return true
    }
}

// ── Data classes ────────────────────────────────────────────────────────

data class EpisodeMappingEntry(
    val season: Int,
    val episode: Int,
    val title: String? = null,
    val videoId: String? = null,
    /** `YYYY-MM-DD` when the source lists one; a second identity signal beside the title. */
    val airDate: String? = null,
)

// ── Trakt API DTOs for seasons endpoint ─────────────────────────────────

@Serializable
private data class TraktSeasonDto(
    @SerialName("number") val number: Int? = null,
    @SerialName("episodes") val episodes: List<TraktSeasonEpisodeDto>? = null,
)

@Serializable
private data class TraktSeasonEpisodeDto(
    @SerialName("number") val number: Int? = null,
    @SerialName("season") val season: Int? = null,
    @SerialName("title") val title: String? = null,
)
