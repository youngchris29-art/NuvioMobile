package com.nuvio.app.features.watchstate

import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1b D8 (note 4.21): a same-profile reinstall writes no interim view. The progress store's install
 * publishes inside the install section; before 4.21 that wrote a view with the new seq and an empty
 * watched part, which a screen reading the view unlocked could show for one frame (every watched
 * tick off, then on). The install now assigns the view once, with both parts.
 *
 * The collector runs on [Dispatchers.Unconfined], so each assignment of the view resumes it inline on
 * the assigning thread: it records every value, not a conflated sample.
 */
class SameRefReinstallViewTest {
    private class QuietAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private lateinit var originalAdapter: WatchedSyncAdapter
    private var transition = 1L
    private val seen = CopyOnWriteArrayList<WatchView>()
    private var collector: Job? = null

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("SameRefReinstallViewTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietAdapter()
        WatchedRepository.clearLocalState()
        cleanFiles()
    }

    @AfterTest
    fun tearDown() {
        try {
            collector?.cancel()
            WatchStateOwner.beforeInstallForTest = {}
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchedRepository.syncAdapter = originalAdapter
            WatchedRepository.clearLocalState()
            cleanFiles()
            PersistedSignInKeys.blank("SameRefReinstallViewTest")
        }
    }

    private fun cleanFiles() {
        WatchedStorage.removeKey(watchedPayloadKey(1))
        WatchProgressStorage.removeKey(watchProgressPayloadKey(1))
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** Slot 1 loaded with watched rows and a progress row on disk, both stamped with its ref. */
    private fun enterWithRowsOnDisk(): ProfileRef {
        val row = OwnerFixture.row(1)
        val ref = checkNotNull(ProfileRef.of(OwnerFixture.account, row))
        WatchedStorage.saveKey(watchedPayloadKey(1), json.encodeToString(StoredWatchedPayload(items = listOf(item("w1"), item("w2")), owner = ref.toStoredStamp())))
        return OwnerFixture.enter(slot = 1, entries = listOf(sweepEntry("p1")), rows = listOf(row))
    }

    private fun record() {
        seen.clear()
        collector = CoroutineScope(Dispatchers.Unconfined).launch { WatchStateOwner.view.collect { seen += it } }
    }

    private fun reload() {
        transition += 1
        OwnerFixture.loadInApply(1, transitionId = transition)
    }

    private fun installing(): Boolean =
        WatchStateOwner::class.java.getDeclaredField("installing").apply { isAccessible = true }.getBoolean(WatchStateOwner)

    @Test
    fun aSameProfileReinstallPublishesOneViewWithBothPartsAndNoInterim() {
        val ref = enterWithRowsOnDisk()
        val before = WatchStateOwner.view.value
        assertEquals(setOf("w1", "w2"), before.watched.items.mapTo(mutableSetOf()) { it.id }, "the first load has the watched rows")
        record()

        reload()

        val final = WatchStateOwner.view.value
        assertEquals(ref, final.ref, "a same-profile reinstall")
        assertTrue(final.seq > before.seq, "a new load seq")
        val newSeq = seen.filter { it.seq == final.seq }
        assertTrue(
            newSeq.none { it.watched.items.isEmpty() || it.progress.entries.isEmpty() },
            "an interim view (the new seq with one part empty) was published: ${newSeq.map { "watched=${it.watched.items.size} progress=${it.progress.entries.size}" }}",
        )
        assertEquals(listOf(final), newSeq, "exactly one view with the new seq, the final one")
        assertFalse(installing(), "the install flag is clear after an install")
    }

    @Test
    fun theInstallFlagIsClearAfterAHeldReservation() {
        enterWithRowsOnDisk()
        val rows = OwnerFixture.profiles.profiles
        WatchStateOwner.beforeInstallForTest = {
            // The row changes under the reservation: it retries and the slot holds.
            val replaced = OwnerFixture.row(1, "srv-reinstall-replaced")
            OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced), activeProfile = replaced)
        }
        reload()
        WatchStateOwner.beforeInstallForTest = {}
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest(), "the reservation retried")
        assertFalse(installing(), "the install flag is clear after a held reservation")

        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows.first())
        reload()
        assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest())
        assertFalse(installing(), "and after the install that follows")
        assertEquals(setOf("w1", "w2"), WatchStateOwner.view.value.watched.items.mapTo(mutableSetOf()) { it.id }, "publishes still reach the view after the hold")
    }

    @Test
    fun aPublishAfterTheInstallStillReachesTheView() {
        enterWithRowsOnDisk()
        reload()
        val seq = WatchStateOwner.view.value.seq
        assertIs<SectionResult.Done<Unit>>(
            WatchStateOwner.sectionCurrent("reinstall.mark") { txn -> WatchedRepository.markFromCompletionLocked(txn, item("w3"), syncRemote = false) },
        )
        assertTrue("w3" in WatchStateOwner.view.value.watched.items.map { it.id }, "a publish after the install is not swallowed")
        assertEquals(seq, WatchStateOwner.view.value.seq)
    }
}
