package com.nuvio.app.features.player.skip

import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.simkl.SimklConfig
import com.nuvio.app.features.watchstate.FakeTraktHttps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A skip-time lookup is cached only when every request in it completed. The loopback fake answers
 * every host; "asked once" is shown by changing the answer and seeing the old result again.
 */
class SkipIntroRetryTest {
    private lateinit var server: FakeTraktHttps
    private lateinit var previousVerifier: HostnameVerifier

    @BeforeTest
    fun fakeProviders() {
        SkipIntroRepository.clearCache()
        server = FakeTraktHttps()
        // The fake's certificate names api.trakt.tv; these lookups go to other hosts.
        previousVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        server.reply(SEARCH, 200, "[]")
    }

    @AfterTest
    fun restore() {
        server.close()
        HttpsURLConnection.setDefaultHostnameVerifier(previousVerifier)
        // The settings are written to the test JVM's storage, which later tests read.
        PlayerSettingsRepository.setAnimeSkipClientId("")
        PlayerSettingsRepository.setAnimeSkipEnabled(false)
        PlayerSettingsRepository.clearLocalState()
        SkipIntroRepository.clearCache()
    }

    @Test
    fun aLostConnectionIsTriedAgain() {
        server.reply(ANISKIP, 200, TIMES)
        val working = ProxySelector.getDefault()
        // Accepts and hangs up. A closed port would make the JDK fall back to a direct connection.
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { dead ->
            thread(isDaemon = true) { runCatching { while (true) dead.accept().close() } }
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), dead.localPort))
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(proxy)
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
            })
            try {
                assertTrue(lookUp().isEmpty())
            } finally {
                ProxySelector.setDefault(working)
            }
        }

        assertEquals(listOf("op"), lookUp().map { it.type })
    }

    @Test
    fun aServerErrorIsTriedAgain() {
        server.reply(ANISKIP, 503, "busy")
        assertTrue(lookUp().isEmpty())

        server.reply(ANISKIP, 200, TIMES)
        assertEquals(listOf("op"), lookUp().map { it.type })
    }

    @Test
    fun anEpisodeWithoutSkipTimesIsAskedForOnce() {
        server.reply(ANISKIP, 404, """{"found":false,"results":[],"statusCode":404}""")
        assertTrue(lookUp().isEmpty())

        server.reply(ANISKIP, 200, TIMES)
        assertTrue(lookUp().isEmpty())
    }

    @Test
    fun foundSkipTimesAreAskedForOnce() {
        server.reply(ANISKIP, 200, TIMES)
        assertEquals(listOf("op"), lookUp().map { it.type })

        server.reply(ANISKIP, 503, "busy")
        assertEquals(listOf("op"), lookUp().map { it.type })
    }

    @Test
    fun anUnansweredAnimeSkipShowLookupIsNotRememberedAsNone() {
        needSimkl()
        PlayerSettingsRepository.setAnimeSkipClientId("test-client")
        PlayerSettingsRepository.setAnimeSkipEnabled(true)
        server.reply(SEARCH, 200, """[{"type":"anime","ids":{"simkl":5}}]""")
        server.reply("/anime/5", 200, """{"ids":{"anilist":"21"}}""")
        server.reply(ANISKIP, 404, "{}")
        server.reply(GRAPHQL, 200, """{"data":null}""")
        assertTrue(lookUp().isEmpty())

        server.reply(
            GRAPHQL,
            200,
            """{"data":{"findShowsByExternalId":[{"id":"s1"}],"findEpisodesByShowId":[{"number":"1",""" +
                """"timestamps":[{"at":0,"type":{"name":"Intro"}},{"at":90,"type":{"name":"Canon"}}]}]}}""",
        )
        assertEquals(listOf("op"), lookUp().map { it.type })
    }

    @Test
    fun anAnimeSkipAnswerWithErrorsIsUsedButAskedForAgain() {
        needSimkl()
        PlayerSettingsRepository.setAnimeSkipClientId("test-client")
        PlayerSettingsRepository.setAnimeSkipEnabled(true)
        server.reply(SEARCH, 200, """[{"type":"anime","ids":{"simkl":8}}]""")
        server.reply("/anime/8", 200, """{"ids":{"anilist":"22"}}""")
        server.reply(ANISKIP, 404, "{}")
        val errors = """, "errors":[{"message":"resolver failed"}]"""
        val times = """[{"at":0,"type":{"name":"Intro"}},{"at":90,"type":{"name":"Canon"}}]"""
        fun answer(shows: String, timestamps: String, errors: String = "") = server.reply(
            GRAPHQL,
            200,
            """{"data":{"findShowsByExternalId":$shows,"findEpisodesByShowId":[{"number":"1","timestamps":$timestamps}]}$errors}""",
        )

        answer(shows = "[]", timestamps = times, errors = errors)
        assertTrue(lookUp().isEmpty())
        // The show is not remembered as unknown, and a field that failed is not "no times".
        answer(shows = """[{"id":"s1"}]""", timestamps = "null", errors = errors)
        assertTrue(lookUp().isEmpty())
        answer(shows = """[{"id":"s1"}]""", timestamps = times, errors = errors)
        assertEquals(listOf("op"), lookUp().map { it.type })
        answer(shows = """[{"id":"s1"}]""", timestamps = "[]")
        assertTrue(lookUp().isEmpty())
        // That answer was complete, so it stands.
        answer(shows = """[{"id":"s1"}]""", timestamps = times)
        assertTrue(lookUp().isEmpty())
    }

    @Test
    fun aSeasonScanWithAFailedDetailsRequestIsNotCached() {
        needSimkl()
        server.reply(SEARCH, 200, """[{"type":"anime","ids":{"simkl":1}},{"type":"anime","ids":{"simkl":2}}]""")
        server.reply("/anime/1", 200, """{"season":1}""")
        server.reply("/anime/2", 503, "busy")
        var failures = 0
        assertEquals(1L, resolveSeasonTwo("tt1") { failures++ })
        assertEquals(1, failures)

        server.reply("/anime/2", 200, """{"season":2}""")
        assertEquals(2L, resolveSeasonTwo("tt1") { failures++ })
        assertEquals(1, failures)
    }

    @Test
    fun aSeasonMatchBesideAFailedDetailsRequestIsNotCached() {
        needSimkl()
        server.reply(SEARCH, 200, """[{"type":"anime","ids":{"simkl":3}},{"type":"anime","ids":{"simkl":4}}]""")
        server.reply("/anime/3", 503, "busy")
        server.reply("/anime/4", 200, """{"season":2}""")
        var failures = 0
        assertEquals(4L, resolveSeasonTwo("tt2") { failures++ })
        assertEquals(1, failures)

        server.reply("/anime/3", 200, """{"season":2}""")
        assertEquals(3L, resolveSeasonTwo("tt2") { failures++ })
        server.reply(SEARCH, 503, "busy")
        assertEquals(3L, resolveSeasonTwo("tt2") { failures++ })
        assertEquals(1, failures)
    }

    @Test
    fun aMovieResolvedThroughAFallbackEntryIsResolvedAgain() {
        needSimkl()
        needIntroDb()
        server.reply(SEARCH, 200, """[{"type":"anime","ids":{"simkl":6}},{"type":"anime","ids":{"simkl":7}}]""")
        server.reply("/anime/6", 503, "busy")
        server.reply("/anime/7", 200, """{"ids":{"imdb":"tt7"}}""")
        server.reply(SEGMENTS, 200, """{"outro":{"start_sec":70,"end_sec":80}}""")
        assertEquals(listOf(70.0), lookUpMovie())

        server.reply("/anime/6", 200, """{"ids":{"imdb":"tt6"}}""")
        server.reply(SEGMENTS, 200, """{"outro":{"start_sec":60,"end_sec":80}}""")
        assertEquals(listOf(60.0), lookUpMovie())
    }

    @Test
    fun aMovieLookupCancelledAtTmdbIsCancelledAndCachesNothing() {
        needIntroDb()
        val held = server.hold("/3/movie/601/external_ids", 200, """{"imdb_id":"tt601"}""")
        server.reply(SEGMENTS, 200, """{"outro":{"start_sec":60,"end_sec":80}}""")
        var returned = false
        val lookup = CoroutineScope(Dispatchers.Default).launch {
            SkipIntroRepository.getMovieSkipIntervals("tmdb:601", null, requireSkipIntroEnabled = false)
            returned = true
        }
        assertTrue(held.awaitArrived())
        lookup.cancel()
        held.release()
        runBlocking { lookup.cancelAndJoin() }
        assertFalse(returned, "a cancelled lookup must not end as a movie without skip times")

        assertEquals(listOf(60.0), lookUpMovie("tmdb:601"))
    }

    @Test
    fun aMovieTmdbHasNoIdForHasNoSkipTimes() {
        needIntroDb()
        server.reply("/3/movie/602/external_ids", 200, "{}")
        server.reply(SEGMENTS, 200, """{"outro":{"start_sec":60,"end_sec":80}}""")
        assertTrue(lookUpMovie("tmdb:602").isEmpty())
    }

    /** Without a Simkl client id there is no AniList id and no season lookup: nothing to test. */
    private fun needSimkl() = assumeTrue("SIMKL_CLIENT_ID is blank", SimklConfig.CLIENT_ID.isNotBlank())

    private fun needIntroDb() = assumeTrue("INTRODB_API_URL is blank", IntroDbConfig.URL.isNotBlank())

    private fun lookUpMovie(contentId: String = "mal:9"): List<Double> = runBlocking {
        SkipIntroRepository.getMovieSkipIntervals(contentId, null, requireSkipIntroEnabled = false).map { it.startTime }
    }

    private fun resolveSeasonTwo(imdbId: String, onFailure: () -> Unit): Long? = runBlocking {
        SimklIdResolver.resolveIds("imdb", imdbId, season = 2, onFailure = onFailure)?.simklId
    }

    private fun lookUp(): List<SkipInterval> = runBlocking {
        SkipIntroRepository.getSkipIntervalsForMal("1", episode = 1, requireSkipIntroEnabled = false)
    }

    private companion object {
        const val ANISKIP = "/v2/skip-times/1/1"
        const val SEARCH = "/search/id"
        const val GRAPHQL = "/graphql"
        const val SEGMENTS = "/segments"
        const val TIMES =
            """{"found":true,"results":[{"interval":{"startTime":10.0,"endTime":100.0},"skipType":"op","skipId":"1"}]}"""
    }
}
