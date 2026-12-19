package com.nuvio.app.features.watchprogress

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b review round 4, 4b-1 (P21, M50): Up Next's seed is Kotlin's alone. Three halves, reported together so each
 * mutation names the half that sees it:
 * - the declaration: `ContinueWatchingNextUp.noteMarkedWatched(entry, call)` is `internal`, so the Swift build cannot
 *   see it;
 * - the Kotlin callers (round 5, 5c-4): the lines under `src/commonMain` and `src/appleMain` that call it on the object
 *   are exactly the two in `WatchingActions.kt` (the section's queued seed and base mode's), so no public Kotlin
 *   wrapper hands it to Swift;
 * - Swift: no Swift file under `iosApp` (every folder, build output excluded) calls `noteMarkedWatched(`, which also
 *   catches a public overload under another parameter name.
 * A missing file or folder fails, so it cannot pass vacuously.
 */
class ContinueWatchingSeedPinTest {
    private val source = File("src/commonMain/kotlin/com/nuvio/app/features/watchprogress/ContinueWatchingNextUp.kt")
    private val kotlinRoots = listOf("src/commonMain", "src/appleMain").map(::File)
    private val iosApp = File("../iosApp")
    private val actions = "src/commonMain/kotlin/com/nuvio/app/features/watching/application/WatchingActions.kt"
    private val expectedCallers = listOf(
        "$actions: txn?.let { t -> t.ref?.let { r -> t.afterUnlock { ContinueWatchingNextUp.noteMarkedWatched(entry, NextUpBinding(r, t.seq)) } } }",
        "$actions: if (!IdentityGate.barrierMode) ContinueWatchingNextUp.noteMarkedWatched(entry, null)",
    )

    private fun declarationProblems(text: String): List<String> {
        val declarations = text.lines().map(String::trim).filter { it.contains("fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)") }
        return if (declarations.size == 1 && declarations.single().startsWith("internal fun ")) emptyList()
        else listOf("noteMarkedWatched(entry, call) is not declared internal exactly once: $declarations")
    }

    // Trimmed lines that are code: a line comment, or a line opening or inside a block comment, is not a call.
    private fun code(text: String) = text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }

    private fun kotlinCallers(path: String, text: String): List<String> =
        code(text).filter { "ContinueWatchingNextUp.noteMarkedWatched(" in it }.map { "$path: $it" }

    private fun callerProblems(callers: List<String>): List<String> =
        if (callers.sorted() == expectedCallers.sorted()) emptyList() else listOf("the Kotlin callers of noteMarkedWatched are not exactly WatchingActions' two: $callers")

    private fun swiftCalls(name: String, text: String): List<String> =
        code(text).filter { "noteMarkedWatched(" in it }.map { "a Swift file seeds Up Next: $name: $it" }

    @Test
    fun upNextsSeedIsInternalAndOnlyWatchingActionsCallsIt() {
        assertTrue(source.isFile, "the Up Next source is missing from ${File(".").absolutePath}")
        kotlinRoots.forEach { assertTrue(it.isDirectory, "the Kotlin folder ${it.path} is missing") }
        assertTrue(iosApp.isDirectory, "the iosApp folder is missing")
        val text = source.readText()

        val kotlin = kotlinRoots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        val callers = kotlin.flatMap { kotlinCallers(it.path, it.readText()) }
        val swift = iosApp.walkTopDown().onEnter { it.name != "build" }.filter { it.isFile && it.extension == "swift" }.toList()
        assertTrue(swift.size > 800, "only ${swift.size} Swift files found under iosApp")
        assertTrue(swift.any { "/NuvioTV/" in it.path } && swift.any { "/NuvioTopShelf/" in it.path }, "the walk missed an app target")

        val problems = declarationProblems(text) + callerProblems(callers) + swift.flatMap { swiftCalls(it.path, it.readText()) }
        assertEquals(emptyList(), problems)

        // The halves see the shapes they are for.
        assertTrue(declarationProblems(text.replace("    internal fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)", "    fun noteMarkedWatched(entry: WatchProgressEntry, call: NextUpBinding?)")).isNotEmpty(), "the lint missed a public declaration")
        val wrapper = kotlinCallers("src/appleMain/Seed.kt", "fun seedUpNext(entry: WatchProgressEntry, call: NextUpBinding?) = ContinueWatchingNextUp.noteMarkedWatched(entry, call)")
        assertTrue(callerProblems(callers + wrapper).isNotEmpty(), "the lint missed a public Kotlin wrapper")
        assertTrue(swiftCalls("probe", "        ContinueWatchingNextUp.shared.noteMarkedWatched(entry: entry, binding: nil)").isNotEmpty(), "the lint missed a Swift seed")
        assertTrue(swiftCalls("probe", "        // noteMarkedWatched(entry:call:) is Kotlin's").isEmpty(), "the lint counted a comment")
    }

    private val homeRows = File("../iosApp/NuvioTV/Screens/Home/HomeRowsList.swift")

    /** `ContinueWatchingMark.perform`'s body: from its declaration to the closing brace at its indentation. */
    private fun performProblems(text: String): List<String> {
        val lines = text.lines()
        val starts = lines.indices.filter { "static func perform(" in lines[it] }
        if (starts.size != 1) return listOf("ContinueWatchingMark.perform found ${starts.size} times")
        val indent = lines[starts.single()].takeWhile { it == ' ' }
        val end = (starts.single() + 1 until lines.size).firstOrNull { lines[it] == "$indent}" } ?: return listOf("perform has no closing brace")
        val calls = code(lines.subList(starts.single() + 1, end).joinToString("\n")).filter { "markProgressEntryWatched(" in it }
        return if (calls.size == 1 && calls.single().endsWith("ref: mark.ref)")) emptyList()
        else listOf("perform does not make the one mark call with ref: mark.ref: $calls")
    }

    /**
     * Round 5 (5c-5): the press's one production call passes the ref of the frame the card was rendered from. No Swift
     * test drives `perform` (the row tests inject the action), so this reads its source.
     */
    @Test
    fun thePressPassesItsMarksRef() {
        assertTrue(homeRows.isFile, "HomeRowsList.swift is missing from ${File(".").absolutePath}")
        val text = homeRows.readText()
        assertEquals(emptyList(), performProblems(text))
        assertTrue(performProblems(text.replace("ref: mark.ref)", "ref: nil)")).isNotEmpty(), "the pin missed ref: nil")
    }
}
