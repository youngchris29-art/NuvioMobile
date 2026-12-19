package com.nuvio.app.features.watched

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b 4.22, decision CV (invariant): a source pin that `WatchedRepository.refreshForSource`'s direct
 * barrier pull (its branch `refreshWatchedFor(seq, forceSnapshot, expected = source)`, outside the
 * owner's `Request`) has no caller in production. Only tests reach it, which is why T25 generates its
 * out-of-order `Applied`/`Failed` events only while a job of their key runs.
 *
 * Read from the `shared` module directory (Gradle's jvmTest working directory): every `shared/src/` and
 * `composeApp/src/` source set whose name does not end in `Test`, plus every Swift file under `iosApp/`
 * outside its test targets and build folders. The four indirect routes the direct pull has in that
 * source are allowed, each in its context:
 *  1. `pullFromServer` and 2. `forceSnapshotRefreshFromServer` in WR, neither called from production
 *     (Kotlin or Swift) nor from WR itself;
 *  3. WPSC's `refreshWatched = WatchedRepository::refreshForSource`, whose field is invoked only as the
 *     fallback of `refreshWatchedFor?.invoke(…) ?: refreshWatched(…)`, with `refreshWatchedFor` null by
 *     default, and the one production construction of the runner passing `refreshWatchedFor =`;
 *  4. WPSC's base-mode call, under `if (!IdentityGate.barrierMode) {`.
 * Any other site, or a change to one of those contexts, fails with its file and line. The analysis is
 * pure over text; [plantedViolationsAreCaught] runs it over planted sources so a matcher that silently
 * matches nothing fails here.
 */
class WatchedDirectPullReachTest {
    private val wrPath = "shared/src/commonMain/kotlin/com/nuvio/app/features/watched/WatchedRepository.kt"
    private val wpscPath = "shared/src/commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressSourceCoordinator.kt"

    private val skippedDirectories = setOf("build", "DerivedData", "SourcePackages", ".build", "MPVKit")

    /** The production source sets, by their path from the repository root. */
    private fun productionRoots(): List<Pair<String, File>> =
        listOf("shared" to File("src"), "composeApp" to File("../composeApp/src")).flatMap { (module, base) ->
            base.listFiles().orEmpty().filter { it.isDirectory && !it.name.endsWith("Test") }.map { "$module/src/${it.name}" to it }
        }

    private fun swiftRoot() = File("../iosApp")

    private fun isProductionSwiftDirectory(dir: File) = dir.name !in skippedDirectories && !dir.name.endsWith("Tests")

    /** Path from the repository root to text, for every Kotlin and Swift production file. */
    private fun productionSources(): Map<String, String> {
        val kotlin = productionRoots().flatMap { (prefix, root) ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { "$prefix/${it.relativeTo(root).path}" to it.readText() }.toList()
        }
        val swift = swiftRoot().walkTopDown().onEnter(::isProductionSwiftDirectory)
            .filter { it.isFile && it.extension == "swift" }
            .map { "iosApp/${it.relativeTo(swiftRoot()).path}" to it.readText() }.toList()
        return (kotlin + swift).toMap()
    }

    /** Code only: line comments and KDoc/block-comment lines are dropped, so prose cannot trip or satisfy a rule. */
    private fun codeLines(text: String): List<Pair<Int, String>> =
        text.lines().mapIndexedNotNull { index, raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@mapIndexedNotNull null
            (index + 1) to raw.substringBefore("//")
        }

    private val vacuityMarkers = listOf(
        "internal suspend fun refreshForSource(",
        "suspend fun pullFromServer(profileId: Int)",
        "suspend fun forceSnapshotRefreshFromServer(profileId: Int)",
        "refreshWatchedFor(seq, forceSnapshot, expected = source)",
    )

    private val namesTheDirectPull = Regex("""WatchedRepository(\.shared)?(\.|::)refreshForSource\b""")
    private val namesARoute = Regex("""WatchedRepository(\.shared)?(\.|::)(pullFromServer|forceSnapshotRefreshFromServer)\b""")
    private val callsARoute = Regex("""\b(pullFromServer|forceSnapshotRefreshFromServer)\s*\(""")
    private val callsTheDirectPull = Regex("""\brefreshForSource\s*\(""")
    private val declaresAFunction = Regex("""\bfun\s+(\w+)""")
    private val invokesTheField = Regex("""\brefreshWatched\(""")
    private val constructsTheRunner = Regex("""(?<!class )\bWatchProgressSourceTransitionRunner\(""")

    private val storedReference = "refreshWatched = WatchedRepository::refreshForSource,"
    private val baseModeCall = "WatchedRepository.refreshForSource(context.profileId, context.effectiveSource, force)"
    private val baseModeGuard = "if (!IdentityGate.barrierMode) {"

    /** Every way [sources] lets production reach the direct pull outside the four routes, as "path:line: why". */
    private fun reachProblems(sources: Map<String, String>): List<String> {
        val problems = mutableListOf<String>()
        val wr = sources[wrPath]?.let(::codeLines) ?: return listOf("$wrPath: not found")
        val wpsc = sources[wpscPath]?.let(::codeLines) ?: return listOf("$wpscPath: not found")

        // No vacuous pass: each anchor of the rules below is declared exactly once.
        vacuityMarkers.forEach { marker ->
            val count = wr.count { (_, line) -> marker in line }
            if (count != 1) problems += "$wrPath: '$marker' found $count times, expected once (renamed or moved?)"
        }

        // Inside WR: the direct pull is called only from the two routes, and neither route is called.
        fun enclosingFunction(number: Int): String? =
            wr.lastOrNull { (n, line) -> n <= number && declaresAFunction.containsMatchIn(line) }?.second?.let { declaresAFunction.find(it)?.groupValues?.get(1) }
        wr.forEach { (number, line) ->
            if (callsTheDirectPull.containsMatchIn(line) && "fun refreshForSource(" !in line) {
                val owner = enclosingFunction(number)
                if (owner != "pullFromServer" && owner != "forceSnapshotRefreshFromServer") problems += "$wrPath:$number: refreshForSource called from $owner: ${line.trim()}"
            }
            if (callsARoute.containsMatchIn(line) && "suspend fun " !in line) problems += "$wrPath:$number: a route called inside WR: ${line.trim()}"
        }

        // Everywhere else: the direct pull named only at routes 3 and 4, each in its context; routes 1 and 2 named nowhere.
        var stored = 0
        var guarded = 0
        sources.filterKeys { it != wrPath }.forEach { (path, text) ->
            val lines = codeLines(text)
            lines.forEachIndexed { index, (number, line) ->
                if (namesARoute.containsMatchIn(line)) problems += "$path:$number: a production caller of a direct-pull route: ${line.trim()}"
                if (!namesTheDirectPull.containsMatchIn(line)) return@forEachIndexed
                when {
                    path == wpscPath && line.trim() == storedReference -> stored += 1
                    path == wpscPath && baseModeCall in line && lines.getOrNull(index - 1)?.second?.trim() == baseModeGuard -> guarded += 1
                    else -> problems += "$path:$number: names WatchedRepository.refreshForSource outside the allowed routes: ${line.trim()}"
                }
            }
        }
        if (stored != 1) problems += "$wpscPath: route 3 ('$storedReference') found $stored times, expected once"
        if (guarded != 1) problems += "$wpscPath: route 4 (the base-mode call under '$baseModeGuard') found $guarded times, expected once"

        // Route 3 is never reached: the field is invoked once, as the fallback of a null-by-default refreshWatchedFor.
        val invocations = wpsc.filter { (_, line) -> invokesTheField.containsMatchIn(line) }
        if (invocations.size != 1 || invocations.none { (_, line) -> "refreshWatchedFor?.invoke(" in line && "?: refreshWatched(" in line }) {
            problems += "$wpscPath: refreshWatched( is invoked other than once behind refreshWatchedFor?.invoke(…) ?: : ${invocations.joinToString { "${it.first}: ${it.second.trim()}" }}"
        }
        if (wpsc.none { (_, line) -> "val refreshWatchedFor:" in line && line.trim().endsWith("= null,") }) {
            problems += "$wpscPath: the runner's refreshWatchedFor is not declared with a null default"
        }
        val constructions = sources.flatMap { (path, text) ->
            codeLines(text).filter { (_, line) -> constructsTheRunner.containsMatchIn(line) }.map { path to it.first }
        }
        if (constructions.size != 1 || constructions.single().first != wpscPath) {
            problems += "WatchProgressSourceTransitionRunner is constructed in production at ${constructions.joinToString { "${it.first}:${it.second}" }}, expected once in $wpscPath"
        } else {
            val start = constructions.single().second
            val opening = wpsc.first { it.first == start }.second
            val indent = opening.takeWhile { it == ' ' }
            val arguments = wpsc.dropWhile { it.first <= start }.takeWhile { (_, line) -> line.trimEnd() != "$indent)" }
            if (arguments.none { (_, line) -> line.trim().startsWith("refreshWatchedFor =") }) {
                problems += "$wpscPath:$start: the production runner is constructed without refreshWatchedFor ="
            }
        }
        return problems
    }

    @Test
    fun everyProductionRootIsReadable() {
        val roots = productionRoots()
        assertTrue(roots.any { it.first == "shared/src/commonMain" } && roots.any { it.first == "composeApp/src/commonMain" }, "source sets not found from ${File(".").absolutePath}: $roots")
        roots.forEach { (name, root) -> assertTrue(root.walkTopDown().any { it.isFile }, "$name holds no file") }
        assertTrue(swiftRoot().walkTopDown().onEnter(::isProductionSwiftDirectory).any { it.isFile && it.extension == "swift" }, "no Swift under iosApp")
        val sources = productionSources()
        assertTrue(wrPath in sources && wpscPath in sources, "WR or WPSC not read")
    }

    @Test
    fun theDirectBarrierPullHasNoProductionCaller() {
        assertEquals(emptyList(), reachProblems(productionSources()))
    }

    @Test
    fun plantedViolationsAreCaught() {
        val wr = """
            object WatchedRepository {
                suspend fun pullFromServer(profileId: Int) {
                    refreshForSource(profileId, source, forceSnapshot = false)
                }
                suspend fun forceSnapshotRefreshFromServer(profileId: Int) {
                    refreshForSource(profileId, source, forceSnapshot = true)
                }
                internal suspend fun refreshForSource(profileId: Int, source: WatchProgressSource, forceSnapshot: Boolean): Boolean {
                    return refreshWatchedFor(seq, forceSnapshot, expected = source) != null
                }
            }
        """.trimIndent()
        val wpsc = """
            class WatchProgressSourceTransitionRunner(
                private val refreshWatched: suspend (Int, WatchProgressSource, Boolean) -> Boolean,
                private val refreshWatchedFor: (suspend (WatchProgressSourceContext, Boolean, Boolean) -> Boolean)? = null,
            ) {
                fun run() {
                    refreshWatchedFor?.invoke(context, changed, force) ?: refreshWatched(
                        context.profileId,
                    )
                }
            }
            object WatchProgressSourceCoordinator {
                private val runner = WatchProgressSourceTransitionRunner(
                    refreshWatched = WatchedRepository::refreshForSource,
                    refreshWatchedFor = { context, _, force ->
                        if (!IdentityGate.barrierMode) {
                            WatchedRepository.refreshForSource(context.profileId, context.effectiveSource, force)
                        } else {
                            refreshWatchedFor(context.loadSeq, context.effectiveSource, force)
                        }
                    },
                )
            }
        """.trimIndent()
        val clean = mapOf(wrPath to wr, wpscPath to wpsc)
        assertEquals(emptyList(), reachProblems(clean))

        fun problems(path: String, text: String) = reachProblems(clean + (path to text))
        fun problemsWith(change: (Map<String, String>) -> Map<String, String>) = reachProblems(change(clean))
        val sm = "shared/src/commonMain/kotlin/com/nuvio/app/core/sync/SyncManager.kt"

        // M25's shapes: a production caller of either route, in Kotlin or Swift; a reference too.
        assertEquals(1, problems(sm, "pullWatchActivity = { profileId -> WatchedRepository.pullFromServer(profileId) }").size)
        assertEquals(1, problems(sm, "    WatchedRepository.forceSnapshotRefreshFromServer(profileId)").size)
        assertEquals(1, problems("iosApp/NuvioTV/X.swift", "try await WatchedRepository.shared.pullFromServer(profileId: 1)").size)
        assertEquals(1, problems(sm, "val pull = WatchedRepository::forceSnapshotRefreshFromServer").size)
        // A direct call of the barrier pull anywhere else, and a commented-out one (ignored).
        assertEquals(1, problems(sm, "WatchedRepository.refreshForSource(1, source, true)").size)
        assertEquals(emptyList(), problems(sm, "// WatchedRepository.pullFromServer(profileId)\n * WatchedRepository.refreshForSource(1)"))
        // Inside WR: a route called from another function, and the direct pull called from another function.
        assertEquals(1, problemsWith { it + (wrPath to wr.replace("internal suspend fun refreshForSource(", "fun sync() { pullFromServer(1) }\ninternal suspend fun refreshForSource(")) }.size)
        assertTrue(problemsWith { it + (wrPath to wr.replace("internal suspend fun refreshForSource(", "fun sync() { refreshForSource(1, s, true) }\ninternal suspend fun refreshForSource(")) }.isNotEmpty())
        // The contexts: the base-mode guard gone, the fallback invoked a second time, refreshWatchedFor without
        // a null default, a second production construction, and the construction without refreshWatchedFor =.
        assertTrue(problemsWith { it + (wpscPath to wpsc.replace("if (!IdentityGate.barrierMode) {", "if (true) {")) }.isNotEmpty())
        assertTrue(problemsWith { it + (wpscPath to wpsc.replace("fun run() {", "fun run() {\n        refreshWatched(1, s, true)")) }.isNotEmpty())
        assertTrue(problemsWith { it + (wpscPath to wpsc.replace("Boolean)? = null,", "Boolean)?,")) }.isNotEmpty())
        assertEquals(1, problems(sm, "val other = WatchProgressSourceTransitionRunner(").size)
        assertTrue(problemsWith { it + (wpscPath to wpsc.replace("refreshWatchedFor = { context, _, force ->", "other = { context, _, force ->")) }.isNotEmpty())
        // No vacuous pass: a renamed anchor fails.
        assertTrue(problemsWith { it + (wrPath to wr.replace("expected = source)", "expected = it)")) }.isNotEmpty())
        assertTrue(problemsWith { it + (wrPath to wr.replace("fun pullFromServer(", "fun pullAll(")) }.isNotEmpty())
    }
}
