package com.nuvio.app.core.observability

import com.nuvio.app.features.tracking.TrackingProviderId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The module's main sources (the JVM test runs in `shared/`): every `src/<name>Main/kotlin` root found
 * on disk, so a target-specific root (`tvosArm64Main` and the like) is picked up without an edit
 * (Codex r2); test source sets (`*Test`) are left out.
 */
internal object MainSources {
    private val roots = File("src").listFiles { dir -> dir.isDirectory && dir.name.endsWith("Main") }.orEmpty()
        .map { File(it, "kotlin") }

    fun files(): List<File> = roots.filter(File::isDirectory)
        .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    fun file(path: String): File = File("src/$path").also { assertTrue(it.isFile, "missing source ${it.path} under ${File(".").absolutePath}") }
}

/**
 * O3a-log I4 (brief 1.1, 2.3): each statement below is pinned whole: the file holds its full source
 * text exactly once, so a reverted or appended interpolation fails. Every string-typed interpolation
 * has a closed provenance, pinned by the caller scans below:
 *
 * - library push: `profileId` is an `Int` (`snapshot.token.profileId`);
 * - persist queue: `name` is a string literal at both production constructions; `writeId` a `Long`;
 *   the class name is code metadata (decision FB), not a closed set;
 * - collector: `provider` is a literal or `providerId.storageId` (pinned by
 *   [TrackingProviderStorageIdPinTest]), `site` a literal, at every caller;
 * - quarantine: slots, days and counts are numbers; `ruleWord` maps to `L1`, `L3` or `other`;
 * - `AD:183`: a fixed sentence and a `Duration`.
 *
 * A regression aid for the named statements only; a line added elsewhere is not covered. The caller
 * scans are a regression aid for ordinary call shapes, with two stated limits (Codex r2, decision GI):
 * an escaped identifier (a name in backticks is skipped as a doc reference, though it is also valid
 * code), and a call through another receiver spelling (an alias, a bound reference) or an unqualified
 * call inside an extension is not seen as a mention.
 */
class LogStatementPinTest {
    private val pinned = listOf(
        "commonMain/kotlin/com/nuvio/app/features/library/LibraryRepository.kt" to
            """log.w { "Skipping library push: anonymous auth profile=${'$'}profileId" }""",
        "commonMain/kotlin/com/nuvio/app/features/watchstate/OwnerPersistQueue.kt" to
            """log.e { "[WatchState] ${'$'}name write ${'$'}{write.writeId} threw ${'$'}{t::class.simpleName ?: "unknown"}" }""",
        "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressRepository.kt" to
            """log.e { "[WatchState] collector emission failed provider=${'$'}provider site=${'$'}site ${'$'}{error::class.simpleName}" }""",
        "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressQuarantine.kt" to
            """log.i { "[WatchState] quarantined slot=${'$'}{copy.slot} (rule ${'$'}{ruleWord(copy.rule)})" }""",
        "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressQuarantine.kt" to
            """log.e { "[WatchState] quarantine bound: slot ${'$'}slot's oldest copy evicted (rule ${'$'}{ruleWord(old.rule)}, ${'$'}{(nowEpochMs - old.writtenAt) / 86_400_000} d, ${'$'}{old.entries} entries)" }""",
        "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressQuarantine.kt" to
            """private fun ruleWord(rule: String): String = if (rule == "L1" || rule == "L3") rule else "other"""",
        "commonMain/kotlin/com/nuvio/app/core/auth/AuthSessionDriver.kt" to
            """effects.log("debug.authRestoreStallSeconds active: delaying session-status collection by ${'$'}collectDelay")""",
    )

    @Test
    fun eachPinnedStatementOccursExactlyOnce() {
        val problems = pinned.mapNotNull { (path, statement) ->
            val count = MainSources.file(path).readText().split(statement).size - 1
            if (count == 1) null else "${path.substringAfterLast('/')}: found $count times: $statement"
        }
        assertEquals(emptyList(), problems)
    }

    /** The two unpinned forms of the edited lines are gone from their files. */
    @Test
    fun theOldFormsAreGone() {
        val gone = listOf(
            "commonMain/kotlin/com/nuvio/app/features/library/LibraryRepository.kt" to "authState.userId",
            "commonMain/kotlin/com/nuvio/app/features/watchstate/OwnerPersistQueue.kt" to "log.e(t)",
            "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressRepository.kt" to "simpleName}: \${error.message}",
            "commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressQuarantine.kt" to "stamp \${",
        )
        val problems = gone.filter { (path, text) -> text in MainSources.file(path).readText() }
        assertEquals(emptyList(), problems)
    }

    /**
     * Every `collectSurviving` call: a literal or `providerId.storageId` provider, a literal site.
     * The count rule (Codex r1): every mention of the name in main sources, outside backticks and
     * less its one declaration, must be one of the validated calls, so a call the pattern cannot
     * parse (a nested expression, a function reference) fails instead of slipping past.
     */
    @Test
    fun everyCollectorCallerPassesClosedStrings() {
        val provider = """(?:"[a-zA-Z]+"|(?:[a-z]+\.)?providerId\.storageId)"""
        val call = Regex("""\.collectSurviving\(\s*$provider\s*,\s*"[a-zA-Z]+"\s*\)\s*\{""")
        val declaration = Regex("""\bfun\b[^\n(]*\.collectSurviving\(""")
        val texts = MainSources.files().map { it.name to it.readText() }
        val mentions = texts.sumOf { (_, text) -> mention("collectSurviving").findAll(text).count() }
        val declarations = texts.sumOf { (_, text) -> declaration.findAll(text).count() }
        val calls = texts.flatMap { (name, text) -> call.findAll(text).map { name }.toList() }
        assertEquals(1, declarations, "the helper is declared once")
        assertEquals(mentions - declarations, calls.size, "a collectSurviving mention is not a validated call")
        assertEquals(3, calls.size, "collectSurviving callers: $calls")
        assertEquals(setOf("WatchProgressRepository.kt"), calls.toSet())
    }

    /**
     * Every production `OwnerPersistQueue` construction names its queue with a string literal. The
     * count rule: every mention outside imports and backticks, less the class's one declaration, must
     * be a validated construction (non-nested type arguments, a literal name), so an unparsed one
     * fails; the queue's own file is scanned too (Codex r2), so a factory there is a mention.
     */
    @Test
    fun everyPersistQueueIsNamedByALiteral() {
        val construction = Regex("""\bOwnerPersistQueue(?:<[^<>()]*>)?\(\s*(?:name\s*=\s*)?("[a-z]+")\s*,""")
        val import = Regex("""^import [\w.]+\.OwnerPersistQueue$""", RegexOption.MULTILINE)
        val declaration = Regex("""\bclass OwnerPersistQueue<""")
        val texts = MainSources.files().map { it.name to it.readText() }
        val mentions = texts.sumOf { (_, text) -> mention("OwnerPersistQueue").findAll(text).count() - import.findAll(text).count() }
        val declarations = texts.sumOf { (_, text) -> declaration.findAll(text).count() }
        val names = texts.flatMap { (file, text) -> construction.findAll(text).map { file to it.groupValues[1] }.toList() }
        assertEquals(1, declarations, "the queue class is declared once")
        assertEquals(mentions - declarations, names.size, "an OwnerPersistQueue mention is not a validated construction")
        assertEquals(
            setOf("WatchProgressRepository.kt" to "\"progress\"", "WatchedRepository.kt" to "\"watched\""),
            names.toSet(),
            "the persist queue constructions",
        )
        assertEquals(2, names.size)
    }

    /** A whole-word mention of [name] that is not wrapped in backticks (a doc reference). */
    private fun mention(name: String) = Regex("""(?<!`)\b$name\b(?!`)""")
}

/** O3a-log I4: the provider values a collector line can print are this closed list. */
class TrackingProviderStorageIdPinTest {
    @Test
    fun theProviderStorageIdsAreTheseThree() {
        assertEquals(
            listOf("TRAKT" to "trakt", "SIMKL" to "simkl", "MDBLIST" to "mdblist"),
            TrackingProviderId.entries.map { it.name to it.storageId },
        )
    }
}
