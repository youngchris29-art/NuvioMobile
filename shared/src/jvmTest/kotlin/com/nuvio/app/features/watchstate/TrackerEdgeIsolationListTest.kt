package com.nuvio.app.features.watchstate

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O2 B1b (test-only; the A8C5 gate failure of 12-22): every jvmTest class that drives a fake tracker
 * edge ([FakeTraktHttps], or [B1bTrackerRig], which installs one) must be in `trackerEdgeTestClasses`
 * in `shared/build.gradle.kts`, so it runs in its own JVM (`jvmTestTrackerEdgeIsolated`, forkEvery = 1)
 * and never inherits LibraryRepository's process-wide observers from an earlier class. A listed class
 * that no longer uses either also fails, so the list cannot go stale. The scan reads sources with
 * comments removed; the two definitions and this file are not users.
 */
class TrackerEdgeIsolationListTest {

    private val definitions = setOf("FakeTraktHttps", "B1bTrackerRig", "TrackerEdgeIsolationListTest")

    private fun buildScript(): String = File("build.gradle.kts").readText()

    /** The simple class names in the build script's `trackerEdgeTestClasses = listOf(…)` block. */
    internal fun listed(script: String): Set<String> {
        val block = Regex("""val trackerEdgeTestClasses = listOf\((.*?)\)""", RegexOption.DOT_MATCHES_ALL)
            .find(script)?.groupValues?.get(1) ?: return emptySet()
        return Regex(""""(\w+)"""").findAll(block).map { it.groupValues[1] }.toSet()
    }

    /** The test files (by simple name) whose code, comments stripped, uses the fake edge or the rig. */
    internal fun users(sources: Map<String, String>): Set<String> =
        sources.filterKeys { it !in definitions }
            .filterValues { text ->
                val code = withoutComments(text)
                Regex("""\bFakeTraktHttps\b""").containsMatchIn(code) || Regex("""\bB1bTrackerRig\(""").containsMatchIn(code)
            }
            .keys

    /**
     * Block comments, then line comments, removed. Simpler than `KotlinBodies.stripComments` (which
     * needs balanced braces and refuses some test files): a `//` inside a string drops the rest of that
     * line, which can only hide a use, and every listed class's use sits on a line of its own.
     */
    private fun withoutComments(text: String): String =
        text.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ").replace(Regex("""//[^\n]*"""), "")

    private fun jvmTestSources(): Map<String, String> =
        File("src/jvmTest/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.nameWithoutExtension to it.readText() }

    @Test
    fun theScriptAndSourcesAreReadable() {
        assertTrue(File("build.gradle.kts").isFile, "build.gradle.kts not found from ${File(".").absolutePath}")
        assertTrue(listed(buildScript()).isNotEmpty(), "no trackerEdgeTestClasses list in build.gradle.kts")
        assertTrue(jvmTestSources().containsKey("FakeTraktHttps"), "jvmTest sources not found")
    }

    @Test
    fun everyFakeEdgeClassIsIsolatedAndEveryListedClassIsOne() {
        val listed = listed(buildScript())
        val users = users(jvmTestSources())
        assertEquals(emptySet(), users - listed, "uses FakeTraktHttps or B1bTrackerRig but is not in trackerEdgeTestClasses (shared/build.gradle.kts)")
        assertEquals(emptySet(), listed - users, "in trackerEdgeTestClasses but uses neither FakeTraktHttps nor B1bTrackerRig")
    }

    @Test
    fun theScanCatchesAnUnlistedUserAndIgnoresAMentionInAComment() {
        val script = "val trackerEdgeTestClasses = listOf(\n    \"ListedTest\",\n).map { it }"
        val sources = mapOf(
            "ListedTest" to "class ListedTest { private val fake = FakeTraktHttps() }",
            "NewReplayTest" to "class NewReplayTest { private val rig = B1bTrackerRig(\"NewReplayTest\") }",
            "CommentOnlyTest" to "/** See [FakeTraktHttps]. */\nclass CommentOnlyTest // B1bTrackerRig(\n",
            "FakeTraktHttps" to "class FakeTraktHttps",
        )
        assertEquals(setOf("ListedTest"), listed(script))
        assertEquals(setOf("ListedTest", "NewReplayTest"), users(sources))
        assertEquals(setOf("NewReplayTest"), users(sources) - listed(script))
    }
}
