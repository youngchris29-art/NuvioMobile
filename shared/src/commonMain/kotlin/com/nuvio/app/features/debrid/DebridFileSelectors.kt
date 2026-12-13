package com.nuvio.app.features.debrid

import com.nuvio.app.features.streams.StreamClientResolve

class TorboxFileSelector {
    fun selectFile(
        files: List<TorboxTorrentFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): TorboxTorrentFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.displayName() },
        isPlayable = {
            it.mimeType.orEmpty().startsWith("video/", ignoreCase = true) || it.displayName().hasVideoExtension()
        },
        size = { it.size ?: 0L },
    )
}

class RealDebridFileSelector {
    fun selectFile(
        files: List<RealDebridTorrentFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): RealDebridTorrentFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.path.orEmpty() },
        isPlayable = { it.displayName().hasVideoExtension() },
        size = { it.bytes ?: 0L },
    )
}

class PremiumizeDirectDownloadFileSelector {
    fun selectFile(
        files: List<PremiumizeDirectDownloadFileDto>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): PremiumizeDirectDownloadFileDto? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.path.orEmpty() },
        isPlayable = { !it.link.isNullOrBlank() && it.displayName().hasVideoExtension() },
        size = { it.size ?: 0L },
    )
}

fun PremiumizeDirectDownloadFileDto.displayName(): String =
    path.orEmpty().substringAfterLast('/').substringAfterLast('\\').ifBlank { path.orEmpty() }

/**
 * A leaf file flattened out of AllDebrid's `magnet/files` folder tree. Public (like the other
 * provider file DTOs in this file) since `AllDebridFileSelector.selectFile` — also public —
 * exposes it in its signature.
 *
 * Fork: [name] holds the file's path relative to the magnet root (folder names joined with `/`),
 * mirroring TorBox's `name` and Premiumize's `path`, so the shared selector can match an exact
 * `behaviorHints.filename` path and tell apart repeated basenames in different season folders.
 * [displayName] returns the leaf filename.
 */
data class AllDebridFlatFile(
    val name: String,
    val size: Long?,
    val link: String,
)

fun AllDebridFlatFile.displayName(): String =
    name.substringAfterLast('/').ifBlank { name }

/**
 * AllDebrid's `magnet/files` response is a tree: file nodes carry `n`/`s`/`l`, folder nodes carry
 * `n`/`e` (children) instead. Flatten it to the leaf files only, keeping each file's folder path
 * in [AllDebridFlatFile.name] so selection can match on paths as well as basenames.
 */
internal fun List<AllDebridFileNodeDto>.flattenAllDebridFiles(): List<AllDebridFlatFile> {
    val result = mutableListOf<AllDebridFlatFile>()
    fun visit(nodes: List<AllDebridFileNodeDto>, parent: String) {
        nodes.forEach { node ->
            val nodeName = node.n.orEmpty()
            val nodePath = if (parent.isEmpty()) nodeName else "$parent/$nodeName"
            val children = node.e
            if (!children.isNullOrEmpty()) {
                visit(children, nodePath)
            } else {
                val link = node.l?.takeIf { it.isNotBlank() } ?: return@forEach
                result.add(AllDebridFlatFile(name = nodePath, size = node.s, link = link))
            }
        }
    }
    visit(this, "")
    return result
}

class AllDebridFileSelector {
    // Fork: AllDebrid is not an upstream provider. It shares upstream's requested-file rules
    // (exact filename/path, then an episode pattern; a miss or an ambiguous match returns null
    // rather than another episode), but its flattened file tree has no stable per-file index,
    // so there is no fileIdx lookup, and a request with no episode whose filename hint misses
    // still falls back to the largest playable video, as it did before the port.
    fun selectFile(
        files: List<AllDebridFlatFile>,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): AllDebridFlatFile? = selectDebridFile(
        files = files,
        resolve = resolve,
        season = season,
        episode = episode,
        path = { it.name },
        isPlayable = { it.name.hasVideoExtension() },
        size = { it.size ?: 0L },
        hasStableFileIndex = false,
    )
}

/**
 * Upstream `6aa42153`: one selection routine for every provider.
 *
 * 1. An explicit filename (`resolve.filename`, then the raw stream filename) must match exactly
 *    one playable file by path, then by basename (case-sensitive before case-insensitive).
 * 2. Otherwise the requested season/episode must match exactly one playable file's basename.
 * 3. A filename or episode request that finds nothing, or finds several files, returns null
 *    instead of guessing another file.
 * 4. With neither, `fileIdx` indexes the provider's file list; with no index, the largest
 *    playable video wins.
 *
 * Fork deviations:
 * - Step 1 is one ranking across both filenames ([hintMatchTiers]): exact names first, then names
 *   that differ only by `&` against `and` (upstream `6f5a492df`), then a hint that is a release
 *   name without the video extension (upstream `dd1453e067` + `35cf0a2821`). A weaker match on
 *   either filename never beats a stronger one; equal strength goes to `resolve.filename`.
 * - In steps 1 and 2, when several files match, basenames with a standalone `sample` token are
 *   dropped and the result is used only if exactly one file remains, otherwise null.
 * - There is deliberately no `fileIdx` fallback when an episode was requested and nothing
 *   matched: a file index cannot be trusted to line up with the provider's file list, so packs
 *   whose file names do not carry the requested SxxEyy / NxM episode do not resolve.
 * - `hasStableFileIndex` = false (AllDebrid) skips step 4's index lookup and lets a filename miss
 *   with no episode request fall through to the largest playable video.
 */
private fun <T> selectDebridFile(
    files: List<T>,
    resolve: StreamClientResolve,
    season: Int?,
    episode: Int?,
    path: (T) -> String,
    isPlayable: (T) -> Boolean,
    size: (T) -> Long,
    hasStableFileIndex: Boolean = true,
): T? {
    val playable = files.filter(isPlayable)
    if (playable.isEmpty()) return null

    val names = listOfNotNull(resolve.filename, resolve.stream?.raw?.filename)
        .map { it.normalizedPath() }
        .filter { it.isNotBlank() }
        .distinct()
    val hintMatches = playable.matchingHints(names, path)
    // Fork: drop `sample` clips when a filename matches several files.
    if (hintMatches.isNotEmpty()) return hintMatches.singleOrDropSamples(path)

    val episodePattern = buildEpisodePattern(season ?: resolve.season, episode ?: resolve.episode)
    if (episodePattern != null) {
        val matches = playable.filter {
            episodePattern.containsMatchIn(path(it).normalizedPath().substringAfterLast('/'))
        }
        // Fork: `Show.S01E05.mkv` next to `Show.S01E05.sample.mkv` is not ambiguous; ignore samples.
        if (matches.isNotEmpty()) return matches.singleOrDropSamples(path)
        // Fork: no fileIdx fallback here. A file index cannot be trusted to line up with the
        // provider's file list, so a miss returns null (upstream's rule).
        return null
    }

    if (hasStableFileIndex) {
        if (names.isNotEmpty()) return null
        resolve.fileIdx?.let { index ->
            return files.getOrNull(index)?.takeIf(isPlayable)
        }
    }

    return playable.maxByOrNull(size)
}

// Fork: several matches -> ignore files whose basename has a standalone `sample` segment; keep
// the result only if exactly one file remains ("Sampler" or "Resampled" are not samples).
private fun <T> List<T>.singleOrDropSamples(path: (T) -> String): T? {
    singleOrNull()?.let { return it }
    return filterNot { sampleSegment.containsMatchIn(path(it).normalizedPath().substringAfterLast('/')) }
        .singleOrNull()
}

private val sampleSegment = Regex("(?<![a-z0-9])sample(?![a-z0-9])", RegexOption.IGNORE_CASE)

private fun String.normalizedPath(): String = trim().replace('\\', '/').removePrefix("/")

/**
 * How a filename hint can match a file, strongest first. The order is the whole ranking rule.
 *
 * Name tiers compare the file's path as it is:
 * - [EXACT_PATH]: the file's path equals the hint, or ends with it when the hint has a folder (a
 *   hint without a folder therefore matches a root file only).
 * - [CANONICAL_PATH_IN_FOLDER]: the same for a hint WITH a folder, comparing `&` and `and` as
 *   equal. A file in the hinted folder outranks a same-named file anywhere else.
 * - [EXACT_BASENAME]: the file's basename equals the hint's.
 * - [CANONICAL_ROOT_PATH]: a hint WITHOUT a folder against a root file, `&` = `and`. It sits below
 *   [EXACT_BASENAME] because a folderless hint carries nothing that prefers the root.
 * - [CANONICAL_BASENAME]: basenames equal with `&` = `and`.
 *
 * Release tiers (upstream `35cf0a2821`): some add-ons send the release or folder name with no
 * extension, so the hint is compared with the file minus a known video extension. They are tried
 * only after every name tier on every hint, in the same shape, except that a hint WITH a folder
 * matches only in that folder (upstream's rule), never by basename elsewhere:
 * [RELEASE_PATH], [CANONICAL_RELEASE_PATH_IN_FOLDER], [RELEASE_BASENAME],
 * [CANONICAL_RELEASE_ROOT_PATH], [CANONICAL_RELEASE_BASENAME].
 *
 * Each tier is tried case-sensitively, then case-insensitively, for every hint. The first
 * (tier, case) with any match decides, the earlier hint winning a tie; several matches there are
 * ambiguous and do not fall through to a weaker tier.
 */
internal enum class HintMatchTier(
    val release: Boolean,
    val canonical: Boolean,
    val byBasename: Boolean,
    /** Null: any hint. True: hints with a folder only. False: hints without a folder only. */
    val hintHasFolder: Boolean?,
) {
    EXACT_PATH(release = false, canonical = false, byBasename = false, hintHasFolder = null),
    CANONICAL_PATH_IN_FOLDER(release = false, canonical = true, byBasename = false, hintHasFolder = true),
    EXACT_BASENAME(release = false, canonical = false, byBasename = true, hintHasFolder = null),
    CANONICAL_ROOT_PATH(release = false, canonical = true, byBasename = false, hintHasFolder = false),
    CANONICAL_BASENAME(release = false, canonical = true, byBasename = true, hintHasFolder = null),
    RELEASE_PATH(release = true, canonical = false, byBasename = false, hintHasFolder = null),
    CANONICAL_RELEASE_PATH_IN_FOLDER(release = true, canonical = true, byBasename = false, hintHasFolder = true),
    RELEASE_BASENAME(release = true, canonical = false, byBasename = true, hintHasFolder = false),
    CANONICAL_RELEASE_ROOT_PATH(release = true, canonical = true, byBasename = false, hintHasFolder = false),
    CANONICAL_RELEASE_BASENAME(release = true, canonical = true, byBasename = true, hintHasFolder = false),
}

/** True when a file path matches the (already normalised) hint in [tier] with [ignoreCase]. */
internal fun hintMatches(tier: HintMatchTier, hint: String, filePath: String, ignoreCase: Boolean): Boolean {
    val hintHasFolder = hint.contains('/')
    if (tier.hintHasFolder != null && tier.hintHasFolder != hintHasFolder) return false
    var file = if (tier.release) filePath.removeVideoExtension() else filePath
    var target = hint
    if (tier.canonical) {
        file = file.canonicalConjunction()
        target = target.canonicalConjunction()
    }
    return if (tier.byBasename) {
        file.substringAfterLast('/').equals(target.substringAfterLast('/'), ignoreCase = ignoreCase)
    } else {
        file.equals(target, ignoreCase = ignoreCase) ||
            (hintHasFolder && file.endsWith("/$target", ignoreCase = ignoreCase))
    }
}

/** The files the strongest match of any hint selects (see [HintMatchTier]), or empty. */
private fun <T> List<T>.matchingHints(hints: List<String>, path: (T) -> String): List<T> {
    for (tier in HintMatchTier.entries) {
        for (ignoreCase in listOf(false, true)) {
            for (hint in hints) {
                val matches = filter { hintMatches(tier, hint, path(it).normalizedPath(), ignoreCase) }
                if (matches.isNotEmpty()) return matches
            }
        }
    }
    return emptyList()
}

// TorBox renames `&` to `and`; some add-ons do the reverse. Only the spaced conjunction is folded,
// both sides alike, so either spelling on either side compares equal.
private fun String.canonicalConjunction(): String = replace(" & ", " and ")

private fun String.removeVideoExtension(): String =
    videoExtensions.firstOrNull { endsWith(it, ignoreCase = true) }?.let { dropLast(it.length) } ?: this

private fun buildEpisodePattern(season: Int?, episode: Int?): Regex? {
    if (season == null || episode == null) return null
    return Regex(
        "(?<![a-z0-9])(?:s0*${season}e0*${episode}|0*${season}x0*${episode})(?![0-9])",
        RegexOption.IGNORE_CASE,
    )
}

private fun String.hasVideoExtension(): Boolean = videoExtensions.any { endsWith(it, ignoreCase = true) }

private val videoExtensions = setOf(
    ".mp4",
    ".mkv",
    ".webm",
    ".avi",
    ".mov",
    ".m4v",
    ".ts",
    ".m2ts",
    ".wmv",
    ".flv",
)
