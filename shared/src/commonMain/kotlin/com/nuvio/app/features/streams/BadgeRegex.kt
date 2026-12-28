package com.nuvio.app.features.streams

/** A badge filter's compiled pattern. */
fun interface BadgeRegex {
    fun containsMatchIn(input: String): Boolean
}

/**
 * Compiles a badge filter's [pattern], or returns null when it isn't valid. Apple platforms use the
 * system regex engine: Kotlin/Native's [Regex] recurses on the patterns large packs use and can
 * overflow a background thread's stack.
 */
internal expect fun compileBadgeRegex(pattern: String): BadgeRegex?

internal fun kotlinBadgeRegex(pattern: String): BadgeRegex? {
    val regex = runCatching { Regex(pattern) }.getOrNull() ?: return null
    return BadgeRegex { input -> regex.containsMatchIn(input) }
}
