package com.nuvio.app.features.trakt

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O2 B1a (docs/batch-open-reports-spec-o2.md 2.6.2, I9; row IT): where the current profile's Trakt
 * credential may be read. Scans the shared and composeApp main sources and the tvOS Swift sources
 * (Gradle runs jvmTest from the `shared` module dir).
 *
 *  1. `@CurrentProfileCredentials` is opted into only by the listed files, never file-wide.
 *  2. No playback or queue file opts in: TraktScrobbleEngine, TraktPendingScrobbleStops,
 *     TraktEpisodeMappingService, the pending-stop list and codec, OwnerGate, TraktCredential.
 *     TraktScrobbleRepository opts in only on its two base-mode Slot rows (B26), each of which reads
 *     nothing in barrier mode (O2 B2); its player and seam functions and its three base-mode Current
 *     entries (marked, which needs no opt-in) do not.
 *  3. TraktProgressRepository opts in only on its current-profile provider, and the owner refresh
 *     (`invalidateAndRefresh(owner`, `refreshNow(owner`) reads no current credential.
 *  4. Row IT: the three Current entries are marked and hidden from Objective-C, and only
 *     composeApp's two player files call them; `credentialForCurrent` is hidden from Objective-C.
 *  5. No Swift source names a Current entry or `credentialForCurrent` (they stay out of SharedCore).
 *  6. No main source outside TraktAuthRepository.kt calls the four old accessors.
 *  7. (r9b) No build file opts a whole module into either marker.
 */
class CurrentCredentialOptInTest {
    private val marker = "CurrentProfileCredentials::class"

    private val optInFiles = setOf(
        "TraktAuthRepository.kt",
        // Base mode, B26: its two Slot-path rows only, checked below.
        "TraktScrobbleRepository.kt",
        "TraktWatchedSyncAdapter.kt",
        "TraktRelatedRepository.kt",
        "TraktLibraryRepository.kt",
        "TraktCommentsRepository.kt",
        "TraktProgressRepository.kt",
        "TraktTrackingProgressProvider.kt",
        "HomeScreen.kt",
        // Row IT: composeApp's base-mode player callers.
        "App.kt",
        "PlayerScreenRuntimePlaybackActions.kt",
    )

    private val playbackFiles = setOf(
        "TraktScrobbleEngine.kt",
        "TraktPendingScrobbleStops.kt",
        "TraktEpisodeMappingService.kt",
        "PendingStopListOps.kt",
        "PendingStopCodec.kt",
        "OwnerGate.kt",
        "TraktCredential.kt",
    )

    private val currentEntries = listOf("buildItemCurrent", "scrobbleStartCurrent", "scrobbleStopCurrent")
    private val composePlayerFiles = setOf("App.kt", "PlayerScreenRuntimePlaybackActions.kt")
    private val oldAccessors = Regex("""TraktAuthRepository\.(authorizedHeaders|authorizedHeadersChecked|classifiedHeaders|currentUserSlug)\b""")

    private fun mainSources(): List<File> =
        listOf(File("src"), File("../composeApp/src")).filter { it.isDirectory }.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> file.path.split(File.separatorChar).any { it.endsWith("Main") } }
                .toList()
        }

    private fun swiftSources(): List<File> =
        File("../iosApp").takeIf { it.isDirectory }?.walkTopDown()
            // Production sources only (Codex r1 P2): NuvioTVTests names the hidden entries on purpose, to check the header.
            ?.filter { it.isFile && it.extension == "swift" && "/build/" !in it.path.replace(File.separatorChar, '/') }
            ?.filterNot { file -> file.path.split(File.separatorChar).any { it.endsWith("Tests") } }
            ?.toList().orEmpty()

    private fun source(name: String): File = mainSources().single { it.name == name }

    /** The text of the function whose declaration starts with [signature], from its `{` to the matching `}`. */
    private fun functionBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        check(start >= 0) { "no declaration starting with '$signature'" }
        val open = text.indexOf('{', start)
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(open, i + 1)
            }
        }
        error("unbalanced body for '$signature'")
    }

    private fun annotationsAbove(lines: List<String>, index: Int): String =
        lines.subList(maxOf(0, index - 4), index).joinToString("\n")

    @Test
    fun theSourceTreesAreReadable() {
        val names = mainSources().map { it.name }.toSet()
        assertTrue("TraktAuthRepository.kt" in names && "App.kt" in names, "main sources not found from ${File(".").absolutePath}")
        assertTrue(swiftSources().any { it.name == "PlaybackProgressRecorder.swift" }, "Swift sources not found")
    }

    @Test
    fun onlyTheListedFilesOptInAndNoneFileWide() {
        val hits = mainSources().flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                if (marker !in line || "OptIn" !in line) return@mapIndexedNotNull null
                when {
                    "@file:" in line -> "${file.name}:${index + 1}: file-wide opt-in"
                    file.name !in optInFiles -> "${file.name}:${index + 1}: opt-in outside the list"
                    else -> null
                }
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun noPlaybackOrQueueFileOptsIn() {
        val hits = mainSources().filter { it.name in playbackFiles }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                if (marker in line && "OptIn" in line) "${file.name}:${index + 1}" else null
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun scrobbleRepositoryOptsInOnlyOnItsBaseModeSlotRows() {
        val lines = source("TraktScrobbleRepository.kt").readLines()
        val optIns = lines.withIndex().filter { (_, line) -> marker in line && "OptIn" in line }
        assertEquals(2, optIns.size, "TraktScrobbleRepository's two base-mode Slot rows")
        for ((index, _) in optIns) {
            val rest = lines.drop(index + 1).dropWhile { it.isBlank() || it.trimStart().startsWith("@") }
            val declaration = rest.first()
            assertTrue("fun replayCredential(" in declaration || "fun replayAccountSlug(" in declaration, "opt-in at line ${index + 1} sits on: ${declaration.trim()}")
            // O2 B2 (item 9): in barrier mode neither reads the current profile's credential or slug.
            val head = rest.take(2).joinToString(" ")
            assertTrue("if (IdentityGate.barrierMode) null else" in head, "${declaration.trim()} must return null in barrier mode")
        }
    }

    @Test
    fun progressOptsInOnlyOnItsCurrentProviderAndTheOwnerRefreshReadsNoCurrentCredential() {
        val file = source("TraktProgressRepository.kt")
        val lines = file.readLines()
        val optIns = lines.withIndex().filter { (_, line) -> marker in line && "OptIn" in line }
        assertTrue(optIns.isNotEmpty(), "TraktProgressRepository's current-profile provider opts in")
        for ((index, _) in optIns) {
            val declaration = lines.drop(index + 1).first { it.isNotBlank() && !it.trimStart().startsWith("@") }
            assertTrue("headersProvider" in declaration || declaration.contains("currentCredential", ignoreCase = true), "opt-in at line ${index + 1} sits on: ${declaration.trim()}")
        }
        val text = file.readText()
        for (signature in listOf("suspend fun invalidateAndRefresh(owner", "suspend fun refreshNow(owner")) {
            val body = functionBody(text, signature)
            for (read in listOf("credentialForCurrent", "headersProvider", "headersOrNull(")) {
                assertTrue(read !in body, "$signature reads $read")
            }
        }
    }

    @Test
    fun theCurrentEntriesAreMarkedHiddenAndCalledOnlyByComposePlayerFiles() {
        val tsr = source("TraktScrobbleRepository.kt").readLines()
        for (entry in currentEntries) {
            val declared = tsr.withIndex().filter { (_, line) -> Regex("""\bfun $entry\(""").containsMatchIn(line) }
            assertEquals(1, declared.size, "$entry is declared once in TraktScrobbleRepository.kt")
            val above = annotationsAbove(tsr, declared.single().index)
            assertTrue("@CurrentProfileCredentials" in above, "$entry is marked")
            assertTrue("@HiddenFromObjC" in above, "$entry is hidden from Objective-C")
        }
        val callers = mainSources().filter { it.name != "TraktScrobbleRepository.kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                currentEntries.firstOrNull { "$it(" in line }?.let { "${file.name}:${index + 1}: $it" }?.takeIf { file.name !in composePlayerFiles || "composeApp" !in file.path }
            }
        }
        assertEquals(emptyList(), callers)
        val composeCalls = mainSources().filter { it.name in composePlayerFiles && "composeApp" in it.path }.sumOf { file ->
            file.readLines().count { line -> currentEntries.any { "$it(" in line } }
        }
        assertEquals(5, composeCalls, "composeApp's five player call sites use the Current entries")

        val tar = source("TraktAuthRepository.kt").readLines()
        val issued = tar.withIndex().single { (_, line) -> Regex("""\bfun credentialForCurrent\(""").containsMatchIn(line) }
        val above = annotationsAbove(tar, issued.index)
        assertTrue("@CurrentProfileCredentials" in above && "@HiddenFromObjC" in above, "credentialForCurrent is marked and hidden from Objective-C")
    }

    @Test
    fun noSwiftSourceNamesACurrentEntry() {
        val names = currentEntries + "credentialForCurrent"
        val hits = swiftSources().flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                names.firstOrNull { it in line }?.let { "${file.name}:${index + 1}: $it" }
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun noBuildFileOptsAModuleIn() {
        val buildFiles = listOf(File("."), File("../composeApp"), File(".."))
            .flatMap { dir -> dir.listFiles { file -> file.name.endsWith(".gradle.kts") || file.name == "gradle.properties" }.orEmpty().toList() }
        assertTrue(buildFiles.any { it.name == "build.gradle.kts" }, "build files not found")
        val hits = buildFiles.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                listOf("CurrentProfileCredentials", "TrackerCredentialIssuer").firstOrNull { it in line }?.let { "${file.path}:${index + 1}: $it" }
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun noMainSourceOutsideTheIssuerCallsAnOldAccessor() {
        val hits = mainSources().filter { it.name != "TraktAuthRepository.kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.substringBefore("//").trimStart()
                if (code.startsWith("*") || code.startsWith("/*")) return@mapIndexedNotNull null
                oldAccessors.find(code)?.let { "${file.name}:${index + 1}: ${it.value}" }
            }
        }
        assertEquals(emptyList(), hits)
    }
}
