package com.nuvio.app.features.watched

import com.nuvio.app.core.media.isEpisodicType
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.LoadTicket
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.PullJobEnd
import com.nuvio.app.features.watchstate.WatchedAdmission
import com.nuvio.app.features.watchstate.TicketApply
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.rules.NextUpBinding
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchstate.OwnedStore
import com.nuvio.app.features.watchstate.OwnerGuard
import com.nuvio.app.features.watchstate.OwnerPersistQueue
import com.nuvio.app.features.watchstate.OwnerTxn
import com.nuvio.app.features.watchstate.PersistQueueControl
import com.nuvio.app.features.watchstate.PersistWriter
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SlotRead
import com.nuvio.app.features.watchstate.StagedLoad
import com.nuvio.app.features.watchstate.StagedWrite
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.FileStamp
import com.nuvio.app.features.watchstate.rules.LoadOutcome
import com.nuvio.app.features.watchprogress.QuarantineCopy
import com.nuvio.app.features.watchprogress.WatchedQuarantine
import com.nuvio.app.features.watchprogress.toFileStamp
import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.tracking.effectiveWatchProgressSource
import com.nuvio.app.features.tracking.providerId
import com.nuvio.app.features.watchprogress.ContinueWatchingNextUp
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watching.sync.SupabaseWatchedSyncAdapter
import com.nuvio.app.features.watching.sync.TraktPullUnavailable
import com.nuvio.app.features.watching.sync.WatchedDeltaEvent
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration

enum class WatchedTrackerHistorySync {
    Mirror,
    Skip,
}

/** Fork shim: composeApp's WatchedRepositoryTest still refers to the Trakt-era enum name. */
typealias WatchedTraktHistorySync = WatchedTrackerHistorySync

data class WatchedPushOutcome(
    val nuvioSyncSucceeded: Boolean = false,
    val succeededTrackerProviderIds: Set<TrackingProviderId> = emptySet(),
)

fun shouldMirrorWatchedMarkToTrackers(
    sync: WatchedTrackerHistorySync,
    hasConnectedTracker: Boolean,
): Boolean = sync == WatchedTrackerHistorySync.Mirror && hasConnectedTracker

/** Fork shim over [shouldMirrorWatchedMarkToTrackers] — composeApp's WatchedRepositoryTest. */
fun shouldMirrorWatchedMarkToTraktHistory(
    sync: WatchedTraktHistorySync,
    isTraktAuthenticated: Boolean,
): Boolean = shouldMirrorWatchedMarkToTrackers(
    sync = sync,
    hasConnectedTracker = isTraktAuthenticated,
)

// Fork: public (upstream: internal) — composeApp tests consume these cross-module.
data class WatchedSourceOperation(
    val source: WatchProgressSource,
    val generation: Long,
)

fun isWatchedSourceOperationCurrent(
    operation: WatchedSourceOperation,
    activeSource: WatchProgressSource,
    activeGeneration: Long,
): Boolean = operation.source == activeSource && operation.generation == activeGeneration

/**
 * Review r1 (mark as watched): the profile and watched source a deferred write was started
 * for. A write whose token no longer matches [WatchedRepository.scopeToken] must be dropped: the
 * profile or the tracker source changed while a meta fetch was pending.
 */
data class WatchedScopeToken(
    val profileId: Int,
    val profileGeneration: Long,
    val source: WatchProgressSource,
    val sourceGeneration: Long,
)

fun watchedItemsForSource(
    source: WatchProgressSource,
    nuvioItems: Collection<WatchedItem>,
    providerItems: Map<TrackingProviderId, Collection<WatchedItem>>,
): Collection<WatchedItem> = source.providerId
    ?.let { providerId -> providerItems[providerId].orEmpty() }
    ?: nuvioItems

/** Fork shim over the provider-map overload — composeApp's WatchedRepositoryTest. */
fun watchedItemsForSource(
    source: WatchProgressSource,
    nuvioItems: Collection<WatchedItem>,
    traktItems: Collection<WatchedItem>,
): Collection<WatchedItem> = watchedItemsForSource(
    source = source,
    nuvioItems = nuvioItems,
    providerItems = mapOf(TrackingProviderId.TRAKT to traktItems),
)

/**
 * Fork shim: upstream deleted this in eb2d5d3a (all sources persist now), but composeApp's
 * WatchedRepositoryTest still calls it cross-module. No internal call sites remain.
 */
fun shouldPersistWatchedSource(source: WatchProgressSource): Boolean =
    source.providerId == null

fun shouldAcknowledgeNuvioWatchedPush(
    source: WatchProgressSource,
    outcome: WatchedPushOutcome,
): Boolean = source.providerId == null && outcome.nuvioSyncSucceeded

/**
 * Upstream names this `replaceWatchedItemsForSource`; the fork keeps that name for the Trakt-shaped
 * shim below (composeApp's WatchedRepositoryTest calls it), and the two would collide after JVM
 * erasure — both take three `Map`s. A distinct Kotlin name avoids relying on `@JvmName`.
 */
fun replaceWatchedItemsForProviderSource(
    source: WatchProgressSource,
    nuvioItems: MutableMap<String, WatchedItem>,
    providerItems: MutableMap<TrackingProviderId, MutableMap<String, WatchedItem>>,
    replacement: Map<String, WatchedItem>,
) {
    val target = source.providerId
        ?.let { providerId -> providerItems.getOrPut(providerId, ::mutableMapOf) }
        ?: nuvioItems
    target.clear()
    target.putAll(replacement)
}

/** Fork shim over [replaceWatchedItemsForProviderSource] — composeApp's WatchedRepositoryTest. */
fun replaceWatchedItemsForSource(
    source: WatchProgressSource,
    nuvioItems: MutableMap<String, WatchedItem>,
    traktItems: MutableMap<String, WatchedItem>,
    replacement: Map<String, WatchedItem>,
) = replaceWatchedItemsForProviderSource(
    source = source,
    nuvioItems = nuvioItems,
    providerItems = mutableMapOf(TrackingProviderId.TRAKT to traktItems),
    replacement = replacement,
)

internal suspend fun <T> watchedProviderRefreshOrNull(
    refresh: suspend () -> T,
    onFailure: (Throwable) -> Unit,
): T? = try {
    refresh()
} catch (error: CancellationException) {
    throw error
} catch (error: Throwable) {
    onFailure(error)
    null
}

internal fun extraWatchedKeysChanged(
    previous: Set<String>?,
    current: Set<String>,
): Boolean = previous.orEmpty() != current

private const val maxRestorableWatchedPayloadChars = 4 * 1024 * 1024

internal fun shouldRestoreWatchedPayload(payloadLength: Int): Boolean =
    payloadLength <= maxRestorableWatchedPayloadChars

/**
 * Content ids whose dismissed Continue Watching "next up" keys a mark-watched call restores:
 * every episode item's series id, deduplicated, in first-seen order (upstream 6fefbcdab).
 * Movies never dismiss a next-up entry, so they are ignored.
 */
internal fun dismissedNextUpContentIdsToRestore(items: Collection<WatchedItem>): List<String> =
    items.filter { it.isEpisode }.map { it.id }.distinct()

object WatchedRepository {
    private data class WatchedRefreshOperation(
        val profileId: Int,
        val profileGeneration: Long,
        val sourceOperation: WatchedSourceOperation,
    )

    private const val watchedItemsPageSize = 900
    private const val watchedItemsDeltaPageSize = 900
    private const val watchedDeltaOperationUpsert = "upsert"
    private const val watchedDeltaOperationDelete = "delete"

    private val accountScopeLock = SynchronizedObject()
    private var accountScopeJob: Job = SupervisorJob()
    private var accountScope = CoroutineScope(accountScopeJob + Dispatchers.Default + uncaughtCoroutineLogger("WatchedRepository"))
    private val log = Logger.withTag("WatchedRepository")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val _uiState = MutableStateFlow(WatchedUiState())
    val uiState: StateFlow<WatchedUiState> = _uiState.asStateFlow()
    private val _fullyWatchedSeriesKeys = MutableStateFlow<Set<String>>(emptySet())
    val fullyWatchedSeriesKeys: StateFlow<Set<String>> = _fullyWatchedSeriesKeys.asStateFlow()

    private var hasLoaded = false
    private var currentProfileId: Int = 1

    /** Ownership spec 2.14 (O1a interim): the slot whose watched state is loaded; the progress cascade checks it. */
    internal val loadedProfileId: Int get() = currentProfileId
    private var profileGeneration: Long = 0L
    private var activeSource: WatchProgressSource = WatchProgressSource.NUVIO_SYNC
    private var sourceGeneration: Long = 0L

    /** The profile and source every watched write goes to right now (see [WatchedScopeToken]). */
    fun scopeToken(): WatchedScopeToken = WatchedScopeToken(
        profileId = currentProfileId,
        profileGeneration = profileGeneration,
        source = activeSource,
        sourceGeneration = sourceGeneration,
    )
    private val itemsStore = WatchedItemsStore()
    private var nuvioFullyWatchedSeriesKeys: Set<String> = emptySet()
    private var providerFullyWatchedSeriesKeys: MutableMap<TrackingProviderId, Set<String>> = mutableMapOf()

    /** Alternate-id watched keys reported by the active provider; persisted compacted since eb2d5d3a/3acbe6f2. */
    private val providerExtraWatchedKeys = mutableMapOf<TrackingProviderId, Set<String>>()
    private var nuvioHasLoaded: Boolean = false
    private var loadedProviders: MutableSet<TrackingProviderId> = mutableSetOf()
    private var nuvioHasLoadedRemote: Boolean = false
    private var providersLoadedFromRemote: MutableSet<TrackingProviderId> = mutableSetOf()
    private var lastSuccessfulPushEpochMs: Long = 0L
    private var deltaCursorEventId: Long = 0L
    private var deltaInitialized: Boolean = false
    internal var syncAdapter: WatchedSyncAdapter = SupabaseWatchedSyncAdapter
    private var extraKeysObserverJob: Job? = null

    /** O1b D4: the (load seq, source generation) the running observer is bound to (barrier mode). */
    private var observerBinding: Pair<Long, Long>? = null

    /** The connected watched adapters the observer resolves its provider from (tests replace it). */
    internal var watchedAdapters: () -> List<TrackingWatchedProvider> = { TrackingProviderRegistry.connectedWatchedProviders() }

    /** The provider a barrier-mode pull of a provider source reads (tests replace it). */
    internal var watchedProviderFor: (TrackingProviderId) -> TrackingWatchedProvider? = { TrackingProviderRegistry.watchedProvider(it) }

    fun ensureLoaded() {
        // O1b D5: never under a section's commit lock; an action loads these inputs before its section.
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth > 0) return
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        // O1b D3 (as WPR:730): in barrier mode only the owner's load step loads; the observer is W4's.
        if (IdentityGate.barrierMode) return
        if (!hasLoaded) {
            loadFromDisk(ProfileRepository.activeProfileId)
            activateEffectiveSource(
                effectiveWatchedSource(
                    requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                    connectedProviderIds = connectedWatchedProviderIds(),
                ),
            )
        }
        startExtraKeysObserverIfNeeded()
    }

    fun onProfileChanged(profileId: Int) {
        // O1b D3: the fan-out's `watched` step does nothing in barrier mode; the owner's load step loads.
        if (IdentityGate.barrierMode) return
        if (profileId == currentProfileId && hasLoaded) return
        loadFromDisk(profileId)
    }

    fun clearLocalState() {
        val previousAccountJob = synchronized(accountScopeLock) {
            accountScopeJob.also {
                accountScopeJob = SupervisorJob()
                accountScope = CoroutineScope(accountScopeJob + Dispatchers.Default + uncaughtCoroutineLogger("WatchedRepository"))
            }
        }
        previousAccountJob.cancel()
        stopExtraKeysObserver()
        // O1b D3: in barrier mode the memory is the owner's to clear (its clear step, run by the
        // progress store's wipe before this one); only the old account's scope is cancelled here, so a
        // send captured before the wipe runs nothing. The legacy flows stay dark.
        if (IdentityGate.barrierMode) return
        hasLoaded = false
        currentProfileId = 1
        profileGeneration += 1L
        activeSource = WatchProgressSource.NUVIO_SYNC
        sourceGeneration += 1L
        itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            nuvioItems.clear()
            providerItems.clear()
            dirtyNuvioKeys.clear()
            dirtyProviderKeys.clear()
        }
        nuvioFullyWatchedSeriesKeys = emptySet()
        providerFullyWatchedSeriesKeys.clear()
        providerExtraWatchedKeys.clear()
        nuvioHasLoaded = false
        loadedProviders.clear()
        nuvioHasLoadedRemote = false
        providersLoadedFromRemote.clear()
        lastSuccessfulPushEpochMs = 0L
        deltaCursorEventId = 0L
        deltaInitialized = false
        _fullyWatchedSeriesKeys.value = emptySet()
        _uiState.value = WatchedUiState()
    }

    private fun loadFromDisk(profileId: Int) {
        // O1b D3: unreachable in barrier mode (only the owner's readSlot and stage read the file); a
        // backstop, refused whatever is loaded (no load is of slot -1).
        if (watchedRefused("loadFromDisk", slot = -1)) return
        // Fork: a profile switch lands here without routing through activateEffectiveSource,
        // so stop the observer explicitly — otherwise it stays pinned to the previous
        // currentProfileId until some later source activation happens to cancel it.
        resetMemory(profileId, WatchProgressSource.NUVIO_SYNC, loaded = true)
        val payload = WatchedStorage.loadPayload(profileId).orEmpty().trim()
        val storedPayload = if (payload.isEmpty()) {
            StoredWatchedPayload()
        } else {
            decodeWatchedPayload(payload) ?: StoredWatchedPayload().also { WatchedStorage.savePayload(profileId, "") }
        }
        fillMemory(restoreWatchedMemory(storedPayload))
        publish()
    }

    /** The tip's decode: null past the restore bound; an undecodable payload reads as empty. */
    private fun decodeWatchedPayload(payload: String): StoredWatchedPayload? =
        if (shouldRestoreWatchedPayload(payload.length)) {
            runCatching { json.decodeFromString<StoredWatchedPayload>(payload) }.getOrDefault(StoredWatchedPayload())
        } else {
            null
        }

    /** The memory a stored payload restores; built outside every lock (the legacy load and the owner's stage). */
    private class WatchedMemory(
        val nuvioItems: Map<String, WatchedItem>,
        val dirtyNuvioKeys: Set<String>,
        val providerItems: Map<TrackingProviderId, Map<String, WatchedItem>>,
        val dirtyProviderKeys: Map<TrackingProviderId, Set<String>>,
        val nuvioFullyWatchedSeriesKeys: Set<String>,
        val providerFullyWatchedSeriesKeys: Map<TrackingProviderId, Set<String>>,
        val providerExtraWatchedKeys: Map<TrackingProviderId, Set<String>>,
        val lastSuccessfulPushEpochMs: Long,
        val deltaCursorEventId: Long,
        val deltaInitialized: Boolean,
    )

    private fun restoreWatchedMemory(storedPayload: StoredWatchedPayload): WatchedMemory {
        val restoredItems = storedPayload.items
            .map(WatchedItem::normalizedMarkedAt)
            .associateBy { watchedItemKey(it.type, it.id, it.season, it.episode) }
        val restoredProviderPayloads = storedPayload.providerPayloads.mapNotNull { (storageId, providerPayload) ->
            TrackingProviderId.fromStorage(storageId)?.let { providerId -> providerId to providerPayload }
        }.toMap()
        val providerItems = restoredProviderPayloads.mapValues { (_, providerPayload) ->
            (providerPayload.items + expandProviderWatchedItems(providerPayload.itemGroups))
                .map(WatchedItem::normalizedMarkedAt)
                .associateBy { watchedItemKey(it.type, it.id, it.season, it.episode) }
        }
        return WatchedMemory(
            nuvioItems = restoredItems,
            dirtyNuvioKeys = storedPayload.dirtyWatchedKeys.filterTo(mutableSetOf()) { key -> key in restoredItems },
            providerItems = providerItems,
            dirtyProviderKeys = restoredProviderPayloads.mapValues { (providerId, providerPayload) ->
                providerPayload.dirtyWatchedKeys.filterTo(mutableSetOf()) { key -> key in providerItems.getValue(providerId) }
            },
            nuvioFullyWatchedSeriesKeys = storedPayload.fullyWatchedSeriesKeys,
            providerFullyWatchedSeriesKeys = restoredProviderPayloads.mapValues { (_, providerPayload) -> providerPayload.fullyWatchedSeriesKeys },
            providerExtraWatchedKeys = restoredProviderPayloads.mapValues { (_, providerPayload) ->
                providerPayload.extraWatchedKeys + expandExtraWatchedKeys(providerPayload.extraWatchedKeyGroups)
            },
            lastSuccessfulPushEpochMs = storedPayload.lastSuccessfulPushEpochMs,
            deltaCursorEventId = storedPayload.deltaCursorEventId,
            deltaInitialized = storedPayload.deltaInitialized,
        )
    }

    /** The tip's load resets, before the file is read: observer stopped, generations bumped, memory empty. */
    private fun resetMemory(profileId: Int, source: WatchProgressSource, loaded: Boolean) {
        stopExtraKeysObserver()
        currentProfileId = profileId
        profileGeneration += 1L
        activeSource = source
        sourceGeneration += 1L
        hasLoaded = loaded
        itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            nuvioItems.clear()
            providerItems.clear()
            dirtyNuvioKeys.clear()
            dirtyProviderKeys.clear()
        }
        nuvioFullyWatchedSeriesKeys = emptySet()
        providerFullyWatchedSeriesKeys.clear()
        providerExtraWatchedKeys.clear()
        nuvioHasLoaded = loaded
        loadedProviders.clear()
        nuvioHasLoadedRemote = false
        providersLoadedFromRemote.clear()
    }

    /** Fills the memory [resetMemory] emptied (memory writes only; the items lock is a leaf). */
    private fun fillMemory(memory: WatchedMemory) {
        itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            nuvioItems.putAll(memory.nuvioItems)
            dirtyNuvioKeys += memory.dirtyNuvioKeys
            memory.providerItems.forEach { (providerId, items) -> providerItems[providerId] = items.toMutableMap() }
            memory.dirtyProviderKeys.forEach { (providerId, keys) -> dirtyProviderKeys[providerId] = keys.toMutableSet() }
        }
        nuvioFullyWatchedSeriesKeys = memory.nuvioFullyWatchedSeriesKeys
        providerFullyWatchedSeriesKeys.putAll(memory.providerFullyWatchedSeriesKeys)
        providerExtraWatchedKeys.putAll(memory.providerExtraWatchedKeys)
        loadedProviders += memory.providerItems.keys
        lastSuccessfulPushEpochMs = memory.lastSuccessfulPushEpochMs
        deltaCursorEventId = memory.deltaCursorEventId
        deltaInitialized = memory.deltaInitialized
    }

    internal fun activateSource(source: WatchProgressSource): WatchProgressSource {
        // O1b D3: barrier mode never loads here; against a store the owner has not loaded it touches nothing.
        if (watchedRefused("activateSource")) return activeSource
        if (IdentityGate.barrierMode) return activeSource.also { WatchStateOwner.loadedSeq()?.let { activateSourceFor(it, source) } }
        if (!hasLoaded) {
            loadFromDisk(ProfileRepository.activeProfileId)
        }
        return activateEffectiveSource(source)
    }

    /**
     * O1b D4: the activation bound to load [seq] (WPSC's watched pair, as the progress store's). An
     * admitted change bumps the watched source generation and restarts the observer after the
     * outermost unlock, waiting for `Open`. True when it changed the source.
     */
    internal fun activateSourceFor(seq: Long, source: WatchProgressSource): Boolean =
        (WatchStateOwner.section(Binding.Load(seq), "watched.activateSource") { txn ->
            if (activeSource == source) return@section false
            stopExtraKeysObserver()
            activeSource = source
            sourceGeneration += 1L
            val generation = WatchStateOwner.bumpSourceGenerationLocked("watched.activateSource", OwnedStoreId.Watched)
            publishLocked(txn)
            val scope = accountScopeSnapshot()
            txn.afterUnlock { startBoundObserver(seq, generation, scope) }
            true
        } as? SectionResult.Done)?.value == true

    private fun activateEffectiveSource(source: WatchProgressSource): WatchProgressSource {
        if (activeSource == source) return source
        mutate("watched.activateSource") { txn ->
            stopExtraKeysObserver()
            activeSource = source
            sourceGeneration += 1L
            publishLocked(txn)
        } ?: return activeSource
        startExtraKeysObserverIfNeeded()
        return source
    }

    private fun newRefreshOperation(profileId: Int): WatchedRefreshOperation? {
        if (ProfileRepository.activeProfileId != profileId) return null
        if (!hasLoaded || currentProfileId != profileId) return null
        return WatchedRefreshOperation(
            profileId = profileId,
            profileGeneration = profileGeneration,
            sourceOperation = WatchedSourceOperation(
                source = activeSource,
                generation = sourceGeneration,
            ),
        )
    }

    private fun isActiveOperation(operation: WatchedRefreshOperation): Boolean =
        currentProfileId == operation.profileId &&
            profileGeneration == operation.profileGeneration &&
            ProfileRepository.activeProfileId == operation.profileId &&
            isWatchedSourceOperationCurrent(
                operation = operation.sourceOperation,
                activeSource = activeSource,
                activeGeneration = sourceGeneration,
            )

    suspend fun pullFromServer(profileId: Int) {
        if (watchedRefused("pullFromServer", profileId)) return
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded(profileId)
        TrackingSettingsRepository.ensureLoaded()
        refreshForSource(
            profileId = profileId,
            source = effectiveWatchedSource(
                requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                connectedProviderIds = connectedWatchedProviderIds(),
            ),
            forceSnapshot = false,
        )
    }

    suspend fun forceSnapshotRefreshFromServer(profileId: Int) {
        if (watchedRefused("forceSnapshotRefreshFromServer", profileId)) return
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded(profileId)
        TrackingSettingsRepository.ensureLoaded()
        refreshForSource(
            profileId = profileId,
            source = effectiveWatchedSource(
                requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                connectedProviderIds = connectedWatchedProviderIds(),
            ),
            forceSnapshot = true,
        )
    }

    internal suspend fun refreshForSource(
        profileId: Int,
        source: WatchProgressSource,
        forceSnapshot: Boolean = true,
    ): Boolean {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded(profileId)
        TrackingSettingsRepository.ensureLoaded()
        if (ProfileRepository.activeProfileId != profileId) {
            log.d { "Skipping watched refresh for inactive profile $profileId" }
            return false
        }
        // O1b D3: barrier mode never loads here (W4 tickets the pull; until then it applies in sections).
        if (watchedRefused("refreshForSource", profileId)) return false
        if (IdentityGate.barrierMode) {
            // O1b D4: the source for the loaded load, then the pull by ticket.
            val seq = WatchStateOwner.loadedSeq() ?: return false
            activateSourceFor(seq, source)
            return refreshWatchedFor(seq, forceSnapshot, expected = source)?.outcome == OwedPullJobOutcome.Succeeded
        }
        if (!hasLoaded || currentProfileId != profileId) {
            loadFromDisk(profileId)
        }

        val effectiveSource = activateEffectiveSource(source)
        val operation = newRefreshOperation(profileId) ?: return false
        if (effectiveSource.providerId == null) {
            val authState = AuthRepository.state.value
            if (authState !is AuthState.Authenticated || authState.isAnonymous) {
                // Local watched state is authoritative when this account has no Nuvio upstream.
                return mutate("watched.pullLocal") { txn ->
                    nuvioHasLoaded = true
                    nuvioHasLoadedRemote = true
                    publishLocked(txn)
                } != null
            }
        }
        return try {
            effectiveSource.providerId?.let { providerId ->
                val provider = TrackingProviderRegistry.watchedProvider(providerId)
                    ?: run {
                        log.w { "Watched provider missing provider=${providerId.storageId} source=$effectiveSource" }
                        return false
                    }
                pullSnapshotFromAdapter(
                    adapter = provider,
                    operation = operation,
                    profileId = profileId,
                    resetDeltaState = true,
                )
            } ?: if (forceSnapshot) {
                refreshNuvioSnapshot(
                    operation = operation,
                    profileId = profileId,
                )
            } else {
                pullSupabaseDeltaFromServer(
                    operation = operation,
                    profileId = profileId,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "Failed to refresh watched items from $effectiveSource" }
            false
        }
    }

    /** D4: what a watched pull's ticket section captured with its ticket: the source and the delta cursor. */
    private class WatchedPull(val ticket: LoadTicket, val source: WatchProgressSource, val cursor: Long, val deltaInitialized: Boolean)

    /**
     * O1b D4: the watched store's pull bound to load [seq]: a ticket section (`Start`), every fetch
     * outside the locks under that one ticket, then ONE apply section under `PullApplyDecision`, so a
     * stale seq or a changed source drops the whole apply. With [expected], no ticket is issued
     * unless the store's source is still that one. With [generation] (an owed job's launch generation,
     * I16), no ticket is issued unless the store's source generation is still that one. Returns the
     * job's end, null when no ticket was issued.
     */
    internal suspend fun refreshWatchedFor(seq: Long, forceSnapshot: Boolean, expected: WatchProgressSource? = null, generation: Long? = null): PullJobEnd? {
        // 4.15: a stale seq is refused before the provider and settings loads, as a refused ticket is (no end, no retry counted).
        if (WatchStateOwner.loadedSeq() != seq) return null
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        val pull = (WatchStateOwner.section(Binding.Load(seq), "watched.pullTicket", kind = CommitKind.Start) { txn ->
            if (expected != null && activeSource != expected) return@section null
            if (generation != null && WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched) != generation) return@section null
            WatchedPull(WatchStateOwner.ticketLocked(txn, OwnedStoreId.Watched), activeSource, deltaCursorEventId, deltaInitialized)
        } as? SectionResult.Done)?.value ?: return null
        var unavailable: TraktTokenUnavailableCause? = null
        val applied = try {
            fetchAndApply(pull, forceSnapshot)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // D7 (H18): an unavailable Trakt token fails the pull; nothing is merged, published or persisted.
            unavailable = (error as? TraktPullUnavailable)?.reason
            log.e(error) { "Failed to refresh watched items from ${pull.source}" }
            null
        }
        val outcome = when (applied) {
            is TicketApply.Applied -> OwedPullJobOutcome.Succeeded
            is TicketApply.Dropped -> OwedPullJobOutcome.Obsolete(applied.reason)
            null -> OwedPullJobOutcome.Failed.also { pullFailed(pull.ticket, unavailable) }
        }
        return PullJobEnd(pull.ticket.stamp, outcome)
    }

    /** D7: the wait before a retry (tests replace it). */
    internal var retryWait: suspend (Duration) -> Unit = { delay(it) }

    /**
     * 4.22: a failed watched pull is the owner's `Failed` (D7's cap, waits and one-waiting rule are the
     * machine's). A scheduled retry waits on the account scope, so the wipe's scope cancel stops it, then
     * applies `RetryFired`, which pulls what the store owes as an owed request (F3).
     */
    internal fun pullFailed(ticket: LoadTicket, cause: TraktTokenUnavailableCause?) {
        log.i { "[WatchState] watched pull failed seq=${ticket.seq} cause=${cause ?: "other"}" }
        val wait = WatchStateOwner.watchedPullFailed(ticket, cause) ?: return
        log.i { "[WatchState] watched pull retry seq=${ticket.seq} in=$wait" }
        accountScopeSnapshot().launch {
            retryWait(wait)
            WatchStateOwner.retryFired(ticket.seq, ticket.stamp.generation)
        }
    }

    /**
     * 4.22 F, the caller contract: WPSC's refresh of load [seq] for [source]. In one commit hold the
     * owner admits it (open, a runner, [seq] loaded, the store's source still [source]) and joins or
     * starts the one job of its key; the handle is awaited after the unlock. True only when a pull of
     * its binding applied that was issued after every demand it is owed for.
     */
    internal suspend fun requestPull(seq: Long, source: WatchProgressSource, snapshot: Boolean, owedSeq: Long? = null): Boolean {
        // 4.24 P17: an owed run's caller (owedSeq) of another load requests nothing (defence; the transition cancels it first).
        if (owedSeq != null && owedSeq != seq) return false
        val admission = IdentityLocks.withCommit {
            WatchStateOwner.requestWatchedLocked(seq, sourceMatches = activeSource == source, snapshot, owedRun = owedSeq != null)
        }
        return when (admission) {
            WatchedAdmission.Refused -> false
            WatchedAdmission.Served -> true
            is WatchedAdmission.Joined -> OwedPulls.callerResult(admission.binding, admission.handle.await())
        }
    }

    /** D4: the fetches of [pull], in the tip's order, then one apply; null is a failed pull. */
    private suspend fun fetchAndApply(pull: WatchedPull, forceSnapshot: Boolean): TicketApply<Unit>? {
        val ticket = pull.ticket
        val slot = ticket.ref?.slot ?: return null
        val source = pull.source
        fun apply(site: String, block: (OwnerTxn) -> Unit) =
            WatchStateOwner.applyTicket(ticket, pull.cursor.takeIf { source.providerId == null }, { deltaCursorEventId }, site) { txn ->
                block(txn)
                WatchStateOwner.markPulledLocked(ticket)
            }
        val adapter: WatchedSyncAdapter = source.providerId?.let { providerId ->
            watchedProviderFor(providerId)
                ?: return null.also { log.w { "Watched provider missing provider=${providerId.storageId} source=$source" } }
        } ?: run {
            val authState = AuthRepository.state.value
            if (authState !is AuthState.Authenticated || authState.isAnonymous) {
                // Local watched state is authoritative when this account has no Nuvio upstream.
                return apply("watched.pullLocal") { txn ->
                    nuvioHasLoaded = true
                    nuvioHasLoadedRemote = true
                    publishLocked(txn)
                }
            }
            syncAdapter
        }
        if (source.providerId == null && !forceSnapshot && pull.deltaInitialized) {
            // Rev 4.11: one section per page under the ticket, applied as it is fetched (memory holds one
            // page); a page's section checks the stored cursor is still the page's start. F4 (code round 1):
            // a page that changed anything publishes and persists, its marks and its cursor in one request,
            // so a same-profile reload between pages reads it through; the last (short or empty) page sets
            // the loaded flags and marks the load pulled (clearing the observer debt).
            var cursor = pull.cursor
            while (true) {
                val page = syncAdapter.pullDelta(profileId = slot, sinceEventId = cursor, limit = watchedItemsDeltaPageSize)
                val last = page.size < watchedItemsDeltaPageSize
                val pageEnd = if (page.isEmpty()) cursor else maxOf(cursor, page.maxOf { it.eventId })
                val result = WatchStateOwner.applyTicket(ticket, cursor, { deltaCursorEventId }, "watched.pullDelta") { txn ->
                    if (page.isNotEmpty()) {
                        itemsStore.update { nuvioItems, _, dirtyNuvioKeys, _ -> applyWatchedDeltaEvents(nuvioItems, dirtyNuvioKeys, page) }
                        deltaCursorEventId = pageEnd
                        deltaInitialized = true
                    }
                    val remoteReadinessChanged = last && !nuvioHasLoadedRemote
                    if (last) {
                        nuvioHasLoaded = true
                        nuvioHasLoadedRemote = true
                    }
                    if (page.isNotEmpty() || remoteReadinessChanged) publishLocked(txn)
                    if (page.isNotEmpty()) persistLocked(txn)
                    if (last) WatchStateOwner.markPulledLocked(ticket)
                }
                if (result !is TicketApply.Applied || last) return result
                cursor = pageEnd
            }
        }
        var cursorBefore: Long? = null
        if (source.providerId == null) {
            cursorBefore = try {
                syncAdapter.getDeltaCursor(slot)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                null
            }
            WatchStateOwner.ticketDrop(ticket)?.let { return TicketApply.Dropped(it) }
        }
        val serverItems = adapter.pull(profileId = slot, pageSize = watchedItemsPageSize)
        val extraWatchedKeys = adapter.pullExtraWatchedKeys(slot)
        WatchStateOwner.ticketDrop(ticket)?.let { return TicketApply.Dropped(it) }
        val fullyWatchedSeriesKeys = adapter.pullFullyWatchedSeriesKeys(slot)
        return apply("watched.pullSnapshot") { txn ->
            mergeSnapshotLocked(source, serverItems)
            finishSnapshotLocked(source, extraWatchedKeys, fullyWatchedSeriesKeys, resetDeltaState = cursorBefore == null)
            cursorBefore?.let { deltaCursorEventId = it; deltaInitialized = true }
            commitLocked(txn)
        }
    }

    private suspend fun refreshNuvioSnapshot(
        operation: WatchedRefreshOperation,
        profileId: Int,
    ): Boolean {
        val cursorBeforeSnapshot = try {
            syncAdapter.getDeltaCursor(profileId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        if (!isActiveOperation(operation)) return false

        val applied = pullSnapshotFromAdapter(
            adapter = syncAdapter,
            operation = operation,
            profileId = profileId,
            resetDeltaState = cursorBeforeSnapshot == null,
        )
        if (!applied || !isActiveOperation(operation)) return false
        if (cursorBeforeSnapshot != null) {
            mutate("watched.pullCursor") { txn ->
                deltaCursorEventId = cursorBeforeSnapshot
                deltaInitialized = true
                persistLocked(txn)
            } ?: return false
        }
        return true
    }

    private suspend fun pullSnapshotFromAdapter(
        adapter: WatchedSyncAdapter,
        operation: WatchedRefreshOperation,
        profileId: Int,
        resetDeltaState: Boolean,
    ): Boolean {
        val serverItems = adapter.pull(
            profileId = profileId,
            pageSize = watchedItemsPageSize,
        )
        val extraWatchedKeys = adapter.pullExtraWatchedKeys(profileId)
        val source = operation.sourceOperation.source
        if (!isActiveOperation(operation)) return false
        mutate("watched.pullSnapshot") { mergeSnapshotLocked(source, serverItems) } ?: return false
        val fullyWatchedSeriesKeys = adapter.pullFullyWatchedSeriesKeys(profileId)
        return mutate("watched.pullSnapshot") { txn ->
            finishSnapshotLocked(source, extraWatchedKeys, fullyWatchedSeriesKeys, resetDeltaState)
            commitLocked(txn)
        } != null
    }

    /** The snapshot's merge into [source]'s items (dirty keys keep their local value); the items lock a leaf. */
    private fun mergeSnapshotLocked(source: WatchProgressSource, serverItems: List<WatchedItem>) =
        itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            val items = source.providerId
                ?.let { providerId -> providerItems[providerId]?.values.orEmpty() }
                ?: nuvioItems.values
            val dirtyKeys = source.providerId
                ?.let { providerId -> dirtyProviderKeys.getOrPut(providerId, ::mutableSetOf) }
                ?: dirtyNuvioKeys
            val merged = mergeWatchedSnapshot(
                serverItems = serverItems,
                localItems = items.toList(),
                dirtyKeys = dirtyKeys,
                acknowledgeDirtyByPresence = source.providerId != null,
            )
            replaceWatchedItemsForProviderSource(
                source = source,
                nuvioItems = nuvioItems,
                providerItems = providerItems,
                replacement = merged.items,
            )
            dirtyKeys.clear()
            dirtyKeys += merged.dirtyKeys
        }

    /** The snapshot's other fields, after its merge. */
    private fun finishSnapshotLocked(
        source: WatchProgressSource,
        extraWatchedKeys: Set<String>,
        fullyWatchedSeriesKeys: Set<String>?,
        resetDeltaState: Boolean,
    ) {
        fullyWatchedSeriesKeys?.let { keys ->
            setFullyWatchedSeriesKeysForSource(source, keys)
        }
        source.providerId?.let { providerId ->
            providerExtraWatchedKeys[providerId] = extraWatchedKeys
            loadedProviders += providerId
            providersLoadedFromRemote += providerId
        } ?: run {
            nuvioHasLoaded = true
            nuvioHasLoadedRemote = true
            if (resetDeltaState) {
                deltaCursorEventId = 0L
                deltaInitialized = false
            }
        }
    }

    private suspend fun pullSupabaseDeltaFromServer(
        operation: WatchedRefreshOperation,
        profileId: Int,
    ): Boolean {
        if (!isActiveOperation(operation)) return false
        if (!deltaInitialized) {
            val cursorBeforeSnapshot = try {
                syncAdapter.getDeltaCursor(profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                null
            }
            if (!isActiveOperation(operation)) return false
            if (cursorBeforeSnapshot == null) {
                return pullSnapshotFromAdapter(
                    adapter = syncAdapter,
                    operation = operation,
                    profileId = profileId,
                    resetDeltaState = true,
                )
            }
            val applied = pullSnapshotFromAdapter(
                adapter = syncAdapter,
                operation = operation,
                profileId = profileId,
                resetDeltaState = false,
            )
            if (!applied || !isActiveOperation(operation)) return false
            return mutate("watched.pullCursor") { txn ->
                deltaCursorEventId = cursorBeforeSnapshot
                deltaInitialized = true
                persistLocked(txn)
            } != null
        }

        var cursor = deltaCursorEventId
        var changed = false

        while (true) {
            val events = syncAdapter.pullDelta(
                profileId = profileId,
                sinceEventId = cursor,
                limit = watchedItemsDeltaPageSize,
            )
            if (!isActiveOperation(operation)) return false
            if (events.isEmpty()) break

            cursor = maxOf(cursor, events.maxOf { it.eventId })
            mutate("watched.pullDelta") {
                itemsStore.update { nuvioItems, _, dirtyNuvioKeys, _ ->
                    applyWatchedDeltaEvents(
                        targetItems = nuvioItems,
                        dirtyKeys = dirtyNuvioKeys,
                        events = events,
                    )
                }
                deltaCursorEventId = cursor
                deltaInitialized = true
            } ?: return false
            changed = true

            if (events.size < watchedItemsDeltaPageSize) break
        }

        if (!isActiveOperation(operation)) return false
        return mutate("watched.pullDelta") { txn ->
            nuvioHasLoaded = true
            val remoteReadinessChanged = !nuvioHasLoadedRemote
            nuvioHasLoadedRemote = true
            if (changed || remoteReadinessChanged) {
                publishLocked(txn)
            }
            if (changed) {
                persistLocked(txn)
            }
        } != null
    }

    private fun applyWatchedDeltaEvents(
        targetItems: MutableMap<String, WatchedItem>,
        dirtyKeys: MutableSet<String>,
        events: Collection<WatchedDeltaEvent>,
    ) {
        var upsertCount = 0
        var deleteCount = 0
        var removedCount = 0
        var removedByFallbackKeyCount = 0
        var preservedDirtyCount = 0
        var acknowledgedDirtyCount = 0
        var ignoredCount = 0

        events.forEach { event ->
            val key = watchedItemKey(event.contentType, event.contentId, event.season, event.episode)
            when (event.operation.lowercase()) {
                watchedDeltaOperationUpsert -> {
                    upsertCount += 1
                    val remoteItem = WatchedItem(
                        id = event.contentId,
                        type = event.contentType,
                        name = event.title,
                        season = event.season,
                        episode = event.episode,
                        markedAtEpochMs = normalizeWatchedMarkedAtEpochMs(event.watchedAt),
                    )
                    val localItem = targetItems[key]?.normalizedMarkedAt()
                    if (
                        key in dirtyKeys &&
                        localItem != null &&
                        remoteItem.markedAtEpochMs < localItem.markedAtEpochMs
                    ) {
                        preservedDirtyCount += 1
                    } else {
                        targetItems[key] = remoteItem
                        if (dirtyKeys.remove(key)) {
                            acknowledgedDirtyCount += 1
                        }
                    }
                }
                watchedDeltaOperationDelete -> {
                    deleteCount += 1
                    val matchingKey = if (key in targetItems) {
                        key
                    } else {
                        findWatchedItemStableDeleteKey(
                            targetItems = targetItems,
                            contentId = event.contentId,
                            contentType = event.contentType,
                            season = event.season,
                            episode = event.episode,
                        )
                    }
                    if (matchingKey == null) {
                        return@forEach
                    }
                    if (matchingKey in dirtyKeys) {
                        preservedDirtyCount += 1
                        return@forEach
                    }
                    val removedItem = targetItems.remove(matchingKey)
                    if (removedItem != null) {
                        removedCount += 1
                        if (matchingKey != key) {
                            removedByFallbackKeyCount += 1
                        }
                    }
                }
                else -> {
                    ignoredCount += 1
                }
            }
        }

        log.i {
            "Applied watched delta events total=${events.size} upserts=$upsertCount deletes=$deleteCount " +
                "removed=$removedCount removedByFallbackKey=$removedByFallbackKeyCount " +
                "preservedDirty=$preservedDirtyCount acknowledgedDirty=$acknowledgedDirtyCount " +
                "ignored=$ignoredCount"
        }
    }

    private fun findWatchedItemStableDeleteKey(
        targetItems: Map<String, WatchedItem>,
        contentId: String,
        contentType: String,
        season: Int?,
        episode: Int?,
    ): String? = targetItems.entries.firstOrNull { (_, item) ->
        item.id == contentId &&
            watchedDeleteTypesCompatible(remoteType = contentType, localType = item.type) &&
            item.season == season &&
            item.episode == episode
    }?.key

    private fun watchedDeleteTypesCompatible(remoteType: String, localType: String): Boolean {
        if (remoteType.equals(localType, ignoreCase = true)) return true
        return remoteType.isEpisodicType(includeAnime = false) && localType.isEpisodicType(includeAnime = false)
    }

    private fun itemsForSourceSnapshot(source: WatchProgressSource): List<WatchedItem> =
        itemsStore.read { nuvioItems, providerItems, _, _ ->
            val items = source.providerId
                ?.let { providerId -> providerItems[providerId]?.values.orEmpty() }
                ?: nuvioItems.values
            items.toList()
        }

    private fun fullyWatchedSeriesKeysForSource(source: WatchProgressSource): Set<String> =
        source.providerId
            ?.let { providerId -> providerFullyWatchedSeriesKeys[providerId].orEmpty() }
            ?: nuvioFullyWatchedSeriesKeys

    private fun setFullyWatchedSeriesKeysForSource(
        source: WatchProgressSource,
        keys: Set<String>,
    ) {
        source.providerId?.let { providerId ->
            providerFullyWatchedSeriesKeys[providerId] = keys
        } ?: run {
            nuvioFullyWatchedSeriesKeys = keys
        }
    }

    private fun hasLoadedSource(source: WatchProgressSource): Boolean =
        source.providerId?.let(loadedProviders::contains) ?: nuvioHasLoaded

    // ---- O1b D5: the action entry points with the frame's ref (barrier mode: one section bound to it;
    // without a ref the unbound overloads below are leaves of a caller's section, or refused and logged;
    // a nil ref here, the frame's actionRef when it names no profile of its own, is refused and logged).
    fun toggleWatched(item: WatchedItem, ref: ProfileRef?) { inActionSection("watched.toggle", ref) { toggleWatched(item) } }

    /** E1 (code round 1): toggles only while [item]'s watched state is still [expectWatched], the pressed label's; else dropped and logged. */
    fun toggleWatched(item: WatchedItem, ref: ProfileRef?, expectWatched: Boolean) {
        inActionSection("watched.toggle", ref) {
            if (isWatched(id = item.id, type = item.type, season = item.season, episode = item.episode) == expectWatched) {
                toggleWatched(item)
            } else {
                log.i { "[WatchState] watched action dropped op=watched.toggle: the state no longer matches its label" }
            }
        }
    }
    fun markWatched(item: WatchedItem, ref: ProfileRef?) = markWatched(listOf(item), ref)
    fun markWatched(items: Collection<WatchedItem>, ref: ProfileRef?) { inActionSection("watched.mark", ref) { markWatched(items) } }
    fun unmarkWatched(item: WatchedItem, ref: ProfileRef?) = unmarkWatched(listOf(item), ref)
    fun unmarkWatched(items: Collection<WatchedItem>, ref: ProfileRef?) { inActionSection("watched.unmark", ref) { unmarkWatched(items) } }

    fun toggleWatched(item: WatchedItem) {
        ensureLoaded()
        // Takes the itemsStore lock itself; nothing is held here, so the call cannot nest locks.
        val isMarked = isWatched(
            id = item.id,
            type = item.type,
            season = item.season,
            episode = item.episode,
        )
        if (isMarked) {
            unmarkWatched(item)
        } else {
            markWatched(item)
        }
    }

    fun markWatched(item: WatchedItem) {
        markWatched(listOf(item))
    }

    fun markWatched(items: Collection<WatchedItem>) {
        // Upstream 6fefbcdab (#2244): a show dismissed from Continue Watching comes back once
        // one of its episodes is marked watched. The id list is a pure helper so the rule is
        // unit-testable without this object's load path (Fork: upstream inlines it).
        // O1b D5: in barrier mode the restore follows the mark's section, bound to its stamp.
        val restore = dismissedNextUpContentIdsToRestore(items)
        if (!IdentityGate.barrierMode) restore.forEach(ContinueWatchingPreferencesRepository::removeDismissedNextUpKeysForContent)
        markWatched(items = items, trackerHistorySync = WatchedTrackerHistorySync.Mirror, restoreDismissed = restore)
    }

    fun markWatchedFromPlaybackCompletion(item: WatchedItem, syncRemote: Boolean = true) {
        markWatched(
            items = listOf(item),
            trackerHistorySync = WatchedTrackerHistorySync.Skip,
            syncRemote = syncRemote,
        )
    }

    /**
     * O1b D5 (spec 2.7): barrier mode's completion cascade, a sibling leaf in the upsert's owner section
     * [txn] after its progress leaf returned: the mark, its publication and persist request; the push
     * captured here and launched after the outermost unlock (CH). No load, no observer start and no
     * `ensureLoaded()`: with tracking settings not loaded the mark stays local, with no push (logged).
     */
    internal fun markFromCompletionLocked(txn: OwnerTxn, item: WatchedItem, syncRemote: Boolean) {
        val (marked, source) = writeMarks(listOf(item))
        commitLocked(txn)
        if (!syncRemote) return
        if (!TrackingSettingsRepository.isLoaded) return log.i { "[WatchState] completion cascade push skipped: tracking settings not loaded key=${item.id}" }
        txn.afterUnlock(marksPush(marked, WatchedTrackerHistorySync.Skip, source, txn.ref))
    }

    private fun markWatched(
        items: Collection<WatchedItem>,
        trackerHistorySync: WatchedTrackerHistorySync,
        syncRemote: Boolean = true,
        restoreDismissed: List<String> = emptyList(),
    ) {
        ensureLoaded()
        if (items.isEmpty()) return
        action("watched.mark") { txn ->
            val (timestampedItems, source) = writeMarks(items)
            commitLocked(txn)
            if (IdentityGate.barrierMode && restoreDismissed.isNotEmpty()) {
                // O1b D5: the dismissed keys after the unlock, bound to the mark's stamp (dropped when it no longer holds).
                val stamp = IdentityGate.stamp()
                txn.afterUnlock { ContinueWatchingPreferencesRepository.removeDismissedNextUpKeysForContent(restoreDismissed, stamp) }
            }
            // D3 (4.4, CH): the tip's capture, at the tip's point; barrier mode launches it after the outermost unlock.
            if (!syncRemote) return@action
            if (IdentityGate.barrierMode) txn.afterUnlock(marksPush(timestampedItems, trackerHistorySync, source, txn.ref))
            else pushMarksToServer(timestampedItems, trackerHistorySync, source)
        }
    }

    /** The in-memory mark of [items] in the active source, restamped now; returns them and the source. */
    private fun writeMarks(items: Collection<WatchedItem>): Pair<List<WatchedItem>, WatchProgressSource> {
        OwnerGuard.check("watched.mark")
        val source = activeSource
        val markedAt = WatchedClock.nowEpochMs()
        val timestampedItems = items.map { watchedItem ->
            watchedItem.copy(markedAtEpochMs = markedAt)
        }
        itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            val targetItems = source.providerId
                ?.let { providerId -> providerItems.getOrPut(providerId, ::mutableMapOf) }
                ?: nuvioItems
            val dirtyKeys = source.providerId
                ?.let { providerId -> dirtyProviderKeys.getOrPut(providerId, ::mutableSetOf) }
                ?: dirtyNuvioKeys
            timestampedItems.forEach { watchedItem ->
                val key = watchedItemKey(watchedItem.type, watchedItem.id, watchedItem.season, watchedItem.episode)
                targetItems[key] = watchedItem
                dirtyKeys += key
            }
        }
        return timestampedItems to source
    }

    fun unmarkWatched(item: WatchedItem) {
        unmarkWatched(listOf(item))
    }

    fun unmarkWatched(
        id: String,
        type: String,
        season: Int? = null,
        episode: Int? = null,
    ) {
        unmarkWatched(
            listOf(
                WatchedItem(
                    id = id,
                    type = type,
                    name = "",
                    season = season,
                    episode = episode,
                    markedAtEpochMs = 0L,
                ),
            ),
        )
    }

    fun unmarkWatched(items: Collection<WatchedItem>) {
        ensureLoaded()
        if (items.isEmpty()) return
        // FEAT-85 (review round 2 P3-2): drop Up Next's temporary Trakt mark seeds for these too.
        // O1b D5: in barrier mode after the unlock, through the binding of the section that unmarks.
        if (!IdentityGate.barrierMode) ContinueWatchingNextUp.onUnmarkedWatched(items)
        action("watched.unmark") { txn -> unmarkLocked(txn, items) }
    }

    /** The unmark's memory change, persist request, publication and delete capture, in its section. */
    private fun unmarkLocked(txn: OwnerTxn, items: Collection<WatchedItem>) {
        OwnerGuard.check("watched.unmark")
        txn.ref?.let { ref -> NextUpBinding(ref, txn.seq) }?.let { call -> txn.afterUnlock { ContinueWatchingNextUp.onUnmarkedWatched(items, call) } }
        val source = activeSource
        val (removedItems, removedExtraKeys) = itemsStore.update { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            val targetItems = source.providerId
                ?.let { providerId -> providerItems.getOrPut(providerId, ::mutableMapOf) }
                ?: nuvioItems
            val dirtyKeys = source.providerId
                ?.let { providerId -> dirtyProviderKeys.getOrPut(providerId, ::mutableSetOf) }
                ?: dirtyNuvioKeys
            var extraKeysChanged = false
            val removed = items.mapNotNull { watchedItem ->
                val keys = watchedItemKeys(
                    type = watchedItem.type,
                    id = watchedItem.id,
                    season = watchedItem.season,
                    episode = watchedItem.episode,
                )
                source.providerId?.let { providerId ->
                    providerExtraWatchedKeys[providerId]?.let { extraKeys ->
                        val updated = extraKeys - keys
                        if (updated != extraKeys) {
                            providerExtraWatchedKeys[providerId] = updated
                            extraKeysChanged = true
                        }
                    }
                }
                val matchingKey = keys.firstOrNull(targetItems::containsKey) ?: return@mapNotNull null
                targetItems.remove(matchingKey)?.also { dirtyKeys -= matchingKey }
            }
            removed to extraKeysChanged
        }
        // D3 (4.4, CH): each delete captured as the tip captures it, launched after the outermost unlock.
        if (removedItems.isNotEmpty()) {
            commitLocked(txn)
            sendDelete(txn, removedItems, source)
        } else if (source.providerId != null) {
            // Nothing matched locally, but the title can still be watched on the provider under an
            // alternate id (that is what `providerExtraWatchedKeys` records). Republish to drop the
            // stale keys, and push the delete so the unmark actually sticks — otherwise the next
            // provider pull re-reports the title as watched and the toggle silently reverts.
            if (removedExtraKeys) {
                commitLocked(txn)
            }
            sendDelete(txn, items.toList(), source)
        }
    }

    fun isWatched(
        id: String,
        type: String,
        season: Int? = null,
        episode: Int? = null,
    ): Boolean {
        ensureLoaded()
        // O1b D3: barrier mode reads the owner's view for the displayed profile (empty during a wipe or switch).
        if (IdentityGate.barrierMode) return WatchStateOwner.view.value.isWatched(WatchStateOwner.displayedActive(), id, type, season, episode)
        val source = activeSource
        val keys = watchedItemKeys(type = type, id = id, season = season, episode = episode)
        val stored = itemsStore.read { nuvioItems, providerItems, _, _ ->
            source.providerId?.let { providerId ->
                providerItems[providerId]?.let { itemsByKey -> keys.any(itemsByKey::containsKey) } == true
            } ?: keys.any(nuvioItems::containsKey)
        }
        if (stored) return true
        val providerId = source.providerId ?: return false
        return providerExtraWatchedKeys[providerId]?.let { extraKeys -> keys.any(extraKeys::contains) } == true
    }

    fun isFullyWatchedSeries(id: String, type: String): Boolean {
        if (IdentityGate.barrierMode) return WatchStateOwner.view.value.isFullyWatchedSeries(WatchStateOwner.displayedActive(), id, type)
        val keys = watchedItemKeys(type = type, id = id)
        return keys.any(_fullyWatchedSeriesKeys.value::contains)
    }

    fun reconcileSeriesWatchedState(
        meta: MetaDetails,
        todayIsoDate: String,
        isEpisodeCompleted: (com.nuvio.app.features.details.MetaVideo) -> Boolean = { false },
    ) {
        if (!meta.type.isEpisodicType(includeAnime = false)) return

        ensureLoaded()
        val shouldMarkSeriesWatched = reconcileFullyWatchedSeriesState(
            meta = meta,
            todayIsoDate = todayIsoDate,
            isEpisodeCompleted = isEpisodeCompleted,
        )
        val seriesWatchedItem = meta.toSeriesWatchedItem()
        val hasSeriesWatchedMarker = isWatched(id = meta.id, type = meta.type)
        if (shouldMarkSeriesWatched) {
            if (!hasSeriesWatchedMarker) {
                markWatched(seriesWatchedItem)
            }
        } else if (hasSeriesWatchedMarker) {
            unmarkWatched(seriesWatchedItem)
        }
    }

    fun reconcileFullyWatchedSeriesState(
        meta: MetaDetails,
        todayIsoDate: String,
        isEpisodeWatched: (MetaVideo) -> Boolean = { episode ->
            isWatched(
                id = meta.id,
                type = meta.type,
                season = episode.season,
                episode = episode.episode,
            )
        },
        isEpisodeCompleted: (MetaVideo) -> Boolean = { false },
    ): Boolean {
        if (!meta.type.isEpisodicType(includeAnime = false)) return false

        val shouldMarkSeriesWatched = calculateFullyWatchedSeriesState(
            meta = meta,
            todayIsoDate = todayIsoDate,
            isEpisodeWatched = isEpisodeWatched,
            isEpisodeCompleted = isEpisodeCompleted,
        )
        updateFullyWatchedSeriesStates(
            mapOf(watchedItemKey(meta.type, meta.id) to shouldMarkSeriesWatched),
        )
        return shouldMarkSeriesWatched
    }

    internal fun calculateFullyWatchedSeriesState(
        meta: MetaDetails,
        todayIsoDate: String,
        isEpisodeWatched: (MetaVideo) -> Boolean,
        isEpisodeCompleted: (MetaVideo) -> Boolean,
    ): Boolean {
        if (!meta.type.isEpisodicType(includeAnime = false)) return false

        ensureLoaded()
        return meta.hasWatchedAllMainSeasonEpisodes(todayIsoDate) { episode ->
            isEpisodeWatched(episode) || isEpisodeCompleted(episode)
        }
    }

    fun updateFullyWatchedSeries(
        id: String,
        type: String,
        isFullyWatched: Boolean,
    ) {
        if (!type.isEpisodicType(includeAnime = false)) return
        ensureLoaded()
        updateFullyWatchedSeriesKey(
            key = watchedItemKey(type, id),
            isFullyWatched = isFullyWatched,
        )
    }

    private fun updateFullyWatchedSeriesKey(
        key: String,
        isFullyWatched: Boolean,
    ) {
        updateFullyWatchedSeriesStates(mapOf(key to isFullyWatched))
    }

    internal fun updateFullyWatchedSeriesStates(states: Map<String, Boolean>) {
        if (states.isEmpty()) return
        ensureLoaded()
        action("watched.fullySeries") { txn ->
            val source = activeSource
            val current = fullyWatchedSeriesKeysForSource(source)
            val updated = current.toMutableSet().apply {
                states.forEach { (key, isFullyWatched) ->
                    if (isFullyWatched) add(key) else remove(key)
                }
            }
            if (updated == current) return@action
            setFullyWatchedSeriesKeysForSource(source = source, keys = updated)
            commitLocked(txn)
        }
    }

    private fun pushMarksToServer(
        items: Collection<WatchedItem>,
        trackerHistorySync: WatchedTrackerHistorySync,
        source: WatchProgressSource,
    ) = marksPush(items, trackerHistorySync, source)()

    /**
     * O1a r6 (R1): the push's slot, generation and account scope captured now; the caller launches it.
     * O1b D3 (4.4): [ref], the section's, binds the acknowledging write ([recordSuccessfulPush]).
     */
    private fun marksPush(
        items: Collection<WatchedItem>,
        trackerHistorySync: WatchedTrackerHistorySync,
        source: WatchProgressSource,
        ref: ProfileRef? = null,
    ): () -> Unit {
        val profileId = currentProfileId
        val operationGeneration = profileGeneration
        val accountScope = accountScopeSnapshot()
        return { accountScope.launch {
            runCatching {
                if (items.isEmpty()) return@runCatching
                val outcome = pushToTargetsForSource(
                    profileId = profileId,
                    items = items,
                    trackerHistorySync = trackerHistorySync,
                    source = source,
                )
                if (shouldAcknowledgeNuvioWatchedPush(source = source, outcome = outcome)) {
                    recordSuccessfulPush(
                        profileId = profileId,
                        operationGeneration = operationGeneration,
                        items = items,
                        ref = ref,
                    )
                }
            }.onFailure { e ->
                log.e(e) { "Failed to push watched items" }
            }
        } }
    }

    private fun pushDeleteToServer(
        items: Collection<WatchedItem>,
        source: WatchProgressSource,
    ) = deletePush(items, source)()

    /** O1b D3 (4.4): the tip's delete capture (slot and account scope, no generation); the caller launches it on that scope. */
    private fun deletePush(
        items: Collection<WatchedItem>,
        source: WatchProgressSource,
    ): () -> Unit {
        val profileId = currentProfileId
        val accountScope = accountScopeSnapshot()
        return { accountScope.launch {
            runCatching {
                if (items.isEmpty()) return@runCatching
                deleteFromTargetsForSource(
                    profileId = profileId,
                    items = items,
                    source = source,
                )
            }.onFailure { e ->
                log.e(e) { "Failed to push watched item delete" }
            }
        } }
    }

    private fun publish() {
        if (IdentityGate.barrierMode) return // O1b D3: the legacy flows are dark; sections publish into the view.
        val state = watchedState()
        _fullyWatchedSeriesKeys.value = state.fullyWatchedSeriesKeys
        // The legacy flow carries no series keys (its own flow does), so its values are the tip's.
        _uiState.value = state.copy(fullyWatchedSeriesKeys = emptySet())
        // Ownership spec 2.15, O1b D8: base mode mirrors into the owner's view (null ref); barrier mode publishes only from the owner (W3).
        if (!IdentityGate.barrierMode) WatchStateOwner.publishWatched(null, state)
    }

    /** The active source's published state, read from memory (the items lock a leaf). */
    private fun watchedState(): WatchedUiState {
        val (nuvioItems, providerItems) = itemsStore.read { storedNuvioItems, storedProviderItems, _, _ ->
            storedNuvioItems.values.toList() to storedProviderItems.mapValues { (_, itemsByKey) ->
                itemsByKey.values.toList()
            }
        }
        val items = watchedItemsForSource(
            source = activeSource,
            nuvioItems = nuvioItems,
            providerItems = providerItems,
        )
            .map(WatchedItem::normalizedMarkedAt)
            .sortedByDescending { it.markedAtEpochMs }
        val watchedKeys = items.mapTo(linkedSetOf()) {
            watchedItemKey(it.type, it.id, it.season, it.episode)
        }
        // Extra provider keys are alternate ids for items we already hold, so they join the key set
        // without adding items.
        activeSource.providerId?.let { providerId ->
            providerExtraWatchedKeys[providerId]?.let { extraKeys -> watchedKeys += extraKeys }
        }
        return WatchedUiState(
            items = items,
            watchedKeys = watchedKeys,
            isLoaded = hasLoadedSource(activeSource),
            hasLoadedRemoteItems = activeSource.providerId
                ?.let(providersLoadedFromRemote::contains)
                ?: nuvioHasLoadedRemote,
            fullyWatchedSeriesKeys = fullyWatchedSeriesKeysForSource(activeSource),
        )
    }

    /**
     * Observes the active provider's extra watched keys (alternate ids for items we already hold).
     * When the provider's snapshot changes (after mutations, syncs), it re-pulls watched items and
     * re-publishes so `watchedKeys` and `items` stay reactive and current.
     *
     * Provider-neutral: the adapter is resolved through [TrackingProviderRegistry], never a
     * hardcoded provider. Adapters whose `observeExtraWatchedKeys` is still the default empty flow
     * simply never emit.
     */
    private fun startExtraKeysObserverIfNeeded() {
        if (IdentityGate.barrierMode) return // O1b D4: barrier mode's observer is bound to its load and source (startBoundObserver).
        if (extraKeysObserverJob != null) return
        val providerId = activeSource.providerId ?: return
        val adapter = watchedAdapters().firstOrNull { it.providerId == providerId } ?: return
        extraKeysObserverJob = accountScopeSnapshot().launch { collectExtraKeys(adapter, ticket = null) }
    }

    /**
     * O1b D4: the observer of load [seq] under watched source generation [generation], started by the
     * install hook and by every admitted source change; it waits for `Open`. A start for a load or
     * source that is no longer current, or one already running, does nothing. It runs on [scope],
     * captured in the section: a wipe before the start cancelled it, so nothing runs on the rebuilt one.
     */
    private fun startBoundObserver(seq: Long, generation: Long, scope: CoroutineScope) {
        // Nuvio Sync has no observer: no adapter lookup (it loads the auth providers) for it.
        val adapters = if (IdentityLocks.withCommit { activeSource.providerId } == null) emptyList() else watchedAdapters()
        IdentityLocks.withCommit {
            val loaded = WatchStateOwner.loadedTxnLocked()
                ?.takeIf { it.seq == seq && WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched) == generation }
            if (loaded == null || !scope.isActive) return@withCommit
            if (observerBinding == seq to generation && extraKeysObserverJob?.isActive == true) return@withCommit
            stopExtraKeysObserver()
            val adapter = adapters.firstOrNull { it.providerId == activeSource.providerId } ?: return@withCommit
            val ticket = LoadTicket(seq, loaded.ref, generation, OwnedStoreId.Watched)
            observerBinding = seq to generation
            extraKeysObserverJob = scope.launch {
                WatchStateOwner.awaitOpen()
                collectExtraKeys(adapter, ticket)
            }
        }
    }

    /** The observer's body; barrier mode applies each emission under its [ticket] (seq, source generation), base mode as the tip. */
    private suspend fun collectExtraKeys(adapter: TrackingWatchedProvider, ticket: LoadTicket?) {
        val providerId = adapter.providerId
        val self = currentCoroutineContext()[Job] // the observer's own job: a drop cancels it, so collection ends
        adapter.observeExtraWatchedKeys(ticket?.ref?.slot ?: currentProfileId)
            .distinctUntilChanged()
            .collectLatest { extraKeys ->
                val keysChanged = extraWatchedKeysChanged(
                    previous = providerExtraWatchedKeys[providerId],
                    current = extraKeys,
                )
                if (!keysChanged) return@collectLatest
                if (ticket != null && observerDropped(ticket)) {
                    self?.cancel()
                    return@collectLatest
                }
                val freshItems = watchedProviderRefreshOrNull(
                    refresh = {
                        adapter.pull(
                            profileId = ticket?.ref?.slot ?: currentProfileId,
                            pageSize = watchedItemsPageSize,
                        )
                    },
                    onFailure = { error ->
                        log.w(error) { "Failed to refresh watched items from ${providerId.storageId}" }
                    },
                ) ?: return@collectLatest
                val apply: (OwnerTxn) -> Unit = { txn ->
                    providerExtraWatchedKeys[providerId] = extraKeys
                    itemsStore.update { _, providerItems, _, dirtyProviderKeys ->
                        val dirtyKeys = dirtyProviderKeys.getOrPut(providerId, ::mutableSetOf)
                        val merged = mergeWatchedSnapshot(
                            serverItems = freshItems,
                            localItems = providerItems[providerId]?.values.orEmpty().toList(),
                            dirtyKeys = dirtyKeys,
                            acknowledgeDirtyByPresence = true,
                        )
                        providerItems[providerId] = merged.items.toMutableMap()
                        dirtyKeys.clear()
                        dirtyKeys += merged.dirtyKeys
                    }
                    loadedProviders += providerId
                    providersLoadedFromRemote += providerId
                    commitLocked(txn)
                }
                if (ticket == null) mutate("watched.observer", block = apply) else WatchStateOwner.observerApply(ticket, "watched.observer", apply)
            }
    }

    /**
     * 4.15: before every observer pull, wait for `Open` and check the ticket. True on a drop (stale
     * load or a changed source): the caller skips the pull and cancels its own job. The binding is
     * cleared only if it is still this ticket's, so a newer observer is never stopped.
     */
    private suspend fun observerDropped(ticket: LoadTicket): Boolean {
        WatchStateOwner.awaitOpen()
        val drop = WatchStateOwner.ticketDrop(ticket) ?: return false
        log.i { "[WatchState] watched observer ended seq=${ticket.seq} reason=$drop" }
        IdentityLocks.withCommit { if (observerBinding == ticket.seq to ticket.sourceGeneration) stopExtraKeysObserver() }
        return true
    }

    private fun stopExtraKeysObserver() {
        extraKeysObserverJob?.cancel()
        extraKeysObserverJob = null
        observerBinding = null
    }

    /**
     * Tests (O1b flake isolation, reading 2026-12-18, D2): [clearLocalState] (cancels the account
     * scope: the observer and the sends), then [stopExtraKeysObserver] (clears [observerBinding], so an
     * earlier class's binding cannot block the next start). Returns the cancelled jobs (the old account
     * scope's job and the observer) for the caller to join.
     */
    internal fun resetJobsForTest(): List<Job> {
        val cancelled = listOfNotNull(synchronized(accountScopeLock) { accountScopeJob }, extraKeysObserverJob)
        clearLocalState()
        stopExtraKeysObserver()
        return cancelled
    }

    /** Tests (D3): the job of [ownedScope], whose children are the watched queue's writes. */
    internal val ownedScopeJobForTest: Job get() = ownedScope.coroutineContext[Job]!!

    // ---- O1b D3 (W3): every mutation is an owner section bound to Profile(ref) (the loaded owner's when
    // [ref] is null). Base mode runs each block at once with the tip's publish and synchronous save.

    /** The section's value, or null when the owner refused it (logged by the owner with [site]). */
    private fun <T> mutate(site: String, ref: ProfileRef? = null, block: (OwnerTxn) -> T): T? {
        val result = if (ref != null) WatchStateOwner.section(Binding.Profile(ref), site, block = block) else WatchStateOwner.sectionCurrent(site, block = block)
        return (result as? SectionResult.Done)?.value
    }

    /**
     * O1b D5: [action] in one owner section bound to [ref], the frame's the user acted on (barrier mode;
     * the load's inputs first, outside the lock). Without a ref, or refused (NotLoaded, StaleLoad,
     * OtherProfile), it is dropped and logged and returns null (OW15). Base mode: at once.
     * [action] receives its section's own txn (O1b 4b-1), null in base mode.
     */
    internal fun <T> inActionSection(site: String, ref: ProfileRef?, action: (OwnerTxn?) -> T): T? {
        if (!IdentityGate.barrierMode) return action(null)
        if (ref == null) return null.also { log.i { "[WatchState] watched action refused op=$site ref=none" } }
        ensureLoaded()
        // C3 (code round 1): the progress reads and clears an action makes inside its section skip their load.
        WatchProgressRepository.ensureLoaded()
        return mutate(site, ref, action)
    }

    /** O1b D5: an action's write, a leaf of the caller's open section (barrier mode), refused and logged outside one. */
    private fun action(site: String, block: (OwnerTxn) -> Unit) {
        if (!IdentityGate.barrierMode) return mutate(site, block = block) ?: Unit
        val txn = if (IdentityLocks.ownerSectionDepth > 0) WatchStateOwner.loadedTxnLocked() else null
        if (txn == null) log.i { "[WatchState] watched action refused op=$site ref=none" } else block(txn)
    }

    /** Barrier mode: into the owner's view under the section's ref and seq. Base mode: the tip's publish. */
    private fun publishLocked(txn: OwnerTxn) {
        if (IdentityGate.barrierMode) WatchStateOwner.publishWatched(txn, watchedState()) else publish()
    }

    /** Barrier mode: a request on the watched queue carrying the section's slot, account, seq and stamp. Base mode: the tip's save. */
    private fun persistLocked(txn: OwnerTxn?) {
        if (!IdentityGate.barrierMode) return persist()
        OwnerGuard.check("watched.persist")
        val ref = txn?.ref ?: return
        ownedWatchedQueue.enqueue(PersistRequest(ref.slot, ref.account, txn.seq, storedPayload().copy(owner = ref.toStoredStamp()), owner = ref).also { OwnerGuard.checkStamp("watched.persist", it.payload.owner, it.owner) })
    }

    /** The tip's publish then persist, of one section. */
    private fun commitLocked(txn: OwnerTxn) {
        publishLocked(txn)
        persistLocked(txn)
    }

    /** D3 (4.4, CH): the delete captured here; barrier mode launches it after the outermost unlock, base mode at once (the tip). */
    private fun sendDelete(txn: OwnerTxn, items: Collection<WatchedItem>, source: WatchProgressSource) {
        if (IdentityGate.barrierMode) txn.afterUnlock(deletePush(items, source)) else pushDeleteToServer(items, source)
    }

    /**
     * O1b D3: the watched and progress parts of one value for a synchronous reader (Shuffle, the
     * resume prompt). Barrier mode: the owner's view through its accessors for the displayed profile,
     * so both belong to one ref and seq (empty when it shows another). Base mode: the tip's flows.
     */
    internal fun watchPartsNow(): Pair<WatchedUiState, WatchProgressUiState> {
        if (!IdentityGate.barrierMode) return uiState.value to WatchProgressRepository.uiState.value
        val view = WatchStateOwner.view.value
        val displayed = WatchStateOwner.displayedActive()
        return view.watchedRows(displayed) to view.progressRows(displayed)
    }

    /** Barrier mode: [op] against a store the owner has not loaded (for [slot], when given) is refused and logged. */
    private fun watchedRefused(op: String, slot: Int? = null): Boolean {
        if (!IdentityGate.barrierMode) return false
        val load = WatchStateOwner.loadState()
        if (load is LoadState.Loaded && (slot == null || load.ref.slot == slot)) return false
        log.i { "[WatchState] watched refused op=$op load=${load::class.simpleName}(seq=${load.seq})" }
        return true
    }

    // ---- Ownership spec (O1b D1, D2), barrier mode only: the watched queue and the owned store the
    // owner's load and clear steps drive (installed on tvOS by the barrier router). composeApp never
    // reaches any of it (OW16). From W3 every barrier-mode persist is a request on this queue, made
    // only by `persistLocked` (pinned by WatchedOwnedQueueTest).

    /** D2 (rev 4.1): a fixed scope of WR's own, never [accountScope], which the wipe cancels and rebuilds. */
    private val ownedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("WatchedRepository"))

    /** 2.6.1: one writer; every request carries the section's slot, account, seq and stamp. */
    internal val ownedWatchedQueue = OwnerPersistQueue<Int, StoredWatchedPayload>(
        name = "watched",
        scope = ownedScope,
        writer = PersistWriter { request, writeId -> watchedStagedWrite(request.key, request.payload, writeId) },
    )

    /** Q13: the data write to a temporary file, carrying the payload's stamp; the queue renames it (or discards it). */
    internal fun watchedStagedWrite(slot: Int, payload: StoredWatchedPayload, writeId: Long): StagedWrite? =
        WatchedStorage.stageKey(watchedPayloadKey(slot), "w$writeId", json.encodeToString(payload))?.let(StagedWrite::of)

    /** D1: what the owner's load and clear steps call for the watched store. */
    internal val ownedWatchedStore: OwnedStore<WatchedUiState> = object : OwnedStore<WatchedUiState> {
        override val name = "watched"
        override val persistControl: PersistQueueControl<Int> get() = ownedWatchedQueue

        /** D2: the stamp mapped as the progress store's; an undecodable or oversize file reads unstamped and empty. Never writes. */
        override fun readSlot(slot: Int): SlotRead {
            val raw = WatchedStorage.loadKey(watchedPayloadKey(slot))?.trim()?.takeIf(String::isNotEmpty)
                ?: return SlotRead(FileFound.None, null)
            val decoded = decodeWatchedPayload(raw) ?: StoredWatchedPayload()
            return SlotRead(decoded.owner?.let { FileFound.Stamped(it.toFileStamp()) } ?: FileFound.Unstamped, decoded)
        }

        override fun copyAndConfirm(ref: ProfileRef, stamp: FileStamp, read: SlotRead): QuarantineCopy? {
            val items = (read.decoded as? StoredWatchedPayload)?.items?.size
            return WatchedQuarantine.copyAndConfirm(ref.slot, stamp, ref, items, WatchStateOwner.nowEpochMs())
        }

        override fun removeIfUnchanged(copy: QuarantineCopy): Boolean = WatchedQuarantine.removeIfUnchanged(copy)

        override fun sweepQuarantine(nowEpochMs: Long) = WatchedQuarantine.sweep(nowEpochMs)

        /** Outside every lock: the effective source, and the items store, provider keys and cursors of the payload. */
        override fun stage(ref: ProfileRef, read: SlotRead, outcome: LoadOutcome): StagedLoad<WatchedUiState> {
            // D13: the payload the queue retained for this ref wins over every outcome.
            val payload = read.retained as? StoredWatchedPayload ?: when (outcome) {
                LoadOutcome.Load, LoadOutcome.Adopt -> read.decoded as? StoredWatchedPayload
                LoadOutcome.Quarantine, LoadOutcome.LoadEmpty, LoadOutcome.Hold -> null
            } ?: StoredWatchedPayload()
            val memory = restoreWatchedMemory(payload)
            val source = effectiveWatchedSource(
                requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                connectedProviderIds = connectedWatchedProviderIds(),
            )
            return StagedLoad { txn -> installOwnedLocked(txn, memory, source) }
        }

        override fun clearLocked() {
            OwnerGuard.check("watched.clear")
            resetMemory(currentProfileId, WatchProgressSource.NUVIO_SYNC, loaded = false)
            fillMemory(restoreWatchedMemory(StoredWatchedPayload()))
        }
    }

    /**
     * D1: the install's field swap, under the commit lock (the items lock a leaf); never throws. The
     * rows go only into the owner's view, never [_uiState] (D3). Like the legacy load it stops the
     * observer, whose next merge would otherwise write into the swapped memory.
     */
    private fun installOwnedLocked(txn: OwnerTxn, memory: WatchedMemory, source: WatchProgressSource): WatchedUiState {
        OwnerGuard.check("watched.install")
        resetMemory(txn.ref?.slot ?: currentProfileId, source, loaded = true)
        fillMemory(memory)
        // D4: the observer of this load and its source generation (the install bumped it), from the next Open.
        val generation = WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched)
        val scope = accountScopeSnapshot()
        txn.afterUnlock { startBoundObserver(txn.seq, generation, scope) }
        return watchedState()
    }

    private fun persist() {
        WatchedStorage.savePayload(
            currentProfileId,
            json.encodeToString(storedPayload()),
        )
    }

    /** The tip's persisted payload of this store's memory. */
    private fun storedPayload(): StoredWatchedPayload =
        itemsStore.read { nuvioItems, providerItems, dirtyNuvioKeys, dirtyProviderKeys ->
            val providerIds = buildSet {
                addAll(providerItems.keys)
                addAll(dirtyProviderKeys.keys)
                addAll(providerFullyWatchedSeriesKeys.keys)
                addAll(providerExtraWatchedKeys.keys)
                addAll(loadedProviders)
            }
            StoredWatchedPayload(
                items = nuvioItems.values
                    .map(WatchedItem::normalizedMarkedAt)
                    .sortedByDescending { it.markedAtEpochMs },
                fullyWatchedSeriesKeys = nuvioFullyWatchedSeriesKeys,
                lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
                deltaCursorEventId = deltaCursorEventId,
                deltaInitialized = deltaInitialized,
                dirtyWatchedKeys = dirtyNuvioKeys.toSet(),
                providerPayloads = providerIds.associate { providerId ->
                    val items = providerItems[providerId]
                        .orEmpty()
                        .values
                        .map(WatchedItem::normalizedMarkedAt)
                    providerId.storageId to StoredProviderWatchedPayload(
                        itemGroups = compactProviderWatchedItems(items),
                        fullyWatchedSeriesKeys = providerFullyWatchedSeriesKeys[providerId].orEmpty(),
                        extraWatchedKeyGroups = compactExtraWatchedKeys(
                            providerExtraWatchedKeys[providerId].orEmpty(),
                        ),
                        dirtyWatchedKeys = dirtyProviderKeys[providerId].orEmpty().toSet(),
                    )
                },
            )
        }

    private fun recordSuccessfulPush(
        profileId: Int,
        operationGeneration: Long,
        items: Collection<WatchedItem>,
        ref: ProfileRef? = null,
    ) {
        // O1b D3 (4.4): barrier mode acknowledges only in a section of the ref captured with the push;
        // refused or stale, it writes nothing. The tip's profile and generation check stays inside.
        if (!IdentityGate.barrierMode) return recordSuccessfulPushLocked(null, profileId, operationGeneration, items)
        if (ref == null) return
        mutate("watched.acknowledgePush", ref) { txn -> recordSuccessfulPushLocked(txn, profileId, operationGeneration, items) }
    }

    private fun recordSuccessfulPushLocked(
        txn: OwnerTxn?,
        profileId: Int,
        operationGeneration: Long,
        items: Collection<WatchedItem>,
    ) {
        if (profileId != currentProfileId || operationGeneration != profileGeneration) return
        val latestPushed = items
            .asSequence()
            .map { item -> normalizeWatchedMarkedAtEpochMs(item.markedAtEpochMs) }
            .maxOrNull()
            ?: return
        val changed = itemsStore.update { nuvioItems, _, dirtyNuvioKeys, _ ->
            val acknowledgedDirtyKeys = acknowledgeSuccessfulWatchedPush(
                currentItems = nuvioItems,
                dirtyKeys = dirtyNuvioKeys,
                pushedItems = items,
            )
            val updatedLastSuccessfulPushEpochMs = maxOf(lastSuccessfulPushEpochMs, latestPushed)
            if (
                acknowledgedDirtyKeys == dirtyNuvioKeys &&
                updatedLastSuccessfulPushEpochMs == lastSuccessfulPushEpochMs
            ) {
                false
            } else {
                dirtyNuvioKeys.clear()
                dirtyNuvioKeys += acknowledgedDirtyKeys
                lastSuccessfulPushEpochMs = updatedLastSuccessfulPushEpochMs
                true
            }
        }
        if (changed) persistLocked(txn)
    }

    private suspend fun pushToTargetsForSource(
        profileId: Int,
        items: Collection<WatchedItem>,
        trackerHistorySync: WatchedTrackerHistorySync,
        source: WatchProgressSource,
    ): WatchedPushOutcome {
        var nuvioSyncSucceeded = false
        val succeededTrackerProviderIds = linkedSetOf<TrackingProviderId>()
        if (source.providerId == null) {
            try {
                syncAdapter.push(profileId = profileId, items = items)
                nuvioSyncSucceeded = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to push watched items to Nuvio Sync" }
            }
        }

        if (trackerHistorySync == WatchedTrackerHistorySync.Mirror) {
            TrackingProviderRegistry.connectedWatchedProviders().forEach { provider ->
                try {
                    provider.push(profileId = profileId, items = items)
                    succeededTrackerProviderIds += provider.providerId
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    log.e(error) { "Failed to push watched items to ${provider.providerId.storageId}" }
                }
            }
        }
        return WatchedPushOutcome(
            nuvioSyncSucceeded = nuvioSyncSucceeded,
            succeededTrackerProviderIds = succeededTrackerProviderIds,
        )
    }

    private suspend fun deleteFromTargetsForSource(
        profileId: Int,
        items: Collection<WatchedItem>,
        source: WatchProgressSource,
    ) {
        if (source.providerId == null) {
            try {
                syncAdapter.delete(profileId = profileId, items = items)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to delete watched items from Nuvio Sync" }
            }
        }

        TrackingProviderRegistry.connectedWatchedProviders().forEach { provider ->
            try {
                provider.delete(profileId = profileId, items = items)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to delete watched items from ${provider.providerId.storageId}" }
            }
        }
    }

    private fun accountScopeSnapshot(): CoroutineScope =
        synchronized(accountScopeLock) {
            accountScope
        }

    private fun connectedWatchedProviderIds(): Set<TrackingProviderId> =
        TrackingProviderRegistry.connectedWatchedProviders()
            .mapTo(linkedSetOf()) { provider -> provider.providerId }
}

// Fork: public (upstream: internal) — composeApp WatchedRepositoryTest consumes these cross-module.
data class WatchedSnapshotMerge(
    val items: Map<String, WatchedItem>,
    val dirtyKeys: Set<String>,
)

fun mergeWatchedSnapshot(
    serverItems: Collection<WatchedItem>,
    localItems: Collection<WatchedItem>,
    dirtyKeys: Set<String>,
    acknowledgeDirtyByPresence: Boolean = false,
): WatchedSnapshotMerge {
    val remoteByKey = serverItems
        .map(WatchedItem::normalizedMarkedAt)
        .associateBy { watchedItemKey(it.type, it.id, it.season, it.episode) }
        .toMutableMap()
    val localByKey = localItems
        .map(WatchedItem::normalizedMarkedAt)
        .associateBy { watchedItemKey(it.type, it.id, it.season, it.episode) }
    val remainingDirtyKeys = dirtyKeys
        .filterTo(mutableSetOf()) { key -> key in localByKey }

    remainingDirtyKeys.toList().forEach { key ->
        val localItem = localByKey.getValue(key)
        val remoteItem = remoteByKey[key]
        if (remoteItem == null) {
            remoteByKey[key] = localItem
        } else if (acknowledgeDirtyByPresence || remoteItem.markedAtEpochMs >= localItem.markedAtEpochMs) {
            remainingDirtyKeys -= key
        } else {
            remoteByKey[key] = localItem
        }
    }

    return WatchedSnapshotMerge(
        items = remoteByKey,
        dirtyKeys = remainingDirtyKeys,
    )
}

// Fork: public (upstream: internal) — composeApp WatchedRepositoryTest consumes this cross-module.
fun acknowledgeSuccessfulWatchedPush(
    currentItems: Map<String, WatchedItem>,
    dirtyKeys: Set<String>,
    pushedItems: Collection<WatchedItem>,
): Set<String> {
    val remainingDirtyKeys = dirtyKeys.toMutableSet()
    pushedItems
        .map(WatchedItem::normalizedMarkedAt)
        .forEach { pushedItem ->
            val key = watchedItemKey(
                type = pushedItem.type,
                id = pushedItem.id,
                season = pushedItem.season,
                episode = pushedItem.episode,
            )
            val currentItem = currentItems[key]?.normalizedMarkedAt()
            if (currentItem == null || currentItem.markedAtEpochMs <= pushedItem.markedAtEpochMs) {
                remainingDirtyKeys -= key
            }
        }
    return remainingDirtyKeys
}

fun effectiveWatchedSource(
    requestedSource: WatchProgressSource,
    connectedProviderIds: Set<TrackingProviderId>,
): WatchProgressSource = effectiveWatchProgressSource(
    requestedSource = requestedSource,
    isProviderAuthenticated = { providerId -> providerId in connectedProviderIds },
)

/** Fork shim over the provider-set overload — composeApp's WatchedRepositoryTest. */
fun effectiveWatchedSource(
    requestedSource: WatchProgressSource,
    isTraktAuthenticated: Boolean,
): WatchProgressSource = effectiveWatchedSource(
    requestedSource = requestedSource,
    connectedProviderIds = if (isTraktAuthenticated) setOf(TrackingProviderId.TRAKT) else emptySet(),
)

/** Fork shim — composeApp's WatchedModelsTest. */
fun shouldUseTraktWatchedSync(
    isAuthenticated: Boolean,
    source: WatchProgressSource,
): Boolean = effectiveWatchedSource(
    requestedSource = source,
    isTraktAuthenticated = isAuthenticated,
) == WatchProgressSource.TRAKT
