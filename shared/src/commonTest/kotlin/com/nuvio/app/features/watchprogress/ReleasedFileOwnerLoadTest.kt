package com.nuvio.app.features.watchprogress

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
 * (OwnerFixture: barrier mode, both real stores, WatchStateOwner.load). [loadThroughOwner] checks that the load
 * installs its ref, that both live files are still there byte for byte (the tip never rewrites a file at adoption;
 * its next write stamps it) and still read Unstamped, and that neither quarantine index changed; each case then checks
 * what the load installed. Shared by [ReleasedFileOwnerLoadTest] (both targets) and the JVM's
 * `ReleasedFileWatchedPayloadTest`, which reads the watched store's private payload.
 */
internal object ReleasedFileOwnerLoad {
    const val LOAD_SLOT = 7

    private object QuietWatchedAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private fun quarantineIndexes(): List<String?> =
        listOf(progressQuarantineStore, watchedQuarantineStore).map { it.load(it.indexKey) }

    /**
     * [progress] and [watched] (null: no file) as [LOAD_SLOT]'s live files, then OwnerFixture's real profile apply of
     * [LOAD_SLOT]: the fixture fails unless the load installs its ref. Checks every load's common facts, then [block].
     */
    fun loadThroughOwner(progress: String?, watched: String?, block: () -> Unit) {
        PersistedSignInKeys.blank("ReleasedFileOwnerLoad")
        val savedAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietWatchedAdapter
        WatchedRepository.clearLocalState()
        val progressKey = watchProgressPayloadKey(LOAD_SLOT)
        val watchedKey = watchedPayloadKey(LOAD_SLOT)
        try {
            if (watched != null) WatchedStorage.saveKey(watchedKey, watched) else WatchedStorage.removeKey(watchedKey)
            val indexesBefore = quarantineIndexes()
            val ref = OwnerFixture.enter(slot = LOAD_SLOT, stamp = null, progressFile = progress)
            assertEquals(ref, WatchStateOwner.view.value.ref, "the view names the adopting ref")
            assertEquals(indexesBefore, quarantineIndexes(), "a released file was quarantined")
            assertEquals(progress, WatchProgressStorage.loadKey(progressKey), "the progress file changed at adoption")
            assertEquals(watched, WatchedStorage.loadKey(watchedKey), "the watched file changed at adoption")
            if (progress != null) assertEquals(FileFound.Unstamped, WatchProgressRepository.ownedProgressStore.readSlot(LOAD_SLOT).found)
            if (watched != null) assertEquals(FileFound.Unstamped, WatchedRepository.ownedWatchedStore.readSlot(LOAD_SLOT).found)
            block()
        } finally {
            try {
                OwnerFixture.exit(slot = LOAD_SLOT)
            } finally {
                WatchedStorage.removeKey(watchedKey)
                WatchProgressStorage.removeKey(progressKey)
                WatchedRepository.syncAdapter = savedAdapter
                WatchedRepository.clearLocalState()
                PersistedSignInKeys.blank("ReleasedFileOwnerLoad")
            }
        }
    }
}

/**
 * Codex round 5 finding 4: the released-file owner loads that need no reflection, in commonTest, so the adoption runs
 * through the Apple file-backed stores on the tvOS leg as well as on the JVM. What the watched store holds beyond its
 * view (the tracker-connected file's provider data, the plain file's last push) is read through its private
 * `storedPayload()` and stays on the JVM, in `ReleasedFileWatchedPayloadTest`.
 */
class ReleasedFileOwnerLoadTest {
    private fun loadThroughOwner(progress: String?, watched: String?, block: () -> Unit) =
        ReleasedFileOwnerLoad.loadThroughOwner(progress, watched, block)

    @Test
    fun beta29sProgressAndWatchedFilesLoadThroughTheOwner() = loadThroughOwner(Beta29Files.progress, Beta29Files.watched) {
        val row = WatchStateOwner.view.value.progress.entries.single()
        assertEquals("tt1:1:2", row.videoId)
        assertEquals(60_000L, row.lastPositionMs)
        assertEquals(1_200_000L, row.durationMs)
        assertEquals(listOf("tt9"), WatchStateOwner.view.value.watched.items.map { it.id })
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
