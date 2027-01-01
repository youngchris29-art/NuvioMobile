package com.nuvio.app.core.observability

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Class declarations in the module's test source sets (by name). */
private fun testClassDeclared(name: String): Boolean =
    File("src").listFiles().orEmpty().filter { it.isDirectory && it.name.endsWith("Test") }
        .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        .any { Regex("""\bclass $name\b""").containsMatchIn(it.readText()) }

/**
 * O3a-log 4.2 (P1): `[WatchState]` is in the mirror's prefix list, and only with the classes that
 * prove its lines: the identity redaction and the statement pins. A limited regression aid: it
 * cannot stop a cherry-pick that drops this pin, and a class's presence does not show the edits
 * landed. A receiving branch's gate runs IdentityLogRedactionTest, AuthLogReasonSweepTest,
 * AuthDriverLogTest, LogStatementPinTest, QuarantineEvictionLogTest and PersistThrewLogTest.
 */
class ConsoleMirrorPrefixPinTest {
    @Test
    fun theWatchStatePrefixComesWithItsProofs() {
        val filter = MainSources.file("commonMain/kotlin/com/nuvio/app/core/observability/ConsoleMirrorFilter.kt").readText()
        assertTrue("\"[WatchState]\"" in filter, "the [WatchState] prefix is in the mirror's list")
        listOf("IdentityLogRedactionTest", "LogStatementPinTest").forEach {
            assertTrue(testClassDeclared(it), "the [WatchState] prefix is mirrored without $it")
        }
    }
}

/**
 * O3a-log B2 (an aid for I3's list): every main-source class whose constructor takes `AccountKey`,
 * `Incarnation` or `ProfileRef` is either one of I3's types or named here, as printing through them.
 * A new holder fails until it is added deliberately. Not a claim that the named classes print no id:
 * one that also holds a plain `String` id is outside I3 (decision GE).
 */
class IdentityHoldersAreCoveredTest {
    private val i3 = setOf("ProfileRef.kt:ProfileRef")

    /** Print only through the I3 types (and numbers, enums and other holders). */
    private val throughI3 = setOf(
        "AddonListModel.kt:ListId", "BarrierModel.kt:HookStarted", "BarrierModel.kt:PendingRemoval",
        "BarrierModel.kt:WindowAccount", "CredentialLoadDecision.kt:Current", "DrainDecision.kt:Account",
        "FlowOwnerDecision.kt:FlowOwnerKey", "IdentityTypes.kt:AccountToken", "IdentityTypes.kt:IdentityScope",
        "LibraryProviderRows.kt:LibraryResumeInputs", "LoadDecision.kt:FileStamp", "LoadReservation.kt:ApplyContext",
        "LoadReservation.kt:InstallView", "LoadReservation.kt:Reservation", "NextUpBinding.kt:NextUpBinding",
        "OwnerTxn.kt:OwnerTxn", "PlaybackOwner.kt:PlaybackOwner", "PersistQueue.kt:Close", "PersistQueue.kt:CloseTimeout", "PersistQueue.kt:Open",
        "PersistQueue.kt:PersistRequest", "PersistQueue.kt:ReadThrough", "PersistQueue.kt:Reopen",
        "PluginRules.kt:PluginPullKey", "PluginRules.kt:PluginPush",
        "ProfileRef.kt:Held", "ProfileRef.kt:ListedRow", "ProfileRef.kt:Loaded", "ProfileRef.kt:Profile",
        "RowsForDisplay.kt:DisplayedIdentity", "TraktAuthRepository.kt:FlowOwner", "TraktRequestLimits.kt:Key",
        "WatchStateOwner.kt:LoadTicket",
        "WatchView.kt:WatchView",
    )

    @Test
    fun everyIdentityHolderIsNamed() {
        val declaration = Regex("""class\s+(\w+)(?:<[^>]*>)?\s*(?:internal\s+constructor\s*)?\(([^)]*)\)""")
        val holds = Regex(""":\s*(AccountKey|Incarnation|ProfileRef)\??\b""")
        val holders = MainSources.files().filter { "commonMain" in it.path }.flatMap { file ->
            declaration.findAll(file.readText())
                .filter { holds.containsMatchIn(it.groupValues[2]) }
                .map { "${file.name}:${it.groupValues[1]}" }.toList()
        }.toSet()
        assertTrue(holders.size > 20, "the scan found the holders (${holders.size})")
        assertEquals(emptySet(), holders - i3 - throughI3, "holders missing from I3 and the named list")
        assertEquals(emptySet(), (i3 + throughI3) - holders, "named holders that no longer exist")
    }
}

/**
 * O3a-log B1 (a regression aid, not a guarantee): no `[WatchState]` statement interpolates a raw id,
 * e-mail, token, exception text or an unnamed `it`. It misses a variable, an alias or a prebuilt
 * message; the reading of the 16 files is the rest of B1.
 */
class NoIdInLogLinesScanTest {
    private val forbidden = Regex("""\.userId|\.guestId|storageKey\(\)|\.incarnation\.id|email|accessToken|apiKey|[$]e\b|[$][{]e[}]|error\.message|[$]it\b|[$][{]it[}]""")

    /** Read: `it` there is a `SectionResult` (enum-holding data classes), WatchStateOwner 229 and 290. */
    private val read = "\"[WatchState] section \$site: \$it\""

    @Test
    fun noWatchStateLineInterpolatesARawValue() {
        val lines = MainSources.files().flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line -> if ("\"[WatchState]" in line) "${file.name}:${i + 1}" to line else null }
        }
        assertTrue(lines.size > 50, "the scan found the [WatchState] lines (${lines.size})")
        val hits = lines.filter { (_, line) -> forbidden.containsMatchIn(line.replace(read, "")) }.map { it.first }
        assertEquals(emptyList(), hits)
    }
}
