package com.nuvio.app.features.tmdb

import com.nuvio.app.core.i18n.StringKey
import com.nuvio.app.core.i18n.resourceString
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.Volatile

/**
 * The one rule for a failed TMDB request: report it and answer null. When the caller itself is
 * cancelled (its own cancellation, or a timeout around it) that cancellation leaves here instead,
 * so "cancelled" is never read as "TMDB has nothing" and cached.
 */
internal suspend inline fun <T> tmdbRequestOrNull(onFailure: (Throwable) -> Unit, request: () -> T): T? =
    try {
        request()
    } catch (error: Throwable) {
        currentCoroutineContext().ensureActive()
        onFailure(error)
        null
    }

/** Set when a request behind a result failed: the result is used, not cached. Requests run in parallel. */
internal class TmdbFailureMark {
    @Volatile
    var isMarked: Boolean = false
        private set

    fun mark() {
        isMarked = true
    }
}

/** `httpGetText` reports the status only in its message, so this builds the same (localized) message. */
internal fun isTmdbNotFound(error: Throwable): Boolean =
    error.message == resourceString("Request failed with HTTP 404", StringKey.network_request_failed_http, 404)
