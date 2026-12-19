package com.nuvio.app.core.bootstrap

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b 4.24 P17 (3a1-1, M36e): the tvOS installer's owed progress run is exactly the coordinator's shared
 * `owedProgressPull`, the one constructor that binds the run to its launch seq. The installer is `appleMain`,
 * so this lint reads its source; a missing file fails, so it cannot pass vacuously.
 */
class OwedProgressPullPinTest {
    private val installer = File("src/appleMain/kotlin/com/nuvio/app/core/bootstrap/TvOsProviderInstaller.kt")

    /** The `WatchStateOwner.install(` call, from its line to its closing line at the same indentation. */
    private fun installCall(text: String): List<String> {
        val lines = text.lines()
        val starts = lines.indices.filter { lines[it].trim().startsWith("WatchStateOwner.install(") }
        assertEquals(1, starts.size, "WatchStateOwner.install( found ${starts.size} times in ${installer.path}")
        val start = starts.single()
        val indent = lines[start].takeWhile { it == ' ' }
        val end = (start + 1 until lines.size).first { lines[it].startsWith("$indent)") }
        return lines.subList(start, end + 1)
    }

    private fun problems(text: String): List<String> {
        val call = installCall(text)
        val problems = mutableListOf<String>()
        val owed = call.filter { "owedPull" in it }
        if (owed.map(String::trim) != listOf("owedPull = WatchProgressSourceCoordinator::owedProgressPull,")) {
            problems += "the install's owedPull is not WatchProgressSourceCoordinator::owedProgressPull: $owed"
        }
        if (call.last().trim() != ")") problems += "the install call ends with a trailing lambda: ${call.last().trim()}"
        if (text.lines().count { "owedPull" in it && !it.trim().startsWith("//") } != 1) problems += "owedPull is named outside the install call"
        return problems
    }

    @Test
    fun theInstallersOwedProgressPullIsTheCoordinatorsBoundRun() {
        assertTrue(installer.isFile, "the installer source is missing from ${File(".").absolutePath}")
        val text = installer.readText()
        assertEquals(emptyList(), problems(text))
        // The lint sees the shapes M36e names: its own lambda, and the old trailing lambda.
        val own = text.replace("owedPull = WatchProgressSourceCoordinator::owedProgressPull,", "owedPull = { seq -> WatchProgressSourceCoordinator.refreshActiveSource(profileId = 1, force = true) },")
        assertTrue(problems(own).isNotEmpty(), "the lint missed the installer's own lambda")
        val trailing = text.replace("        owedPull = WatchProgressSourceCoordinator::owedProgressPull,\n    )", "    ) { seq ->\n        WatchProgressSourceCoordinator.refreshActiveSource(profileId = seq.toInt(), force = true)\n    }")
        assertTrue(trailing != text && problems(trailing).isNotEmpty(), "the lint missed a trailing lambda")
    }
}
