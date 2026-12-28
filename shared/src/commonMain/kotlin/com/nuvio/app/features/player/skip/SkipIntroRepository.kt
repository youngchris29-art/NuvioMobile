package com.nuvio.app.features.player.skip

import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.tmdb.TmdbService
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object SkipIntroRepository {

    private val cache = HashMap<String, List<SkipInterval>>()
    private val animeSkipShowIdCache = HashMap<String, String>()
    private const val NO_ID = "__none__"

    private val introDbConfigured: Boolean
        get() = IntroDbConfig.URL.isNotBlank()

    /**
     * IntroDB movie segments (end credits + post-credits scene). Shares [cache] with the episode
     * lookups (keys are `movie:<imdb>`), so the existing `clear()` also drops these. Upstream cbe4dc0a.
     */
    suspend fun getMovieSkipIntervals(
        contentId: String?,
        videoId: String?,
        requireSkipIntroEnabled: Boolean = true,
    ): List<SkipInterval> {
        if (!introDbConfigured ||
            (requireSkipIntroEnabled && !PlayerSettingsRepository.uiState.value.skipIntroEnabled)
        ) return emptyList()
        val imdbId = resolveMovieSkipImdbId(
            contentId, videoId,
            resolveTmdb = { id ->
                val resolved = TmdbService.tmdbToImdb(id, "movie")
                // TmdbService answers null for any failed request, our own cancellation included.
                if (resolved == null) currentCoroutineContext().ensureActive()
                resolved
            },
            resolveAnime = { source, id -> SimklIdResolver.resolveIds(source, id)?.imdb },
        ) ?: return emptyList()
        // Keyed on the resolved id: times found through a fallback entry are never reused for another title.
        val cacheKey = "movie:$imdbId"
        cache[cacheKey]?.let { return it }
        val data = SkipIntroApi.getIntroDbMovieSegments(imdbId) ?: return emptyList()
        return data.movieSkipIntervals().also { cache[cacheKey] = it }
    }

    suspend fun getSkipIntervals(
        imdbId: String?,
        season: Int,
        episode: Int,
        requireSkipIntroEnabled: Boolean = true,
    ): List<SkipInterval> = coroutineScope {
        if (imdbId == null) return@coroutineScope emptyList()
        val settings = PlayerSettingsRepository.uiState.value
        if (requireSkipIntroEnabled && !settings.skipIntroEnabled) return@coroutineScope emptyList()

        val cacheKey = "$imdbId:$season:$episode"
        cache[cacheKey]?.let { return@coroutineScope it }
        // A lookup with a failed request is not cached, so that it is tried again the next time.
        var complete = true
        val onFailure = { complete = false }

        val introDbDeferred = async {
            if (introDbConfigured) fetchFromIntroDb(imdbId, season, episode, onFailure) else emptyList()
        }
        // Season-aware (Codex r2): an IMDb series spanning several anime seasons resolves to the
        // Simkl entry for THIS season, so AniSkip/Anime-Skip get the right MAL/AniList ids.
        // Upstream aa748fa8 adds a second pass on top of the fork's candidate scan: when the chosen
        // anime entry maps to another TVDB season, follow the entry's `full_anime_seasons` siblings.
        val simklIdsDeferred = async { SimklIdResolver.resolveIdsForImdbEpisode(imdbId, season, episode, onFailure) }
        val simklIds = simklIdsDeferred.await()
        val malId = simklIds?.mal
        val anilistId = simklIds?.anilist

        // Upstream aa748fa8: AniSkip/Anime-Skip number episodes per anime entry, not per TVDB
        // season, so remap TVDB S/E → the entry's own episode (TVDB episode when unmapped).
        // Fork: only fetch the episode map when an anime provider will actually be queried —
        // upstream fetched it for every Simkl-resolved IMDB title, anime or not.
        val animeEpisode = if (simklIds != null && (malId != null || anilistId != null)) {
            SimklIdResolver.animeEpisodeFor(
                SimklIdResolver.getEpisodeMapping(simklIds.simklId, simklIds.type, onFailure),
                season,
                episode,
            )
        } else episode

        val aniSkipDeferred = async {
            if (malId != null) fetchFromAniSkip(malId, animeEpisode, onFailure) else emptyList()
        }
        val animeSkipDeferred = async {
            if (anilistId != null) fetchFromAnimeSkip(anilistId, animeEpisode, season = null, onFailure) else emptyList()
        }

        return@coroutineScope mergeByPriority(
            introDbDeferred.await(),
            aniSkipDeferred.await(),
            animeSkipDeferred.await(),
        ).also { if (complete) cache[cacheKey] = it }
    }

    suspend fun getSkipIntervalsForMal(
        malId: String,
        episode: Int,
        requireSkipIntroEnabled: Boolean = true,
        imdbId: String? = null,
        imdbSeason: Int? = null,
        imdbEpisode: Int? = null,
    ): List<SkipInterval> = coroutineScope {
        val settings = PlayerSettingsRepository.uiState.value
        if (requireSkipIntroEnabled && !settings.skipIntroEnabled) return@coroutineScope emptyList()

        // Codex r1: the IMDB hint tuple changes which IntroDB coordinates are queried, so hinted and
        // unhinted lookups for the same episode must not share a cache slot (upstream shares it).
        val cacheKey = animeCacheKey("mal", malId, episode, imdbId, imdbSeason, imdbEpisode)
        cache[cacheKey]?.let { return@coroutineScope it }
        // A lookup with a failed request is not cached, so that it is tried again the next time.
        var complete = true
        val onFailure = { complete = false }

        val aniSkipDeferred = async { fetchFromAniSkip(malId, episode, onFailure) }

        val simklIdsDeferred = async { SimklIdResolver.resolveIds("mal", malId, onFailure = onFailure) }
        val simklIds = simklIdsDeferred.await()
        val resolvedImdbId = imdbId ?: simklIds?.imdb

        val anilistId = simklIds?.anilist
        val animeSkipDeferred = async {
            if (anilistId != null) fetchFromAnimeSkip(anilistId, episode, season = null, onFailure) else emptyList()
        }

        // Only reach for Simkl's TVDB episode map when IntroDB will actually be queried and the
        // caller gave no season hint.
        val tvdbDeferred = async {
            if (introDbConfigured && resolvedImdbId != null && imdbSeason == null && simklIds != null) {
                SimklIdResolver.resolveEpisodeTvdb("mal", malId, episode, onFailure)
            } else null
        }
        // Fork deviation from upstream f212242a (Codex r1): a missing TVDB mapping only removes the
        // IntroDB lookup — upstream returned early here and dropped the Anime-Skip result too.
        val introDbDeferred = async {
            if (!introDbConfigured || resolvedImdbId == null) return@async emptyList()
            val tvdb = tvdbDeferred.await()
            val introDbSeason = imdbSeason ?: tvdb?.first ?: return@async emptyList()
            val introDbEpisode = imdbEpisode ?: tvdb?.second ?: episode
            fetchFromIntroDb(resolvedImdbId, introDbSeason, introDbEpisode, onFailure)
        }

        return@coroutineScope mergeByPriority(
            introDbDeferred.await(),
            aniSkipDeferred.await(),
            animeSkipDeferred.await(),
        ).also { if (complete) cache[cacheKey] = it }
    }

    suspend fun getSkipIntervalsForKitsu(
        kitsuId: String,
        episode: Int,
        requireSkipIntroEnabled: Boolean = true,
        imdbId: String? = null,
        imdbSeason: Int? = null,
        imdbEpisode: Int? = null,
    ): List<SkipInterval> = coroutineScope {
        val settings = PlayerSettingsRepository.uiState.value
        if (requireSkipIntroEnabled && !settings.skipIntroEnabled) return@coroutineScope emptyList()

        // Codex r1: the IMDB hint tuple changes which IntroDB coordinates are queried, so hinted and
        // unhinted lookups for the same episode must not share a cache slot (upstream shares it).
        val cacheKey = animeCacheKey("kitsu", kitsuId, episode, imdbId, imdbSeason, imdbEpisode)
        cache[cacheKey]?.let { return@coroutineScope it }
        // A lookup with a failed request is not cached, so that it is tried again the next time.
        var complete = true
        val onFailure = { complete = false }

        val simklIdsDeferred = async { SimklIdResolver.resolveIds("kitsu", kitsuId, onFailure = onFailure) }
        val simklIds = simklIdsDeferred.await()
        val malIdStr = simklIds?.mal
        val resolvedImdbId = imdbId ?: simklIds?.imdb

        val aniSkipDeferred = async {
            if (malIdStr != null) fetchFromAniSkip(malIdStr, episode, onFailure) else emptyList()
        }

        val anilistId = simklIds?.anilist
        val animeSkipDeferred = async {
            if (anilistId != null) fetchFromAnimeSkip(anilistId, episode, season = null, onFailure) else emptyList()
        }

        // Only reach for Simkl's TVDB episode map when IntroDB will actually be queried and the
        // caller gave no season hint.
        val tvdbDeferred = async {
            if (introDbConfigured && resolvedImdbId != null && imdbSeason == null && simklIds != null) {
                SimklIdResolver.resolveEpisodeTvdb("kitsu", kitsuId, episode, onFailure)
            } else null
        }
        // Fork deviation from upstream f212242a (Codex r1): a missing TVDB mapping only removes the
        // IntroDB lookup — upstream returned early here and dropped the Anime-Skip result too.
        val introDbDeferred = async {
            if (!introDbConfigured || resolvedImdbId == null) return@async emptyList()
            val tvdb = tvdbDeferred.await()
            val introDbSeason = imdbSeason ?: tvdb?.first ?: return@async emptyList()
            val introDbEpisode = imdbEpisode ?: tvdb?.second ?: episode
            fetchFromIntroDb(resolvedImdbId, introDbSeason, introDbEpisode, onFailure)
        }

        return@coroutineScope mergeByPriority(
            introDbDeferred.await(),
            aniSkipDeferred.await(),
            animeSkipDeferred.await(),
        ).also { if (complete) cache[cacheKey] = it }
    }

    /**
     * Route a content id to the right lookup. Anime served by a Kitsu/MAL-backed addon carries a
     * `kitsu:`/`mal:` id that the IMDB-mapped path can never resolve, so those go to the anime
     * providers directly; everything else keeps the IMDB behaviour.
     *
     * Mirrors mobile's routing in `PlayerScreenRuntimeEffects`. It lives here rather than in the
     * tvOS Swift callers so the prefix parsing exists once instead of once per player screen.
     *
     * `season` is IMDB-space and only used on the IMDB branch. The anime branches carry no IMDB id
     * to hint with, so they leave `getSkipIntervalsForMal`/`ForKitsu`'s `imdbId`/`imdbSeason`/
     * `imdbEpisode` at their defaults and let [SimklIdResolver.resolveEpisodeTvdb] map the anime
     * episode onto TVDB season/episode for IntroDB (upstream f212242a's behaviour for that case).
     * The Swift-facing signature is deliberately unchanged — adding parameters would rewrite the
     * exported ObjC selector both player screens call.
     */
    suspend fun getSkipIntervalsForContentId(
        contentId: String?,
        season: Int,
        episode: Int,
        requireSkipIntroEnabled: Boolean = true,
    ): List<SkipInterval> = when {
        contentId == null -> emptyList()
        contentId.startsWith("mal:") -> getSkipIntervalsForMal(
            malId = contentId.removePrefix("mal:").substringBefore(':'),
            episode = episode,
            requireSkipIntroEnabled = requireSkipIntroEnabled,
        )
        contentId.startsWith("kitsu:") -> getSkipIntervalsForKitsu(
            kitsuId = contentId.removePrefix("kitsu:").substringBefore(':'),
            episode = episode,
            requireSkipIntroEnabled = requireSkipIntroEnabled,
        )
        else -> getSkipIntervals(
            imdbId = contentId,
            season = season,
            episode = episode,
            requireSkipIntroEnabled = requireSkipIntroEnabled,
        )
    }

    private fun animeCacheKey(
        source: String,
        id: String,
        episode: Int,
        imdbId: String?,
        imdbSeason: Int?,
        imdbEpisode: Int?,
    ): String = buildString {
        append(source).append(':').append(id).append(':').append(episode)
        if (imdbId != null || imdbSeason != null || imdbEpisode != null) {
            append(":hint:").append(imdbId ?: "").append(':').append(imdbSeason ?: "").append(':').append(imdbEpisode ?: "")
        }
    }

    /**
     * Merge provider results into one best-of: fill each segment category (opening / ending /
     * recap) from the highest-priority provider that has it. Arguments MUST be passed in priority
     * order: IntroDB (broadest coverage), then AniSkip (equal or better intro/ending coverage than
     * Anime-Skip and always explicit segment ends, upstream 030fe83eb), then Anime-Skip (fills
     * what AniSkip lacks, mostly recaps). A partial result from one provider never shadows a
     * complete segment from another.
     */
    private fun mergeByPriority(vararg providerResults: List<SkipInterval>): List<SkipInterval> {
        val chosen = LinkedHashMap<String, SkipInterval>()
        for (result in providerResults) {
            for (interval in result) {
                val category = segmentCategory(interval.type) ?: continue
                if (category !in chosen) chosen[category] = interval
            }
        }
        return chosen.values.toList()
    }

    private suspend fun fetchFromIntroDb(
        imdbId: String,
        season: Int,
        episode: Int,
        onFailure: () -> Unit,
    ): List<SkipInterval> {
        return skipRequest(emptyList(), onFailure) {
            val data = SkipIntroApi.getIntroDbSegments(imdbId, season, episode)
            if (data == null) {
                onFailure()
                return emptyList()
            }
            listOfNotNull(
                data.intro.toSkipIntervalOrNull("intro"),
                data.recap.toSkipIntervalOrNull("recap"),
                data.outro.toSkipIntervalOrNull("outro"),
            )
        }
    }

    private suspend fun fetchFromAniSkip(malId: String, episode: Int, onFailure: () -> Unit): List<SkipInterval> {
        return skipRequest(emptyList(), onFailure) {
            val response = SkipIntroApi.getAniSkipTimes(malId, episode)
            if (response == null) {
                onFailure()
                return emptyList()
            }
            if (!response.found) return emptyList()
            response.results?.map { result ->
                SkipInterval(
                    startTime = result.interval.startTime,
                    endTime = result.interval.endTime,
                    type = result.skipType,
                    provider = "aniskip",
                )
            } ?: emptyList()
        }
    }

    private suspend fun fetchFromAnimeSkip(
        anilistId: String,
        episode: Int,
        season: Int?,
        onFailure: () -> Unit,
    ): List<SkipInterval> {
        val settings = PlayerSettingsRepository.uiState.value
        val clientId = settings.animeSkipClientId.trim()
        if (clientId.isBlank()) return emptyList()
        if (!settings.animeSkipEnabled) return emptyList()

        return skipRequest(emptyList(), onFailure) {
            val showIds = resolveAnimeSkipShowIds(anilistId, clientId, onFailure)
            if (showIds.isEmpty()) return emptyList()

            for (showId in showIds) {
                val query = "{ findEpisodesByShowId(showId: \"$showId\") { season number baseDuration timestamps { at type { name } } } }"
                val episodes = SkipIntroApi.queryAnimeSkip(clientId, query, onFailure)?.findEpisodesByShowId
                if (episodes == null) {
                    onFailure()
                    continue
                }

                // Upstream 030fe83eb + 68156d224: a show can hold several community entries for
                // the same episode number; take the most complete one, not the first.
                val result = episodes
                    .filter { ep ->
                        ep.number?.toIntOrNull() == episode &&
                            (season == null || ep.season?.toIntOrNull() == season)
                    }
                    .bestAnimeSkipIntervals()
                if (result.isNotEmpty()) return result
            }
            emptyList()
        }
    }

    private suspend fun resolveAnimeSkipShowIds(
        anilistId: String,
        clientId: String,
        onFailure: () -> Unit,
    ): List<String> {
        animeSkipShowIdCache[anilistId]?.let { cached ->
            return if (cached == NO_ID) emptyList() else listOf(cached)
        }
        val query = "{ findShowsByExternalId(service: ANILIST, serviceId: \"$anilistId\") { id } }"
        var complete = true
        val showIds = SkipIntroApi.queryAnimeSkip(clientId, query) {
            complete = false
            onFailure()
        }?.findShowsByExternalId?.map { it.id }
        if (showIds == null) {
            onFailure()
            return emptyList()
        }
        if (!complete) return showIds

        if (showIds.size == 1) animeSkipShowIdCache[anilistId] = showIds[0]
        else if (showIds.isEmpty()) animeSkipShowIdCache[anilistId] = NO_ID
        return showIds
    }

    suspend fun submitIntro(
        imdbId: String,
        season: Int,
        episode: Int,
        startSec: Double,
        endSec: Double,
        segmentType: String,
    ): Boolean {
        val settings = PlayerSettingsRepository.uiState.value
        val apiKey = settings.introDbApiKey.trim()
        if (!settings.introSubmitEnabled || apiKey.isBlank()) return false

        val request = SubmitIntroRequest(
            imdbId = imdbId,
            season = season,
            episode = episode,
            startSec = startSec,
            endSec = endSec,
            startMs = (startSec * 1000).toLong(),
            endMs = (endSec * 1000).toLong(),
            segmentType = segmentType,
        )

        return SkipIntroApi.submitIntro(apiKey, request)
    }

    suspend fun verifyIntroDbApiKey(apiKey: String): Boolean {
        return SkipIntroApi.verifyIntroDbApiKey(apiKey)
    }

    fun clearCache() {
        cache.clear()
        animeSkipShowIdCache.clear()
        SimklIdResolver.clearCache()
    }
}

internal suspend fun resolveMovieSkipImdbId(
    contentId: String?,
    videoId: String?,
    resolveTmdb: suspend (Int) -> String?,
    resolveAnime: suspend (String, String) -> String?,
): String? {
    val ids = listOfNotNull(contentId, videoId).map(String::trim).distinct()
    val imdbPattern = Regex("tt[0-9]+")
    ids.map { it.substringBefore(':') }.firstOrNull { imdbPattern.matches(it) }?.let { return it }
    return ids.firstNotNullOfOrNull { id ->
        val parts = id.split(':')
        val value = parts.getOrNull(1)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: return@firstNotNullOfOrNull null
        when (parts.first().lowercase()) {
            "tmdb" -> value.toIntOrNull()?.takeIf { it > 0 }?.let { resolveTmdb(it) }
            "mal", "kitsu" -> resolveAnime(parts.first().lowercase(), value)
            else -> null
        }?.trim()?.takeIf { imdbPattern.matches(it) }
    }
}

/**
 * The skip category (opening / ending / recap) of a provider segment type, or null for types
 * that are not skippable. Public so the player can key chip state on the category, which stays
 * the same when a chapter-derived interval replaces a provider one (`op` -> `intro`).
 */
fun segmentCategory(type: String): String? = when (type.lowercase()) {
    "intro", "op", "mixed-op" -> "opening"
    "outro", "ed", "mixed-ed", "credits", "ending" -> "ending"
    "recap" -> "recap"
    else -> null
}

/** IntroDB episode segment to interval; rejects missing, non-finite, negative or empty ranges. */
internal fun IntroDbSegment?.toSkipIntervalOrNull(type: String): SkipInterval? {
    if (this == null) return null
    val start = startSec ?: startMs?.let { it / 1000.0 }
    val end = endSec ?: endMs?.let { it / 1000.0 }
    if (start == null || end == null || !start.isFinite() || !end.isFinite() || start < 0 || end <= start) return null
    return SkipInterval(startTime = start, endTime = end, type = type, provider = "introdb")
}

/** Anime-Skip timestamp type name to segment type, or null for types the player does not skip. */
internal fun animeSkipSegmentType(name: String): String? = when (name.lowercase()) {
    "intro", "new intro" -> "op"
    "credits", "new credits" -> "ed"
    "mixed intro" -> "mixed-op"
    "mixed credits" -> "mixed-ed"
    "recap" -> "recap"
    else -> null
}

/**
 * Upstream 68156d224: a show can hold several community entries for the same episode number, some
 * incomplete. Pick the entry covering the most segment categories (opening / ending / recap), then
 * the one with the most segments; on a tie the earlier entry wins.
 */
internal fun List<AnimeSkipEpisode>.bestAnimeSkipIntervals(): List<SkipInterval> =
    map { it.timestamps.orEmpty().toAnimeSkipIntervals(it.baseDuration) }
        .filter { it.isNotEmpty() }
        .maxWithOrNull(
            compareBy<List<SkipInterval>>(
                { intervals -> intervals.mapNotNull { segmentCategory(it.type) }.toSet().size },
                { it.size },
            )
        )
        .orEmpty()

/**
 * Upstream 030fe83eb: Anime-Skip timestamps only mark where a segment starts; each one ends where
 * the next begins. The last timestamp has no known end. Only an ending may run to the end of the
 * episode, and only when it starts in the second half of it (if the duration is known); an
 * open-ended intro or recap is dropped, since stretching it would skip the whole episode. A
 * zero-length segment (two timestamps at the same time) is dropped.
 *
 * Fork: a non-finite or non-positive [baseDuration] counts as unknown.
 */
internal fun List<AnimeSkipTimestamp>.toAnimeSkipIntervals(baseDuration: Double? = null): List<SkipInterval> {
    val duration = baseDuration?.takeIf { it.isFinite() && it > 0.0 }
    val sorted = sortedBy { it.at }
    return sorted.mapIndexedNotNull { i, ts ->
        val type = animeSkipSegmentType(ts.type.name) ?: return@mapIndexedNotNull null
        val next = sorted.getOrNull(i + 1)
        val endTime = when {
            next != null -> next.at.takeIf { it > ts.at } ?: return@mapIndexedNotNull null
            segmentCategory(type) == "ending" && (duration == null || ts.at >= duration / 2) -> Double.MAX_VALUE
            else -> return@mapIndexedNotNull null
        }
        SkipInterval(startTime = ts.at, endTime = endTime, type = type, provider = "animeskip")
    }
}
