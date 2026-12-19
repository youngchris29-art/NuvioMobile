package com.nuvio.app.features.mdblist

import com.nuvio.app.features.tmdb.TmdbSeasonEpisode
import com.nuvio.app.features.tmdb.TmdbSeasonListSource
import com.nuvio.app.features.tracking.AddonEpisodeListSource
import com.nuvio.app.features.trakt.EpisodeMappingEntry
import io.ktor.utils.io.errors.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.TimeSource

internal const val MDBLIST_TEST_TIME = "2026-09-06T00:00:00Z"

internal class MdbListTestSyncStorage : MdbListSyncStorage {
    val profiles = mutableMapOf<Int, String>()
    var failSave = false
    var failLoad = false
    var beforeSave: suspend () -> Unit = {}

    override suspend fun load(profileId: Int): String? {
        if (failLoad) throw IOException("Disk unavailable")
        return profiles[profileId]
    }
    override suspend fun save(profileId: Int, payload: String, checkScope: () -> Unit) {
        beforeSave()
        checkScope()
        if (failSave) throw IOException("Disk unavailable")
        profiles[profileId] = payload
    }
    override suspend fun remove(profileId: Int, checkScope: () -> Unit) {
        checkScope()
        profiles.remove(profileId)
    }
}

internal class MdbListTestSyncRemote : MdbListSyncRemote {
    val calls = mutableListOf<String>()
    var beforeActivities: suspend () -> Unit = {}
    var activities = MdbListActivities(mapOf("journal_at" to null), MDBLIST_TEST_TIME)
    var watched = emptyList<MdbListWatchedRecord>()
    var playback = emptyList<MdbListPlayback>()
    var dropped = emptyList<MdbListDroppedRecord>()
    var error: Exception? = null

    override suspend fun activities(): MdbListActivities {
        calls += "activities"
        beforeActivities()
        error?.let { throw it }
        return activities
    }
    override suspend fun watched() = watched.also { calls += "watched" }
    override suspend fun playback() = playback.also { calls += "playback" }
    override suspend fun dropped() = dropped.also { calls += "dropped" }
    override suspend fun journal(since: String) = MdbListPage<MdbListJournalRecord>(emptyList()).also { calls += "journal" }
}

internal class MdbListSyncTestHarness(coroutineScope: CoroutineScope) {
    val http = MdbListTestHarness().apply {
        now = mdbListTimestamp(MDBLIST_TEST_TIME)
        connected(expiresIn = 30L * 24 * 60 * 60 * 1_000)
        store.saveUser(MdbListUser(42, "viewer"), store.scope())
    }
    val activeProfile = MutableStateFlow(1)
    val storage = MdbListTestSyncStorage()
    val remote = MdbListTestSyncRemote()
    val repository = MdbListSyncRepository(
        storage, http.store, http.api, activeProfile, coroutineScope, { http.now },
        coroutineScope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    ) { remote }

    fun seed(snapshot: MdbListSyncSnapshot = snapshot(), profileId: Int = 1) {
        storage.profiles[profileId] = Json.encodeToString(snapshot)
    }

    fun snapshot(accountId: Long = 42) = MdbListSyncSnapshot(
        accountId, watched = listOf(mdbListTestMovie()), activities = remote.activities,
        watermark = MDBLIST_TEST_TIME, checkedAtEpochMs = http.now, isInitialized = true
    )

    fun switch(profileId: Int, accountId: Long? = null) {
        // The profile's stored sign-in is written before the store selects it, as the app has it on
        // disk before a switch: the sync collector (keyed on the active profile and the auth scope)
        // never observes the profile signed out, which would remove its seeded snapshot (O1b, 2026-12-18).
        val seededBeforeSelect = accountId != null && http.store.scope().profileId != profileId
        if (seededBeforeSelect) {
            http.persistence.write(
                profileId,
                switchJson.encodeToString(
                    MdbListStoredAuth(
                        tokens = MdbListTokens("access-one", "refresh-one", http.now + 120_000L),
                        user = MdbListUser(accountId, "viewer-$accountId"),
                    ),
                ),
            )
        }
        activeProfile.value = profileId
        http.store.selectProfile(profileId)
        if (accountId != null && !seededBeforeSelect) {
            http.connected()
            http.store.saveUser(MdbListUser(accountId, "viewer-$accountId"), http.store.scope())
        }
    }

    private val switchJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * BUG-282 (pre-existing, MDBList wave): MdbListSyncRepository's collector clears the published
     * projection and reloads it on every sign-in generation change (a switch's `connected()` or
     * `selectProfile`), and its stale check and clear run outside the repository mutex. A load the test
     * runs itself (`ensureLoaded`) can publish between that check and that clear and be wiped, and the
     * row can be present before the clear lands (O1b 12-18, solo run 1; O1b 12-19, ProviderCachedFirstTest in
     * a full run). So a test does not load the repository itself after a switch: it waits until the
     * collector's own load has published the current scope with [expected] rows ([rows], the caller's
     * provider snapshot), which comes after the collector's clear. This is that wait, not slack. It goes away
     * when the MDBList wave moves the collector's stale check and clear under the repository mutex.
     * Fails by [what] after 10 s.
     */
    suspend fun awaitCollectorPublished(what: String, expected: Int = 1, rows: () -> Int) = withContext(Dispatchers.Default) {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val scope = http.store.scope()
            if (repository.state.value.scope == scope && rows() == expected) return@withContext
            check(start.elapsedNow().inWholeMilliseconds < 10_000) {
                "$what: MDBList's collector never published $expected row(s) on scope $scope: state scope=${repository.state.value.scope} snapshot=${repository.currentSnapshot()}"
            }
            delay(5)
        }
    }
}

internal fun mdbListTestMovie(id: Long = 1) = MdbListWatchedRecord(
    MdbListItemType.MOVIE, MdbListMedia(MdbListIds(imdb = "tt$id", tmdb = id), "Movie $id"), MDBLIST_TEST_TIME
)

internal fun mdbListTestEpisode(season: Int = 1, episode: Int = 1, watchedAt: String = MDBLIST_TEST_TIME) =
    mdbListTestMovie().copy(type = MdbListItemType.EPISODE, season = season, episode = episode, watchedAt = watchedAt)

internal fun mdbListTestPlayback(progress: Float = 40f, timestamp: String = MDBLIST_TEST_TIME) = MdbListPlayback(
    7, MdbListItemType.MOVIE, mdbListTestMovie().media, progress, timestamp
)

/**
 * Fake add-on side of the episode remap: one show, [seasons] episodes per season, video ids
 * `<contentId>:<season>:<episode>`, titles from [titles] (`season to episode` → title).
 */
internal open class MdbListTestAddonEpisodes(
    var seasons: List<Int> = emptyList(),
    var titles: Map<Pair<Int, Int>, String> = emptyMap(),
    var airDates: Map<Pair<Int, Int>, String> = emptyMap(),
    /** First episode number per season (default 1): an add-on that numbers season 2 from 13. */
    var firstEpisode: Map<Int, Int> = emptyMap(),
) : AddonEpisodeListSource {
    val calls = mutableListOf<Pair<String, String>>()
    /** The add-on set / metadata language stamp; bump it to invalidate what was built on it. */
    var generation: Any = 0
    /** When set, every fetch suspends on it first (cancellation and generation-change tests). */
    var gate: CompletableDeferred<Unit>? = null
    override fun generation(): Any = generation
    val refreshes = mutableListOf<Boolean>()
    override suspend fun episodes(contentId: String, contentType: String, refresh: Boolean): List<EpisodeMappingEntry> {
        calls += contentId to contentType
        refreshes += refresh
        gate?.await()
        return seasons.flatMapIndexed { index, count ->
            val season = index + 1
            val first = firstEpisode[season] ?: 1
            (first until first + count).map { episode ->
                EpisodeMappingEntry(season, episode, titles[season to episode], "$contentId:$season:$episode", airDates[season to episode])
            }
        }
    }
}

/** Fake TMDB side: show [tmdbShowId] with [seasons] episodes per season, titles from [titles]. */
internal class MdbListTestTmdbSeasons(
    var seasons: List<Int> = emptyList(),
    var titles: Map<Pair<Int, Int>, String> = emptyMap(),
    var airDates: Map<Pair<Int, Int>, String> = emptyMap(),
    var tmdbShowId: Int = 1,
    var lookup: Map<String, Int> = emptyMap(),
    /** Seasons whose episode request fails (null), as a TMDB outage would. */
    var failingSeasons: Set<Int> = emptySet(),
    /** Seasons whose episode list comes back with this many episodes fewer than advertised. */
    var shortSeasons: Map<Int, Int> = emptyMap(),
) : TmdbSeasonListSource {
    val calls = mutableListOf<String>()
    override suspend fun seasonEpisodeCounts(tmdbShowId: Int): Map<Int, Int>? {
        calls += "counts:$tmdbShowId"
        if (tmdbShowId != this.tmdbShowId) return null
        return seasons.mapIndexed { index, count -> index + 1 to count }.toMap()
    }
    override suspend fun seasonEpisodes(tmdbShowId: Int, season: Int): List<TmdbSeasonEpisode>? {
        calls += "season:$tmdbShowId:$season"
        if (season in failingSeasons) return null
        val count = (seasons.getOrNull(season - 1) ?: return emptyList()) - (shortSeasons[season] ?: 0)
        return (1..count).map { TmdbSeasonEpisode(it, titles[season to it], airDates[season to it]) }
    }
    override suspend fun findTmdbShowId(imdbId: String?, tvdbId: String?): Int? {
        calls += "find:${imdbId ?: ""}:${tvdbId ?: ""}"
        return lookup[imdbId] ?: lookup[tvdbId]
    }
}

/** A mapping service over the two fakes; the defaults know no show, so nothing is ever remapped. */
internal fun mdbListTestEpisodeMappings(
    addon: MdbListTestAddonEpisodes = MdbListTestAddonEpisodes(),
    tmdb: MdbListTestTmdbSeasons = MdbListTestTmdbSeasons(),
    scope: CoroutineScope? = null,
    timeSource: TimeSource = TimeSource.Monotonic,
) = MdbListEpisodeMappingService(addon, tmdb, scope, timeSource)
