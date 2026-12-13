package com.nuvio.app.features.debrid

import com.nuvio.app.features.streams.StreamClientResolve
import com.nuvio.app.features.streams.StreamClientResolveRaw
import com.nuvio.app.features.streams.StreamClientResolveStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The filename-hint ranking in `selectDebridFile` (see `HintMatchTier`): exact names, then `&` /
 * `and` variants, then extensionless release names, across both hints at once. The rows cover
 * every finding from the 12-05 review rounds of the `&` port (path order, reverse direction,
 * folderless hint, first hint against second hint) and upstream's release-name hints.
 */
class DebridFileSelectorRankingTest {
    private data class Row(
        val label: String,
        val files: List<String>,
        val hint: String?,
        val rawHint: String? = null,
        /** 1-based index into [files] of the expected pick, or null for no pick. */
        val expected: Int?,
    )

    // `{c}` is the first hint's own spelling (`&` or `and`), `{o}` the other one. Every row runs
    // in both directions.
    private val conjunctionRows = listOf(
        // A hint WITH a folder: exact path, then the hinted folder in the other spelling, then an
        // exact basename elsewhere, then a basename in the other spelling.
        Row("folder: canonical in hinted folder beats exact elsewhere", listOf("A/T {o} X.mkv", "B/T {c} X.mkv"), "A/T {c} X.mkv", expected = 1),
        Row("folder: exact path beats everything", listOf("A/T {c} X.mkv", "B/T {o} X.mkv"), "A/T {c} X.mkv", expected = 1),
        Row("folder: canonical path alone", listOf("A/T {o} X.mkv"), "A/T {c} X.mkv", expected = 1),
        Row("folder: exact basename elsewhere", listOf("B/T {c} X.mkv"), "A/T {c} X.mkv", expected = 1),
        Row("folder: canonical basename elsewhere", listOf("B/T {o} X.mkv"), "A/T {c} X.mkv", expected = 1),
        Row("folder: root exact basename loses to hinted folder", listOf("T {c} X.mkv", "A/T {o} X.mkv"), "A/T {c} X.mkv", expected = 2),
        Row("folder: no match", listOf("A/Other.mkv"), "A/T {c} X.mkv", expected = null),
        // A hint WITHOUT a folder: exact root file, exact basename anywhere, then the other
        // spelling at the root, then the other spelling anywhere.
        Row("folderless: exact basename beats canonical in a folder", listOf("A/T {o} X.mkv", "B/T {c} X.mkv"), "T {c} X.mkv", expected = 2),
        Row("folderless: exact basename beats canonical root", listOf("T {o} X.mkv", "B/T {c} X.mkv"), "T {c} X.mkv", expected = 2),
        Row("folderless: exact root beats exact basename", listOf("T {c} X.mkv", "B/T {c} X.mkv"), "T {c} X.mkv", expected = 1),
        Row("folderless: canonical root alone", listOf("T {o} X.mkv"), "T {c} X.mkv", expected = 1),
        Row("folderless: canonical root beats canonical basename", listOf("T {o} X.mkv", "A/T {o} X.mkv"), "T {c} X.mkv", expected = 1),
        Row("folderless: canonical basename alone", listOf("B/T {o} X.mkv"), "T {c} X.mkv", expected = 1),
        Row("folderless: two canonical basenames are ambiguous", listOf("A/T {o} X.mkv", "B/T {o} X.mkv"), "T {c} X.mkv", expected = null),
        // Across both hints: an exact match on the second hint beats a weaker one on the first.
        Row("second hint exact beats first hint canonical", listOf("T {o} X.mkv", "Other.mkv"), "T {c} X.mkv", rawHint = "Other.mkv", expected = 2),
        Row("first hint ambiguous canonical does not hide second hint exact", listOf("A/T {o} X.mkv", "B/T {o} X.mkv", "Other.mkv"), "T {c} X.mkv", rawHint = "Other.mkv", expected = 3),
        Row("equal strength goes to the first hint", listOf("T {c} X.mkv", "Other.mkv"), "T {c} X.mkv", rawHint = "Other.mkv", expected = 1),
        Row("canonical on second hint when first misses", listOf("T {o} X.mkv"), "Missing.mkv", rawHint = "T {c} X.mkv", expected = 1),
    )

    @Test
    fun `ampersand and and rows hold in both directions`() {
        for ((own, other) in listOf("&" to "and", "and" to "&")) {
            for (row in conjunctionRows) {
                fun spell(text: String) = text.replace("{c}", own).replace("{o}", other)
                val files = row.files.map(::spell)
                assertEquals(
                    row.expected,
                    pick(files, row.hint?.let(::spell), row.rawHint?.let(::spell)),
                    "${row.label}: hint=${row.hint?.let(::spell)} raw=${row.rawHint?.let(::spell)} files=$files",
                )
            }
        }
    }

    private val releaseRows = listOf(
        Row("extensionless release name picks the main file over its sample", listOf("Movie.2020.1080p.mkv", "Movie.2020.1080p.sample.mkv"), "Movie.2020.1080p", expected = 1),
        Row("release name case-insensitive", listOf("movie.2020.1080p.mkv"), "Movie.2020.1080P", expected = 1),
        Row("release name honours a folder in the hint", listOf("A/Movie.mkv", "B/Movie.mkv"), "B/Movie", expected = 2),
        Row("folderless release name in two folders is ambiguous", listOf("A/Movie.mkv", "B/Movie.mkv"), "Movie", expected = null),
        Row("release name in the other conjunction", listOf("Tom and Jerry.mkv"), "Tom & Jerry", expected = 1),
        Row("hint ending in a video-like token still matches", listOf("Show.Name.TS.mkv"), "Show.Name.TS", expected = 1),
        Row("only known video extensions are stripped", listOf("Movie.rar", "Movie.sample.mkv"), "Movie", expected = null),
        Row("a release hint miss stays a miss", listOf("Other.Movie.mkv"), "Movie.2020", expected = null),
        Row("a lone video does not rescue a hint miss", listOf("Unrelated.mkv"), "Missing.mkv", expected = null),
        Row("strict second hint beats release-name first hint", listOf("Movie.mkv", "Movie.Extended.mkv"), "Movie", rawHint = "Movie.Extended.mkv", expected = 2),
        Row("release name tried on the second hint after strict misses on both", listOf("Movie.mkv"), "Missing.mkv", rawHint = "Movie", expected = 1),
        Row("two strict-ambiguous files stop before the release name", listOf("A/Movie.mkv", "B/Movie.mkv"), "Movie.mkv", expected = null),
        Row("a folder release hint on the second filename beats a folderless one on the first", listOf("A/Movie.mkv", "B/Movie.mkv"), "Movie", rawHint = "B/Movie", expected = 2),
        Row("a folder release hint does not match by basename elsewhere", listOf("A/Movie.mkv"), "B/Movie", expected = null),
        Row("folderless release name prefers the root file", listOf("Movie.mkv", "A/Movie.mkv"), "Movie", expected = 1),
        Row("release name in the hinted folder in the other conjunction", listOf("A/Tom and Jerry.mkv", "B/Tom & Jerry.mkv"), "A/Tom & Jerry", expected = 1),
    )

    @Test
    fun `release name hints match after every strict rule`() {
        for (row in releaseRows) {
            assertEquals(row.expected, pick(row.files, row.hint, row.rawHint), "${row.label}: files=${row.files}")
        }
    }

    @Test
    fun `release name rules hold for every provider shape`() {
        val files = listOf("Pack/Movie.2020.1080p.mkv", "Pack/Movie.2020.1080p.sample.mkv")
        val resolve = resolve(filename = "Movie.2020.1080p")
        assertEquals(1, TorboxFileSelector().selectFile(files.torbox(), resolve, null, null)?.id)
        assertEquals(
            1,
            RealDebridFileSelector().selectFile(
                files.mapIndexed { i, name -> RealDebridTorrentFileDto(id = i + 1, path = "/$name", bytes = 10) },
                resolve, null, null,
            )?.id,
        )
        assertEquals(
            files[0],
            PremiumizeDirectDownloadFileSelector().selectFile(
                files.map { PremiumizeDirectDownloadFileDto(path = it, size = 10, link = "https://example.com/$it") },
                resolve, null, null,
            )?.path,
        )
        assertEquals(
            files[0],
            AllDebridFileSelector().selectFile(
                files.map { AllDebridFlatFile(name = it, size = 10, link = "https://example.com/$it") },
                resolve, null, null,
            )?.name,
        )
    }

    @Test
    fun `every tier is tried case-sensitively before case-insensitively`() {
        for (tier in HintMatchTier.entries) {
            val stem = if (tier.canonical) "Ta and Xa" else "Ta & Xa"
            val name = if (tier.release) "Ta & Xa" else "Ta & Xa.mkv"
            val hint = if (tier.hintHasFolder == true) "A/$name" else name
            val file = when {
                tier.byBasename -> "B/$stem.mkv"
                tier.hintHasFolder == true || (tier.hintHasFolder == null && !tier.byBasename && hint.contains('/')) -> "A/$stem.mkv"
                else -> "$stem.mkv"
            }
            kotlin.test.assertTrue(hintMatches(tier, hint, file, ignoreCase = false), "$tier exact case: $hint vs $file")
            kotlin.test.assertTrue(hintMatches(tier, hint.uppercase(), file, ignoreCase = true), "$tier any case")
            kotlin.test.assertFalse(hintMatches(tier, hint.uppercase(), file, ignoreCase = false), "$tier case kept")
        }
    }

    @Test
    fun `folder-only and folderless-only tiers ignore the other hint shape`() {
        for (tier in HintMatchTier.entries.filter { it.hintHasFolder != null }) {
            val wrongShape = if (tier.hintHasFolder == true) "T & X.mkv" else "A/T & X.mkv"
            for (file in listOf("T and X.mkv", "A/T and X.mkv", "T & X.mkv", "A/T & X.mkv", "B/T & X.mkv")) {
                kotlin.test.assertFalse(hintMatches(tier, wrongShape, file, ignoreCase = true), "$tier $wrongShape vs $file")
            }
        }
    }

    private fun pick(files: List<String>, hint: String?, rawHint: String?): Int? {
        val resolve = resolve(filename = hint).let {
            if (rawHint == null) it else it.copy(stream = StreamClientResolveStream(raw = StreamClientResolveRaw(filename = rawHint)))
        }
        return TorboxFileSelector().selectFile(files.torbox(), resolve, null, null)?.id
    }

    private fun List<String>.torbox(): List<TorboxTorrentFileDto> =
        mapIndexed { index, name -> TorboxTorrentFileDto(id = index + 1, name = name, size = 100L - index) }

    private fun resolve(filename: String?): StreamClientResolve =
        StreamClientResolve(
            type = "debrid",
            service = DebridProviders.TORBOX_ID,
            isCached = true,
            infoHash = "hash",
            filename = filename,
        )
}
