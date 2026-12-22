package com.nuvio.app.features.watchstate

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O2 B1b (test-only; the A8C5 gate failure of 12-22, Codex r3): every jvmTest **test class** that drives
 * a fake tracker edge ([FakeTraktHttps], or [B1bTrackerRig], which installs one) must be in
 * `trackerEdgeTestClasses` in `shared/build.gradle.kts`, by its fully qualified name, so it runs in its
 * own JVM (`jvmTestTrackerEdgeIsolated`, forkEvery = 1) and never inherits LibraryRepository's
 * process-wide observers from an earlier class. A listed name that is no such class also fails, so the
 * list cannot go stale.
 *
 * One decision, [EdgeScan.edgeTestClasses]: a file uses the fake edge when its code (comments and
 * string contents removed by [EdgeScan.code], which reads strings, raw strings, templates, chars and
 * nested comments as Kotlin does) names `FakeTraktHttps` or calls `B1bTrackerRig(`; each top-level,
 * non-abstract class in such a file whose body has an `@Test` is an edge test class. The two
 * definitions and this file are not users.
 */
class TrackerEdgeIsolationListTest {

    private fun buildScript(): String = File("build.gradle.kts").readText()

    private fun jvmTestSources(): Map<String, String> =
        File("src/jvmTest/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.nameWithoutExtension to it.readText() }

    @Test
    fun theScriptAndSourcesAreReadable() {
        assertTrue(File("build.gradle.kts").isFile, "build.gradle.kts not found from ${File(".").absolutePath}")
        assertTrue(EdgeScan.listed(buildScript()).isNotEmpty(), "no trackerEdgeTestClasses list in build.gradle.kts")
        assertTrue(jvmTestSources().containsKey("FakeTraktHttps"), "jvmTest sources not found")
    }

    @Test
    fun everyFakeEdgeTestClassIsIsolatedAndEveryListedNameIsOne() {
        val listed = EdgeScan.listed(buildScript())
        val edge = EdgeScan.edgeTestClasses(jvmTestSources())
        assertEquals(emptySet(), edge - listed, "uses FakeTraktHttps or B1bTrackerRig but is not in trackerEdgeTestClasses (shared/build.gradle.kts)")
        assertEquals(emptySet(), listed - edge, "in trackerEdgeTestClasses but is no test class that uses FakeTraktHttps or B1bTrackerRig")
    }

    @Test
    fun theListIsReadFullyQualified() {
        val script = "val trackerEdgeTestClasses = listOf(\n    \"a.b.ListedTest\",\n    \"a.b.OtherTest\",\n)\nval x = listOf(\"c.d.NotIt\")"
        assertEquals(setOf("a.b.ListedTest", "a.b.OtherTest"), EdgeScan.listed(script))
        assertEquals(emptySet(), EdgeScan.listed("val other = listOf(\"a.b.C\")"))
    }

    @Test
    fun aUseAfterAUrlStringCounts() {
        // Codex r3 #2: a "//" inside a string is not a comment.
        val file = "package p\nclass FutureTest {\n  val fixture = Pair(\"https://example.invalid\", B1bTrackerRig(\"FutureTest\"))\n  @Test fun t() {}\n}\n"
        assertEquals(setOf("p.FutureTest"), EdgeScan.edgeTestClasses(mapOf("FutureTest" to file)))
    }

    @Test
    fun everyTestClassInAUserFileCountsNotOnlyTheFileName() {
        // Codex r3 #1: a second test class in an already-listed file.
        val file = "package p\nclass ListedTest {\n  private val fake = FakeTraktHttps()\n  @Test fun a() {}\n}\n" +
            "class SecondTest {\n  private val rig = B1bTrackerRig(\"SecondTest\")\n  @Test fun b() {}\n}\n"
        assertEquals(setOf("p.ListedTest", "p.SecondTest"), EdgeScan.edgeTestClasses(mapOf("ListedTest" to file)))
    }

    @Test
    fun abstractBasesHelpersAndNonUsersDoNotCount() {
        val user = "package p\nabstract class BaseTest {\n  val rig = B1bTrackerRig(\"x\")\n  @Test fun a() {}\n}\n" +
            "class Concrete200Test : BaseTest()\n{\n  @Test fun b() {}\n}\nprivate class Helper { fun f() = 1 }\nobject Fixture { @Test fun notAClass() {} }\n"
        val nonUser = "package q\nclass PlainTest { @Test fun a() {} }\n"
        assertEquals(setOf("p.Concrete200Test"), EdgeScan.edgeTestClasses(mapOf("User" to user, "PlainTest" to nonUser)))
    }

    @Test
    fun mentionsInCommentsAndStringsAreNotUses() {
        val file = "package p\n/** See [FakeTraktHttps]. /* nested B1bTrackerRig( */ still a comment */\n" +
            "class CommentOnlyTest { // B1bTrackerRig(\n  val s = \"FakeTraktHttps\"\n  val r = \"\"\"B1bTrackerRig(\"x\") // raw\"\"\"\n  val c = '\"'\n  @Test fun t() {}\n}\n"
        assertEquals(emptySet(), EdgeScan.edgeTestClasses(mapOf("CommentOnlyTest" to file)))
    }

    @Test
    fun templateCodeIsCodeAndItsBracesDoNotEndTheClass() {
        val file = "package p\nclass TemplateTest {\n  val s = \"tag-\${ mapOf(1 to \"}\").size }-\${B1bTrackerRig(\"x\").hashCode()}\"\n  @Test fun t() {}\n}\n"
        assertEquals(setOf("p.TemplateTest"), EdgeScan.edgeTestClasses(mapOf("TemplateTest" to file)))
        assertEquals("val s = \"\${ mapOf(1 to \"\").size }\"", EdgeScan.code("val s = \"a\${ mapOf(1 to \"}\").size }b\""))
    }

    @Test
    fun theDefinitionsAreNotUsers() {
        val sources = mapOf(
            "FakeTraktHttps" to "package p\nclass FakeTraktHttps { @Test fun t() { FakeTraktHttps() } }",
            "B1bTrackerRig" to "package p\nclass B1bTrackerRig(val tag: String) { @Test fun t() { B1bTrackerRig(\"x\") } }",
        )
        assertEquals(emptySet(), EdgeScan.edgeTestClasses(sources))
    }
}

/** The guard's one decision and the lexer it reads sources with (see [TrackerEdgeIsolationListTest]). */
internal object EdgeScan {
    private val definitions = setOf("FakeTraktHttps", "B1bTrackerRig", "TrackerEdgeIsolationListTest")

    /** The fully qualified names in the build script's `trackerEdgeTestClasses = listOf(…)` block. */
    fun listed(script: String): Set<String> {
        val block = Regex("""val trackerEdgeTestClasses = listOf\((.*?)\)""", RegexOption.DOT_MATCHES_ALL)
            .find(script)?.groupValues?.get(1) ?: return emptySet()
        return Regex(""""([\w.]+)"""").findAll(block).map { it.groupValues[1] }.toSet()
    }

    /** Fully qualified names of the edge test classes in [sources] (file simple name to text). */
    fun edgeTestClasses(sources: Map<String, String>): Set<String> =
        sources.filterKeys { it !in definitions }.flatMap { (_, text) ->
            val code = code(text)
            val uses = Regex("""\bFakeTraktHttps\b""").containsMatchIn(code) || Regex("""\bB1bTrackerRig\(""").containsMatchIn(code)
            if (!uses) return@flatMap emptyList()
            val pkg = Regex("""^\s*package\s+([\w.]+)""", RegexOption.MULTILINE).find(code)?.groupValues?.get(1)
            topLevelClasses(code).filter { (_, body) -> "@Test" in body }.map { (name, _) -> if (pkg == null) name else "$pkg.$name" }
        }.toSet()

    /** Top-level, non-abstract `class` declarations in [code] with their bodies (empty when none). */
    private fun topLevelClasses(code: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val decl = Regex("""((?:\b(?:public|internal|private|open|final|data|sealed|abstract|inner|annotation|enum|value)\s+)*)class\s+(\w+)""")
        var depth = 0
        var i = 0
        while (i < code.length) {
            val ch = code[i]
            if (depth == 0) {
                val m = decl.matchAt(code, i)
                if (m != null && (i == 0 || !code[i - 1].isLetterOrDigit() && code[i - 1] != '_')) {
                    val open = code.indexOf('{', m.range.last + 1)
                    val nextDecl = decl.find(code, m.range.last + 1)?.range?.first ?: code.length
                    val body = if (open in 0 until nextDecl) {
                        val close = matchingBrace(code, open)
                        code.substring(open, close + 1).also { i = close + 1 }
                    } else {
                        i = m.range.last + 1
                        ""
                    }
                    if ("abstract" !in m.groupValues[1]) out += m.groupValues[2] to body
                    continue
                }
            }
            if (ch == '{') depth++ else if (ch == '}') depth--
            i++
        }
        return out
    }

    private fun matchingBrace(code: String, open: Int): Int {
        var depth = 0
        for (j in open until code.length) {
            if (code[j] == '{') depth++ else if (code[j] == '}' && --depth == 0) return j
        }
        error("no closing '}' for the '{' at $open")
    }

    /**
     * [text] as code only: comments removed (block comments nest, as in Kotlin), string and char
     * contents removed with their quotes kept, and a string template's `${…}` kept as code.
     */
    fun code(text: String): String {
        val out = StringBuilder()
        var i = 0
        // Each open string: true for a raw string. A template inside a string pushes a code frame
        // (null) whose braces are counted, and returns to the string at its closing brace.
        val frames = ArrayDeque<Any?>()
        val braces = ArrayDeque<Int>()
        fun inString() = frames.lastOrNull() is Boolean
        while (i < text.length) {
            val c = text[i]
            if (inString()) {
                val raw = frames.last() as Boolean
                when {
                    !raw && c == '\\' -> i += 2
                    raw && text.startsWith("\"\"\"", i) -> { frames.removeLast(); out.append("\"\"\""); i += 3; while (i < text.length && text[i] == '"') i++ }
                    !raw && c == '"' -> { frames.removeLast(); out.append('"'); i++ }
                    text.startsWith("\${", i) -> { frames.addLast(null); braces.addLast(0); out.append("\${"); i += 2 }
                    else -> i++
                }
                continue
            }
            when {
                text.startsWith("//", i) -> { while (i < text.length && text[i] != '\n') i++ }
                text.startsWith("/*", i) -> {
                    var depth = 0
                    while (i < text.length) {
                        if (text.startsWith("/*", i)) { depth++; i += 2 } else if (text.startsWith("*/", i)) { depth--; i += 2; if (depth == 0) break } else i++
                    }
                    out.append(' ')
                }
                text.startsWith("\"\"\"", i) -> { frames.addLast(true); out.append("\"\"\""); i += 3 }
                c == '"' -> { frames.addLast(false); out.append('"'); i++ }
                c == '\'' -> {
                    out.append("''")
                    i++
                    if (i < text.length && text[i] == '\\') i += 2 else i++
                    while (i < text.length && text[i] != '\'') i++
                    i++
                }
                frames.isNotEmpty() && c == '{' -> { braces.addLast(braces.removeLast() + 1); out.append(c); i++ }
                frames.isNotEmpty() && c == '}' -> {
                    val open = braces.removeLast()
                    out.append(c)
                    i++
                    if (open == 0) frames.removeLast() else braces.addLast(open - 1)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
