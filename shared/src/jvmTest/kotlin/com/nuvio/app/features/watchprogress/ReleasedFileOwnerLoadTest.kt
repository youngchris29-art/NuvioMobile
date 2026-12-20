package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.testing.PersistedSignInKeys
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Codex code round 2, finding 2: [Beta29Files] put in place as a slot's live files, then the REAL profile apply
 * (OwnerFixture: barrier mode, both real stores, WatchStateOwner.load). Checks the installed rows and tracker data,
 * that both live files are still there byte for byte (the tip never rewrites a file at adoption; its next write
 * stamps it) and still read Unstamped, and that neither quarantine index changed. JVM only: the watched store's
 * tracker data is read through its private `storedPayload()`, the store's own encoding of what it holds.
 */
class ReleasedFileOwnerLoadTest {

    private val loadSlot = 7

    private object QuietWatchedAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private fun quarantineIndexes(): List<String?> =
        listOf(progressQuarantineStore, watchedQuarantineStore).map { it.load(it.indexKey) }

    /** What the watched store holds after the load, encoded by the store itself (its private `storedPayload()`). */
    private fun watchedHeld(): StoredWatchedPayload =
        WatchedRepository::class.java.getDeclaredMethod("storedPayload").apply { isAccessible = true }
            .invoke(WatchedRepository) as StoredWatchedPayload

    /**
     * [progress] and [watched] (null: no file) as [loadSlot]'s live files, then OwnerFixture's real profile apply of
     * [loadSlot]: the fixture fails unless the load installs its ref. Checks every load's common facts, then [block].
     */
    private fun loadThroughOwner(progress: String?, watched: String?, block: () -> Unit) {
        PersistedSignInKeys.blank("ReleasedFileOwnerLoadTest")
        val savedAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietWatchedAdapter
        WatchedRepository.clearLocalState()
        val progressKey = watchProgressPayloadKey(loadSlot)
        val watchedKey = watchedPayloadKey(loadSlot)
        try {
            if (watched != null) WatchedStorage.saveKey(watchedKey, watched) else WatchedStorage.removeKey(watchedKey)
            val indexesBefore = quarantineIndexes()
            val ref = OwnerFixture.enter(slot = loadSlot, stamp = null, progressFile = progress)
            assertEquals(ref, WatchStateOwner.view.value.ref, "the view names the adopting ref")
            assertEquals(indexesBefore, quarantineIndexes(), "a released file was quarantined")
            assertEquals(progress, WatchProgressStorage.loadKey(progressKey), "the progress file changed at adoption")
            assertEquals(watched, WatchedStorage.loadKey(watchedKey), "the watched file changed at adoption")
            if (progress != null) assertEquals(FileFound.Unstamped, WatchProgressRepository.ownedProgressStore.readSlot(loadSlot).found)
            if (watched != null) assertEquals(FileFound.Unstamped, WatchedRepository.ownedWatchedStore.readSlot(loadSlot).found)
            block()
        } finally {
            try {
                OwnerFixture.exit(slot = loadSlot)
            } finally {
                WatchedStorage.removeKey(watchedKey)
                WatchProgressStorage.removeKey(progressKey)
                WatchedRepository.syncAdapter = savedAdapter
                WatchedRepository.clearLocalState()
                PersistedSignInKeys.blank("ReleasedFileOwnerLoadTest")
            }
        }
    }

    @Test
    fun beta29sProgressAndWatchedFilesLoadThroughTheOwner() = loadThroughOwner(Beta29Files.progress, Beta29Files.watched) {
        val row = WatchStateOwner.view.value.progress.entries.single()
        assertEquals("tt1:1:2", row.videoId)
        assertEquals(60_000L, row.lastPositionMs)
        assertEquals(1_200_000L, row.durationMs)
        assertEquals(listOf("tt9"), WatchStateOwner.view.value.watched.items.map { it.id })
        assertEquals(5L, watchedHeld().lastSuccessfulPushEpochMs)
    }

    @Test
    fun beta29sTrackerConnectedWatchedFileLoadsThroughTheOwnerWithItsProviderData() = loadThroughOwner(null, Beta29Files.watchedTracker) {
        assertEquals(listOf("tt9"), WatchStateOwner.view.value.watched.items.map { it.id })
        val held = watchedHeld()
        assertEquals(listOf("tt9"), held.items.map { it.id })
        assertEquals(setOf("series:tt5"), held.fullyWatchedSeriesKeys)
        assertEquals(setOf("movie:tt9:-1:-1"), held.dirtyWatchedKeys)
        assertEquals(42L, held.deltaCursorEventId)
        assertEquals(true, held.deltaInitialized)
        val provider = held.providerPayloads.getValue("mdblist")
        val group = provider.itemGroups.single()
        assertEquals("mdblist", group.trackingProviderId, "the group's provider id survives adoption")
        assertEquals("5", group.trackingProviderItemId, "the group's provider item id survives adoption")
        val entries = provider.itemGroups.flatMap { group -> group.entries.map { group.id to it } }
        assertEquals(listOf("tt5" to "tt5:1:1", "tt5" to "tt5:1:2"), entries.map { (id, e) -> id to e.videoId })
        assertEquals(listOf(null, "mdblist:show-5:1:2"), entries.map { it.second.trackingEpisodeKey })
        assertEquals(setOf("series:tt5"), provider.fullyWatchedSeriesKeys)
        assertEquals(mapOf(1 to listOf(1, 2)), provider.extraWatchedKeyGroups.single().seasons)
        assertEquals(setOf("series:tt5:1:2"), provider.dirtyWatchedKeys)
    }

    @Test
    fun beta29sTrackerConnectedProgressFileLoadsThroughTheOwnerWithItsTrackerFields() =
        loadThroughOwner(Beta29Files.progressTracker, Beta29Files.watchedEmpty) {
            val row = WatchStateOwner.view.value.progress.entries.single()
            assertEquals("tt5:1:2", row.videoId)
            assertEquals(675_000L, row.lastPositionMs)
            assertEquals(25f, row.progressPercent)
            assertEquals("mdblist_playback", row.source)
            assertEquals("mdblist", row.trackingProviderId)
            assertEquals("mdblist:5", row.trackingProviderItemId)
            assertEquals(Beta29Files.PROGRESS_TRACKER_SOURCE, row.trackingSourceUrl)
            assertEquals("mdblist:show-5:1:2", row.trackingEpisodeKey)
            assertEquals(setOf(3), row.excludedNextUpSeasons)
            assertEquals(setOf("2:4"), row.excludedNextUpEpisodeKeys)
        }

    @Test
    fun beta29sEmptyFilesLoadThroughTheOwnerEmpty() = loadThroughOwner(Beta29Files.progressEmpty, Beta29Files.watchedEmpty) {
        assertEquals(emptyList(), WatchStateOwner.view.value.progress.entries)
        assertEquals(emptyList(), WatchStateOwner.view.value.watched.items)
    }

    @Test
    fun filesWithAnUnknownTopLevelFieldLoadThroughTheOwnerWithTheirRows() =
        loadThroughOwner(Beta29Files.progressWithUnknownField, Beta29Files.watchedWithUnknownField) {
            assertEquals(listOf("tt1:1:2"), WatchStateOwner.view.value.progress.entries.map { it.videoId })
            assertEquals(listOf("tt9"), WatchStateOwner.view.value.watched.items.map { it.id })
        }
}
