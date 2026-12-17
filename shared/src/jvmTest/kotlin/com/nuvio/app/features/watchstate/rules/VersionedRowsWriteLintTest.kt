package com.nuvio.app.features.watchstate.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1s K-T6 (spec 2, K2; spec 5): source lint for the version-carrying flows.
 *
 * With lever 1 the trackers' write sites are unchanged (`.value =` and `.update` stay as they were):
 * the guarantee comes from the DECLARATION. `versionedRows(...)` and `VersionedStateFlow(...)` expose
 * only a write surface whose every write passes through the version step in the same compare-and-set,
 * so no write site can bypass it as long as the flow is declared that way. This lint therefore pins:
 *  1. `TraktProgressRepository._uiState`, `SimklSyncRepository._state` and `MdbListSyncRepository.mutableState`
 *     are declared with `versionedRows(`;
 *  2. `ProfileRepository._state` is declared with `VersionedStateFlow(` and the step `ActiveRowRevision::next` (R3-1);
 *  3. no raw `MutableStateFlow<S>` or `MutableStateFlow(S(` of the four state types exists anywhere in the
 *     shared main sources (a second, unversioned flow of the same state would be a write path around the step).
 *
 * Gradle runs jvmTest from the `shared` module directory, so the sources are read from `src/`. The
 * matchers are pure functions over text, and [plantedViolationsAreCaught] runs them over planted
 * sources so a matcher that silently matches nothing fails here.
 */
class VersionedRowsWriteLintTest {
    private data class Declaration(val file: String, val field: String, val required: List<String>)

    private val declarations = listOf(
        Declaration("features/trakt/TraktProgressRepository.kt", "_uiState", listOf("versionedRows(")),
        Declaration("features/simkl/SimklSyncRepository.kt", "_state", listOf("versionedRows(")),
        Declaration("features/mdblist/MdbListSyncRepository.kt", "mutableState", listOf("versionedRows(")),
        Declaration("features/profiles/ProfileRepository.kt", "_state", listOf("VersionedStateFlow(", "ActiveRowRevision::next")),
    )

    private val stateTypes = listOf("TraktProgressUiState", "SimklSyncUiState", "MdbListSyncState", "ProfileState")

    private val packageRoot = "kotlin/com/nuvio/app/"

    private fun mainSources(): List<File> =
        File("src").listFiles().orEmpty()
            .filter { it.isDirectory && it.name.endsWith("Main") }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    private fun commonMainFile(relative: String): File = File("src/commonMain/$packageRoot$relative")

    /** Code only: line comments and KDoc/block-comment lines are dropped, so prose cannot trip or satisfy a rule. */
    private fun codeLines(text: String): List<Pair<Int, String>> =
        text.lines().mapIndexedNotNull { index, raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@mapIndexedNotNull null
            (index + 1) to raw.substringBefore("//")
        }

    /** The initializer of `val <field> =` (any modifiers), or null when the source declares no such field. */
    private fun initializerOf(text: String, field: String): String? {
        val pattern = Regex("""\bva[lr]\s+${Regex.escape(field)}\s*(?::[^=]+)?=\s*(.+)$""")
        return codeLines(text).firstNotNullOfOrNull { (_, line) -> pattern.find(line)?.groupValues?.get(1)?.trim() }
    }

    /** Rule 1/2: the problems with [text]'s declaration of [field], empty when it is declared as required. */
    private fun declarationProblems(text: String, field: String, required: List<String>): List<String> {
        val initializer = initializerOf(text, field) ?: return listOf("no declaration of $field")
        val problems = mutableListOf<String>()
        if (!initializer.startsWith(required.first())) problems += "$field is not declared with ${required.first()}: $initializer"
        required.drop(1).filterNot { it in initializer }.forEach { problems += "$field's declaration lacks $it: $initializer" }
        return problems
    }

    private val rawFlowPatterns: List<Regex> = stateTypes.flatMap { type ->
        listOf(
            Regex("""MutableStateFlow\s*<\s*$type\s*>"""),
            Regex("""MutableStateFlow\s*\(\s*$type\s*\("""),
        )
    }

    /** Rule 3: every raw `MutableStateFlow` of a version-carrying state in [text], as "line: code". */
    private fun rawFlowHits(text: String): List<String> =
        codeLines(text).mapNotNull { (number, line) ->
            if (rawFlowPatterns.any { it.containsMatchIn(line) }) "$number: ${line.trim()}" else null
        }

    @Test
    fun theSourceTreeIsReadable() {
        val sources = mainSources()
        assertTrue(sources.any { it.name == "VersionedRows.kt" }, "shared main sources not found from ${File(".").absolutePath}")
        declarations.forEach { assertTrue(commonMainFile(it.file).isFile, "missing ${it.file}") }
    }

    @Test
    fun theFourVersionCarryingFlowsAreDeclaredThroughTheVersionStep() {
        val problems = declarations.flatMap { declaration ->
            declarationProblems(commonMainFile(declaration.file).readText(), declaration.field, declaration.required)
                .map { "${declaration.file}: $it" }
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun noRawMutableStateFlowOfAVersionCarryingStateExists() {
        val hits = mainSources().flatMap { file -> rawFlowHits(file.readText()).map { "${file.path}:$it" } }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun plantedViolationsAreCaught() {
        // Rule 1: a raw flow in place of versionedRows, a missing field, and the clean form.
        val raw = "    private val _uiState = MutableStateFlow(TraktProgressUiState())"
        assertEquals(1, declarationProblems(raw, "_uiState", listOf("versionedRows(")).size)
        assertEquals(listOf("no declaration of _uiState"), declarationProblems("val other = 1", "_uiState", listOf("versionedRows(")))
        assertEquals(emptyList(), declarationProblems("    private val _uiState = versionedRows(TraktProgressUiState())", "_uiState", listOf("versionedRows(")))
        // A typed declaration is still read.
        assertEquals(
            emptyList(),
            declarationProblems("private val _state: VersionedStateFlow<SimklSyncUiState> = versionedRows(SimklSyncUiState())", "_state", listOf("versionedRows(")),
        )
        // Rule 2: the wrapper without the revision step, and with it.
        val profiles = listOf("VersionedStateFlow(", "ActiveRowRevision::next")
        assertEquals(1, declarationProblems("private val _state = VersionedStateFlow(ProfileState()) { _, n -> n }", "_state", profiles).size)
        assertEquals(emptyList(), declarationProblems("private val _state = VersionedStateFlow(ProfileState(), ActiveRowRevision::next)", "_state", profiles))
        // A commented-out declaration does not satisfy the rule.
        assertEquals(
            listOf("no declaration of _state"),
            declarationProblems("// private val _state = VersionedStateFlow(ProfileState(), ActiveRowRevision::next)", "_state", profiles),
        )

        // Rule 3: each type in both forms is caught; versioned declarations, other types and comments are not.
        stateTypes.forEach { type ->
            assertEquals(1, rawFlowHits("val a = MutableStateFlow<$type>($type())").size, "typed form of $type")
            assertEquals(1, rawFlowHits("val a = MutableStateFlow( $type(snapshot = x))").size, "constructor form of $type")
        }
        assertEquals(emptyList(), rawFlowHits("val a = versionedRows(SimklSyncUiState())\nval b = MutableStateFlow(SimklProgressUiState())"))
        assertEquals(emptyList(), rawFlowHits("// was MutableStateFlow(ProfileState())\n * MutableStateFlow<MdbListSyncState>"))
        assertEquals(emptyList(), rawFlowHits("val p = MutableStateFlow(ProfileStateHolder())"))
    }
}
