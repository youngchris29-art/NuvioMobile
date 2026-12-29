package com.nuvio.app.features.tmdb

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.watchstate.FakeTraktHttps
import kotlinx.coroutines.runBlocking
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A result left short by a failed TMDB request is shown but asked for again; TMDB having nothing is
 * remembered. The caches live as long as the process, so every test uses its own ids.
 */
class TmdbFailedRequestCacheTest {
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

    // A failed request: asked again.

    @Test
    fun aFailedTrailerRequestIsAskedAgain() {
        server.reply("/3/movie/801", 200, """{"id":801,"title":"Film"}""")
        server.reply("/3/movie/801/videos", 503, "{}")
        val short = enrich(801)
        assertEquals("Film", short.name)
        assertTrue(short.trailers.isEmpty())

        server.reply("/3/movie/801/videos", 200, videos("abc"))
        assertEquals(listOf("abc"), enrich(801).trailers.map { it.key })
    }

    @Test
    fun oneFailedSeasonOfTrailersIsAskedAgain() {
        server.reply("/3/tv/802", 200, """{"id":802,"name":"Show","number_of_seasons":2}""")
        server.reply("/3/tv/802/videos", 200, videos())
        server.reply("/3/tv/802/season/1/videos", 200, videos("s1"))
        server.reply("/3/tv/802/season/2/videos", 503, "{}")
        assertEquals(setOf("s1"), trailerKeys(enrich(802, type = "series")))

        server.reply("/3/tv/802/season/2/videos", 200, videos("s2"))
        assertEquals(setOf("s1", "s2"), trailerKeys(enrich(802, type = "series")))
    }

    @Test
    fun aFailedCollectionRequestIsAskedAgain() {
        server.reply("/3/movie/803", 200, filmInCollection(803, "Film", 93))
        server.reply("/3/movie/803/videos", 200, videos())
        server.reply("/3/collection/93", 503, "{}")
        val short = enrich(803)
        assertEquals("Film", short.name)
        assertTrue(short.collectionItems.isEmpty())

        server.reply("/3/collection/93", 200, COLLECTION)
        assertEquals(listOf("One"), enrich(803).collectionItems.map { it.name })
    }

    @Test
    fun aFailedHeaderRequestIsAskedAgain() {
        val pages = listOf(TmdbEntityKind.COMPANY to "/3/company/81", TmdbEntityKind.NETWORK to "/3/network/81")
        for ((kind, path) in pages) {
            server.reply(path, 503, "{}")
            val bare = assertNotNull(browse(81, kind = kind)).header
            assertEquals("Studio", bare.name)
            assertNull(bare.secondaryLabel)

            server.reply(path, 200, """{"id":81,"name":"Studio","headquarters":"Burbank"}""")
            assertEquals("Burbank", browse(81, kind = kind)?.header?.secondaryLabel, path)
        }
    }

    @Test
    fun anUnreadableHeaderAnswerIsAskedAgain() {
        server.reply("/3/company/82", 200, "<html>busy</html>")
        assertNull(assertNotNull(browse(82)).header.secondaryLabel)

        server.reply("/3/company/82", 200, """{"id":82,"name":"Studio","headquarters":"Burbank"}""")
        assertEquals("Burbank", browse(82)?.header?.secondaryLabel)
    }

    // TMDB has nothing: remembered.

    @Test
    fun anEmptyTrailerListIsRemembered() {
        // The failed collection keeps the enrichment itself uncached, so the second list can only
        // come from the trailer cache.
        server.reply("/3/movie/804", 200, filmInCollection(804, "Film", 94))
        server.reply("/3/movie/804/videos", 200, videos())
        server.reply("/3/collection/94", 503, "{}")
        assertTrue(enrich(804).trailers.isEmpty())

        server.reply("/3/movie/804/videos", 200, videos("late"))
        assertTrue(enrich(804).trailers.isEmpty())
    }

    @Test
    fun anEmptyCollectionIsRemembered() {
        server.reply("/3/movie/805", 200, filmInCollection(805, "Before", 95))
        server.reply("/3/movie/805/videos", 200, videos())
        server.reply("/3/collection/95", 200, """{"name":"Saga","parts":[]}""")
        assertTrue(enrich(805).collectionItems.isEmpty())

        server.reply("/3/movie/805", 200, filmInCollection(805, "After", 95))
        server.reply("/3/collection/95", 200, COLLECTION)
        val again = enrich(805)
        assertEquals("Before", again.name)
        assertTrue(again.collectionItems.isEmpty())
    }

    @Test
    fun aFilmWithNoCollectionIsRemembered() {
        server.reply("/3/movie/806", 200, """{"id":806,"title":"Before"}""")
        server.reply("/3/movie/806/videos", 200, videos())
        assertEquals("Before", enrich(806).name)

        server.reply("/3/movie/806", 200, """{"id":806,"title":"After"}""")
        assertEquals("Before", enrich(806).name)
    }

    @Test
    fun aMissingCollectionIsRemembered() {
        server.reply("/3/movie/807", 200, filmInCollection(807, "Before", 97))
        server.reply("/3/movie/807/videos", 200, videos())
        server.reply("/3/collection/97", 404, "{}")
        assertTrue(enrich(807).collectionItems.isEmpty())

        server.reply("/3/movie/807", 200, filmInCollection(807, "After", 97))
        server.reply("/3/collection/97", 200, COLLECTION)
        val again = enrich(807)
        assertEquals("Before", again.name)
        assertTrue(again.collectionItems.isEmpty())
    }

    @Test
    fun aSeasonTmdbDoesNotHaveIsRemembered() {
        // Seasons numbered with a gap: one of 1..number_of_seasons is always a 404.
        server.reply("/3/tv/808", 200, """{"id":808,"name":"Before","number_of_seasons":2}""")
        server.reply("/3/tv/808/videos", 200, videos())
        server.reply("/3/tv/808/season/1/videos", 404, "{}")
        server.reply("/3/tv/808/season/2/videos", 200, videos("s2"))
        assertEquals(setOf("s2"), trailerKeys(enrich(808, type = "series")))

        server.reply("/3/tv/808", 200, """{"id":808,"name":"After","number_of_seasons":2}""")
        server.reply("/3/tv/808/season/1/videos", 200, videos("s1"))
        val again = enrich(808, type = "series")
        assertEquals("Before", again.name)
        assertEquals(setOf("s2"), trailerKeys(again))
    }

    @Test
    fun aHeaderWithNothingMoreAndItsPageAreRemembered() {
        server.reply("/3/company/83", 200, """{"id":83,"name":"Studio"}""")
        server.reply("/3/discover/movie", 200, """{"results":[]}""")
        server.reply("/3/discover/tv", 200, """{"results":[]}""")
        assertNull(assertNotNull(browse(83)).header.secondaryLabel)

        server.reply("/3/company/83", 200, """{"id":83,"name":"Studio","headquarters":"Burbank"}""")
        server.reply("/3/discover/movie", 200, """{"results":[{"id":1,"title":"One","poster_path":"/p.jpg"}]}""")
        val samePage = assertNotNull(browse(83))
        assertNull(samePage.header.secondaryLabel)
        assertTrue(samePage.rails.isEmpty())

        // The other source type is a page of its own, built around the remembered header.
        val otherPage = assertNotNull(browse(83, sourceType = "tv"))
        assertNull(otherPage.header.secondaryLabel)
        assertTrue(otherPage.rails.isNotEmpty())
    }

    @Test
    fun aCompanyTmdbDoesNotHaveIsRemembered() {
        server.reply("/3/company/84", 404, "{}")
        assertEquals("Studio", assertNotNull(browse(84)).header.name)

        server.reply("/3/company/84", 200, """{"id":84,"name":"Studio","headquarters":"Burbank"}""")
        assertNull(assertNotNull(browse(84)).header.secondaryLabel)
        assertNull(assertNotNull(browse(84, sourceType = "tv")).header.secondaryLabel)
    }

    private fun trailerKeys(meta: MetaDetails): Set<String> = meta.trailers.map { it.key }.toSet()

    private fun videos(vararg keys: String): String = keys.joinToString(",", """{"results":[""", "]}") { key ->
        """{"id":"$key","key":"$key","name":"Trailer","site":"YouTube","type":"Trailer","official":true}"""
    }

    private fun filmInCollection(id: Int, title: String, collectionId: Int): String =
        """{"id":$id,"title":"$title","belongs_to_collection":{"id":$collectionId,"name":"Saga"}}"""

    private fun enrich(tmdbId: Int, type: String = "movie"): MetaDetails = runBlocking {
        TmdbMetadataService.enrichMeta(
            meta = MetaDetails(id = "tmdb:$tmdbId", type = type, name = "From the add-on"),
            fallbackItemId = "tmdb:$tmdbId",
            settings = TmdbSettings(enabled = true, language = "en"),
        )
    }

    private fun browse(
        id: Int,
        kind: TmdbEntityKind = TmdbEntityKind.COMPANY,
        sourceType: String = "movie",
    ): TmdbEntityBrowseData? = runBlocking {
        TmdbMetadataService.fetchEntityBrowse(
            entityKind = kind,
            entityId = id,
            sourceType = sourceType,
            fallbackName = "Studio",
        )
    }

    private companion object {
        const val COLLECTION = """{"name":"Saga","parts":[{"id":1,"title":"One"}]}"""
    }
}
