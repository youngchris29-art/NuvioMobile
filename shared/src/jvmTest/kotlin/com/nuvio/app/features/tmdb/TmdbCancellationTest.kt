package com.nuvio.app.features.tmdb

import com.nuvio.app.features.collection.CollectionSource
import com.nuvio.app.features.collection.TmdbCollectionSourceResolver
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.watchstate.FakeTraktHttps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A TMDB request cancelled in flight is not "TMDB has nothing": nothing is answered or cached from it. */
class TmdbCancellationTest {
    private lateinit var server: FakeTraktHttps
    private lateinit var previousVerifier: HostnameVerifier
    private lateinit var previousSettings: TmdbSettings

    @BeforeTest
    fun fakeTmdb() {
        server = FakeTraktHttps()
        // The fake's certificate names api.trakt.tv; these requests go to another host.
        previousVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        previousSettings = TmdbSettingsRepository.snapshot()
        TmdbSettingsRepository.setApiKey("test-key")
        TmdbSettingsRepository.setEnabled(true)
    }

    @AfterTest
    fun restore() {
        // The settings are written to the test JVM's storage, which later tests read.
        TmdbSettingsRepository.setEnabled(previousSettings.enabled)
        TmdbSettingsRepository.setApiKey(previousSettings.apiKey)
        server.close()
        HttpsURLConnection.setDefaultHostnameVerifier(previousVerifier)
    }

    @Test
    fun aCancelledTrailerRequestIsNotRememberedAsNoTrailers() {
        server.reply("/3/movie/701", 200, """{"id":701,"title":"Film"}""")
        val videos = server.hold(
            "/3/movie/701/videos",
            200,
            """{"results":[{"id":"v","key":"abc","name":"Trailer","site":"YouTube","type":"Trailer","official":true}]}""",
        )
        assertCancelled(inFlight = { videos }) { enrich(701) }

        assertEquals(listOf("abc"), runBlocking { enrich(701) }.trailers.map { it.key })
    }

    @Test
    fun aCancelledCollectionRequestIsNotRememberedAsNoCollection() {
        server.reply("/3/movie/703", 200, """{"id":703,"title":"Film","belongs_to_collection":{"id":9,"name":"Saga"}}""")
        val collection = server.hold("/3/collection/9", 200, """{"name":"Saga","parts":[{"id":1,"title":"One"}]}""")
        assertCancelled(inFlight = { collection }) { enrich(703) }

        assertEquals(listOf("One"), runBlocking { enrich(703) }.collectionItems.map { it.name })
    }

    @Test
    fun aCancelledEnglishNamesRequestDoesNotCacheTheEnrichment() {
        val credits = "/3/movie/704/credits"
        val cast = """{"cast":[{"id":1,"name":"山田","original_name":"山田"}]}"""
        server.reply("/3/movie/704", 200, """{"id":704,"title":"Before"}""")
        val localized = server.hold(credits, 200, cast)
        assertCancelled(
            inFlight = {
                // Both languages use one path: the second hold catches the English request.
                assertTrue(localized.awaitArrived())
                val english = server.hold(credits, 200, cast)
                localized.release()
                english
            },
        ) { enrich(704, language = "fr") }

        // A cached enrichment would still carry the first title.
        server.reply("/3/movie/704", 200, """{"id":704,"title":"After"}""")
        assertEquals("After", runBlocking { enrich(704, language = "fr") }.name)
    }

    @Test
    fun aCancelledHeaderRequestIsNotRememberedAsABareHeader() {
        val company = server.hold("/3/company/71", 200, """{"id":71,"name":"Studio","description":"About it"}""")
        assertCancelled(inFlight = { company }) { browse() }

        assertEquals("About it", runBlocking { browse() }?.header?.description)
    }

    @Test
    fun aCancelledShowLookupIsNotAnAnswer() {
        val byImdb = server.hold("/3/find/tt77", 200, """{"tv_results":[{"id":77}]}""")
        assertCancelled(inFlight = { byImdb }) { TmdbSeasonListService.findTmdbShowId(imdbId = "tt77", tvdbId = null) }

        val byTvdb = server.hold("/3/find/78", 200, """{"tv_results":[{"id":78}]}""")
        assertCancelled(inFlight = { byTvdb }) { TmdbSeasonListService.findTmdbShowId(imdbId = null, tvdbId = "78") }

        val seasons = server.hold("/3/tv/79", 200, """{"seasons":[{"season_number":1,"episode_count":8}]}""")
        assertCancelled(inFlight = { seasons }) { TmdbSeasonListService.seasonEpisodeCounts(79) }
    }

    @Test
    fun aCancelledCollectionSourceIsCancelledNotMissing() {
        val list = server.hold("/3/list/7", 200, """{"page":1,"total_pages":1,"items":[]}""")
        val source = CollectionSource(provider = "tmdb", tmdbSourceType = "LIST", tmdbId = 7, mediaType = "MOVIE")
        assertCancelled(inFlight = { list }) { TmdbCollectionSourceResolver.resolve(source) }
    }

    /** Cancels [call] while the request [inFlight] names is parked, and checks that it ended as cancelled. */
    private fun assertCancelled(inFlight: () -> FakeTraktHttps.Hold, call: suspend () -> Any?) {
        val ended = CompletableDeferred<Result<Any?>>()
        val caller = CoroutineScope(Dispatchers.Default).launch { ended.complete(runCatching { call() }) }
        val request = inFlight()
        assertTrue(request.awaitArrived())
        caller.cancel()
        request.release()
        val result = runBlocking {
            withTimeout(20_000) {
                caller.join()
                ended.await()
            }
        }
        assertIs<CancellationException>(result.exceptionOrNull(), "a cancelled request was answered: $result")
    }

    private suspend fun enrich(tmdbId: Int, language: String = "en"): MetaDetails = TmdbMetadataService.enrichMeta(
        meta = MetaDetails(id = "tmdb:$tmdbId", type = "movie", name = "From the add-on"),
        fallbackItemId = "tmdb:$tmdbId",
        settings = TmdbSettings(enabled = true, language = language),
    )

    private suspend fun browse(): TmdbEntityBrowseData? = TmdbMetadataService.fetchEntityBrowse(
        entityKind = TmdbEntityKind.COMPANY,
        entityId = 71,
        sourceType = "movie",
        fallbackName = "Studio",
    )
}
