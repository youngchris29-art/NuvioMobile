package com.nuvio.app.features.player.skip

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The one rule for a failed skip-time request: report it and carry on with [fallback]. A request's
 * own timeout can surface as a cancellation; only the caller's cancellation leaves here.
 */
internal suspend inline fun <T> skipRequest(fallback: T, onFailure: () -> Unit = {}, request: () -> T): T =
    try {
        request()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        onFailure()
        fallback
    }
