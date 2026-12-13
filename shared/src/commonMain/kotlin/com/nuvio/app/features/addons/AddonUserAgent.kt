package com.nuvio.app.features.addons

import com.nuvio.app.core.build.AppVersionConfig
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders

/** The identity add-ons use to decide which stream variants a client can play. */
internal fun nuvioAddonUserAgent(): String = "Nuvio/${AppVersionConfig.VERSION_NAME.ifBlank { "dev" }}"

/**
 * Upstream `594aaf5bd4`: Ktor otherwise sends its own `ktor-client` User-Agent. `defaultRequest`
 * sees the request's own headers and `header()` would append to them, so the default is added only
 * when the request carries no User-Agent: a caller's own value is sent alone.
 */
internal fun HttpClientConfig<*>.defaultNuvioUserAgent(userAgent: String = nuvioAddonUserAgent()) {
    defaultRequest {
        if (!headers.contains(HttpHeaders.UserAgent)) {
            headers.append(HttpHeaders.UserAgent, userAgent)
        }
    }
}
