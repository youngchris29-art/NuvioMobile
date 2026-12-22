package com.nuvio.app.features.tracking

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * O2 B1b, brief item 7 (spec 2.6.3, B20; T-B29 (e)): a source scan of the scrobble path. It reads
 * **named function bodies**, not whole files, since `SimklMutationRepository.kt` legitimately stamps
 * in its list and history overrides. Comments are stripped first; strings are kept (a token in a log
 * line still fails, which is the safe side).
 *
 * In the scanned units it fails on a current-profile read (`store.scope()`, `auth.scope()`,
 * `currentScope()`, `store.authorization()`, `captureForRequest()`, `captureCredential()`,
 * `IdentityGate.stamp()`), on `PlaybackOwner.capture(`, on an MDBList client verb without `scope =`,
 * and on a Simkl `execute` without a credential. In all main code it fails on a `scrobbleIn` or service
 * `scrobble` call whose check argument is `{}`. `OwnerGate.stampIfHolds`, the issuer, is not scanned.
 */
class TrackerScrobblePathCallersTest {

    private val forbidden = listOf(
        "store.scope()", "auth.scope()", "currentScope()", "store.authorization()",
        "captureForRequest()", "captureCredential()", "IdentityGate.stamp()", "PlaybackOwner.capture(",
    )

    private class ScanUnit(val name: String, val body: String)

    private fun mainSources(): List<File> =
        listOf(File("src/commonMain"), File("src/appleMain"), File("src/jvmMain")).filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    private fun source(name: String): String = mainSources().single { it.name == name }.readText()

    private fun units(): List<ScanUnit> {
        val mtw = source("MdbListTrackingWrites.kt")
        val smr = source("SimklMutationRepository.kt")
        val mss = source("MdbListScrobbleService.kt")
        val tp = source("TrackingProvider.kt")
        val tsr = source("TraktScrobbleRepository.kt")
        return listOf(
            ScanUnit("MTW.scrobble", KotlinBodies.body(mtw, Regex("""override suspend fun scrobble\("""))),
            ScanUnit("MTW.scrobbleIn", KotlinBodies.body(mtw, Regex("""suspend fun scrobbleIn\("""))),
            ScanUnit("SMR.scrobble override", KotlinBodies.body(smr, Regex("""override suspend fun scrobble\("""))),
            ScanUnit("SMR.scrobbleBound", KotlinBodies.body(smr, Regex("""suspend fun scrobbleBound\("""))),
            ScanUnit("SimklMutationService.scrobble", KotlinBodies.body(smr, Regex("""(?<!override )suspend fun scrobble\(\s*action:"""))),
            ScanUnit("MdbListScrobbleService.scrobble", KotlinBodies.body(mss, Regex("""suspend fun scrobble\("""))),
            ScanUnit("TrackingProviderRegistry.connectedScrobblers", KotlinBodies.body(tp, Regex("""fun connectedScrobblers\(owner"""))),
            ScanUnit("TrackingScrobbleCoordinator.kt", KotlinBodies.stripComments(source("TrackingScrobbleCoordinator.kt"))),
            ScanUnit("ExternalPlaybackProgress.kt", KotlinBodies.stripComments(source("ExternalPlaybackProgress.kt"))),
            ScanUnit("TSR.scrobble override", KotlinBodies.body(tsr, Regex("""override suspend fun scrobble\("""))),
        )
    }

    @Test
    fun theSourcesAreReadable() {
        assertTrue(mainSources().any { it.name == "TrackingScrobbleCoordinator.kt" }, "main sources not found from ${File(".").absolutePath}")
        assertEquals(10, units().size)
    }

    @Test
    fun noScannedUnitReadsTheCurrentProfileOrCapturesAnOwner() {
        val hits = units().flatMap { unit -> forbidden.filter { it in unit.body }.map { "${unit.name}: $it" } }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun everyMdbListClientVerbOnThePathPassesScopeByName() {
        val hits = units().filter { it.name.startsWith("MTW") || it.name.startsWith("MdbList") }.flatMap { unit ->
            KotlinBodies.calls(unit.body, Regex("""\bapi\.(get|post|put|patch|delete|refreshUser)\(""")).filter { "scope =" !in it }
                .map { "${unit.name}: $it" }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun everySimklExecuteOnThePathCarriesACredential() {
        val hits = units().filter { it.name.startsWith("Simkl") || it.name.startsWith("SMR") }.flatMap { unit ->
            KotlinBodies.calls(unit.body, Regex("""\bclient\.execute\(""")).filter { call ->
                KotlinBodies.arguments(call).none { "credential" in it }
            }.map { "${unit.name}: $it" }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun noMainCallPassesAnEmptyOwnerCheck() {
        val hits = mainSources().flatMap { file ->
            val text = KotlinBodies.stripComments(file.readText())
            KotlinBodies.calls(text, Regex("""(?<!fun )\bscrobbleIn\(|\bscrobble\.scrobble\(""")).filter { call ->
                KotlinBodies.arguments(call).any { it == "{}" || it.replace(" ", "") == "attemptCheck={}" }
            }.map { "${file.name}: $it" }
        }
        assertEquals(emptyList(), hits)
    }

    // ── The extractor's own test ──────────────────────────────────────────────────────────────

    @Test
    fun theExtractorFollowsNestedBracesSkipsBracesInStringsAndFailsOnAMissingFunction() {
        val fixture = """
            class Fixture {
                // fun commented() { store.scope() }
                fun first(a: Int): String {
                    if (a > 0) { while (true) { break } }
                    val text = "a } brace and ${'$'}{a + 1} and { more"
                    val c = '}'
                    /* } */
                    return text + "${'$'}{listOf(1).map { "{" }}"
                }

                fun second() { store.scope() }
            }
        """.trimIndent()
        val body = KotlinBodies.body(fixture, Regex("""fun first\("""))
        assertTrue("return text" in body, "the body runs past the nested and quoted braces: $body")
        assertTrue("store.scope()" !in body, "the body stops at its own closing brace: $body")
        assertTrue("store.scope()" in KotlinBodies.body(fixture, Regex("""fun second\(""")))
        assertTrue("commented" !in KotlinBodies.stripComments(fixture))
        assertFailsWith<AssertionError> { KotlinBodies.body(fixture, Regex("""fun missing\(""")) }
        assertFailsWith<AssertionError> { KotlinBodies.body("fun a() {} fun a() {}", Regex("""fun a\(""")) }
        assertEquals(listOf("x", "{ y }", "\"a,b\""), KotlinBodies.arguments("f(x, { y }, \"a,b\")"))
    }
}

/** A small Kotlin lexer for source scans: comments, strings (with templates), chars and brace depth. */
internal object KotlinBodies {
    /** The text with `//` and `/* */` comments removed; strings and chars kept as they are. */
    fun stripComments(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> while (i < text.length && text[i] != '\n') i++
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }
                text[i] == '"' || text[i] == '\'' -> {
                    val end = skipLiteral(text, i)
                    out.append(text, i, end)
                    i = end
                }
                else -> out.append(text[i++])
            }
        }
        return out.toString()
    }

    /** The index after the string or char literal starting at [start]. */
    private fun skipLiteral(text: String, start: Int): Int {
        if (text[start] == '\'') {
            var i = start + 1
            while (i < text.length && text[i] != '\'') i += if (text[i] == '\\') 2 else 1
            return i + 1
        }
        val raw = text.startsWith("\"\"\"", start)
        var i = start + if (raw) 3 else 1
        while (i < text.length) {
            when {
                raw && text.startsWith("\"\"\"", i) -> return i + 3
                !raw && text[i] == '"' -> return i + 1
                !raw && text[i] == '\\' -> i += 2
                text.startsWith("\${", i) -> i = matching(text, i + 1) + 1
                else -> i++
            }
        }
        return i
    }

    /** The index of the closer matching the opener at [open] (`{` or `(`), skipping literals. */
    fun matching(text: String, open: Int): Int {
        val opener = text[open]
        val closer = if (opener == '{') '}' else ')'
        var depth = 0
        var i = open
        while (i < text.length) {
            val c = text[i]
            when {
                c == '"' || c == '\'' -> { i = skipLiteral(text, i); continue }
                c == opener -> depth++
                c == closer -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        throw AssertionError("no closing '$closer' for the '$opener' at $open")
    }

    /** The block body of the one function whose header matches [header], comments stripped. */
    fun body(text: String, header: Regex): String {
        val code = stripComments(text)
        val matches = header.findAll(code).toList()
        if (matches.size != 1) throw AssertionError("expected one function for /${header.pattern}/, found ${matches.size}")
        val paramsOpen = code.indexOf('(', matches.single().range.first)
        val paramsClose = matching(code, paramsOpen)
        val brace = code.indexOf('{', paramsClose)
        val equals = code.indexOf('=', paramsClose)
        if (brace < 0 || (equals in 0 until brace)) throw AssertionError("/${header.pattern}/ has no block body")
        return code.substring(brace, matching(code, brace) + 1)
    }

    /** Every call in [code] that [opener] matches (its match ends with the call's `(`), as text. */
    fun calls(code: String, opener: Regex): List<String> = opener.findAll(code).map { match ->
        val open = match.range.last
        code.substring(match.range.first, matching(code, open) + 1)
    }.toList()

    /** The top-level arguments of [call] (text after its first `(`), trimmed. */
    fun arguments(call: String): List<String> {
        val open = call.indexOf('(')
        val inner = call.substring(open + 1, matching(call, open))
        val args = mutableListOf<String>()
        var depth = 0
        var start = 0
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            when {
                c == '"' || c == '\'' -> { i = skipLiteral(inner, i); continue }
                c == '(' || c == '{' || c == '[' -> depth++
                c == ')' || c == '}' || c == ']' -> depth--
                c == ',' && depth == 0 -> { args += inner.substring(start, i).trim(); start = i + 1 }
            }
            i++
        }
        inner.substring(start).trim().takeIf(String::isNotEmpty)?.let(args::add)
        return args
    }
}
