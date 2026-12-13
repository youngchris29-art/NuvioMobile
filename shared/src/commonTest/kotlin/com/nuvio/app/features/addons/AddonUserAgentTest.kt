package com.nuvio.app.features.addons

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AddonUserAgentTest {
    private val sent = mutableListOf<List<String>>()

    private fun client() = HttpClient(MockEngine { request ->
        sent += request.headers.getAll(HttpHeaders.UserAgent).orEmpty()
        respondOk("{}")
    }) {
        defaultNuvioUserAgent(userAgent = "Nuvio/1.2.3")
    }

    @Test
    fun aRequestWithoutAUserAgentCarriesTheNuvioIdentity() = runTest {
        client().get("https://addon.example/manifest.json")
        assertEquals(listOf(listOf("Nuvio/1.2.3")), sent)
    }

    @Test
    fun aCallersOwnUserAgentIsSentAlone() = runTest {
        client().get("https://api.example/sync") { header(HttpHeaders.UserAgent, "nuvio/7.0") }
        assertEquals(listOf(listOf("nuvio/7.0")), sent)
    }

    @Test
    fun theIdentityNamesNuvioAndAVersion() {
        val agent = nuvioAddonUserAgent()
        assertEquals("Nuvio/", agent.substring(0, 6))
        assertEquals(true, agent.length > 6)
    }
}
