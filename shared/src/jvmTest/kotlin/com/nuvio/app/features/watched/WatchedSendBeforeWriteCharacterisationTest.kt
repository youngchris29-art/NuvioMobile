package com.nuvio.app.features.watched

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitWatchedPersisted
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * O1b B-T15 (spec D3 "Persist order", revisions 4.10 and 4.11, decision CN). A CHARACTERISATION test:
 * it documents a KNOWN GAP, not a protection, and O1c inverts it.
 *
 * In barrier mode a watched send launches after its section's outermost unlock, on the scope the
 * section captured, and does not wait for the section's file write (the watched queue writes
 * asynchronously; at the tip `persist()` wrote synchronously before the launch). A process death
 * between the send's launch and its write leaves the old file on disk. Each case here runs one
 * mutation of an item the old file already holds, dirty (its earlier push failed) or clean (its push
 * was acknowledged); lets the send reach the server; then "kills" the process: the file goes back to
 * what it held before the mutation (the write and any acknowledging write lost), and the owner reloads
 * the slot from disk. The next snapshot pull then runs, and the test asserts what the code does today:
 * - **delete of a dirty item: the gap.** The server has no copy and the old file still holds the item
 *   as dirty, so the snapshot merge keeps it: the unmark comes back, still dirty in memory, the view and
 *   the file. At the tip the write landed before the send and the item stayed gone. Nothing re-sends
 *   it today: the server sees no push and no delete from the reload through the next pull.
 * - delete of a clean item: the server's delete wins; the item is gone, as at the tip.
 * - mark of a dirty item and of a clean item: the server holds the new mark; the pull restores it and
 *   acknowledges it (clean), as at the tip.
 *
 * O1c's outbox makes the send durable with (or before) the local change; then the dirty delete case
 * must stay gone, and this test is inverted. No cut before O1c (spec Not verified).
 */
class WatchedSendBeforeWriteCharacterisationTest {
    /** Nuvio Sync's server: pushes and deletes change it; a pull returns it; there is no delta cursor. */
    private class FakeServer : WatchedSyncAdapter {
        val rows = ConcurrentHashMap<String, WatchedItem>()
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var failPush = false

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = rows.values.toList()

        override suspend fun getDeltaCursor(profileId: Int): Long? = null

        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
            items.forEach { calls += "push:${it.id}" }
            if (failPush) error("push fails (the item stays dirty)")
            items.forEach { rows[keyOf(it)] = it }
        }

        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) {
            items.forEach { calls += "delete:${it.id}" }
            items.forEach { rows.remove(keyOf(it)) }
        }
    }

    private val server = FakeServer()
    private val json = Json { ignoreUnknownKeys = true }
    private val indexKey = "watched_quarantine_index"
    private lateinit var savedSyncAdapter: WatchedSyncAdapter
    private lateinit var savedAdapters: () -> List<TrackingWatchedProvider>
    private var savedAuth: AuthState? = null
    private var reloads = 1L

    @Suppress("UNCHECKED_CAST")
    private val authState: MutableStateFlow<AuthState> by lazy {
        AuthRepository::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(AuthRepository) as MutableStateFlow<AuthState>
    }

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchedSendBeforeWriteCharacterisationTest")
        IdentityGate.barrierMode = false
        WatchProgressSourceCoordinator.clearLocalState()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        savedSyncAdapter = WatchedRepository.syncAdapter
        savedAdapters = WatchedRepository.watchedAdapters
        WatchedRepository.syncAdapter = server
        WatchedRepository.watchedAdapters = { emptyList() }
        savedAuth = authState.value
        authState.value = AuthState.Authenticated("characterisation-user", null, isAnonymous = false)
        ref = OwnerFixture.enter(slot = 1)
        WatchedRepository.activateSourceFor(seq(), WatchProgressSource.NUVIO_SYNC)
    }

    @AfterTest
    fun tearDown() {
        try {
            // G4: unconditional; exit skips the owner's clear when barrier mode is already off.
            OwnerFixture.exit(slot = 1)
            IdentityGate.barrierMode = false
            WatchedRepository.syncAdapter = savedSyncAdapter
            WatchedRepository.watchedAdapters = savedAdapters
            savedAuth?.let { authState.value = it }
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            PersistedSignInKeys.blank("WatchedSendBeforeWriteCharacterisationTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(watchedPayloadKey(1))
        WatchedStorage.removeKey(watchedPayloadKey(ProfileRepository.activeProfileId))
    }

    // ================================================================================== helpers

    private fun seq(): Long = assertNotNull(WatchStateOwner.loadedSeq())

    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(condition(), what)
    }

    private fun queueIdle() = eventually("the watched queue went idle") { WatchedRepository.ownedWatchedQueue.accountsWithWork().isEmpty() }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 0L)

    private fun file(): String? = WatchedStorage.loadPayload(1)

    private fun stored(): StoredWatchedPayload = json.decodeFromString(file().orEmpty().ifBlank { "{}" })

    private fun storedItem(id: String): WatchedItem? = stored().items.firstOrNull { it.id == id }

    private fun dirtyInFile(id: String): Boolean = keyOf(item(id)) in stored().dirtyWatchedKeys

    private fun inView(id: String): Boolean = WatchStateOwner.view.value.watched.items.any { it.id == id }

    private fun pushes(id: String) = server.calls.count { it == "push:$id" }

    private fun deletes(id: String) = server.calls.count { it == "delete:$id" }

    /** O1b W5 (D5): the frame's ref the barrier-mode actions carry (the fixture's; a reload keeps the row). */
    private lateinit var ref: ProfileRef

    /** The old file holds [id], dirty (its push failed) or clean (its push acknowledged). */
    private fun seed(id: String, dirty: Boolean) {
        server.failPush = dirty
        WatchedRepository.markWatched(item(id), ref)
        eventually("the seeding push ran") { pushes(id) == 1 }
        eventually("the seeded file holds $id, dirty=$dirty") { storedItem(id) != null && dirtyInFile(id) == dirty }
        queueIdle()
        server.failPush = false
        Thread.sleep(20) // the mutation below stamps a later markedAt
    }

    /**
     * The kill: [mutation]'s send reaches the server ([sent]); then the file goes back to [oldFile] (its
     * write, and any acknowledging write, never landed) and the owner reloads the slot from disk.
     * Returns the server's calls just before the reload. G10 (2026-12-18): the send's job is joined
     * first, so a mark's acknowledging write (recordSuccessfulPush, run in that job after the push
     * returns) has made its request before the queue is awaited, and cannot land over the restored file.
     */
    private fun killAfterTheSend(oldFile: String?, sent: () -> Boolean, mutation: () -> Unit): List<String> {
        joinWatchedLaunches("the mutation's send") { mutation() }
        eventually("the send reached the server") { sent() }
        queueIdle()
        val callsBeforeTheReload = server.calls.toList()
        WatchedStorage.saveKey(watchedPayloadKey(1), checkNotNull(oldFile))
        OwnerFixture.loadInApply(1, transitionId = ++reloads)
        return callsBeforeTheReload
    }

    /** The next pull after the reload (the install's owed snapshot pull, as TvOsProviderInstaller runs it). */
    private fun nextPull() {
        // G8: every job the pull launched on WR's account scope (a re-send would be one) has ended
        // before the callers compare the server's calls.
        val (end, _) = joinWatchedLaunches("the next pull") { runBlocking { WatchedRepository.refreshWatchedFor(seq(), forceSnapshot = true) } }
        assertEquals(OwedPullJobOutcome.Succeeded, end?.outcome)
        queueIdle()
    }

    // ==================================================================================== cases

    /** THE GAP (O1c inverts this case): the unmark of a dirty item comes back after the kill and the next pull. */
    @Test
    fun aDirtyItemsUnmarkComesBackAfterAKillBetweenItsSendAndItsWrite() {
        seed("dirty-unmark", dirty = true)
        val old = file()
        val callsBeforeTheReload = killAfterTheSend(old, sent = { deletes("dirty-unmark") == 1 }) { WatchedRepository.unmarkWatched(item("dirty-unmark"), ref) }
        assertTrue(inView("dirty-unmark"), "the reload reads the old file: the item is back before the pull")
        assertFalse(server.rows.containsKey(keyOf(item("dirty-unmark"))), "the server has no copy")

        nextPull()
        assertTrue(inView("dirty-unmark"), "today: the snapshot merge keeps the dirty item, so the unmark comes back")
        assertNotNull(storedItem("dirty-unmark"), "today: the file holds it again")
        assertTrue(dirtyInFile("dirty-unmark"), "today: still dirty, so every later snapshot pull keeps it too")
        assertEquals(callsBeforeTheReload, server.calls.toList(), "today: nothing re-sends it (no push, no delete) and the server stays without it")
    }

    /** As at the tip: the unmark of a clean item stays gone (the server's delete wins). */
    @Test
    fun aCleanItemsUnmarkStaysGoneAfterAKillBetweenItsSendAndItsWrite() {
        seed("clean-unmark", dirty = false)
        val old = file()
        killAfterTheSend(old, sent = { deletes("clean-unmark") == 1 }) { WatchedRepository.unmarkWatched(item("clean-unmark"), ref) }
        assertTrue(inView("clean-unmark"), "the reload reads the old file")

        nextPull()
        assertFalse(inView("clean-unmark"), "the server's delete wins over a clean local copy")
        assertEquals(null, storedItem("clean-unmark"))
    }

    /** As at the tip: a re-mark of a dirty item is restored and acknowledged by the next pull. */
    @Test
    fun aDirtyItemsMarkIsRestoredAndAcknowledgedAfterAKillBetweenItsSendAndItsWrite() {
        assertMarkRestored("dirty-mark", dirty = true)
    }

    /** As at the tip: a re-mark of a clean item is restored by the next pull. */
    @Test
    fun aCleanItemsMarkIsRestoredAfterAKillBetweenItsSendAndItsWrite() {
        assertMarkRestored("clean-mark", dirty = false)
    }

    private fun assertMarkRestored(id: String, dirty: Boolean) {
        seed(id, dirty)
        val old = file()
        val oldMarkedAt = assertNotNull(storedItem(id)).markedAtEpochMs
        killAfterTheSend(old, sent = { pushes(id) == 2 && server.rows.containsKey(keyOf(item(id))) }) { WatchedRepository.markWatched(item(id), ref) }
        val serverMarkedAt = assertNotNull(server.rows[keyOf(item(id))]).markedAtEpochMs
        assertNotEquals(oldMarkedAt, serverMarkedAt, "the server holds the newer mark")
        awaitWatchedPersisted("WatchedSendBeforeWriteCharacterisationTest.assertMarkRestored($id)")
        assertEquals(oldMarkedAt, assertNotNull(storedItem(id)).markedAtEpochMs, "the kill left the old file")
        assertEquals(dirty, dirtyInFile(id))

        nextPull()
        assertTrue(inView(id))
        assertEquals(serverMarkedAt, assertNotNull(storedItem(id)).markedAtEpochMs, "the pull restores the newer mark")
        assertFalse(dirtyInFile(id), "and acknowledges it")
    }
}

private fun keyOf(item: WatchedItem): String = watchedItemKey(item.type, item.id, item.season, item.episode)
