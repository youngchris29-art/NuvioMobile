@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.trakt.TraktCredentialFixture

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.features.watchstate.LoadTicket
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.testing.withLockDiagnosis
import com.nuvio.app.testing.PersistedSignInKeys
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.WatchView
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktWatchedHttpEngine
import com.nuvio.app.features.trakt.TraktWatchedShowSnapshotRepository
import com.nuvio.app.features.watching.sync.ProgressDeltaEvent
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.PersistDropReason
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import com.nuvio.app.features.details.MetaDetails
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Ownership spec O1a, test T11 (the coordinator's ruling of 2026-12-15): the sweep that proves every
 * write path of WatchProgressRepository that the jvm test source set can reach goes through the
 * owner. Each case runs under OwnerFixture.enter (barrier mode, strict lock order, the owner loaded
 * for slot 1 over a stamped file); a write outside an owner section would throw
 * "[WatchState] unowned write site=...". Paths with no test seam to fake the server are listed as
 * GAPs in the T11 report, not driven here.
 */

/** A recording [ProgressSyncAdapter]: no network, every push and delete observable. */
internal class RecordingSyncAdapter : ProgressSyncAdapter {
    val pushes = Channel<List<WatchProgressEntry>>(Channel.UNLIMITED)
    val deletes = Channel<List<WatchProgressEntry>>(Channel.UNLIMITED)

    /** What the "server" answers: the snapshot, the delta cursor, and one list of events per delta page request. */
    @kotlin.concurrent.Volatile var records: List<ProgressSyncRecord> = emptyList()
    @kotlin.concurrent.Volatile var cursor: Long? = null
    val deltaPages = Channel<List<ProgressDeltaEvent>>(Channel.UNLIMITED)

    /** When set, `pull` suspends on it after signalling [pullStarted] (a fetch in flight while the seq moves). */
    @kotlin.concurrent.Volatile var pullGate: CompletableDeferred<Unit>? = null
    val pullStarted = Channel<Unit>(Channel.UNLIMITED)

    /** When set, `pullDelta` signals [deltaStarted] and suspends on it (a delta page fetch in flight). */
    @kotlin.concurrent.Volatile var deltaGate: CompletableDeferred<Unit>? = null
    val deltaStarted = Channel<Unit>(Channel.UNLIMITED)

    /** Runs inside every `pull` call, before the gate. */
    @kotlin.concurrent.Volatile var onPull: () -> Unit = {}

    override suspend fun pull(profileId: Int, sinceLastWatched: Long?, limit: Int?): List<ProgressSyncRecord> {
        onPull()
        pullStarted.trySend(Unit)
        pullGate?.await()
        return records
    }

    override suspend fun getDeltaCursor(profileId: Int): Long? = cursor

    override suspend fun pullDelta(profileId: Int, sinceEventId: Long, limit: Int): List<ProgressDeltaEvent> {
        deltaStarted.trySend(Unit)
        deltaGate?.await()
        return deltaPages.tryReceive().getOrNull() ?: emptyList()
    }

    override suspend fun push(profileId: Int, entries: Collection<WatchProgressEntry>) {
        pushes.trySend(entries.toList())
    }

    override suspend fun delete(profileId: Int, entries: Collection<WatchProgressEntry>) {
        deletes.trySend(entries.toList())
    }
}

/**
 * Observes the owner's persist queue through its `onOutput` hook (the deterministic seam): every
 * finished write wakes [awaitFile], every dropped request lands in [dropped]. No sleeps.
 */
internal class PersistWatcher {
    private val writes = Channel<Boolean>(Channel.UNLIMITED)
    val dropped = Channel<PersistDropReason>(Channel.UNLIMITED)

    fun attach() {
        WatchProgressRepository.ownedPersistQueue.onOutput = { output ->
            when (output) {
                is PersistOutput.WriteFinished -> writes.trySend(output.ok)
                is PersistOutput.Dropped<*, *> -> dropped.trySend(output.reason)
                else -> Unit
            }
        }
    }

    fun detach() {
        WatchProgressRepository.ownedPersistQueue.onOutput = {}
    }

    /** True once no write finished since [attach] or the last [awaitFile] consumed it. */
    fun noWriteFinished(): Boolean = writes.tryReceive().isFailure

    /** The slot's stored file once [predicate] holds: checked first, then after every finished write. */
    suspend fun awaitFile(slot: Int = 1, predicate: (StoredWatchProgressPayload) -> Boolean): StoredWatchProgressPayload =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_MS) {
                var found: StoredWatchProgressPayload? = null
                while (found == null) {
                    found = readStoredFile(slot)?.takeIf(predicate)
                    if (found == null) writes.receive()
                }
                found
            }
        }

    companion object {
        const val AWAIT_MS = 10_000L
    }
}

internal fun readStoredFile(slot: Int = 1): StoredWatchProgressPayload? =
    WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let(WatchProgressCodec::decodePayload)

/** Waits on a real dispatcher: the timeout is a safety net, not a delay. */
internal suspend fun <T> awaitReceive(channel: Channel<T>): T =
    withContext(Dispatchers.Default) { withTimeout(PersistWatcher.AWAIT_MS) { channel.receive() } }

/** Complete display metadata: loading it never starts a remote metadata fetch. */
internal fun sweepEntry(
    videoId: String,
    parentMetaId: String = videoId,
    type: String = "movie",
    season: Int? = null,
    episode: Int? = null,
    positionMs: Long = 9_000L,
) = WatchProgressEntry(
    contentType = type,
    parentMetaId = parentMetaId,
    parentMetaType = type,
    videoId = videoId,
    title = "Title $videoId",
    poster = "https://example.com/$videoId/poster.jpg",
    background = "https://example.com/$videoId/background.jpg",
    seasonNumber = season,
    episodeNumber = episode,
    lastPositionMs = positionMs,
    durationMs = 120_000L,
    lastUpdatedEpochMs = 1_000L,
)

internal fun sweepSession(videoId: String, profileId: Int = 1) = WatchProgressPlaybackSession(
    profileId = profileId,
    contentType = "movie",
    parentMetaId = videoId,
    parentMetaType = "movie",
    videoId = videoId,
    title = "Title $videoId",
    poster = "https://example.com/$videoId/poster.jpg",
    background = "https://example.com/$videoId/background.jpg",
)

internal fun sweepSnapshot(positionMs: Long) = PlayerPlaybackSnapshot(
    isLoading = false,
    isPlaying = true,
    durationMs = 1_200_000L,
    positionMs = positionMs,
)

class WatchProgressBarrierSweepTest {
    private val adapter = RecordingSyncAdapter()
    private val watcher = PersistWatcher()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private lateinit var ref: ProfileRef

    // Diagnosis only: counts providerChanged log lines since setUp (see stateDump).
    private val providerLogLock = SynchronizedObject()
    private val providerLogLines = mutableListOf<String>()
    private val providerLogWriter = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.contains("providerChanged")) synchronized(providerLogLock) { providerLogLines += message }
        }
    }

    @BeforeTest
    fun setUp() {
        synchronized(providerLogLock) { providerLogLines.clear() }
        Logger.addLogWriter(providerLogWriter)
        PersistedSignInKeys.blank("WatchProgressBarrierSweepTest")
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        ref = OwnerFixture.enter(entries = listOf(sweepEntry("tt-a"), sweepEntry("tt-b")))
        watcher.attach()
    }

    @AfterTest
    fun tearDown() {
        try {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== providerLogWriter })
            watcher.detach()
            com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator.clearLocalState()
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
        } finally {
            try {
                WatchProgressRepository.syncAdapter = originalAdapter
                OwnerFixture.exit()
            } finally {
                PersistedSignInKeys.blank("WatchProgressBarrierSweepTest")
            }
        }
    }

    private fun viewIds(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.videoId }

    private fun viewEntry(videoId: String): WatchProgressEntry? =
        WatchStateOwner.view.value.progress.entries.firstOrNull { it.videoId == videoId }

    private fun assertViewIsFixtureRef() {
        assertEquals(ref, WatchStateOwner.view.value.ref, "the view is published under the fixture's ref")
    }

    private fun capturingLogs(block: () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        val lock = SynchronizedObject()
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                synchronized(lock) { lines += message }
            }
        }
        val before = Logger.config.logWriterList
        Logger.addLogWriter(writer)
        try {
            block()
        } finally {
            Logger.setLogWriters(before)
        }
        return synchronized(lock) { lines.toList() }
    }

    /** The fan-out's apply window for [slot], as OwnerFixture.loadInApply sets it, around [block]. */
    private fun <T> inApply(slot: Int = 1, block: () -> T): T {
        val open = BarrierState.initial(slot).copy(
            scope = IdentityScope(OwnerFixture.account, slot),
            latestAccount = OwnerFixture.account,
            epoch = IdentityEpoch(1),
        )
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 2)),
        )
        try {
            return IdentityLocks.withApply(block)
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    // ------------------------------------------------------------------ the guard is live

    @Test
    fun `a mutation primitive called outside a section throws in strict mode`() {
        val stale = LoadTicket(seq = 0, ref = null, sourceGeneration = 0)
        val error = assertFailsWith<IllegalStateException> { WatchStateOwner.markPulledLocked(stale) }
        assertTrue("unowned write site=markPulled" in error.message.orEmpty(), error.message)
        val bump = assertFailsWith<IllegalStateException> { WatchStateOwner.bumpSourceGenerationLocked("sweep", OwnedStoreId.Progress) }
        assertTrue("unowned write site=sweep" in bump.message.orEmpty(), bump.message)
        // The same primitive inside a section is owned.
        val result = WatchStateOwner.sectionCurrent("sweepGuard") { WatchStateOwner.markPulledLocked(stale) }
        assertTrue(result is SectionResult.Done, "$result")
    }

    // ------------------------------------------------------------------ player saves

    @Test
    fun `upsertPlaybackProgress for the loaded slot lands in the view and in the stamped file`() = runTest {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = false)

        assertEquals(60_000L, viewEntry("tt-new")?.lastPositionMs)
        assertEquals(setOf("tt-a", "tt-b", "tt-new"), viewIds())
        assertViewIsFixtureRef()
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-new" } }
        assertEquals(ref.toStoredStamp(), file.owner)
        assertEquals(setOf("tt-a", "tt-b", "tt-new"), file.entries.map(WatchProgressEntry::videoId).toSet())
        assertTrue(file.dirtyProgressKeys.isNotEmpty(), "the save is dirty until its push is acknowledged")
    }

    @Test
    fun `flushPlaybackProgress for the loaded slot lands in the view and in the stamped file`() = runTest {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = false)
        WatchProgressRepository.flushPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(90_000L), syncRemote = false)

        assertEquals(90_000L, viewEntry("tt-new")?.lastPositionMs)
        val file = watcher.awaitFile { payload -> payload.entries.singleOrNull { it.videoId == "tt-new" }?.lastPositionMs == 90_000L }
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `a save with remote sync pushes under the load and its acknowledgement clears the dirty mark`() = runTest {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = true)

        val pushed = awaitReceive(adapter.pushes)
        assertEquals(listOf("tt-new"), pushed.map(WatchProgressEntry::videoId))
        // recordSuccessfulPush: its own section, bound to the load the push started in.
        val file = watcher.awaitFile { payload ->
            payload.entries.any { it.videoId == "tt-new" } && payload.dirtyProgressKeys.isEmpty() && payload.lastSuccessfulPushEpochMs > 0L
        }
        assertEquals(ref.toStoredStamp(), file.owner)
        assertViewIsFixtureRef()
    }

    @Test
    fun `a save for another slot is dropped and logged and changes nothing`() = runTest {
        val before = readStoredFile()
        val idsBefore = viewIds()

        val lines = capturingLogs {
            WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-other", profileId = 2), sweepSnapshot(60_000L), syncRemote = true)
            WatchProgressRepository.flushPlaybackProgress(sweepSession("tt-other", profileId = 2), sweepSnapshot(90_000L), syncRemote = true)
        }

        assertTrue(lines.any { "[WatchState] save dropped key=tt-other slot=2 loaded=1" in it }, "$lines")
        assertEquals(idsBefore, viewIds())
        assertNull(viewEntry("tt-other"))
        assertEquals(before, readStoredFile(), "no write for another slot's save")
        assertTrue(watcher.noWriteFinished(), "no persist request was enqueued")
        assertTrue(adapter.pushes.tryReceive().isFailure, "nothing was pushed")
        assertTrue(readStoredFile(2) == null, "the other slot's file was not created")
    }

    // ------------------------------------------------------------------ user removals

    @Test
    fun `clearProgress by video removes the row and the stored entry and pushes the delete`() = runTest {
        WatchProgressRepository.clearProgress("tt-a")

        assertEquals(setOf("tt-b"), viewIds())
        assertViewIsFixtureRef()
        assertEquals(listOf("tt-a"), awaitReceive(adapter.deletes).map(WatchProgressEntry::videoId))
        val file = watcher.awaitFile { payload -> payload.entries.map(WatchProgressEntry::videoId) == listOf("tt-b") }
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `clearProgress by parent removes only that parent's rows`() = runTest {
        OwnerFixture.exit()
        ref = OwnerFixture.enter(
            entries = listOf(
                sweepEntry("shared-video", parentMetaId = "parent-1"),
                sweepEntry("shared-video", parentMetaId = "parent-2"),
                sweepEntry("tt-b"),
            ),
        )
        watcher.attach()
        assertEquals(3, WatchStateOwner.view.value.progress.entries.size)

        WatchProgressRepository.clearProgress(listOf("shared-video"), parentMetaId = "parent-1")

        assertEquals(setOf("parent-2", "tt-b"), WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.parentMetaId })
        assertEquals(listOf("parent-1"), awaitReceive(adapter.deletes).map(WatchProgressEntry::parentMetaId))
        val file = watcher.awaitFile { payload -> payload.entries.none { it.parentMetaId == "parent-1" } }
        assertEquals(setOf("parent-2", "tt-b"), file.entries.map(WatchProgressEntry::parentMetaId).toSet())
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `removeProgress removes one episode and leaves the rest of the show`() = runTest {
        OwnerFixture.exit()
        ref = OwnerFixture.enter(
            entries = listOf(
                sweepEntry("tt-show:1:1", parentMetaId = "tt-show", type = "series", season = 1, episode = 1),
                sweepEntry("tt-show:1:2", parentMetaId = "tt-show", type = "series", season = 1, episode = 2),
                sweepEntry("tt-b"),
            ),
        )
        watcher.attach()
        // One row per show would collapse the two episodes; the stored rows are what matters.
        WatchProgressRepository.removeProgress("tt-show", seasonNumber = 1, episodeNumber = 1)

        assertNull(viewEntry("tt-show:1:1"))
        assertEquals(listOf("tt-show:1:1"), awaitReceive(adapter.deletes).map(WatchProgressEntry::videoId))
        val file = watcher.awaitFile { payload -> payload.entries.none { it.videoId == "tt-show:1:1" } }
        assertEquals(setOf("tt-show:1:2", "tt-b"), file.entries.map(WatchProgressEntry::videoId).toSet())
        assertEquals(ref.toStoredStamp(), file.owner)

        WatchProgressRepository.removeProgress("tt-b")
        assertNull(viewEntry("tt-b"))
        watcher.awaitFile { payload -> payload.entries.none { it.videoId == "tt-b" } }
    }

    @Test
    fun `restoreLocalEntriesForVideo puts the captured entries back through a section`() = runTest {
        val captured = WatchProgressRepository.localEntriesForVideo("tt-a")
        assertEquals(1, captured.size)
        WatchProgressRepository.upsertPlaybackProgress(
            sweepSession("tt-a"), sweepSnapshot(600_000L), syncRemote = false,
        )
        assertEquals(600_000L, viewEntry("tt-a")?.lastPositionMs)
        watcher.awaitFile { payload -> payload.entries.singleOrNull { it.videoId == "tt-a" }?.lastPositionMs == 600_000L }

        WatchProgressRepository.restoreLocalEntriesForVideo("tt-a", captured)

        assertEquals(captured.single().lastPositionMs, viewEntry("tt-a")?.lastPositionMs)
        assertViewIsFixtureRef()
        val file = watcher.awaitFile { payload -> payload.entries.singleOrNull { it.videoId == "tt-a" }?.lastPositionMs == captured.single().lastPositionMs }
        assertEquals(ref.toStoredStamp(), file.owner)
        assertTrue(captured.single().resolvedProgressKey() in file.dirtyProgressKeys, "the restored key is re-dirtied")

        // A restore with nothing captured removes the session's own entry for a video it created.
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-fresh"), sweepSnapshot(60_000L), syncRemote = false)
        assertNotNull(viewEntry("tt-fresh"))
        WatchProgressRepository.restoreLocalEntriesForVideo("tt-fresh", emptyList())
        assertNull(viewEntry("tt-fresh"))
        watcher.awaitFile { payload -> payload.entries.none { it.videoId == "tt-fresh" } }
    }

    // ------------------------------------------------------------------ lifecycle entries

    @Test
    fun `clearLocalState goes through the owner's clear and empties the view`() = runTest {
        WatchProgressRepository.clearLocalState()

        val state = WatchStateOwner.loadStateForTest()
        assertTrue(state is LoadState.Unloaded, "$state")
        assertTrue(WatchProgressRepository.uiState.value.entries.isEmpty())
        assertTrue(WatchStateOwner.view.value.progress.entries.isEmpty())
        assertNull(WatchStateOwner.view.value.ref)
        // The clear step does not erase the file (the wipe does): the stamped file is still there.
        assertEquals(ref.toStoredStamp(), readStoredFile()?.owner)
        // Clearing again with nothing loaded is safe.
        WatchProgressRepository.clearLocalState()
    }

    @Test
    fun `onProfileChanged does not load outside an apply in barrier mode`() {
        val seqBefore = WatchStateOwner.loadStateForTest().seq
        val idsBefore = viewIds()

        val error = assertFailsWith<IllegalStateException> { WatchProgressRepository.onProfileChanged(1) }
        assertTrue("load outside an apply" in error.message.orEmpty(), error.message)
        assertEquals(seqBefore, WatchStateOwner.loadStateForTest().seq)
        assertEquals(idsBefore, viewIds())

        // Without strict mode the refusal is logged and nothing loads either.
        IdentityLocks.strictLockOrder = false
        try {
            val lines = capturingLogs { WatchProgressRepository.onProfileChanged(2) }
            assertTrue(lines.any { "load outside an apply" in it }, "$lines")
        } finally {
            IdentityLocks.strictLockOrder = true
        }
        assertEquals(seqBefore, WatchStateOwner.loadStateForTest().seq)
        assertEquals(idsBefore, viewIds())
    }

    @Test
    fun `onProfileChanged inside an apply is the owner's load step`() {
        val seqBefore = WatchStateOwner.loadStateForTest().seq

        inApply { WatchProgressRepository.onProfileChanged(1) }

        val state = WatchStateOwner.loadStateForTest()
        assertTrue(state is LoadState.Loaded && state.ref == ref, "$state")
        assertTrue(state.seq > seqBefore, "a new load")
        assertEquals(setOf("tt-a", "tt-b"), viewIds())
        assertViewIsFixtureRef()
    }

    @Test
    fun `ensureLoaded is a no-op in barrier mode`() {
        val seqBefore = WatchStateOwner.loadStateForTest().seq
        val lines = capturingLogs { WatchProgressRepository.ensureLoaded() }
        assertEquals(seqBefore, WatchStateOwner.loadStateForTest().seq)
        assertEquals(setOf("tt-a", "tt-b"), viewIds())
        assertTrue(lines.none { "loadFromDisk" in it }, "$lines")

        // Nothing loaded: ensureLoaded must not load either.
        WatchProgressRepository.clearLocalState()
        val unloaded = WatchStateOwner.loadStateForTest()
        val afterClear = capturingLogs { WatchProgressRepository.ensureLoaded() }
        assertEquals(unloaded, WatchStateOwner.loadStateForTest())
        assertTrue(WatchStateOwner.view.value.progress.entries.isEmpty())
        assertTrue(afterClear.none { "loadFromDisk" in it }, "$afterClear")
    }

    // ------------------------------------------------------------------ source activation

    @Test
    fun `activateSourceFor publishes the same source and bumps the generation on a change`() {
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        val generation0 = generation()

        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.NUVIO_SYNC))
        assertEquals(generation0, generation(), "the same source: a publish only")
        assertViewIsFixtureRef()

        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.TRAKT))
        assertEquals(WatchProgressSource.TRAKT, WatchStateOwner.view.value.progress.source)
        assertEquals(generation0 + 1, generation())

        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.NUVIO_SYNC))
        assertEquals(WatchProgressSource.NUVIO_SYNC, WatchStateOwner.view.value.progress.source)
        assertEquals(generation0 + 2, generation())
        assertEquals(setOf("tt-a", "tt-b"), viewIds())

        // A seq of an earlier load activates nothing.
        assertFalse(WatchProgressRepository.activateSourceFor(seq + 100, WatchProgressSource.SIMKL))
        assertEquals(WatchProgressSource.NUVIO_SYNC, WatchStateOwner.view.value.progress.source)
    }

    @Test
    fun `activateSource binds to the loaded seq and does nothing when nothing is loaded`() {
        val generation0 = generation()
        WatchProgressRepository.activateSource(WatchProgressSource.TRAKT)
        assertEquals(WatchProgressSource.TRAKT, WatchStateOwner.view.value.progress.source)
        assertEquals(generation0 + 1, generation())
        WatchProgressRepository.activateSource(WatchProgressSource.NUVIO_SYNC)
        assertEquals(WatchProgressSource.NUVIO_SYNC, WatchStateOwner.view.value.progress.source)

        WatchProgressRepository.clearLocalState()
        WatchProgressRepository.activateSource(WatchProgressSource.TRAKT)
        assertEquals(WatchProgressSource.NUVIO_SYNC, WatchProgressRepository.activeSourceState.value)
        assertTrue(WatchStateOwner.view.value.progress.entries.isEmpty())
    }

    private fun generation(): Long {
        var value = -1L
        WatchStateOwner.sectionCurrent("sweepGeneration") { value = WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Progress) }
        return value
    }

    @Test
    fun `the provider-changed publish runs in a section under the load`() = runTest {
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.TRAKT))
        val trakt = sweepEntry("tt-trakt")

        // TraktProgressRepository.uiState changes: WatchProgressRepository's collector for the active
        // provider publishes in sectionCurrent("providerChanged") on its own scope.
        TraktProgressRepository.seedRemoteForTest(listOf(trakt))

        val published = try {
            withContext(Dispatchers.Default) {
                withLockDiagnosis {
                    withTimeout(PersistWatcher.AWAIT_MS) {
                        WatchStateOwner.view.first { view -> view.progress.entries.any { it.videoId == "tt-trakt" } }
                    }
                }
            }
        } catch (original: AssertionError) {
            throw AssertionError(original.message + "\n--- state at timeout ---\n" + stateDump(), original)
        }
        assertEquals(ref, published.ref)
        assertEquals(WatchProgressSource.TRAKT, published.progress.source)
    }

    /** One line per item; each read is guarded so one failing read does not hide the others. */
    private fun stateDump(): String {
        fun line(name: String, read: () -> Any?): String =
            "$name: " + try { read().toString() } catch (t: Throwable) { "<read failed: $t>" }
        return listOf(
            line("barrier") { IdentityRuntime.snapshot() },
            line("loadedSeq") { WatchStateOwner.loadedSeq() },
            line("view.ref") { WatchStateOwner.view.value.ref },
            line("activeSourceState") { WatchProgressRepository.activeSourceState.value },
            line("trakt.videoIds") { TraktProgressRepository.uiState.value.entries.map { it.videoId } },
            line("trakt.isLoading") { TraktProgressRepository.uiState.value.isLoading },
            line("published.videoIds") { WatchStateOwner.view.value.progress.entries.map { it.videoId } },
            line("published.source") { WatchStateOwner.view.value.progress.source },
            line("rejected providerChanged sections (only rejections are logged)") {
                val seen = synchronized(providerLogLock) { providerLogLines.toList() }
                "${seen.size} since setUp; last 3: ${seen.takeLast(3)}"
            },
        ).joinToString("\n")
    }

    // ------------------------------------------------------------------ pulls

    @Test
    fun `refreshForSource with no upstream applies the local-source pull under the ticket`() = runTest {
        assertTrue(WatchStateOwner.isPullOwed(), "the load is pulled once")

        val refreshed = WatchProgressRepository.refreshForSource(
            profileId = 1,
            source = WatchProgressSource.NUVIO_SYNC,
            sourceChanged = false,
            force = false,
        )

        assertTrue(refreshed)
        assertTrue(WatchStateOwner.view.value.progress.hasLoadedRemoteProgress)
        assertFalse(WatchStateOwner.isPullOwed(), "markPulledLocked ran in the apply section")
        assertViewIsFixtureRef()
        assertEquals(setOf("tt-a", "tt-b"), viewIds())
    }

    @Test
    fun `refreshForSource for another slot starts no pull`() = runTest {
        val refreshed = WatchProgressRepository.refreshForSource(
            profileId = 2,
            source = WatchProgressSource.NUVIO_SYNC,
            sourceChanged = false,
            force = true,
        )
        assertFalse(refreshed)
        assertTrue(WatchStateOwner.isPullOwed())
    }

    @Test
    fun `the source coordinator's refreshActiveSource refreshes the loaded profile through the owner`() = runTest {
        val result = WatchProgressSourceCoordinator.refreshActiveSource(profileId = 1, force = true)

        assertTrue(result.progressRefreshed, "$result")
        assertFalse(WatchStateOwner.isPullOwed())
        assertEquals(setOf("tt-a", "tt-b"), viewIds())
        assertViewIsFixtureRef()
    }

    @Test
    fun `pullFromServer and forceSnapshotRefreshFromServer run through the owned pull`() = runTest {
        WatchProgressRepository.pullFromServer(1)
        assertFalse(WatchStateOwner.isPullOwed())
        WatchProgressRepository.forceSnapshotRefreshFromServer(1)
        assertTrue(WatchStateOwner.view.value.progress.hasLoadedRemoteProgress)
        assertEquals(setOf("tt-a", "tt-b"), viewIds())
    }

    // ------------------------------------------------------------------ signed-in pulls, provider refresh, metadata

    private fun serverRecord(id: String, positionMs: Long = 50_000L, lastWatched: Long = 5_000L) = ProgressSyncRecord(
        contentId = id,
        contentType = "movie",
        videoId = id,
        position = positionMs,
        duration = 120_000L,
        lastWatched = lastWatched,
    )

    private fun fakeMeta(id: String, name: String = "Fetched $id") = MetaDetails(
        id = id,
        type = "movie",
        name = name,
        poster = "https://example.com/$id/fetched-poster.jpg",
        background = "https://example.com/$id/fetched-background.jpg",
    )

    private suspend fun awaitView(predicate: (WatchView) -> Boolean): WatchView =
        withContext(Dispatchers.Default) { withLockDiagnosis { withTimeout(PersistWatcher.AWAIT_MS) { WatchStateOwner.view.first(predicate) } } }

    private suspend fun refreshNuvio(force: Boolean) = WatchProgressRepository.refreshForSource(
        profileId = 1,
        source = WatchProgressSource.NUVIO_SYNC,
        sourceChanged = false,
        force = force,
    )

    @Test
    fun `a signed-in snapshot pull applies for the loaded slot and its metadata result is applied and persisted`() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        WatchProgressRepository.metaFetcher = { _, id -> fakeMeta(id) }
        adapter.cursor = 7L
        adapter.records = listOf(serverRecord("tt-srv"))

        assertTrue(refreshNuvio(force = true))

        assertNotNull(viewEntry("tt-srv"))
        assertViewIsFixtureRef()
        assertFalse(WatchStateOwner.isPullOwed())
        // snapshotCursor apply: the cursor taken before the snapshot is stored.
        // metadata + metadataPersist: the fetched artwork lands in the view and in the stamped file.
        awaitView { view -> view.progress.entries.any { it.videoId == "tt-srv" && it.title == "Fetched tt-srv" } }
        val file = watcher.awaitFile { payload ->
            payload.deltaCursorEventId == 7L && payload.deltaInitialized &&
                payload.entries.any { it.videoId == "tt-srv" && it.poster == "https://example.com/tt-srv/fetched-poster.jpg" }
        }
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `a signed-in delta pull initialises the cursor then applies upserts and deletes for the loaded slot`() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        WatchProgressRepository.metaFetcher = { _, id -> fakeMeta(id) }
        adapter.cursor = 3L
        adapter.records = listOf(serverRecord("tt-srv"))

        // deltaInit: no cursor yet, so cursor + full snapshot, then the cursor is stored.
        assertTrue(refreshNuvio(force = false))
        assertNotNull(viewEntry("tt-srv"))
        watcher.awaitFile { it.deltaInitialized && it.deltaCursorEventId == 3L }

        // deltaPage + deltaFinish: one page of an upsert and a delete.
        adapter.deltaPages.trySend(
            listOf(
                ProgressDeltaEvent(
                    eventId = 4L, operation = "upsert", progressKey = sweepEntry("tt-delta").resolvedProgressKey(),
                    contentId = "tt-delta", contentType = "movie", videoId = "tt-delta",
                    position = 40_000L, duration = 120_000L, lastWatched = 6_000L,
                ),
                ProgressDeltaEvent(
                    eventId = 5L, operation = "delete", progressKey = sweepEntry("tt-srv").resolvedProgressKey(),
                    contentId = "tt-srv", contentType = "movie", videoId = "tt-srv", lastWatched = 10_000L,
                ),
            ),
        )
        assertTrue(refreshNuvio(force = false))

        assertEquals(40_000L, viewEntry("tt-delta")?.lastPositionMs)
        assertNull(viewEntry("tt-srv"))
        assertViewIsFixtureRef()
        val file = watcher.awaitFile { payload -> payload.deltaCursorEventId == 5L && payload.entries.none { it.videoId == "tt-srv" } }
        assertTrue(file.entries.any { it.videoId == "tt-delta" })
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `a snapshot fetch that returns after the load moved is dropped and leaves view and file unchanged`() = runTest {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        WatchProgressRepository.metaFetcher = { _, id -> fakeMeta(id) }
        adapter.cursor = 9L
        adapter.records = listOf(serverRecord("tt-late"))
        val gate = CompletableDeferred<Unit>()
        adapter.pullGate = gate

        // The ticket is taken before the fetch starts; the fetch is held in flight.
        val pull = async(Dispatchers.Default) { refreshNuvio(force = true) }
        awaitReceive(adapter.pullStarted)
        val seqBefore = WatchStateOwner.loadStateForTest().seq
        OwnerFixture.loadInApply(1)
        assertTrue(WatchStateOwner.loadStateForTest().seq > seqBefore, "the load moved")
        val viewBefore = WatchStateOwner.view.value
        val fileBefore = readStoredFile()

        gate.complete(Unit)
        pull.await()

        assertEquals(viewBefore, WatchStateOwner.view.value, "the stale apply changed the view")
        assertNull(viewEntry("tt-late"))
        assertEquals(fileBefore, readStoredFile(), "the stale apply changed the file")
        assertTrue(WatchStateOwner.isPullOwed(), "the dropped pull stays owed for the new load")
        assertTrue(watcher.noWriteFinished(), "no persist came from the dropped pull")
    }

    /** O1b L2 (4.23, 2b-1): a fetch with no credentials never loads, so it is published but not marked, and its failure is recorded. */
    @Test
    fun `a provider refresh with no credentials is published under the pull ticket but not marked`() = runTest {
        WatchProgressRepository.providerAuthenticatedForTest = { true }
        // The real Trakt provider with no authorised headers: refresh publishes its empty state, no network.
        TraktProgressRepository.headersProvider = { TraktCredentialFixture.answer(null) }

        val refreshed = WatchProgressRepository.refreshForSource(
            profileId = 1,
            source = WatchProgressSource.TRAKT,
            sourceChanged = true,
            force = true,
        )

        assertEquals(WatchProgressSource.TRAKT, WatchStateOwner.view.value.progress.source)
        assertViewIsFixtureRef()
        assertFalse(refreshed, "a fetch that never loaded is not a refresh")
        assertTrue(WatchStateOwner.isPullOwed(), "the unhealthy fetch is not marked")
        assertFalse(WatchStateOwner.pullCovered(OwnedStoreId.Progress), "the failure is recorded: not covered while Open")
    }

    @Test
    fun `a metadata result for a stored entry is applied in its section and persisted`() = runTest {
        OwnerFixture.exit()
        WatchProgressRepository.metaFetcher = { _, id -> fakeMeta(id) }
        ref = OwnerFixture.enter(entries = listOf(sweepEntry("tt-nometa").copy(poster = null, background = null)))
        watcher.attach()

        val view = awaitView { v -> v.progress.entries.any { it.videoId == "tt-nometa" && it.title == "Fetched tt-nometa" } }
        assertEquals(ref, view.ref)
        val file = watcher.awaitFile { payload ->
            payload.entries.any { it.videoId == "tt-nometa" && it.poster == "https://example.com/tt-nometa/fetched-poster.jpg" }
        }
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    @Test
    fun `a metadata result that returns after the load moved is not applied`() = runTest {
        OwnerFixture.exit()
        val calls = Channel<Unit>(Channel.UNLIMITED)
        val staleGate = CompletableDeferred<Unit>()
        val lock = SynchronizedObject()
        var count = 0
        WatchProgressRepository.metaFetcher = { _, id ->
            val n = synchronized(lock) { ++count }
            calls.trySend(Unit)
            if (n == 1) {
                staleGate.await()
                fakeMeta(id, name = "STALE")
            } else {
                fakeMeta(id, name = "FRESH")
            }
        }
        ref = OwnerFixture.enter(entries = listOf(sweepEntry("tt-nometa").copy(poster = null, background = null)))
        watcher.attach()

        awaitReceive(calls) // the first load's fetch is in flight
        OwnerFixture.loadInApply(1) // the load moves: the first resolution is cancelled, the second fetches
        awaitView { v -> v.progress.entries.any { it.videoId == "tt-nometa" && it.title == "FRESH" } }
        staleGate.complete(Unit)
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-nometa" && it.title == "FRESH" } }

        assertTrue(WatchStateOwner.view.value.progress.entries.none { it.title == "STALE" })
        assertTrue(file.entries.none { it.title == "STALE" })
    }

    // ------------------------------------------------------------------ tracker refresh with real rows

    private val traktPlayback =
        """[{"progress":40.0,"paused_at":"2026-12-01T00:00:00.000Z","movie":{"title":"Trakt Movie","ids":{"imdb":"tt1234567"}}}]"""

    private val watchedSnapshotLock = SynchronizedObject()
    private val watchedSnapshotUrls = mutableListOf<String>()

    /**
     * The real Trakt provider over its own seams: the playback payload for movies, `[]` for every other GET and for the
     * watched-shows snapshot; raw requests (the episode history) answer [historyStatus].
     */
    private fun installTraktFakes(
        entered: Channel<Unit>? = null,
        gate: CompletableDeferred<Unit>? = null,
        historyStatus: Int = 404,
    ) {
        WatchProgressRepository.providerAuthenticatedForTest = { true }
        TraktProgressRepository.headersProvider = { TraktCredentialFixture.answer(mapOf("Authorization" to "Bearer test")) }
        TraktProgressRepository.authenticatedProvider = { true }
        TraktProgressRepository.getHook = { url, _ ->
            if (url.endsWith("/sync/playback/movies")) {
                entered?.trySend(Unit)
                gate?.await()
                traktPlayback
            } else {
                "[]"
            }
        }
        TraktProgressRepository.rawHook = { _, url, _, _ ->
            val body = if (historyStatus == 200) "[]" else ""
            RawHttpResponse(status = historyStatus, statusText = "", url = url, body = body, headers = emptyMap())
        }
        TraktWatchedShowSnapshotRepository.engineForTest = TraktWatchedHttpEngine { url, _, _ ->
            synchronized(watchedSnapshotLock) { watchedSnapshotUrls += url }
            RawHttpResponse(status = 200, statusText = "", url = url, body = "[]", headers = emptyMap())
        }
        TraktProgressRepository.addonMetaFetcher = { _, _ -> null }
        WatchProgressRepository.metaFetcher = { _, _ -> null }
    }

    private suspend fun refreshTrakt() = WatchProgressRepository.refreshForSource(
        profileId = 1,
        source = WatchProgressSource.TRAKT,
        sourceChanged = true,
        force = true,
    )

    /** O1b L2 (4.23, 2b-1), with real rows: every request answers, so the rows land and the pull is marked. */
    @Test
    fun `a healthy tracker refresh publishes its rows and is marked`() = runTest {
        installTraktFakes(historyStatus = 200)

        val refreshed = refreshTrakt()

        val view = awaitView { v -> v.progress.entries.any { it.videoId == "tt1234567" } }
        assertEquals(ref, view.ref)
        assertEquals(WatchProgressSource.TRAKT, view.progress.source, "published under another source")
        assertTrue(refreshed)
        assertFalse(WatchStateOwner.isPullOwed(), "the healthy fetch is marked")
        assertEquals(
            listOf("https://api.trakt.tv/sync/watched/shows?page=1&limit=250&extended=progress"),
            synchronized(watchedSnapshotLock) { watchedSnapshotUrls.toList() },
        )
    }

    /** The same with a failing history request: the rows still land through the publish, nothing is marked. */
    @Test
    fun `a tracker refresh whose history fetch fails publishes its rows but is not marked`() = runTest {
        installTraktFakes()

        val refreshed = refreshTrakt()

        val view = awaitView { v -> v.progress.entries.any { it.videoId == "tt1234567" } }
        assertEquals(ref, view.ref)
        assertEquals(WatchProgressSource.TRAKT, view.progress.source, "published under another source") // round 3, 3c-10
        assertFalse(refreshed)
        assertTrue(WatchStateOwner.isPullOwed(), "the unhealthy fetch is not marked")
        assertFalse(WatchStateOwner.pullCovered(OwnedStoreId.Progress), "the failure is recorded: not covered while Open")
    }

    @Test
    fun `a tracker refresh that returns after the load moved reaches nothing of the new load`() = runTest {
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val gate = CompletableDeferred<Unit>()
        installTraktFakes(entered, gate)

        val pull = async(Dispatchers.Default) { refreshTrakt() }
        awaitReceive(entered)
        val seqBefore = WatchStateOwner.loadStateForTest().seq
        // loadInApply runs the apply-start hooks first, as a real apply does: Trakt's request id moves.
        OwnerFixture.loadInApply(1)
        assertTrue(WatchStateOwner.loadStateForTest().seq > seqBefore, "the load moved")
        val viewBefore = WatchStateOwner.view.value
        val fileBefore = readStoredFile()

        gate.complete(Unit)
        pull.await()

        assertEquals(viewBefore, WatchStateOwner.view.value, "the stale refresh changed the new load's view")
        assertTrue(WatchStateOwner.view.value.progress.entries.none { it.videoId == "tt1234567" })
        assertEquals(fileBefore, readStoredFile())
        assertTrue(WatchStateOwner.isPullOwed(), "the dropped refresh stays owed for the new load")
    }

    @Test
    fun `a forced snapshot started while a delta page is held waits for the page`() = runTest {
        // Pins what makes the page's cursor-moved drop unreachable: nuvioPullMutex serialises the pulls.
        WatchProgressRepository.nuvioSignedInForTest = { true }
        WatchProgressRepository.metaFetcher = { _, id -> fakeMeta(id) }
        adapter.cursor = 3L
        adapter.records = listOf(serverRecord("tt-srv"))
        assertTrue(refreshNuvio(force = false)) // deltaInit: the delta is initialised at cursor 3
        watcher.awaitFile { it.deltaInitialized && it.deltaCursorEventId == 3L }
        while (adapter.pullStarted.tryReceive().isSuccess) Unit

        adapter.deltaPages.trySend(
            listOf(
                ProgressDeltaEvent(
                    eventId = 4L, operation = "upsert", progressKey = sweepEntry("tt-delta").resolvedProgressKey(),
                    contentId = "tt-delta", contentType = "movie", videoId = "tt-delta",
                    position = 40_000L, duration = 120_000L, lastWatched = 6_000L,
                ),
            ),
        )
        val deltaGate = CompletableDeferred<Unit>()
        adapter.deltaGate = deltaGate
        val seenAtSnapshotPull = Channel<Boolean>(Channel.UNLIMITED)
        adapter.onPull = { seenAtSnapshotPull.trySend(viewEntry("tt-delta") != null) }
        val page = async(Dispatchers.Default) { refreshNuvio(force = false) }
        awaitReceive(adapter.deltaStarted) // the page fetch is in flight, holding the pull mutex
        val viewBefore = WatchStateOwner.view.value
        val fileBefore = readStoredFile()
        adapter.cursor = 50L

        // Test hygiene (2026-12-18): no fixed wait. UNDISPATCHED runs the snapshot on this thread to its
        // first suspension, and nothing on its path suspends before nuvioPullMutex (the ticket and source
        // sections are synchronous). So when async returns, the snapshot is parked on the mutex the held
        // page owns, or, unserialised, it has already reached the adapter's pull.
        val snapshot = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { WatchProgressRepository.forceSnapshotRefreshFromServer(1) }
        assertTrue(adapter.pullStarted.tryReceive().isFailure, "the snapshot fetch must wait for the held page")
        assertEquals(viewBefore, WatchStateOwner.view.value)
        assertEquals(fileBefore, readStoredFile(), "the stored cursor did not move")
        assertEquals(3L, fileBefore?.deltaCursorEventId)

        deltaGate.complete(Unit)
        page.await()
        snapshot.await()

        // The page applied first: its row was in the view when the snapshot's fetch started.
        assertEquals(true, awaitReceive(seenAtSnapshotPull))
        val file = watcher.awaitFile { it.deltaCursorEventId == 50L }
        assertTrue(file.deltaInitialized)
        assertEquals(ref.toStoredStamp(), file.owner)
    }

    // ------------------------------------------------------------------ persist path

    @Test
    fun `a persist request carries the load slot and account and stamp and another ref's request is dropped`() = runTest {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = false)
        val file = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-new" } }
        assertEquals(ref.toStoredStamp(), file.owner)

        // D13 (4.20): the queue fences by owner, not by seq. A request of another ref of slot 1 (a
        // replaced profile row) is dropped while this load owns the key, whatever its seq.
        val other = ref.copy(incarnation = com.nuvio.app.features.watchstate.Incarnation.Server("srv-replaced-sweep"))
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        WatchProgressRepository.ownedPersistQueue.enqueue(
            com.nuvio.app.features.watchstate.rules.PersistRequest(
                key = 1,
                account = other.account,
                seq = seq,
                payload = StoredWatchProgressPayload(entries = listOf(sweepEntry("tt-other")), owner = other.toStoredStamp()),
                owner = other,
            ),
        )
        assertEquals(PersistDropReason.Stale, awaitReceive(watcher.dropped))
        assertTrue(readStoredFile()?.entries.orEmpty().none { it.videoId == "tt-other" })
    }

    @Test
    fun `a same-ref request of an earlier load is written since D13 inverts the old seq drop`() = runTest {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = false)
        watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-new" } }

        // Before D13 a request below the installed seq was dropped (Q6 by seq). A same-ref change is
        // the same profile's data, so it is now written (R1: no accepted change of this ref is lost).
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        WatchProgressRepository.ownedPersistQueue.enqueue(
            com.nuvio.app.features.watchstate.rules.PersistRequest(
                key = 1,
                account = ref.account,
                seq = seq - 1,
                payload = StoredWatchProgressPayload(entries = listOf(sweepEntry("tt-earlier")), owner = ref.toStoredStamp()),
                owner = ref,
            ),
        )
        val written = watcher.awaitFile { payload -> payload.entries.any { it.videoId == "tt-earlier" } }
        assertEquals(ref.toStoredStamp(), written.owner)
        assertTrue(watcher.dropped.tryReceive().isFailure, "the same-ref request was dropped")
    }
}
