package com.nuvio.app.features.watched

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.testing.PersistedSignInKeys
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * O1b W1 (spec rev 4.2, D1 "Between W1 and W3"): the real watched store is installed with the
 * progress store from W1 on, but no mutation enqueues to the watched queue before W3. That keeps
 * D1's interval argument true: no watched file is stamped, every watched file reads unstamped and
 * is adopted (L4), nothing is quarantined, and the install never writes the file. WR's legacy
 * mutations, `persist()`, `publish()` and lazy load run as at the tip meanwhile.
 *
 * The first two tests are the coordinator's guard and fail the moment anything enqueues on the
 * watched queue: one drives the legacy entry points and the owner's steps in barrier mode, the other
 * reads the main sources. The last two are the real-store smoke (part of B-T3): an unstamped file
 * adopted, and another incarnation's stamped file quarantined into the watched store's own place.
 */
class WatchedQueueIdleUntilW3Test {
    private class QuietAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val json = Json { encodeDefaults = false }
    private val key = watchedPayloadKey(1)
    private val indexKey = "watched_quarantine_index"
    private lateinit var originalAdapter: WatchedSyncAdapter
    private val enqueued = CopyOnWriteArrayList<String>()

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("WatchedQueueIdleUntilW3Test")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietAdapter()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        // Only an Enqueue (and the Pick it triggers) reports these outputs.
        WatchedRepository.ownedWatchedQueue.onOutput = { output ->
            when (output) {
                is PersistOutput.Write, is PersistOutput.Dropped, PersistOutput.NoPick, PersistOutput.Idle -> enqueued += output.toString()
                else -> Unit
            }
        }
    }

    @AfterTest
    fun leave() {
        try {
            WatchedRepository.ownedWatchedQueue.onOutput = {}
            WatchedRepository.syncAdapter = originalAdapter
            if (IdentityGate.barrierMode) OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            PersistedSignInKeys.blank("WatchedQueueIdleUntilW3Test")
        }
    }

    /** The live file, the quarantine index and every copy it lists. */
    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(key)
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun writeWatchedFile(ids: List<String>, owner: com.nuvio.app.features.watchprogress.StoredOwnerStamp?): String {
        val raw = json.encodeToString(StoredWatchedPayload(items = ids.map(::item), owner = owner))
        WatchedStorage.saveKey(key, raw)
        return raw
    }

    private fun fileStamp(): com.nuvio.app.features.watchprogress.StoredOwnerStamp? =
        WatchedStorage.loadKey(key)?.takeIf { it.isNotBlank() }?.let { Json { ignoreUnknownKeys = true }.decodeFromString<StoredWatchedPayload>(it).owner }

    // O1b W3 removes or inverts this: from W3 on every barrier-mode mutation enqueues on the watched queue.
    @Test
    fun nothingEnqueuesOnTheWatchedQueueInBarrierModeBeforeW3() {
        writeWatchedFile(listOf("tt-file"), owner = null)
        OwnerFixture.enter(slot = 1)
        val ref = (WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref

        // The legacy entry points (unbound in barrier mode until W3/W5) and the bound cascade.
        WatchedRepository.onProfileChanged(1)
        WatchedRepository.ensureLoaded()
        WatchedRepository.markWatched(item("tt-1"))
        WatchedRepository.markWatched(listOf(item("tt-2"), item("tt-3")))
        WatchedRepository.unmarkWatched(item("tt-2"))
        WatchedRepository.toggleWatched(item("tt-4"))
        WatchedRepository.toggleWatched(item("tt-4"))
        WatchedRepository.updateFullyWatchedSeries("tt-series", "series", isFullyWatched = true)
        WatchedRepository.markWatchedFromPlaybackCompletion(item("tt-5"), syncRemote = false, owner = IdentityGate.stamp())
        runBlocking {
            WatchedRepository.pullFromServer(1)
            WatchedRepository.forceSnapshotRefreshFromServer(1)
        }
        // The owner's steps over both stores: a reload, an unload, a reload, and the clear.
        OwnerFixture.loadInApply(1, transitionId = 2)
        WatchStateOwner.unloadUnless(AccountKey.Account("user-shown"))
        OwnerFixture.loadInApply(1, transitionId = 3)
        assertEquals(ref, (WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref)
        WatchStateOwner.clear()
        WatchedRepository.clearLocalState()
        Thread.sleep(200) // any write a stray enqueue launched would have reported by now

        assertTrue(enqueued.isEmpty(), "O1b W1: nothing may enqueue on the watched queue before W3; saw $enqueued")
        assertNull(fileStamp(), "O1b W1: the watched file stays unstamped (legacy writes only)")
        assertTrue(WatchedStorage.loadKey(key).orEmpty().contains("tt-1"), "the legacy persist() still wrote the file")

        // Control: the hook sees an enqueue (here one the clear's close drops).
        WatchedRepository.ownedWatchedQueue.enqueue(PersistRequest(1, OwnerFixture.account, 0, StoredWatchedPayload()))
        assertTrue(enqueued.isNotEmpty(), "the guard's hook must see an enqueue")
    }

    // O1b W3 removes or inverts this: W3 adds the watched queue's enqueue sites.
    @Test
    fun noMainSourceEnqueuesOnTheWatchedQueue() {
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
        assertEquals(2, references.size, "only the declaration and persistControl name the watched queue: $references")
        assertTrue(references.any { "val ownedWatchedQueue" in it } && references.any { "get() = ownedWatchedQueue" in it }, "$references")
        val enqueues = code.filter { it.startsWith("WatchedRepository.kt:") && ".enqueue(" in it }
        assertTrue(enqueues.isEmpty(), "WatchedRepository enqueues before W3: $enqueues")
    }

    @Test
    fun anUnstampedWatchedFileIsAdoptedIntoTheViewAndNeverWritten() {
        val raw = writeWatchedFile(listOf("tt-adopt"), owner = null)
        val legacyBefore = WatchedRepository.uiState.value
        OwnerFixture.enter(slot = 1)

        val view = WatchStateOwner.view.value
        assertEquals(listOf("tt-adopt"), view.watched.items.map { it.id }, "L4: the unstamped file is adopted")
        assertTrue(view.isWatched(WatchStateOwner.displayedActive(OwnerFixture.profiles), "tt-adopt", "movie"))
        assertEquals(raw, WatchedStorage.loadKey(key), "the install never writes the file")
        assertSame(legacyBefore, WatchedRepository.uiState.value, "D3: the install publishes only into the view, never _uiState")
        assertTrue(WatchedRepository.isWatched("tt-adopt", "movie"), "WR's memory was swapped in under the install")
    }

    @Test
    fun anotherIncarnationsWatchedFileIsQuarantinedIntoTheWatchedStore() {
        OwnerFixture.enter(slot = 1)
        val raw = writeWatchedFile(listOf("tt-old"), owner = ProfileRef(OwnerFixture.account, 1, Incarnation.Server("srv-old")).toStoredStamp())
        OwnerFixture.loadInApply(1, transitionId = 2)

        assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest(), "L3: quarantined, then the slot loads")
        assertTrue(WatchStateOwner.view.value.watched.items.isEmpty(), "L3: the watched store starts empty")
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
