package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fix to C3 (full JVM list, 2026-12-18): a WatchProgressRepository function that wraps itself in an
 * owner section at depth 0 (`ownerSectionDepth == 0` → a section whose body calls the function
 * again) reaches its `ensureLoaded()` on the re-entry, inside its own section, unless the load comes
 * first. The C3 skip then finds the slot's inputs not loaded: an error log line, and under strict
 * lock order a throw. clearProgress, removeProgress and restoreLocalEntriesForVideo did that.
 *
 * The pin reads the source, so a later self-wrapper given an `ensureLoaded()` after its wrap fails
 * here on every platform, not only when some test happens to call it at depth 0. The two behaviour
 * tests call removeProgress and restoreLocalEntriesForVideo at depth 0 in barrier mode, under strict
 * lock order, with the inputs not loaded and slot 1's MDBList credential unreadable (so every load
 * retries the read): the effect lands and no credential read runs inside the section.
 */
class SelfWrappedProgressLoadTest {
    private val progressRow = sweepEntry("show:1:1", parentMetaId = "show", type = "series", season = 1, episode = 1)

    @Volatile private var failSlot: Int? = null
    private val readsInSection = AtomicInteger()
    private val reads = AtomicInteger()

    private lateinit var savedProgressAdapter: ProgressSyncAdapter

    private fun stored(access: String): String =
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, "refresh-$access", Long.MAX_VALUE)))

    @BeforeTest
    fun setUp() {
        resetOwnerJobsForTest()
        PersistedSignInKeys.blank("SelfWrappedProgressLoadTest")
        savedProgressAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = RecordingSyncAdapter()
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        OwnerFixture.enter(slot = 1, entries = listOf(progressRow))
        PlatformMdbListAuthPersistence.write(1, stored("access-1"))
        MdbListTracker.credentialReadHookForTest = { key ->
            reads.incrementAndGet()
            if (IdentityLocks.ownerSectionDepth > 0) readsInSection.incrementAndGet()
            if (failSlot == key) throw IllegalStateException("simulated unreadable credential store")
        }
        MdbListTracker.ensureLoaded(1)
        assertTrue(MdbListTracker.store.reloadCurrentProfile())
    }

    @AfterTest
    fun tearDown() {
        try {
            failSlot = null
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            MdbListTracker.credentialReadHookForTest = null
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            WatchProgressRepository.syncAdapter = savedProgressAdapter
            PersistedSignInKeys.blank("SelfWrappedProgressLoadTest")
        }
    }

    /** Depth 0, barrier mode, strict lock order, the inputs not loaded, slot 1's credential unreadable. */
    private fun atDepthZeroWithInputsNotLoaded() {
        assertTrue(IdentityLocks.strictLockOrder, "the fixture runs under strict lock order")
        assertEquals(0, IdentityLocks.ownerSectionDepth)
        failSlot = 1
        assertTrue(MdbListTracker.store.reloadCurrentProfile())
        assertFalse(MdbListTracker.store.state.value.isAuthenticated)
        WatchProgressRepository::class.java.getDeclaredField("inputsLoadedFor").apply { isAccessible = true }.set(WatchProgressRepository, null)
        readsInSection.set(0)
    }

    @Test
    fun removeProgressAtDepthZeroLoadsBeforeItsSection() {
        assertTrue(WatchStateOwner.view.value.progress.entries.any { it.videoId == "show:1:1" }, "the fixture row is in the view")
        atDepthZeroWithInputsNotLoaded()
        val before = reads.get()

        WatchProgressRepository.removeProgress("show", seasonNumber = 1, episodeNumber = 1)

        assertFalse(WatchStateOwner.view.value.progress.entries.any { it.videoId == "show:1:1" }, "the episode's progress was not removed")
        assertEquals(0, readsInSection.get(), "a credential read ran inside removeProgress's owner section")
        assertTrue(reads.get() > before, "the pre-section load retried the failed read")
    }

    @Test
    fun restoreLocalEntriesAtDepthZeroLoadsBeforeItsSection() {
        atDepthZeroWithInputsNotLoaded()
        val before = reads.get()
        val captured = sweepEntry("show:1:1", parentMetaId = "show", type = "series", season = 1, episode = 1, positionMs = 42_000L)

        WatchProgressRepository.restoreLocalEntriesForVideo("show:1:1", listOf(captured))

        val row = WatchStateOwner.view.value.progress.entries.singleOrNull { it.videoId == "show:1:1" }
        assertEquals(42_000L, row?.lastPositionMs, "the captured entry was not restored")
        assertEquals(0, readsInSection.get(), "a credential read ran inside restoreLocalEntriesForVideo's owner section")
        assertTrue(reads.get() > before, "the pre-section load retried the failed read")
    }

    /** A member function of WatchProgressRepository.kt, comments removed: its name and body lines. */
    private class Member(val name: String, val firstLine: Int, val body: List<String>)

    private fun members(): List<Member> {
        val source = File("src/commonMain/kotlin/com/nuvio/app/features/watchprogress/WatchProgressRepository.kt").readLines()
            .map { it.replace(Regex("""//.*$"""), "") }
        val start = Regex("""^    (?:(?:private|internal|override|suspend|inline)\s+)*fun\s+(?:<[^>]*>\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        val starts = source.indices.mapNotNull { i -> start.find(source[i])?.let { i to it.groupValues[1] } }
        return starts.mapIndexed { k, (line, name) ->
            val end = if (k + 1 < starts.size) starts[k + 1].first else source.size
            Member(name, line + 1, source.subList(line, end))
        }
    }

    /** The index of the depth-0 self-wrap: `ownerSectionDepth == 0`, then before its `return` a section call and a call of [Member.name]. */
    private fun selfWrapAt(member: Member): Int? {
        val depth = member.body.indexOfFirst { "ownerSectionDepth == 0" in it }
        if (depth < 0) return null
        val block = member.body.drop(depth).takeWhile { it.trim() != "return" }
        val sectionCall = block.any { Regex("""WatchStateOwner\.section\w*\(""").containsMatchIn(it) }
        val selfCall = block.drop(1).any { Regex("""(?<![A-Za-z0-9_.])${member.name}\s*\(""").containsMatchIn(it) }
        return if (sectionCall && selfCall) depth else null
    }

    @Test
    fun everySelfWrappingFunctionLoadsBeforeItsWrap() {
        val wrappers = members().mapNotNull { m -> selfWrapAt(m)?.let { m to it } }
        val names = wrappers.map { it.first.name }.toSet()
        // The matcher is not vacuous: the five self-wrappers at the fix all count.
        for (known in listOf("clearProgress", "removeProgress", "restoreLocalEntriesForVideo", "upsert", "recordSuccessfulPush")) {
            assertTrue(known in names, "the self-wrap matcher no longer finds $known: $names")
        }
        val offenders = wrappers.flatMap { (m, wrap) ->
            m.body.withIndex().filter { (i, line) -> i > wrap && Regex("""(?<![A-Za-z0-9_.])ensureLoaded\(\)""").containsMatchIn(line) }
                .map { (i, _) -> "${m.name} (line ${m.firstLine + i}): ensureLoaded() after its depth-0 self-wrap runs inside its own section" }
        }
        assertEquals(emptyList(), offenders)
    }
}
