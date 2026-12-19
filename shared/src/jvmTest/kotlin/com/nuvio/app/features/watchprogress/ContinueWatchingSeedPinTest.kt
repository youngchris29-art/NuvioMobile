package com.nuvio.app.features.watchprogress

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b review round 4, 4b-1 (P21, M50): Up Next's seed is Kotlin's alone. `ContinueWatchingNextUp.noteMarkedWatched`
 * is declared `internal` (so the Swift build cannot see it) and no Swift file calls it. A public declaration with a
 * Swift seed restored compiles, so only this lint fails on it. A missing file or folder fails, so it cannot pass
 * vacuously.
 */
class ContinueWatchingSeedPinTest {
    private val source = File("src/commonMain/kotlin/com/nuvio/app/features/watchprogress/ContinueWatchingNextUp.kt")
    private val swiftRoots = listOf("NuvioTV", "NuvioTopShelf", "NuvioTVTests", "NuvioTVUITests").map { File("../iosApp/$it") }

    private fun declarationProblems(text: String): List<String> {
        val declarations = text.lines().map(String::trim).filter { it.contains("fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)") }
        return if (declarations.size == 1 && declarations.single().startsWith("internal fun ")) emptyList()
        else listOf("noteMarkedWatched(entry, call) is not declared internal exactly once: $declarations")
    }

    private fun swiftCalls(name: String, text: String): List<String> = text.lines()
        .filter { "noteMarkedWatched(" in it && !it.trim().startsWith("//") }
        .map { "$name: ${it.trim()}" }

    @Test
    fun upNextsSeedIsInternalAndNoSwiftFileCallsIt() {
        assertTrue(source.isFile, "the Up Next source is missing from ${File(".").absolutePath}")
        val text = source.readText()
        assertEquals(emptyList(), declarationProblems(text))
        assertTrue(declarationProblems(text.replace("    internal fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)", "    fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)")).isNotEmpty(), "the lint missed a public declaration")

        val swift = swiftRoots.onEach { assertTrue(it.isDirectory, "the Swift folder ${it.path} is missing") }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "swift" && "/build/" !in it.path }.toList() }
        assertTrue(swift.size > 50, "only ${swift.size} Swift files found")
        assertEquals(emptyList(), swift.flatMap { swiftCalls(it.path, it.readText()) }, "a Swift file seeds Up Next")
        assertTrue(swiftCalls("probe", "        seed: { ContinueWatchingNextUp.shared.noteMarkedWatched(entry: $0, call: $1) }").isNotEmpty(), "the lint missed a Swift seed")
    }
}
