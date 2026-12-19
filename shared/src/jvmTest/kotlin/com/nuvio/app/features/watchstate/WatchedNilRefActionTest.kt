package com.nuvio.app.features.watchstate

import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O1b D5 (the nil-ref rule): the frame's `actionRef` is nil when the view names no profile of the
 * frame's own, and every Swift action passes it as is. In barrier mode a nil at each of WR's three ref
 * forms takes the one refusal path: no memory change, no view change, no persist request, no send.
 * The same call with the loaded ref writes, so the test can see a write when there is one.
 */
class WatchedNilRefActionTest {
    private class SpyAdapter : WatchedSyncAdapter {
        val sends = AtomicInteger()
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) { sends.incrementAndGet() }
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) { sends.incrementAndGet() }
    }

    private enum class Form { Toggle, Mark, Unmark }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val spy = SpyAdapter()
    private val writes = AtomicInteger()
    private lateinit var originalAdapter: WatchedSyncAdapter

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchedNilRefActionTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = spy
        WatchedRepository.clearLocalState()
        WatchedStorage.removeKey(watchedPayloadKey(1))
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchedRepository.ownedWatchedQueue.onOutput = {}
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchedRepository.syncAdapter = originalAdapter
            WatchedRepository.clearLocalState()
            WatchedStorage.removeKey(watchedPayloadKey(1))
            PersistedSignInKeys.blank("WatchedNilRefActionTest")
        }
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** Slot 1 loaded with "kept" marked on disk, so an unmark and a toggle have a row to act on. */
    private fun enter(): ProfileRef {
        val row = OwnerFixture.row(1)
        val ref = checkNotNull(ProfileRef.of(OwnerFixture.account, row))
        WatchedStorage.saveKey(watchedPayloadKey(1), json.encodeToString(StoredWatchedPayload(items = listOf(item("kept")), owner = ref.toStoredStamp())))
        return OwnerFixture.enter(slot = 1, rows = listOf(row)).also {
            // After the enter: its queue reset drops the onOutput hook (G5).
            WatchedRepository.ownedWatchedQueue.onOutput = { output -> if (output is PersistOutput.Write) writes.incrementAndGet() }
        }
    }

    private fun act(form: Form, ref: ProfileRef?) = when (form) {
        Form.Toggle -> WatchedRepository.toggleWatched(item("kept"), ref)
        Form.Mark -> WatchedRepository.markWatched(item("new"), ref)
        Form.Unmark -> WatchedRepository.unmarkWatched(item("kept"), ref)
    }

    private fun ids() = WatchStateOwner.view.value.watched.items.mapTo(mutableSetOf()) { it.id }

    private fun awaitIdle() {
        val deadline = System.currentTimeMillis() + 10_000
        while (WatchedRepository.ownedWatchedQueue.accountsWithWork().isNotEmpty()) {
            check(System.currentTimeMillis() < deadline) { "the watched queue did not go idle" }
            Thread.sleep(20)
        }
    }

    @Test
    fun aNilRefAtEachOfTheThreeFormsWritesNothingAndSendsNothing() {
        for (form in Form.entries) {
            val ref = enter()
            awaitIdle()
            val view = WatchStateOwner.view.value
            val file = WatchedStorage.loadKey(watchedPayloadKey(1))
            val writesBefore = writes.get()
            val sendsBefore = spy.sends.get()

            // G8: a send is launched after its section's outermost unlock, so a wrongly admitted one is a
            // job on WR's account scope when act returns; every such job is joined before the checks.
            joinWatchedLaunches("$form on a nil ref") { act(form, null) }
            awaitIdle()

            assertEquals(view, WatchStateOwner.view.value, "$form: the view changed on a nil ref")
            assertEquals(file, WatchedStorage.loadKey(watchedPayloadKey(1)), "$form: the file changed on a nil ref")
            assertEquals(writesBefore, writes.get(), "$form: a persist request was made on a nil ref")
            assertEquals(sendsBefore, spy.sends.get(), "$form: a send went out on a nil ref")

            // The control: the same form with the loaded ref changes the rows, makes a persist request and
            // sends, so each check above can see the thing it says did not happen (G8).
            val (_, launched) = joinWatchedLaunches("$form on the loaded ref") { act(form, ref) }
            awaitIdle()
            assertTrue(ids() != view.watched.items.mapTo(mutableSetOf()) { it.id }, "$form: the loaded ref's action changed nothing, so the test cannot see a write")
            assertTrue(writes.get() > writesBefore, "$form: the loaded ref's action made no persist request, so the write counter cannot see one")
            assertTrue(spy.sends.get() > sendsBefore, "$form: the loaded ref's action sent nothing (launched=$launched), so the send counter cannot see one")
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            WatchedStorage.removeKey(watchedPayloadKey(1))
        }
    }
}
