package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.LoadDecision
import com.nuvio.app.features.watchstate.rules.LoadOutcome
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every file a released build wrote reads Unstamped and is adopted (L4): no released build ever wrote a stamp.
 * A guard for any later change to how a file's owner is read, so beta.29's files keep loading as they do today.
 * The files are [Beta29Files]; ReleasedFileOwnerLoadTest (JVM) loads the same files through the real owner.
 */
class ReleasedFileAdoptsTest {
    private val slot = 7
    private val ref = ProfileRef(AccountKey.Account("u-released"), slot, Incarnation.Server("p-released"))

    private fun <T> withProgressFile(raw: String, block: () -> T): T {
        WatchProgressStorage.saveKey(watchProgressPayloadKey(slot), raw)
        return try { block() } finally { WatchProgressStorage.removeKey(watchProgressPayloadKey(slot)) }
    }

    private fun <T> withWatchedFile(raw: String, block: () -> T): T {
        WatchedStorage.saveKey(watchedPayloadKey(slot), raw)
        return try { block() } finally { WatchedStorage.removeKey(watchedPayloadKey(slot)) }
    }

    @Test
    fun beta29sProgressFileIsUnstampedAndAdoptedWithItsRows() = withProgressFile(Beta29Files.progress) {
        val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
        assertEquals(FileFound.Unstamped, read.found)
        assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
        assertEquals(listOf("tt1:1:2"), (read.decoded as StoredWatchProgressPayload).entries.map { it.videoId })
    }

    @Test
    fun beta29sWatchedFileIsUnstampedAndAdoptedWithItsRows() = withWatchedFile(Beta29Files.watched) {
        val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
        assertEquals(FileFound.Unstamped, read.found)
        assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
        assertEquals(listOf("tt9"), (read.decoded as StoredWatchedPayload).items.map { it.id })
    }

    @Test
    fun beta29sTrackerConnectedWatchedFileIsUnstampedAndAdoptedWithItsProviderRows() = withWatchedFile(Beta29Files.watchedTracker) {
        val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
        assertEquals(FileFound.Unstamped, read.found)
        assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
        val payload = read.decoded as StoredWatchedPayload
        assertEquals(listOf("tt9"), payload.items.map { it.id })
        assertEquals(setOf("series:tt5"), payload.fullyWatchedSeriesKeys)
        val provider = payload.providerPayloads.getValue("mdblist")
        val entries = provider.itemGroups.single().entries
        assertEquals(listOf("tt5:1:1", "tt5:1:2"), entries.map { it.videoId })
        assertEquals(listOf(null, "mdblist:show-5:1:2"), entries.map { it.trackingEpisodeKey })
        assertEquals(setOf("series:tt5"), provider.fullyWatchedSeriesKeys)
        assertEquals(mapOf(1 to listOf(1, 2)), provider.extraWatchedKeyGroups.single().seasons)
        assertEquals(setOf("series:tt5:1:2"), provider.dirtyWatchedKeys)
    }

    @Test
    fun beta29sEmptyFilesAreUnstampedAndAdoptedEmpty() {
        withProgressFile(Beta29Files.progressEmpty) {
            val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(emptyList(), (read.decoded as StoredWatchProgressPayload).entries)
        }
        withWatchedFile(Beta29Files.watchedEmpty) {
            val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(emptyList(), (read.decoded as StoredWatchedPayload).items)
        }
    }

    /**
     * An unknown top-level field: the tip's codecs (and beta.29's) set `ignoreUnknownKeys = true`, so the
     * file decodes with its rows and the field is dropped; the classifier reads only `owner`, so it is
     * Unstamped and adopted, exactly as at the tip.
     */
    @Test
    fun anUnknownTopLevelFieldIsIgnoredAsAtTheTip() {
        withProgressFile(Beta29Files.progressWithUnknownField) {
            val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(listOf("tt1:1:2"), (read.decoded as StoredWatchProgressPayload).entries.map { it.videoId })
        }
        withWatchedFile(Beta29Files.watchedWithUnknownField) {
            val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(listOf("tt9"), (read.decoded as StoredWatchedPayload).items.map { it.id })
        }
    }

    /** As at the tip: text that is not JSON reads as an empty, unstamped payload in both stores. */
    @Test
    fun aFileThatIsNotJsonReadsAsAtTheTip() {
        withProgressFile("not json {") {
            val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(emptyList(), (read.decoded as StoredWatchProgressPayload).entries)
        }
        withWatchedFile("not json {") {
            val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(emptyList(), (read.decoded as StoredWatchedPayload).items)
        }
    }
}
