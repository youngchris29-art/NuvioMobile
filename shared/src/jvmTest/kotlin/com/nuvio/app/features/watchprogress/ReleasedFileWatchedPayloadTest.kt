package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The released-file owner loads whose checks read what the watched store holds beyond its view, through its private
 * `storedPayload()` (the store's own encoding of what it holds): JVM only. The loads are the same real profile apply
 * as commonTest's [ReleasedFileOwnerLoadTest] ([ReleasedFileOwnerLoad.loadThroughOwner]), which runs the
 * non-reflective cases on both targets (Codex round 5 finding 4).
 */
class ReleasedFileWatchedPayloadTest {
    private fun watchedHeld(): StoredWatchedPayload =
        WatchedRepository::class.java.getDeclaredMethod("storedPayload").apply { isAccessible = true }
            .invoke(WatchedRepository) as StoredWatchedPayload

    @Test
    fun beta29sWatchedFileKeepsItsLastPushTimeThroughTheOwner() =
        ReleasedFileOwnerLoad.loadThroughOwner(Beta29Files.progress, Beta29Files.watched) {
            assertEquals(listOf("tt9"), WatchStateOwner.view.value.watched.items.map { it.id })
            assertEquals(5L, watchedHeld().lastSuccessfulPushEpochMs)
        }

    @Test
    fun beta29sTrackerConnectedWatchedFileLoadsThroughTheOwnerWithItsProviderData() =
        ReleasedFileOwnerLoad.loadThroughOwner(null, Beta29Files.watchedTracker) {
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
}
