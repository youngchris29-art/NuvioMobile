package com.nuvio.app.core.observability

import com.nuvio.app.features.tracking.TrackingProviderId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The module's main sources (the JVM test runs in `shared/`); test source sets are left out. */
internal object MainSources {
    private val roots = listOf("commonMain", "appleMain", "tvosMain", "iosMain", "jvmMain", "androidMain")
        .map { File("src/$it/kotlin") }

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
 * A regression aid for the named statements only; a line added elsewhere is not covered.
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

    /** Every `collectSurviving(` call: a literal or `providerId.storageId` provider, a literal site. */
    @Test
    fun everyCollectorCallerPassesClosedStrings() {
        val call = Regex("""\.collectSurviving\(\s*([^,]+?)\s*,\s*([^,)]+?)\s*[,)]""")
        val calls = MainSources.files().flatMap { file ->
            call.findAll(file.readText()).filterNot { ':' in it.groupValues[1] } // the helper's own definition
                .map { file.name to (it.groupValues[1] to it.groupValues[2]) }.toList()
        }
        val literal = Regex(""""[a-zA-Z]+"""")
        val provider = Regex("""(?:[a-z]+\.)?providerId\.storageId""")
        assertEquals(3, calls.size, "collectSurviving callers: ${calls.map { it.first }}")
        val bad = calls.filterNot { (_, args) ->
            (args.first.matches(literal) || args.first.matches(provider)) && args.second.matches(literal)
        }
        assertEquals(emptyList(), bad, "a collector caller passes a free string")
        assertEquals(setOf("WatchProgressRepository.kt"), calls.map { it.first }.toSet())
    }

    /** Every production `OwnerPersistQueue` construction names its queue with a string literal. */
    @Test
    fun everyPersistQueueIsNamedByALiteral() {
        val construction = Regex("""OwnerPersistQueue(?:<[^>]*>)?\(\s*(?:name\s*=\s*)?([^,]+?)\s*,""")
        val names = MainSources.files()
            .filter { it.name != "OwnerPersistQueue.kt" }
            .flatMap { file -> construction.findAll(file.readText()).map { file.name to it.groupValues[1] }.toList() }
        assertEquals(
            setOf("WatchProgressRepository.kt" to "\"progress\"", "WatchedRepository.kt" to "\"watched\""),
            names.toSet(),
            "the persist queue constructions",
        )
        assertEquals(2, names.size)
    }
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
