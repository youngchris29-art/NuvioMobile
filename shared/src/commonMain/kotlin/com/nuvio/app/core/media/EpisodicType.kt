package com.nuvio.app.core.media

private val EpisodicTypes = setOf("series", "show", "tv", "tvshow")

/**
 * Upstream `f3d46f86fc`: whether a content type (as sent by a catalog or meta addon) behaves like
 * episodic content: `series`, `show`, `tv`, `tvshow` and, unless [includeAnime] is false, `anime`.
 * Trimmed and case-insensitive.
 */
internal fun String?.isEpisodicType(includeAnime: Boolean = true): Boolean {
    val normalized = this?.trim()?.lowercase() ?: return false
    return normalized in EpisodicTypes || (includeAnime && normalized == "anime")
}
