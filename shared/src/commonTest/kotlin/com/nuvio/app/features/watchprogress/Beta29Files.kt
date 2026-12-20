package com.nuvio.app.features.watchprogress

/**
 * beta.29's live files, the one copy ReleasedFileAdoptsTest (every platform, the store's classifier) and
 * ReleasedFileOwnerLoadTest (JVM, the real owner load) both read.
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
internal object Beta29Files {
    val progress =
        """{"entries":[{"contentType":"series","parentMetaId":"tt1","parentMetaType":"series","videoId":"tt1:1:2","title":"Show",""" +
            """"logo":null,"poster":null,"background":null,"seasonNumber":1,"episodeNumber":2,"episodeTitle":null,"episodeThumbnail":null,""" +
            """"lastPositionMs":60000,"durationMs":1200000,"lastUpdatedEpochMs":1700000000000,"providerName":null,"providerAddonId":null,""" +
            """"lastStreamTitle":null,"lastStreamSubtitle":null,"pauseDescription":null,"lastSourceUrl":null,"isCompleted":false,""" +
            """"progressPercent":null,"source":"local","trackingProviderId":null,"trackingProviderItemId":null,"trackingSourceUrl":null,""" +
            """"progressKey":null,"excludedNextUpSeasons":[],"trackingEpisodeKey":null,"excludedNextUpEpisodeKeys":[]}],""" +
            """"lastSuccessfulPushEpochMs":0,"deltaCursorEventId":0,"deltaInitialized":false,"dirtyProgressKeys":[]}"""

    /**
     * beta.29's progress file of an MDBList-connected profile: one row as `MdbListProgressProjection.entry` builds it at the
     * tag (mdblist/MdbListProgressProjection.kt; source "mdblist_playback", provider "mdblist", item id "mdblist:<id>", the
     * provider's episode key, dropped seasons), plus a partial-season drop in `excludedNextUpEpisodeKeys`. Every tracker
     * field is non-null or non-empty; the top level is the same five fields as [progress].
     */
    val progressTracker =
        """{"entries":[{"contentType":"series","parentMetaId":"tt5","parentMetaType":"series","videoId":"tt5:1:2","title":"Show",""" +
            """"logo":null,"poster":null,"background":null,"seasonNumber":1,"episodeNumber":2,"episodeTitle":"Two","episodeThumbnail":null,""" +
            """"lastPositionMs":675000,"durationMs":2700000,"lastUpdatedEpochMs":1700000002000,"providerName":null,"providerAddonId":null,""" +
            """"lastStreamTitle":null,"lastStreamSubtitle":null,"pauseDescription":null,"lastSourceUrl":null,"isCompleted":false,""" +
            """"progressPercent":25.0,"source":"mdblist_playback","trackingProviderId":"mdblist","trackingProviderItemId":"mdblist:5",""" +
            """"trackingSourceUrl":"https://mdblist.com/show/5","progressKey":null,"excludedNextUpSeasons":[3],"trackingEpisodeKey":"mdblist:show-5:1:2",""" +
            """"excludedNextUpEpisodeKeys":["2:4"]}],"lastSuccessfulPushEpochMs":7,"deltaCursorEventId":0,"deltaInitialized":false,""" +
            """"dirtyProgressKeys":[]}"""

    /** [progressTracker]'s `trackingSourceUrl`. */
    const val PROGRESS_TRACKER_SOURCE = "https://mdblist.com/show/5"

    /** beta.29's progress file with no rows: `encodePayload(emptyList(), 0, 0, false)`. */
    val progressEmpty =
        """{"entries":[],"lastSuccessfulPushEpochMs":0,"deltaCursorEventId":0,"deltaInitialized":false,"dirtyProgressKeys":[]}"""

    /** beta.29's watched file with every field at its default (`encodeDefaults = false`). */
    val watchedEmpty = "{}"

    /**
     * Dirty keys are in `watchedKey`'s form (`type:id:season:episode`, -1 for none; watching/domain/WatchingPolicies.kt at
     * the tag), and a load keeps only the keys of rows it holds.
     * beta.29's watched file of a tracker-connected profile, as its `persist()` (watched/WatchedRepository.kt at the
     * tag) builds it: per provider (`TrackingProviderId.storageId`, tracking/TrackingProvider.kt) a
     * `StoredProviderWatchedPayload` with `itemGroups` (compactProviderWatchedItems; a group of two entries, one with
     * `trackingEpisodeKey`), `fullyWatchedSeriesKeys`, `extraWatchedKeyGroups` (compactExtraWatchedKeys; `seasons` is a
     * map, so its keys are JSON strings) and `dirtyWatchedKeys`; `items` and `extraWatchedKeys` are never set there, so
     * they are defaults and left out. Top level: `fullyWatchedSeriesKeys` is set; `expandedSiblingKeys` is never set by
     * beta.29's persist, so it is always the default and never written. Field order is the declaration order.
     */
    val watchedTracker =
        """{"items":[{"id":"tt9","type":"movie","name":"Movie","markedAtEpochMs":1700000000000}],""" +
            """"fullyWatchedSeriesKeys":["series:tt5"],"lastSuccessfulPushEpochMs":5,"deltaCursorEventId":42,"deltaInitialized":true,""" +
            """"dirtyWatchedKeys":["movie:tt9:-1:-1"],"providerPayloads":{"mdblist":{"itemGroups":[{"id":"tt5","type":"series","name":"Show",""" +
            """"trackingProviderId":"mdblist","trackingProviderItemId":"5","entries":[""" +
            """{"season":1,"episode":1,"videoId":"tt5:1:1","markedAtEpochMs":1700000000000},""" +
            """{"season":1,"episode":2,"videoId":"tt5:1:2","markedAtEpochMs":1700000001000,"trackingEpisodeKey":"mdblist:show-5:1:2"}]}],""" +
            """"fullyWatchedSeriesKeys":["series:tt5"],"extraWatchedKeyGroups":[{"type":"series","ids":["tt7"],"seasons":{"1":[1,2]}}],""" +
            """"dirtyWatchedKeys":["series:tt5:1:2"]}}}"""

    /** A top-level field no build here knows, as an older or newer build might leave. */
    val progressWithUnknownField = progress.dropLast(1) + ""","writtenByAFutureBuild":{"x":1}}"""

    val watched =
        """{"items":[{"id":"tt9","type":"movie","name":"Movie","markedAtEpochMs":1700000000000}],"lastSuccessfulPushEpochMs":5}"""

    /** [watched] with a top-level field no build here knows, as an older or newer build might leave. */
    val watchedWithUnknownField = watched.dropLast(1) + ""","writtenByAFutureBuild":[1,2]}"""
}
