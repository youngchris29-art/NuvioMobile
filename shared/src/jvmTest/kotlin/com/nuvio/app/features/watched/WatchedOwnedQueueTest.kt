package com.nuvio.app.features.watched

import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitWatchedPersisted
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.testing.PersistedSignInKeys
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * O1b W3 (spec D3, 2.6.1; inverts W1's `WatchedQueueIdleUntilW3Test`): in barrier mode every WR
 * mutation is an owner section whose persist is a request on the watched queue carrying the
 * section's slot, account, seq and stamp; a refused section enqueues nothing; only `persistLocked`
 * enqueues. A wipe in the middle of a watched write leaves the writer free (the clear step's close
 * handles it) and the queue's fixed scope alive for the next load. The last two tests are W1's
 * real-store smoke (part of B-T3), kept: an unstamped file adopted, another incarnation's quarantined.
 */
class WatchedOwnedQueueTest {
    private class QuietAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val json = Json { encodeDefaults = false }
    private val key = watchedPayloadKey(1)
    private val indexKey = "watched_quarantine_index"
    private lateinit var originalAdapter: WatchedSyncAdapter
    private val requests = CopyOnWriteArrayList<PersistRequest<Int, StoredWatchedPayload>>()
    private val outputs = CopyOnWriteArrayList<String>()

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("WatchedOwnedQueueTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietAdapter()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
    }

    /** The queue's outputs, recorded; attached after the fixture's enter, whose queue reset drops the hook (G5). */
    private fun record() {
        WatchedRepository.ownedWatchedQueue.onOutput = { output ->
            outputs += output::class.simpleName.orEmpty()
            if (output is PersistOutput.Write) requests += output.write.request
        }
    }

    private fun enterSlotOne(): ProfileRef = OwnerFixture.enter(slot = 1).also { record() }

    @AfterTest
    fun leave() {
        try {
            WatchedRepository.ownedWatchedQueue.onOutput = {}
            WatchedRepository.syncAdapter = originalAdapter
            // G4: unconditional; exit skips the owner's clear when barrier mode is already off.
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            PersistedSignInKeys.blank("WatchedOwnedQueueTest")
        }
    }

    /** The live file, the quarantine index and every copy it lists. */
    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(key)
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun writeWatchedFile(ids: List<String>, owner: StoredOwnerStamp?): String {
        val raw = json.encodeToString(StoredWatchedPayload(items = ids.map(::item), owner = owner))
        WatchedStorage.saveKey(key, raw)
        return raw
    }

    private fun filePayload(): StoredWatchedPayload? =
        WatchedStorage.loadKey(key)?.takeIf { it.isNotBlank() }?.let { Json { ignoreUnknownKeys = true }.decodeFromString<StoredWatchedPayload>(it) }

    /** Polls the live file until [check] holds (the queue writes after the section). */
    private fun fileSoon(check: (StoredWatchedPayload?) -> Boolean): StoredWatchedPayload? {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            val payload = filePayload()
            if (check(payload)) return payload
            Thread.sleep(10)
        }
        return filePayload()
    }

    private fun loaded(): LoadState.Loaded = assertIs(WatchStateOwner.loadStateForTest())

    /** Every write job on the watched queue's scope has ended (round 2: a positive signal in place of a sleep). */
    private fun joinQueueWrites(what: String) = runBlocking {
        withTimeout(5_000) { WatchedRepository.ownedScopeJobForTest.children.toList().forEach { it.join() } }
    }.also { assertTrue(WatchedRepository.ownedScopeJobForTest.children.none { !it.isCompleted }, "$what: a write job is still running on the queue's scope") }

    @Test
    fun everyBarrierModeMutationEnqueuesWithTheSectionsSlotAccountSeqAndStamp() {
        writeWatchedFile(listOf("tt-file"), owner = null)
        val ref = enterSlotOne()
        val load = loaded()
        val stamp = load.ref.toStoredStamp()

        // O1b W5 (D5): every barrier-mode action carries the frame's ref; the series state and the
        // cascade are leaves of a caller's section (WatchingActions', the upsert's).
        WatchedRepository.markWatched(item("tt-1"), ref)
        WatchedRepository.markWatched(listOf(item("tt-2"), item("tt-3")), ref)
        WatchedRepository.unmarkWatched(item("tt-2"), ref)
        WatchedRepository.toggleWatched(item("tt-4"), ref)
        WatchedRepository.toggleWatched(item("tt-4"), ref)
        WatchedRepository.inActionSection("test.series", ref) { WatchedRepository.updateFullyWatchedSeries("tt-series", "series", isFullyWatched = true) }
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.sectionCurrent("test.cascade") { txn -> WatchedRepository.markFromCompletionLocked(txn, item("tt-5"), syncRemote = false) })

        val file = fileSoon { p -> p?.owner == stamp && p.items.map { it.id }.toSet() == setOf("tt-file", "tt-1", "tt-3", "tt-5") && watchedItemKey("series", "tt-series") in p.fullyWatchedSeriesKeys }
        assertNotNull(file, "the watched queue wrote nothing")
        assertEquals(stamp, file.owner, "the file carries the section's stamp")
        assertEquals(setOf("tt-file", "tt-1", "tt-3", "tt-5"), file.items.map { it.id }.toSet())
        assertTrue(requests.isNotEmpty(), "no request reached the writer")
        requests.forEach { request ->
            assertEquals(1, request.key, "slot")
            assertEquals(OwnerFixture.account, request.account, "account")
            assertEquals(load.seq, request.seq, "seq")
            assertEquals(stamp, request.payload.owner, "stamp")
        }
        assertEquals(setOf("tt-file", "tt-1", "tt-3", "tt-5"), WatchStateOwner.view.value.watched.items.map { it.id }.toSet(), "each section published into the view")
        assertEquals(WatchedUiState(), WatchedRepository.uiState.value, "D3: the legacy flow stays dark")
    }

    @Test
    fun aRefusedMutationEnqueuesNothing() {
        val ref = enterSlotOne()
        WatchStateOwner.clear()
        // Round 2 (2026-12-18), in place of a 100 ms sleep: the clear's own queue work is over (no
        // account has work and every write job has ended) before the record is reset.
        awaitWatchedPersisted("WatchedOwnedQueueTest.aRefusedMutationEnqueuesNothing, after the clear")
        joinQueueWrites("after the clear")
        outputs.clear()
        requests.clear()

        // Round 2, in place of a 200 ms sleep: every job the refused actions launched on WR's account
        // scope has ended, then every write job on the queue's scope, before the record is read.
        joinWatchedLaunches("the refused mutations") {
            WatchedRepository.markWatched(item("tt-refused"), ref)
            WatchedRepository.unmarkWatched(item("tt-refused"), ref)
            WatchedRepository.inActionSection("test.series", ref) { WatchedRepository.updateFullyWatchedSeries("tt-series", "series", isFullyWatched = true) }
            WatchedRepository.updateFullyWatchedSeries("tt-series", "series", isFullyWatched = true)
            assertTrue(WatchStateOwner.sectionCurrent("test.cascade") { txn -> WatchedRepository.markFromCompletionLocked(txn, item("tt-refused"), syncRemote = false) } !is SectionResult.Done)
        }
        awaitWatchedPersisted("WatchedOwnedQueueTest.aRefusedMutationEnqueuesNothing")
        joinQueueWrites("after the refused mutations")

        assertTrue(outputs.isEmpty(), "a refused section reached the queue: $outputs")
        assertNull(WatchedStorage.loadKey(key), "a refused section wrote the file")
    }

    /**
     * The wipe mid watched write: the write is in flight when the wipe runs its clear step (both queues
     * closed for the account) and WR's scope rotation. The close returns, nothing of the account is left
     * on the queue (the writer is free), and the fixed scope still runs the next load's writes.
     * G2 (2026-12-18): the mark's write is held between its stage and RenameStart (the runner's D13
     * seam), so it is in flight when the clear starts; the clear step's close waiting for it (its
     * WaitFor) releases it, so the test fails if the close never waits for the write in flight.
     */
    @Test
    fun aWipeMidWatchedWriteLeavesTheWriterFreeAndTheFixedScopeAlive() {
        val ref = enterSlotOne()
        val queue = WatchedRepository.ownedWatchedQueue
        val held = CompletableDeferred<Long>()
        val release = CompletableDeferred<Unit>()
        queue.stagedForTest = { write, staged ->
            held.complete(write.writeId)
            release.await()
            staged
        }
        queue.onOutput = { output ->
            outputs += output::class.simpleName.orEmpty()
            if (output is PersistOutput.WaitFor) release.complete(Unit)
        }
        try {
            WatchedRepository.markWatched(item("tt-inflight"), ref)
            runBlocking { withTimeout(5_000) { held.await() } }
            assertEquals(setOf(OwnerFixture.account), queue.accountsWithWork(), "the mark's write is not in flight before the wipe")
            assertFalse(release.isCompleted, "the write was released before the wipe")
            WatchStateOwner.clear()
            WatchedRepository.clearLocalState()
            assertTrue("WaitFor" in outputs, "the clear step's close never waited for the write in flight: $outputs")
            assertTrue("Released" in outputs, "the write in flight was never released to the close: $outputs")
        } finally {
            release.complete(Unit)
            queue.stagedForTest = null
            queue.onOutput = {}
        }

        assertTrue(WatchedRepository.ownedWatchedQueue.accountsWithWork().isEmpty(), "the close left work on the watched queue")
        assertTrue(WatchStateOwner.view.value.watched.items.isEmpty(), "the clear left rows in the view")

        WatchedStorage.removeKey(key) // the wipe's file erase
        OwnerFixture.loadInApply(1, transitionId = 2)
        val stamp = loaded().ref.toStoredStamp()
        WatchedRepository.markWatched(item("tt-next"), ref)
        val file = fileSoon { p -> p?.items?.map { it.id } == listOf("tt-next") }
        assertEquals(listOf("tt-next"), file?.items?.map { it.id }, "the fixed scope did not run the next load's write")
        assertEquals(stamp, file?.owner)
    }

    /** Only `persistLocked` names the queue's enqueue, and it carries the section's seq and stamp. */
    @Test
    fun onlyTheOwnedPersistEnqueuesOnTheWatchedQueue() {
        val mainSources = File("src").listFiles().orEmpty()
            .filter { it.isDirectory && it.name.endsWith("Main") }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(mainSources.size > 100, "jvmTest runs from the shared module directory")
        val code = mainSources.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, raw ->
                val line = raw.substringBefore("//").trim()
                if (line.isEmpty() || line.startsWith("*") || line.startsWith("/*")) null else "${file.name}:${index + 1}: $line"
            }
        }
        val references = code.filter { "ownedWatchedQueue" in it }
        assertEquals(3, references.size, "the declaration, persistControl and persistLocked's enqueue: $references")
        val enqueue = references.single { ".enqueue(" in it }
        assertTrue(enqueue.startsWith("WatchedRepository.kt:"), enqueue)
        assertTrue("txn.seq" in enqueue && "ref.toStoredStamp()" in enqueue, enqueue)
        val repository = File("src/commonMain/kotlin/com/nuvio/app/features/watched/WatchedRepository.kt").readText()
        val body = repository.substringAfter("private fun persistLocked(").substringBefore("\n    }\n")
        assertTrue("OwnerGuard.check(" in body && "ownedWatchedQueue.enqueue(" in body, body)
    }

    @Test
    fun anUnstampedWatchedFileIsAdoptedIntoTheViewAndNeverWritten() {
        val raw = writeWatchedFile(listOf("tt-adopt"), owner = null)
        val legacyBefore = WatchedRepository.uiState.value
        enterSlotOne()

        val view = WatchStateOwner.view.value
        assertEquals(listOf("tt-adopt"), view.watched.items.map { it.id }, "L4: the unstamped file is adopted")
        assertTrue(view.isWatched(WatchStateOwner.displayedActive(OwnerFixture.profiles), "tt-adopt", "movie"))
        awaitWatchedPersisted("WatchedOwnedQueueTest.anUnstampedWatchedFileIsAdoptedIntoTheViewAndNeverWritten")
        assertEquals(raw, WatchedStorage.loadKey(key), "the install never writes the file")
        assertSame(legacyBefore, WatchedRepository.uiState.value, "D3: the install publishes only into the view, never _uiState")
        assertTrue(WatchedRepository.isWatched("tt-adopt", "movie"), "WR's read is the view's in barrier mode")
    }

    @Test
    fun anotherIncarnationsWatchedFileIsQuarantinedIntoTheWatchedStore() {
        enterSlotOne()
        val raw = writeWatchedFile(listOf("tt-old"), owner = ProfileRef(OwnerFixture.account, 1, Incarnation.Server("srv-old")).toStoredStamp())
        OwnerFixture.loadInApply(1, transitionId = 2)

        assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest(), "L3: quarantined, then the slot loads")
        assertTrue(WatchStateOwner.view.value.watched.items.isEmpty(), "L3: the watched store starts empty")
        awaitWatchedPersisted("WatchedOwnedQueueTest.anotherIncarnationsWatchedFileIsQuarantinedIntoTheWatchedStore")
        assertNull(WatchedStorage.loadKey(key), "the live watched file was moved aside")
        val index = assertNotNull(WatchedStorage.loadKey(indexKey), "the watched store keeps its own index")
        val copies = Json.parseToJsonElement(index).jsonObject.keys
        assertEquals(1, copies.size, "$copies")
        val copy = copies.single()
        assertTrue(copy.startsWith("$key.q-"), copy)
        assertEquals(raw, WatchedStorage.loadKey(copy), "the copy is the live file's bytes, in the watched store")
        assertNull(WatchProgressStorage.loadKey(indexKey), "nothing of it lands in the progress store")
        assertNull(WatchProgressStorage.loadKey(copy))
    }
}
