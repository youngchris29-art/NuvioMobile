package com.nuvio.app.features.details

import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.features.library.LibraryClock
import com.nuvio.app.features.tmdb.TmdbService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object ImdbEpisodeRatingsRepository {
    private data class CacheEntry(
        val ratings: Map<Pair<Int, Int>, Double>,
        val expiresAtMs: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("ImdbEpisodeRatings"))
    private val mutex = Mutex()
    private val cache = mutableMapOf<String, CacheEntry>()
    private val inFlight = mutableMapOf<String, Deferred<Map<Pair<Int, Int>, Double>>>()

    suspend fun getEpisodeRatings(
        imdbId: String?,
        tmdbId: Int?,
    ): Map<Pair<Int, Int>, Double> {
        val normalizedImdbId = normalizeImdbId(imdbId)
        val normalizedTmdbId = tmdbId?.takeIf { it > 0 }
        if (normalizedImdbId == null && normalizedTmdbId == null) return emptyMap()

        val cacheKey = normalizedImdbId?.let { "imdb:$it" } ?: "tmdb:$normalizedTmdbId"
        val now = currentTimeMs()
        mutex.withLock {
            cache[cacheKey]?.let { cached ->
                if (cached.expiresAtMs > now) return cached.ratings
                cache.remove(cacheKey)
            }
        }

        val deferred = mutex.withLock {
            inFlight[cacheKey] ?: scope.async {
                try {
                    fetchEpisodeRatings(
                        imdbId = normalizedImdbId,
                        tmdbId = normalizedTmdbId,
                    ).also { ratings ->
                        mutex.withLock {
                            cache[cacheKey] = CacheEntry(
                                ratings = ratings,
                                expiresAtMs = currentTimeMs() + CACHE_TTL_MS,
                            )
                        }
                    }
                } finally {
                    mutex.withLock {
                        inFlight.remove(cacheKey)
                    }
                }
            }.also { created ->
                inFlight[cacheKey] = created
            }
        }

        return deferred.await()
    }

    fun clearCache() {
        cache.clear()
        inFlight.clear()
    }

    private suspend fun fetchEpisodeRatings(
        imdbId: String?,
        tmdbId: Int?,
    ): Map<Pair<Int, Int>, Double> =
        fetchEpisodeRatings(
            imdbId = imdbId,
            tmdbId = tmdbId,
            tmdbKeyed = SeriesGraphApi::getSeasonRatings,
            resolveTmdbId = { id -> TmdbService.ensureTmdbId(videoId = id, mediaType = "tv") },
            canUseSeriesGraph = ImdbEpisodeRatingsConfig.IMDB_RATINGS_API_BASE_URL.isNotBlank(),
        )

    /**
     * The lookup, with its network sources injected so it can be tested: SeriesGraph by TMDB id.
     * Upstream `9490c37aa5` dropped the IMDb-keyed tapframe host that used to be tried first (it no
     * longer resolves). With no SeriesGraph base URL ([canUseSeriesGraph] false) that request would
     * return nothing, so the TMDB lookup is skipped too.
     */
    internal suspend fun fetchEpisodeRatings(
        imdbId: String?,
        tmdbId: Int?,
        tmdbKeyed: suspend (Int) -> List<SeriesGraphSeasonRatingsDto>,
        resolveTmdbId: suspend (String) -> String?,
        canUseSeriesGraph: Boolean = true,
    ): Map<Pair<Int, Int>, Double> {
        if (!canUseSeriesGraph) return emptyMap()

        // Fork: most add-ons (Cinemeta included) give IMDb ids only, so there is no TMDB id for
        // SeriesGraph. Resolve one through TMDB's find-by-IMDb lookup (cached in TmdbService).
        val resolvedTmdbId = tmdbId ?: imdbId?.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { resolveTmdbId(id) }
                .onFailure { error -> if (error is CancellationException) throw error }
                .getOrNull()
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        }
        if (resolvedTmdbId != null) {
            return toRatingsMap(tmdbKeyed(resolvedTmdbId))
        }

        return emptyMap()
    }

    private fun toRatingsMap(payload: List<SeriesGraphSeasonRatingsDto>): Map<Pair<Int, Int>, Double> =
        buildMap {
            payload.forEach { season ->
                season.episodes.orEmpty().forEach { episode ->
                    val seasonNumber = episode.seasonNumber ?: return@forEach
                    val episodeNumber = episode.episodeNumber ?: return@forEach
                    val voteAverage = episode.voteAverage?.takeIf { it > 0.0 } ?: return@forEach
                    put(seasonNumber to episodeNumber, voteAverage)
                }
            }
        }

    private fun normalizeImdbId(value: String?): String? =
        value
            ?.trim()
            ?.substringBefore(':')
            ?.takeIf { it.startsWith("tt", ignoreCase = true) }

    private fun currentTimeMs(): Long = LibraryClock.nowEpochMs()

    private const val CACHE_TTL_MS = 30L * 60L * 1000L
}
