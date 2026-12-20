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
 *
 * The fixtures are literal JSON text, written by hand from the types and codecs at tag
 * `tvos-v0.3.0-beta.29` (2801c8e6a8), never encoded from today's types:
 * - progress: `StoredWatchProgressPayload` (watchprogress/WatchProgressRules.kt) and `WatchProgressEntry`
 *   (watchprogress/WatchProgressModels.kt, field order and defaults; `source` default "local"), encoded by
 *   `WatchProgressCodec` with `encodeDefaults = true`, so every field is present and there is no `owner`.
 * - watched: `StoredWatchedPayload` (watched/StoredWatchedPayload.kt) and `WatchedItem`
 *   (watched/WatchedModels.kt), encoded by WatchedRepository's `Json` with `encodeDefaults = false`, so
 *   only non-default fields appear; the empty payload is `{}`. The tracker-connected fixture adds
 *   `StoredProviderWatchedPayload` and its groups (watched/StoredWatchedPayload.kt).
 * beta.29's progress payload has no tracker-specific top-level field (entries, lastSuccessfulPushEpochMs,
 * deltaCursorEventId, deltaInitialized, dirtyProgressKeys); its tracker fields are per entry and present in the fixture.
 * Paths are under shared/src/commonMain/kotlin/com/nuvio/app/features/.
 */
class ReleasedFileAdoptsTest {
    private val slot = 7
    private val ref = ProfileRef(AccountKey.Account("u-released"), slot, Incarnation.Server("p-released"))

    private val beta29Progress =
        """{"entries":[{"contentType":"series","parentMetaId":"tt1","parentMetaType":"series","videoId":"tt1:1:2","title":"Show",""" +
            """"logo":null,"poster":null,"background":null,"seasonNumber":1,"episodeNumber":2,"episodeTitle":null,"episodeThumbnail":null,""" +
            """"lastPositionMs":60000,"durationMs":1200000,"lastUpdatedEpochMs":1700000000000,"providerName":null,"providerAddonId":null,""" +
            """"lastStreamTitle":null,"lastStreamSubtitle":null,"pauseDescription":null,"lastSourceUrl":null,"isCompleted":false,""" +
            """"progressPercent":null,"source":"local","trackingProviderId":null,"trackingProviderItemId":null,"trackingSourceUrl":null,""" +
            """"progressKey":null,"excludedNextUpSeasons":[],"trackingEpisodeKey":null,"excludedNextUpEpisodeKeys":[]}],""" +
            """"lastSuccessfulPushEpochMs":0,"deltaCursorEventId":0,"deltaInitialized":false,"dirtyProgressKeys":[]}"""

    /** beta.29's progress file with no rows: `encodePayload(emptyList(), 0, 0, false)`. */
    private val beta29ProgressEmpty =
        """{"entries":[],"lastSuccessfulPushEpochMs":0,"deltaCursorEventId":0,"deltaInitialized":false,"dirtyProgressKeys":[]}"""

    /** beta.29's watched file with every field at its default (`encodeDefaults = false`). */
    private val beta29WatchedEmpty = "{}"

    /**
     * beta.29's watched file of a tracker-connected profile, as its `persist()` (watched/WatchedRepository.kt at the
     * tag) builds it: per provider (`TrackingProviderId.storageId`, tracking/TrackingProvider.kt) a
     * `StoredProviderWatchedPayload` with `itemGroups` (compactProviderWatchedItems; a group of two entries, one with
     * `trackingEpisodeKey`), `fullyWatchedSeriesKeys`, `extraWatchedKeyGroups` (compactExtraWatchedKeys; `seasons` is a
     * map, so its keys are JSON strings) and `dirtyWatchedKeys`; `items` and `extraWatchedKeys` are never set there, so
     * they are defaults and left out. Top level: `fullyWatchedSeriesKeys` is set; `expandedSiblingKeys` is never set by
     * beta.29's persist, so it is always the default and never written. Field order is the declaration order.
     */
    private val beta29WatchedTracker =
        """{"items":[{"id":"tt9","type":"movie","name":"Movie","markedAtEpochMs":1700000000000}],""" +
            """"fullyWatchedSeriesKeys":["series:tt5"],"lastSuccessfulPushEpochMs":5,"deltaCursorEventId":42,"deltaInitialized":true,""" +
            """"dirtyWatchedKeys":["movie:tt9"],"providerPayloads":{"mdblist":{"itemGroups":[{"id":"tt5","type":"series","name":"Show",""" +
            """"trackingProviderId":"mdblist","trackingProviderItemId":"5","entries":[""" +
            """{"season":1,"episode":1,"videoId":"tt5:1:1","markedAtEpochMs":1700000000000},""" +
            """{"season":1,"episode":2,"videoId":"tt5:1:2","markedAtEpochMs":1700000001000,"trackingEpisodeKey":"mdblist:show-5:1:2"}]}],""" +
            """"fullyWatchedSeriesKeys":["series:tt5"],"extraWatchedKeyGroups":[{"type":"series","ids":["tt7"],"seasons":{"1":[1,2]}}],""" +
            """"dirtyWatchedKeys":["series:tt5:1:2"]}}}"""

    /** A top-level field no build here knows, as an older or newer build might leave. */
    private val progressWithUnknownField = beta29Progress.dropLast(1) + ""","writtenByAFutureBuild":{"x":1}}"""

    private val beta29Watched =
        """{"items":[{"id":"tt9","type":"movie","name":"Movie","markedAtEpochMs":1700000000000}],"lastSuccessfulPushEpochMs":5}"""

    private fun <T> withProgressFile(raw: String, block: () -> T): T {
        WatchProgressStorage.saveKey(watchProgressPayloadKey(slot), raw)
        return try { block() } finally { WatchProgressStorage.removeKey(watchProgressPayloadKey(slot)) }
    }

    private fun <T> withWatchedFile(raw: String, block: () -> T): T {
        WatchedStorage.saveKey(watchedPayloadKey(slot), raw)
        return try { block() } finally { WatchedStorage.removeKey(watchedPayloadKey(slot)) }
    }

    @Test
    fun beta29sProgressFileIsUnstampedAndAdoptedWithItsRows() = withProgressFile(beta29Progress) {
        val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
        assertEquals(FileFound.Unstamped, read.found)
        assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
        assertEquals(listOf("tt1:1:2"), (read.decoded as StoredWatchProgressPayload).entries.map { it.videoId })
    }

    @Test
    fun beta29sWatchedFileIsUnstampedAndAdoptedWithItsRows() = withWatchedFile(beta29Watched) {
        val read = WatchedRepository.ownedWatchedStore.readSlot(slot)
        assertEquals(FileFound.Unstamped, read.found)
        assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
        assertEquals(listOf("tt9"), (read.decoded as StoredWatchedPayload).items.map { it.id })
    }

    @Test
    fun beta29sTrackerConnectedWatchedFileIsUnstampedAndAdoptedWithItsProviderRows() = withWatchedFile(beta29WatchedTracker) {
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
        withProgressFile(beta29ProgressEmpty) {
            val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(emptyList(), (read.decoded as StoredWatchProgressPayload).entries)
        }
        withWatchedFile(beta29WatchedEmpty) {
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
        withProgressFile(progressWithUnknownField) {
            val read = WatchProgressRepository.ownedProgressStore.readSlot(slot)
            assertEquals(FileFound.Unstamped, read.found)
            assertEquals(LoadOutcome.Adopt, LoadDecision.decide(read.found, ref))
            assertEquals(listOf("tt1:1:2"), (read.decoded as StoredWatchProgressPayload).entries.map { it.videoId })
        }
        withWatchedFile(beta29Watched.dropLast(1) + ""","writtenByAFutureBuild":[1,2]}""") {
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
