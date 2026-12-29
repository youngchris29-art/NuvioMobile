package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.rules.Publication
import com.nuvio.app.features.watchstate.PersistWriter
import com.nuvio.app.features.watchstate.StagedWrite
import com.nuvio.app.features.tracking.TrackingProgressSnapshot
import com.nuvio.app.features.tracking.ProviderLabel
import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.LoadTicket
import com.nuvio.app.features.watchstate.OwnedStore
import com.nuvio.app.features.watchstate.OwnerGuard
import com.nuvio.app.features.watchstate.OwnerPersistQueue
import com.nuvio.app.features.watchstate.OwnerTxn
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.PersistQueueControl
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.SlotRead
import com.nuvio.app.features.watchstate.StagedLoad
import com.nuvio.app.features.watchstate.TicketApply
import com.nuvio.app.features.watchstate.rules.ProgressPullExit
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.FileStamp
import com.nuvio.app.features.watchstate.rules.LoadOutcome
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.AddonsUiState
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.tracking.effectiveWatchProgressSource
import com.nuvio.app.features.tracking.providerId
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressDeltaEvent
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.SupabaseProgressSyncAdapter
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

private const val WATCH_PROGRESS_METADATA_RESOLUTION_CONCURRENCY = 4
private const val WATCH_PROGRESS_METADATA_RESOLUTION_LIMIT = 64
private const val WATCH_PROGRESS_METADATA_FETCH_ATTEMPTS = 3
private const val WATCH_PROGRESS_METADATA_ENRICHMENT_MAX_ATTEMPTS = 3
private const val WATCH_PROGRESS_METADATA_RETRY_BASE_DELAY_MS = 750L
private const val WATCH_PROGRESS_DELTA_PAGE_SIZE = 900
private const val WATCH_PROGRESS_DELTA_OPERATION_UPSERT = "upsert"
private const val WATCH_PROGRESS_DELTA_OPERATION_DELETE = "delete"
private const val WATCH_PROGRESS_REMOTE_WRITE_DEDUP_WINDOW_MS = 5_000L

private data class RemoteMetadataResolutionResult(
    val key: WatchProgressMetadataKey,
    val entries: List<WatchProgressEntry>,
    val meta: MetaDetails?,
)

/**
 * Snapshot of the state a persist will write. It is kept in memory until the background
 * write lands so a reload never observes an older file than the state we already have.
 */
internal data class PendingWatchProgressPayload(
    val sequence: Long = 0L,
    val entries: List<WatchProgressEntry>,
    val lastSuccessfulPushEpochMs: Long,
    val deltaCursorEventId: Long,
    val deltaInitialized: Boolean,
    val dirtyProgressKeys: Set<String>,
)

private data class MetadataProviderReadiness(
    val providers: List<AddonManifest>,
) {
    val fingerprint: String
        get() = providers.map(AddonManifest::transportUrl).sorted().joinToString(separator = "|")

    val isReady: Boolean
        get() = providers.isNotEmpty()
}

// Fork: public (upstream: internal) — composeApp WatchProgressIdentityTest consumes this cross-module.
class MetadataResolutionRetryCoordinator {
    private val lock = SynchronizedObject()
    private var generation = 0L
    private var activeGeneration: Long? = null
    private var activeProviderFingerprint: String? = null
    private var lastRequestedProviderFingerprint: String? = null
    private var pendingProviderFingerprint: String? = null

    fun reset() {
        synchronized(lock) {
            generation += 1L
            activeGeneration = null
            activeProviderFingerprint = null
            lastRequestedProviderFingerprint = null
            pendingProviderFingerprint = null
        }
    }

    fun invalidateActiveResolution() {
        synchronized(lock) {
            generation += 1L
            activeGeneration = null
            activeProviderFingerprint = null
            pendingProviderFingerprint = null
        }
    }

    fun requestForProviders(providerFingerprint: String): Boolean =
        synchronized(lock) {
            if (activeGeneration != null) {
                if (providerFingerprint != activeProviderFingerprint) {
                    pendingProviderFingerprint = providerFingerprint
                }
                return@synchronized false
            }
            if (providerFingerprint == lastRequestedProviderFingerprint) {
                return@synchronized false
            }

            lastRequestedProviderFingerprint = providerFingerprint
            true
        }

    fun beginResolution(providerFingerprint: String?): Long =
        synchronized(lock) {
            generation += 1L
            activeGeneration = generation
            activeProviderFingerprint = providerFingerprint
            pendingProviderFingerprint = null
            if (providerFingerprint != null) {
                lastRequestedProviderFingerprint = providerFingerprint
            }
            generation
        }

    fun providersObservedBeforeFetch(
        resolutionGeneration: Long,
        providerFingerprint: String,
    ) {
        synchronized(lock) {
            if (activeGeneration != resolutionGeneration) return@synchronized
            activeProviderFingerprint = providerFingerprint
            lastRequestedProviderFingerprint = providerFingerprint
            if (pendingProviderFingerprint == providerFingerprint) {
                pendingProviderFingerprint = null
            }
        }
    }

    fun finishResolution(
        resolutionGeneration: Long,
        currentProviderFingerprint: String?,
    ): Boolean = synchronized(lock) {
        if (activeGeneration != resolutionGeneration) return@synchronized false

        activeGeneration = null
        val shouldRetry = currentProviderFingerprint != null &&
            currentProviderFingerprint != activeProviderFingerprint &&
            (pendingProviderFingerprint != null ||
                currentProviderFingerprint != lastRequestedProviderFingerprint)
        activeProviderFingerprint = null
        pendingProviderFingerprint = null
        if (shouldRetry) {
            lastRequestedProviderFingerprint = currentProviderFingerprint
        }
        shouldRetry
    }
}

private data class WatchProgressDeltaApplyResult(
    val appliedUpserts: Int,
    val appliedDeletes: Int,
    val preservedLocalItems: Boolean,
    val changed: Boolean,
)

// Fork: public (upstream: internal) — composeApp WatchProgressIdentityTest consumes these cross-module.
enum class WatchProgressDeltaDecisionType {
    UPSERT,
    DELETE,
    PRESERVE_LOCAL,
    IGNORE,
}

data class WatchProgressDeltaDecision(
    val type: WatchProgressDeltaDecisionType,
    val updatedEntry: WatchProgressEntry? = null,
    val clearsDirtyProgress: Boolean = false,
)

fun enrichWatchProgressEntry(
    current: WatchProgressEntry,
    meta: MetaDetails,
): WatchProgressEntry {
    val episodeVideo = if (current.seasonNumber != null && current.episodeNumber != null) {
        meta.videos.firstOrNull { video ->
            video.season == current.seasonNumber && video.episode == current.episodeNumber
        }
    } else {
        null
    }
    return current.copy(
        title = meta.name.takeIf(String::isNotBlank) ?: current.title,
        poster = meta.poster?.takeIf(String::isNotBlank) ?: current.poster,
        background = meta.background?.takeIf(String::isNotBlank) ?: current.background,
        logo = meta.logo?.takeIf(String::isNotBlank) ?: current.logo,
        episodeTitle = episodeVideo?.title?.takeIf(String::isNotBlank) ?: current.episodeTitle,
        episodeThumbnail = episodeVideo?.thumbnail?.takeIf(String::isNotBlank) ?: current.episodeThumbnail,
        pauseDescription = episodeVideo?.overview?.takeIf(String::isNotBlank)
            ?: meta.description?.takeIf(String::isNotBlank)
            ?: current.pauseDescription,
    )
}

fun WatchProgressEntry.needsRemoteMetadataEnrichment(): Boolean =
    title.isBlank() ||
        title.equals(parentMetaId, ignoreCase = true) ||
        poster.isNullOrBlank() ||
        background.isNullOrBlank()

private data class RemoteProgressWriteKey(
    val profileId: Int,
    val progressKey: String,
)

private data class RemoteProgressWrite(
    val entry: WatchProgressEntry,
    val sentAtEpochMs: Long,
)

// Upstream-faithful (d0c7bff7): a suppressed write is a complete no-op — local upsert, persist,
// publish, and the completion cascade are all skipped, not just the network push. That is safe
// because suppression requires the entry to be CONTENT-IDENTICAL (everything but
// `lastUpdatedEpochMs`) to one sent < windowMs ago: the first write already persisted the same
// state, marked its key dirty, and ran the cascade. The remaining hazard is DELIVERY, not state:
// entries are recorded here at send time, before the async push resolves, and dirty keys only
// win pull merges — nothing re-pushes them. So a failed first push would silently absorb an
// identical terminal flush inside the window (Codex 2026-08-24, P1). Fork divergence from
// upstream, which has the same latent gap: `pushScrobbleToServer` rolls the key back via
// [clearEntry] on failure and retries once, re-resolving the key's freshest entry at retry time
// (`latestScrobbleForRetry`) — an absorbed flush was content-identical, so delivering the current
// state delivers the flush, while progress recorded during the delay is never regressed.
internal class RemoteProgressWriteDeduplicator(
    private val windowMs: Long = WATCH_PROGRESS_REMOTE_WRITE_DEDUP_WINDOW_MS,
) {
    private val lock = SynchronizedObject()
    private val recentWrites = mutableMapOf<RemoteProgressWriteKey, RemoteProgressWrite>()

    fun shouldSend(
        profileId: Int,
        entry: WatchProgressEntry,
        nowEpochMs: Long,
    ): Boolean = synchronized(lock) {
        recentWrites.entries.removeAll { (_, write) ->
            val elapsedMs = nowEpochMs - write.sentAtEpochMs
            elapsedMs < 0L || elapsedMs >= windowMs
        }
        val key = RemoteProgressWriteKey(
            profileId = profileId,
            progressKey = entry.resolvedProgressKey(),
        )
        val normalizedEntry = entry.copy(lastUpdatedEpochMs = 0L)
        val previous = recentWrites[key]
        if (previous?.entry == normalizedEntry) {
            return@synchronized false
        }
        recentWrites[key] = RemoteProgressWrite(
            entry = normalizedEntry,
            sentAtEpochMs = nowEpochMs,
        )
        true
    }

    // Roll back one key so an identical rewrite is no longer suppressed — the failure path of
    // an unacknowledged push (see the class comment).
    fun clearEntry(profileId: Int, progressKey: String) {
        synchronized(lock) {
            recentWrites.remove(RemoteProgressWriteKey(profileId = profileId, progressKey = progressKey))
        }
    }

    fun clear() {
        synchronized(lock) {
            recentWrites.clear()
        }
    }

    /** Ownership spec 2.6 build step: forget [profileId]'s entries (a load of that slot). */
    fun clearProfile(profileId: Int) {
        synchronized(lock) {
            recentWrites.keys.removeAll { it.profileId == profileId }
        }
    }
}

// Upstream bb94cb1c1 moved the watch-progress persist off the caller's thread: the player
// persists progress ticks from the main thread, and the JSON encode of a large history plus the
// storage write do not belong there. Each persist snapshots the state, takes a monotonic
// sequence, and encodes + writes on [scope]; a write whose sequence is not newer than what
// already landed is dropped, so a slow older encode never overwrites a newer payload.
//
// Fork divergences (upstream keeps these fields inline in the repository object):
//  - lifted into this class so the ordering rules are testable without the singleton;
//  - the "already landed" mark is per profile. Upstream's single global mark let a newer persist
//    for profile B drop a still-encoding older persist for profile A right after a switch, which
//    lost A's last write on the next launch (A's snapshot stayed only in memory);
//  - [invalidate] is fork-only: the sign-out wipe calls it so a launched-but-not-yet-written
//    encode cannot recreate the payload after the on-disk erasure;
//  - the queue also owns the read side ([latest], [update]): the load path and the cross-profile
//    helpers (a scrobble for a profile that is not loaded) start from the pending snapshot when
//    one exists, and the cross-profile writes join the same sequence ordering. Upstream's helpers
//    read and write the file directly, so an in-flight persist landing after them dropped their
//    entry, and a switch back inside that window loaded the snapshot without it for good.
//
// The write runs inside [lock], so a main-thread persist(), pending() or latest() can wait for
// one whole atomic file write (~191 KB on the Living Room box). That is the price of
// [invalidate] being able to wait for an in-progress write; [update] and [latest] also decode
// the stored file under the lock when nothing is pending, which only profile loads and
// cross-profile writes pay.
internal class WatchProgressPersistQueue(
    private val scope: CoroutineScope,
    private val encode: suspend (PendingWatchProgressPayload) -> String,
    private val write: (profileId: Int, payload: String) -> Unit,
    private val read: (profileId: Int) -> StoredWatchProgressPayload?,
) {
    private val lock = SynchronizedObject()
    private var persistSequence = 0L
    private var invalidatedThroughSequence = 0L
    private val persistedSequenceByProfile = mutableMapOf<Int, Long>()
    private val pendingPersists = mutableMapOf<Int, PendingWatchProgressPayload>()

    /** The newest snapshot for [profileId] whose write has not landed yet, if any. */
    fun pending(profileId: Int): PendingWatchProgressPayload? =
        synchronized(lock) { pendingPersists[profileId] }

    /**
     * What [profileId]'s storage will hold once every issued persist lands: the pending snapshot
     * when one is in flight (it is newer than the file), else the stored payload, else null.
     * Both reads happen under one lock hold, like [update]'s base: otherwise an [update] landing
     * between them hands the caller the pre-update file.
     */
    fun latest(profileId: Int): StoredWatchProgressPayload? =
        synchronized(lock) { pendingPersists[profileId]?.toStoredPayload() ?: read(profileId) }

    fun enqueue(profileId: Int, snapshot: PendingWatchProgressPayload): Job {
        val pending = synchronized(lock) { issue(profileId, snapshot) }
        return launchWrite(profileId, pending)
    }

    /**
     * Read-modify-write of a profile that is not loaded. [transform] gets [latest]'s payload
     * (null when nothing is stored) and returns the payload to write, or null to write nothing.
     * Base and issue happen under one lock hold, so two writers never start from the same base.
     */
    fun update(
        profileId: Int,
        transform: (StoredWatchProgressPayload?) -> StoredWatchProgressPayload?,
    ): Job? {
        val pending = synchronized(lock) {
            val base = pendingPersists[profileId]?.toStoredPayload() ?: read(profileId)
            val next = transform(base) ?: return@synchronized null
            issue(profileId, next.toPendingPayload())
        } ?: return null
        return launchWrite(profileId, pending)
    }

    // Callers hold [lock].
    private fun issue(profileId: Int, snapshot: PendingWatchProgressPayload): PendingWatchProgressPayload {
        persistSequence += 1
        return snapshot.copy(sequence = persistSequence).also { pendingPersists[profileId] = it }
    }

    private fun launchWrite(profileId: Int, pending: PendingWatchProgressPayload): Job =
        scope.launch {
            val payload = encode(pending)
            synchronized(lock) {
                val persistedSequence = maxOf(
                    invalidatedThroughSequence,
                    persistedSequenceByProfile[profileId] ?: 0L,
                )
                if (pending.sequence <= persistedSequence) return@synchronized
                persistedSequenceByProfile[profileId] = pending.sequence
                write(profileId, payload)
                if (pendingPersists[profileId]?.sequence == pending.sequence) {
                    pendingPersists.remove(profileId)
                }
            }
        }

    /**
     * Sign-out: forget every pending snapshot and drop every persist already issued. A write
     * in progress holds [lock], so this waits for it; the on-disk wipe that follows erases it.
     */
    fun invalidate() {
        synchronized(lock) {
            pendingPersists.clear()
            persistedSequenceByProfile.clear()
            invalidatedThroughSequence = persistSequence
        }
    }
}

private fun PendingWatchProgressPayload.toStoredPayload() = StoredWatchProgressPayload(
    entries = entries,
    lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
    deltaCursorEventId = deltaCursorEventId,
    deltaInitialized = deltaInitialized,
    dirtyProgressKeys = dirtyProgressKeys,
)

private fun StoredWatchProgressPayload.toPendingPayload() = PendingWatchProgressPayload(
    entries = entries,
    lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
    deltaCursorEventId = deltaCursorEventId,
    deltaInitialized = deltaInitialized,
    dirtyProgressKeys = dirtyProgressKeys,
)

// Upstream bb94cb1c1: an entry whose metadata fetch keeps failing (offline, or an id no add-on
// knows) is retried at most [maxAttempts] times per video id instead of on every upsert. Fork:
// a class (upstream inlines the map and its lock) for the same testability reason as above, and
// a fetch made before any metadata add-on was ready does not count: upstream counted those, so
// three cold-start runs ahead of the add-ons parked the rows until the next profile load.
internal class MetadataEnrichmentBackoff(
    private val maxAttempts: Int = WATCH_PROGRESS_METADATA_ENRICHMENT_MAX_ATTEMPTS,
) {
    private val lock = SynchronizedObject()
    private val attemptsByVideoId = mutableMapOf<String, Int>()

    fun isBackedOff(entry: WatchProgressEntry): Boolean =
        synchronized(lock) {
            (attemptsByVideoId[entry.videoId] ?: 0) >= maxAttempts
        }

    fun withoutBackedOff(entries: List<WatchProgressEntry>): List<WatchProgressEntry> =
        entries.filterNot(::isBackedOff)

    fun recordFailure(entries: List<WatchProgressEntry>, providersReady: Boolean) {
        if (!providersReady) return
        synchronized(lock) {
            entries.forEach { entry ->
                attemptsByVideoId[entry.videoId] = (attemptsByVideoId[entry.videoId] ?: 0) + 1
            }
        }
    }

    fun recordSuccess(entries: List<WatchProgressEntry>) {
        synchronized(lock) {
            entries.forEach { entry -> attemptsByVideoId.remove(entry.videoId) }
        }
    }

    fun clear() {
        synchronized(lock) {
            attemptsByVideoId.clear()
        }
    }
}

object WatchProgressRepository {
    private val syncScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("WatchProgressRepository"))
    private val accountScopeLock = SynchronizedObject()
    private var accountScopeJob: Job = SupervisorJob()
    private var accountScope =
        CoroutineScope(accountScopeJob + Dispatchers.Default + uncaughtCoroutineLogger("WatchProgressRepository"))
    private val log = Logger.withTag("WatchProgressRepository")

    private val _uiState = MutableStateFlow(WatchProgressUiState())
    val uiState: StateFlow<WatchProgressUiState> = _uiState.asStateFlow()

    /**
     * BUG-76: every show the user has progress on, **deliberately NOT source-projected** — the
     * union of the local store and the active provider's snapshot.
     *
     * [uiState]'s entries answer "what should Continue Watching show?", so they are scoped to the
     * active watch-progress source and correctly go empty when that provider has no history.
     * Consumers that mean "which shows does this user follow?" must not inherit that scoping:
     * `UpcomingEpisodesRepository` seeds its air-date sweep from progress ∪ library, and while it
     * read [uiState] a Trakt→Simkl flip emptied half the seed and took the whole Upcoming row down
     * with it — a row that depends on the Library, not on the progress source.
     */
    private val _followedShows = MutableStateFlow<List<WatchProgressEntry>>(emptyList())
    val followedShows: StateFlow<List<WatchProgressEntry>> = _followedShows.asStateFlow()

    // Store state of the loaded profile (2.6, inventory in o1a/inventory.md): in barrier mode each is
    // written only inside an owner section; a write after a section ends fails in strict mode.
    private var hasLoaded = false
        set(value) {
            OwnerGuard.check("hasLoaded")
            field = value
        }
    private var hasLoadedNuvioRemoteProgress = false
        set(value) {
            OwnerGuard.check("hasLoadedNuvioRemoteProgress")
            field = value
        }
    private var currentProfileId: Int = 1
        set(value) {
            OwnerGuard.check("currentProfileId")
            field = value
        }
    private var profileGeneration: Long = 0L
        set(value) {
            OwnerGuard.check("profileGeneration")
            field = value
        }
    private var activeSource: WatchProgressSource = WatchProgressSource.NUVIO_SYNC
        set(value) {
            OwnerGuard.check("activeSource")
            field = value
        }
    private val _activeSourceState = MutableStateFlow(activeSource)
    // Fork: public (upstream: internal) — composeApp HomeScreen consumes this cross-module.
    val activeSourceState: StateFlow<WatchProgressSource> = _activeSourceState.asStateFlow()
    private val entriesLock = SynchronizedObject()
    private var entriesByProgressKey: MutableMap<String, WatchProgressEntry> = mutableMapOf()
    private var dirtyProgressKeys: MutableSet<String> = mutableSetOf()
    private var metadataResolutionJob: Job? = null
    private val metadataResolutionRetryCoordinator = MetadataResolutionRetryCoordinator()
    private val metadataEnrichmentBackoff = MetadataEnrichmentBackoff()
    // Test seam (like [syncAdapter]): WatchProgressRepositoryPersistTest swaps in a queue over
    // in-memory storage to check the load path and the sign-out invalidation.
    internal var persistQueue = WatchProgressPersistQueue(
        scope = syncScope,
        encode = { pending ->
            WatchProgressCodec.encodePayload(
                entries = pending.entries,
                lastSuccessfulPushEpochMs = pending.lastSuccessfulPushEpochMs,
                deltaCursorEventId = pending.deltaCursorEventId,
                deltaInitialized = pending.deltaInitialized,
                dirtyProgressKeys = pending.dirtyProgressKeys,
            )
        },
        // A failed write is silent today: savePayload drops PayloadFileStore.save's false return.
        write = WatchProgressStorage::savePayload,
        read = { profileId ->
            WatchProgressStorage.loadPayload(profileId)
                .orEmpty()
                .trim()
                .takeIf(String::isNotEmpty)
                ?.let(WatchProgressCodec::decodePayload)
        },
    )
    private val providerMetadataOverlay = ProviderProgressMetadataOverlay()
    private val nuvioPullMutex = Mutex()
    private var lastSuccessfulPushEpochMs = 0L
        set(value) {
            OwnerGuard.check("lastSuccessfulPushEpochMs")
            field = value
        }
    // The stored delta cursor is store state like the entries (2.6): in barrier mode it is written
    // only inside an owner section, so a write after a section ends fails in strict mode (round 1 #3).
    private var deltaCursorEventId = 0L
        set(value) {
            OwnerGuard.check("deltaCursorEventId")
            field = value
        }
    private var deltaInitialized = false
        set(value) {
            OwnerGuard.check("deltaInitialized")
            field = value
        }
    private val remoteWriteDeduplicator = RemoteProgressWriteDeduplicator()
    internal var syncAdapter: ProgressSyncAdapter = SupabaseProgressSyncAdapter

    // ---- Ownership spec (O1a), barrier mode only: the owner's persist queue, the owned store the
    // load and clear steps drive, and the pull tickets. composeApp never reaches any of it (OW16).

    /** 2.6.1: one writer; every request carries the section's slot, account, seq and stamp. */
    internal val ownedPersistQueue = OwnerPersistQueue<Int, StoredWatchProgressPayload>(
        name = "progress",
        scope = syncScope,
        writer = PersistWriter { request, writeId -> progressStagedWrite(request.key, request.payload, writeId) },
    )

    /** Q13: the data write to a temporary file; the queue renames it (or discards it, abandoned). */
    private fun progressStagedWrite(slot: Int, payload: StoredWatchProgressPayload, writeId: Long): StagedWrite? =
        WatchProgressStorage.stageKey(
            watchProgressPayloadKey(slot),
            "w$writeId",
            WatchProgressCodec.encodePayload(
                entries = payload.entries,
                lastSuccessfulPushEpochMs = payload.lastSuccessfulPushEpochMs,
                deltaCursorEventId = payload.deltaCursorEventId,
                deltaInitialized = payload.deltaInitialized,
                dirtyProgressKeys = payload.dirtyProgressKeys,
                owner = payload.owner,
            ),
        )?.let(StagedWrite::of)

    /** 2.6: what the owner's load and clear steps call (installed on tvOS by the barrier router). */
    internal val ownedProgressStore: OwnedStore<WatchProgressUiState> = object : OwnedStore<WatchProgressUiState> {
        override val name = "progress"
        override val persistControl: PersistQueueControl<Int> get() = ownedPersistQueue

        override fun readSlot(slot: Int): SlotRead {
            val raw = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))?.trim()?.takeIf(String::isNotEmpty)
                ?: return SlotRead(FileFound.None, null)
            val decoded = WatchProgressCodec.decodePayload(raw)
            return SlotRead(decoded.owner?.let { FileFound.Stamped(it.toFileStamp()) } ?: FileFound.Unstamped, decoded)
        }

        override fun copyAndConfirm(ref: ProfileRef, stamp: FileStamp, read: SlotRead): QuarantineCopy? {
            val entries = (read.decoded as? StoredWatchProgressPayload)?.entries?.size
            return WatchProgressQuarantine.copyAndConfirm(ref.slot, stamp, ref, entries, WatchStateOwner.nowEpochMs())
        }

        override fun removeIfUnchanged(copy: QuarantineCopy): Boolean = WatchProgressQuarantine.removeIfUnchanged(copy)

        override fun sweepQuarantine(nowEpochMs: Long) = WatchProgressQuarantine.sweep(nowEpochMs)

        override fun stage(ref: ProfileRef, read: SlotRead, outcome: LoadOutcome): StagedLoad<WatchProgressUiState> {
            // D13: the payload the queue retained for this ref wins over every outcome.
            val payload = read.retained as? StoredWatchProgressPayload ?: when (outcome) {
                LoadOutcome.Load, LoadOutcome.Adopt -> read.decoded as? StoredWatchProgressPayload
                LoadOutcome.Quarantine, LoadOutcome.LoadEmpty, LoadOutcome.Hold -> null
            } ?: StoredWatchProgressPayload()
            val source = effectiveWatchProgressSource(
                requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                isProviderAuthenticated = ::isProgressProviderAvailable,
            )
            // Build step (W6 r1 #1), outside the commit lock: the slot's dedup entries and its
            // Continue Watching enrichment hash start over.
            remoteWriteDeduplicator.clearProfile(ref.slot)
            ContinueWatchingEnrichmentCache.resetForLoad(ref.slot)
            return StagedLoad { txn -> installOwnedLocked(txn, payload, source) }
        }

        override fun clearLocked() = clearOwnedMemoryLocked()
    }

    /** A pull's ticket and, for its exit (L2, 4.23), each data apply's outcome and whether a marking apply was reached. */
    private class BarrierPull(val ticket: LoadTicket, val slot: Int) {
        val applies = mutableListOf<TicketApply<*>>()
        var markRan = false
    }
    private val barrierPullsLock = SynchronizedObject()
    private val barrierPulls = mutableMapOf<Long, BarrierPull>()
    private var barrierPullCounter = 0L

    init {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.progressProviders().forEach { provider ->
            syncScope.launch {
                provider.changes.collectSurviving(provider.providerId.storageId, "providerChanged") {
                    if (activeSource.providerId == provider.providerId) {
                        if (IdentityGate.barrierMode) {
                            WatchStateOwner.sectionCurrentOrOwe("providerChanged", Publication.Progress, ::publish)
                        } else {
                            publish()
                        }
                        if (hasLoaded && !provider.providesCompleteMetadata) {
                            resolveRemoteMetadata()
                        }
                    } else {
                        // BUG-76: an inactive provider still feeds `followedShows`, so its
                        // changes matter here even though they must not touch `uiState` — most
                        // importantly a profile switch, which clears the outgoing profile's
                        // snapshot only after loadFromDisk() has already published.
                        publishFollowedShowsFromCollector()
                    }
                }
            }
        }

        // A connect/disconnect changes which snapshots `followedShows` may include, and it does
        // not necessarily emit through any provider's `changes`.
        syncScope.launch {
            TrackingProviderRegistry.connectedProviderIds.collectSurviving("registry", "connectedProviders") {
                publishFollowedShowsFromCollector()
            }
        }

        syncScope.launch {
            AddonRepository.uiState.collectSurviving("addons", "addonsReady") { state ->
                retryMetadataResolutionWhenAddonMetaProvidersReady(state)
            }
        }

    }

    /**
     * O1a: a long-lived collector logs and survives one failed emission, so that emission cannot end
     * the collector for the rest of the process. Cancellation still ends it (latest-wins, shutdown).
     */
    private suspend fun <T> Flow<T>.collectSurviving(provider: String, site: String, action: suspend (T) -> Unit) =
        collectLatest { value ->
            try {
                action(value)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                log.e { "[WatchState] collector emission failed provider=$provider site=$site ${error::class.simpleName}" }
            }
        }

    /** C3 (code round 1): the slot the tracking inputs were last loaded for outside a section; null since a wipe. */
    @Volatile
    private var inputsLoadedFor: Int? = null

    fun ensureLoaded() {
        // C3 (code round 1), as WR.ensureLoaded: never under a section's commit lock (a tracker's
        // credential load may read the Keychain); an action loads these inputs before its section.
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth > 0) return inputsSkippedInSection()
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::ensureLoaded)
        if (IdentityGate.barrierMode) inputsLoadedFor = IdentityRuntime.activeSlot()
        // Ownership spec 2.6: in barrier mode only the owner's load step loads.
        if (!hasLoaded && !IdentityGate.barrierMode) {
            updateActiveSource(
                effectiveWatchProgressSource(
                    requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                    isProviderAuthenticated = ::isProgressProviderAvailable,
                ),
            )
            loadFromDisk(ProfileRepository.activeProfileId)
        }
    }

    /** C3: a skipped load is right only when the section's slot had its inputs loaded before it. */
    private fun inputsSkippedInSection() {
        if (inputsLoadedFor != null && inputsLoadedFor == WatchStateOwner.loadedTxnLocked()?.ref?.slot) return
        val message = "[WatchState] progress inputs not loaded before an owner section"
        log.e { message }
        if (IdentityLocks.strictLockOrder) error(message)
    }

    fun onProfileChanged(profileId: Int) {
        if (IdentityGate.barrierMode) {
            // Ownership spec 2.6: the fan-out's watchProgress step is the owner's load step (O1a: progress).
            TrackingSettingsRepository.onProfileChanged()
            WatchStateOwner.load()
            TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::onProfileChanged)
            return
        }
        if (profileId == currentProfileId && hasLoaded) return
        // Fork: the tvOS/composeApp profile fan-out already calls TraktSettingsRepository
        // .onProfileChanged() as its own step, so the settings reload stays where it was.
        TrackingSettingsRepository.onProfileChanged()
        updateActiveSource(
            effectiveWatchProgressSource(
                requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
                isProviderAuthenticated = ::isProgressProviderAvailable,
            ),
        )
        loadFromDisk(profileId)
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::onProfileChanged)
    }

    fun clearLocalState() {
        inputsLoadedFor = null
        if (IdentityGate.barrierMode) {
            clearLocalStateOwned()
            return
        }
        val previousAccountJob = synchronized(accountScopeLock) {
            accountScopeJob.also {
                accountScopeJob = SupervisorJob()
                accountScope = CoroutineScope(
                    accountScopeJob + Dispatchers.Default + uncaughtCoroutineLogger("WatchProgressRepository"),
                )
            }
        }
        previousAccountJob.cancel()
        cancelMetadataResolution(resetProviderHistory = true)
        hasLoaded = false
        hasLoadedNuvioRemoteProgress = false
        currentProfileId = 1
        profileGeneration += 1L
        updateActiveSource(WatchProgressSource.NUVIO_SYNC)
        providerMetadataOverlay.clear()
        clearLocalEntries()
        metadataEnrichmentBackoff.clear()
        // Fork: both account wipes (TvOsAccountDataCleaner, composeApp's LocalAccountDataCleaner)
        // call this before erasing the stored payloads, so dropping in-flight persists here means
        // none can write the outgoing account's history back after that erasure. A plain profile
        // switch (loadFromDisk) keeps them: the outgoing profile's last persist must still land.
        persistQueue.invalidate()
        lastSuccessfulPushEpochMs = 0L
        deltaCursorEventId = 0L
        deltaInitialized = false
        remoteWriteDeduplicator.clear()
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::clearLocalState)
        TrackingSettingsRepository.clearLocalState()
        _uiState.value = WatchProgressUiState()
    }

    private fun loadFromDisk(profileId: Int) {
        if (IdentityGate.barrierMode) {
            log.e { "[WatchState] loadFromDisk refused in barrier mode slot=$profileId" }
            return
        }
        cancelMetadataResolution(resetProviderHistory = true)
        currentProfileId = profileId
        profileGeneration += 1L
        hasLoaded = true
        hasLoadedNuvioRemoteProgress = false
        providerMetadataOverlay.clear()
        clearLocalEntries()
        metadataEnrichmentBackoff.clear()

        // A persist still in flight is newer than the stored file: latest() prefers its snapshot.
        val storedPayload = persistQueue.latest(profileId)
        if (storedPayload != null) {
            lastSuccessfulPushEpochMs = storedPayload.lastSuccessfulPushEpochMs
            deltaCursorEventId = storedPayload.deltaCursorEventId
            deltaInitialized = storedPayload.deltaInitialized
            replaceLocalEntries(storedPayload.entries)
            replaceDirtyProgressKeys(storedPayload.dirtyProgressKeys)
        } else {
            lastSuccessfulPushEpochMs = 0L
            deltaCursorEventId = 0L
            deltaInitialized = false
        }
        log.d {
            "Loaded watch progress for profile $profileId: entries=${localEntryCount()} " +
                "deltaInitialized=$deltaInitialized cursor=$deltaCursorEventId lastPush=$lastSuccessfulPushEpochMs"
        }
        publish()
        resolveRemoteMetadata()
    }

    private fun activeOperationGeneration(profileId: Int): Long? {
        if (IdentityGate.barrierMode) return takePullTicket(profileId)
        if (ProfileRepository.activeProfileId != profileId) return null
        if (!hasLoaded || currentProfileId != profileId) {
            loadFromDisk(profileId)
        }
        return profileGeneration
    }

    private fun isActiveOperation(profileId: Int, generation: Long): Boolean =
        if (IdentityGate.barrierMode) {
            barrierPullIsCurrent(profileId, generation)
        } else {
            currentProfileId == profileId &&
                profileGeneration == generation &&
                ProfileRepository.activeProfileId == profileId
        }

    private fun isActiveMetadataTarget(
        profileId: Int,
        generation: Long,
        source: WatchProgressSource,
    ): Boolean = if (IdentityGate.barrierMode) {
        // Barrier mode: [generation] is the load seq the resolution started under (a pre-check;
        // its writes are bound to that load by their section).
        WatchStateOwner.loadedSeq() == generation && currentProfileId == profileId && activeSource == source
    } else {
        isActiveOperation(profileId, generation) && activeSource == source
    }

    suspend fun pullFromServer(profileId: Int) {
        refreshForSource(
            profileId = profileId,
            source = activeSource,
            sourceChanged = false,
            force = false,
        )
    }

    suspend fun forceSnapshotRefreshFromServer(profileId: Int) {
        refreshForSource(
            profileId = profileId,
            source = activeSource,
            sourceChanged = false,
            force = true,
        )
    }

    suspend fun selectWatchProgressSource(profileId: Int, source: WatchProgressSource) {
        WatchProgressSourceCoordinator.selectSource(profileId = profileId, source = source)
    }

    suspend fun clearLocalAndForceSnapshotRefreshFromServer(profileId: Int) {
        ContinueWatchingEnrichmentCache.clearAll(profileId)
        WatchProgressSourceCoordinator.refreshActiveSource(profileId = profileId, force = true)
    }

    internal fun activateSource(source: WatchProgressSource) {
        if (IdentityGate.barrierMode) {
            WatchStateOwner.loadedSeq()?.let { activateSourceFor(it, source) }
            return
        }
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::ensureLoaded)
        if (!hasLoaded) {
            loadFromDisk(ProfileRepository.activeProfileId)
        }
        if (activeSource == source) {
            publish()
            return
        }

        updateActiveSource(source)
        cancelMetadataResolution(resetProviderHistory = false)
        providerMetadataOverlay.clear()
        activeProgressProvider()?.onActivated() ?: run { hasLoadedNuvioRemoteProgress = false }
        publish()
        if (activeProgressProvider()?.providesCompleteMetadata != true) {
            resolveRemoteMetadata()
        }
    }

    internal suspend fun refreshForSource(
        profileId: Int,
        source: WatchProgressSource,
        sourceChanged: Boolean,
        force: Boolean,
        loadSeq: Long? = null,
    ): Boolean {
        if (IdentityGate.barrierMode) return refreshForSourceOwned(profileId, source, sourceChanged, force, loadSeq)
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded(profileId)
        ensureLoaded()
        if (currentProfileId != profileId) {
            loadFromDisk(profileId)
        }
        val operationGeneration = activeOperationGeneration(profileId) ?: run {
            log.d { "Skipping watch progress refresh for inactive profile $profileId" }
            return false
        }

        activateSource(source)
        activeProgressProvider()?.let { provider ->
            return refreshProviderSource(
                provider = provider,
                profileId = profileId,
                operationGeneration = operationGeneration,
                sourceChanged = sourceChanged,
                force = force,
            )
        }
        return refreshNuvioSource(
            profileId = profileId,
            operationGeneration = operationGeneration,
            force = force,
        )
    }

    private suspend fun refreshProviderSource(
        provider: TrackingProgressProvider,
        profileId: Int,
        operationGeneration: Long,
        sourceChanged: Boolean,
        force: Boolean,
    ): Boolean {
        if (!isProgressProviderAvailable(provider.providerId)) {
            log.d { "Skipping ${provider.providerId.storageId} progress refresh because it is unavailable" }
            return false
        }

        if (IdentityGate.barrierMode) {
            // 2.6.2 cache-first: a load installs while the phase is Applying, when Simkl and MDBList
            // give no label, so it publishes none of their rows (2.15's empty state). The first
            // refresh after settle shows the cached rows before the network: (1) in this pull's
            // apply section, under the label current then; (2) the cache is the profile's own
            // (Simkl snapshotIfLive's stamp, MDBList's projection scope); (3) only through the
            // owner's labelled read into WatchView (publish); (4) a later switch ends this pull's
            // ticket, so the apply is refused and nothing is published.
            applyPull(profileId, operationGeneration, "providerCached") {
                if (activeSource.providerId == provider.providerId) publish()
            }
        }
        return try {
            provider.refresh(force = force, sourceChanged = sourceChanged)
            // L2 (4.23, 2b-1): the result is read before the marking apply, so a failed fetch is never marked.
            val fetchOk = provider.snapshot().let { it.hasLoadedRemoteProgress && it.errorMessage == null }
            if (IdentityGate.barrierMode) {
                applyPull(profileId, operationGeneration, "providerRefresh", marks = fetchOk) {
                    if (activeSource.providerId == provider.providerId) publish()
                }
            } else if (
                isActiveOperation(profileId, operationGeneration) &&
                activeSource.providerId == provider.providerId
            ) {
                publish()
            }
            fetchOk
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "Failed to refresh ${provider.providerId.storageId} watch progress" }
            false
        }
    }

    private fun activeProgressProvider(): TrackingProgressProvider? =
        activeSource.providerId?.let(TrackingProviderRegistry::progressProvider)

    private fun isProgressProviderAvailable(providerId: TrackingProviderId): Boolean =
        TrackingProviderRegistry.progressProvider(providerId) != null &&
            (providerAuthenticatedForTest?.invoke(providerId) ?: TrackingProviderRegistry.isAuthenticated(providerId))

    // Test seams (T11 barrier sweep): null in production.
    internal var nuvioSignedInForTest: (() -> Boolean)? = null
    internal var providerAuthenticatedForTest: ((TrackingProviderId) -> Boolean)? = null
    /** Tests: called each time [publishFollowedShows] recomputes the followed-shows row. Null in production. */
    internal var followedShowsRecomputedForTest: (() -> Unit)? = null
    internal var metaFetcher: suspend (String, String) -> MetaDetails? = { type, id -> MetaDetailsRepository.fetch(type, id) }
    internal fun resetMetaFetcherForTest() {
        metaFetcher = { type, id -> MetaDetailsRepository.fetch(type, id) }
    }

    private suspend fun removeProviderProgress(
        provider: TrackingProgressProvider,
        entries: Collection<WatchProgressEntry>,
        reason: String,
        captured: ProviderLabel? = null,
    ) {
        try {
            if (IdentityGate.barrierMode) provider.removeProgress(entries, captured) else provider.removeProgress(entries)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "Failed to $reason from ${provider.providerId.storageId}" }
        }
    }

    private suspend fun refreshNuvioSource(
        profileId: Int,
        operationGeneration: Long,
        force: Boolean,
    ): Boolean {
        val authState = AuthRepository.state.value
        val signedIn = nuvioSignedInForTest?.invoke() ?: (authState is AuthState.Authenticated && !authState.isAnonymous)
        if (!signedIn) {
            // There is no upstream source for this account, so local state is authoritative.
            if (IdentityGate.barrierMode) {
                applyPull(profileId, operationGeneration, "localSource", marks = true) {
                    hasLoadedNuvioRemoteProgress = true
                    publish()
                }
                return true
            }
            hasLoadedNuvioRemoteProgress = true
            publish()
            return true
        }

        return nuvioPullMutex.withLock {
            try {
                if (force) {
                    pullNuvioSnapshotFromServer(
                        profileId = profileId,
                        operationGeneration = operationGeneration,
                    )
                } else {
                    pullSupabaseDeltaFromServer(
                        profileId = profileId,
                        operationGeneration = operationGeneration,
                    )
                }
                true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to refresh Nuvio watch progress" }
                false
            }
        }
    }

    private suspend fun pullNuvioSnapshotFromServer(
        profileId: Int,
        operationGeneration: Long,
    ) {
        val cursorBeforeSnapshot = try {
            syncAdapter.getDeltaCursor(profileId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Watch progress cursor unavailable during snapshot refresh: ${error.message}" }
            null
        }

        pullFullFromAdapter(
            profileId = profileId,
            resetDeltaState = cursorBeforeSnapshot == null,
            operationGeneration = operationGeneration,
            preserveLocalEntries = true,
            cursorAfter = cursorBeforeSnapshot,
        )
    }

    private suspend fun pullSupabaseDeltaFromServer(
        profileId: Int,
        operationGeneration: Long,
    ) {
        if (!isActiveOperation(profileId, operationGeneration)) return
        log.d {
            "Watch progress delta sync start: profile=$profileId entries=${localEntryCount()} " +
                "deltaInitialized=$deltaInitialized cursor=$deltaCursorEventId lastPush=$lastSuccessfulPushEpochMs"
        }
        if (!deltaInitialized) {
            log.d { "Watch progress delta not initialized for profile $profileId; requesting cursor before snapshot" }
            val cursorBeforeSnapshot = try {
                syncAdapter.getDeltaCursor(profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.w { "Watch progress delta cursor unavailable, falling back to full pull: ${error.message}" }
                null
            }
            if (cursorBeforeSnapshot == null) {
                log.d { "Watch progress delta cursor unavailable for profile $profileId; using snapshot fallback" }
                pullFullFromAdapter(
                    profileId = profileId,
                    resetDeltaState = true,
                    operationGeneration = operationGeneration,
                )
                return
            }

            log.d { "Watch progress delta cursor before snapshot for profile $profileId is $cursorBeforeSnapshot" }
            pullFullFromAdapter(
                profileId = profileId,
                resetDeltaState = false,
                operationGeneration = operationGeneration,
                cursorAfter = cursorBeforeSnapshot,
            )
            return
        }

        var cursor = deltaCursorEventId
        var changed = false
        var totalUpserts = 0
        var totalDeletes = 0
        var preservedLocalItems = false
        var cursorAdvanced = false
        var page = 1

        while (true) {
            log.d { "Pulling watch progress delta page $page for profile $profileId from cursor $cursor" }
            val events = try {
                syncAdapter.pullDelta(
                    profileId = profileId,
                    sinceEventId = cursor,
                    limit = WATCH_PROGRESS_DELTA_PAGE_SIZE,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.w { "Watch progress delta pull unavailable, falling back to full pull: ${error.message}" }
                pullFullFromAdapter(
                    profileId = profileId,
                    resetDeltaState = true,
                    operationGeneration = operationGeneration,
                )
                return
            }
            if (!isActiveOperation(profileId, operationGeneration)) return
            if (events.isEmpty()) {
                log.d { "Watch progress delta page $page returned no events for profile $profileId at cursor $cursor" }
                break
            }

            val firstEvent = events.firstOrNull()?.eventId
            val lastEvent = events.lastOrNull()?.eventId
            val eventUpserts = events.count { it.operation.equals(WATCH_PROGRESS_DELTA_OPERATION_UPSERT, ignoreCase = true) }
            val eventDeletes = events.count { it.operation.equals(WATCH_PROGRESS_DELTA_OPERATION_DELETE, ignoreCase = true) }
            log.d {
                "Watch progress delta page $page fetched ${events.size} events for profile $profileId " +
                    "first=$firstEvent last=$lastEvent upserts=$eventUpserts deletes=$eventDeletes"
            }

            val pageStartCursor = cursor
            val pageResult = applyPull(profileId, operationGeneration, "deltaPage", cursor = pageStartCursor) {
                applyWatchProgressDeltaEvents(events = events).also { result ->
                    deltaCursorEventId = maxOf(pageStartCursor, events.maxOf { it.eventId })
                    deltaInitialized = true
                }
            } ?: return
            changed = pageResult.changed || changed
            totalUpserts += pageResult.appliedUpserts
            totalDeletes += pageResult.appliedDeletes
            preservedLocalItems = preservedLocalItems || pageResult.preservedLocalItems
            val previousCursor = cursor
            cursor = maxOf(cursor, events.maxOf { it.eventId })
            cursorAdvanced = cursorAdvanced || cursor > previousCursor
            // The stored cursor was written inside the page's section (2.6): a write here, after the
            // unlock, could land on another load's cursor.
            log.d {
                "Watch progress delta page $page applied for profile $profileId: " +
                    "appliedUpserts=${pageResult.appliedUpserts} appliedDeletes=${pageResult.appliedDeletes} " +
                    "preservedLocal=${pageResult.preservedLocalItems} newCursor=$cursor"
            }

            if (events.size < WATCH_PROGRESS_DELTA_PAGE_SIZE) break
            page += 1
        }

        applyOwned(profileId, operationGeneration, "deltaFinish", marks = true) {
            hasLoaded = true
            val remoteReadinessChanged = !hasLoadedNuvioRemoteProgress
            hasLoadedNuvioRemoteProgress = true
            if (changed || remoteReadinessChanged) {
                publish()
            }
            if (changed || cursorAdvanced) {
                persist()
            }
            if (changed) {
                resolveRemoteMetadata()
            }
        } ?: return
        log.d {
            "Watch progress delta sync finished for profile $profileId: changed=$changed " +
                "appliedUpserts=$totalUpserts appliedDeletes=$totalDeletes preservedLocal=$preservedLocalItems " +
                "cursor=$deltaCursorEventId entries=${localEntryCount()}"
        }
    }

    /**
     * O1b 4.24 P18 (3a3-1): [cursorAfter], the delta cursor read before this snapshot (exclusive with
     * [resetDeltaState]), moves only in this snapshot's own section, before its `persist()`: a refused snapshot moves nothing.
     */
    private suspend fun pullFullFromAdapter(
        profileId: Int,
        resetDeltaState: Boolean,
        operationGeneration: Long,
        preserveLocalEntries: Boolean = true,
        cursorAfter: Long? = null,
    ) {
        val serverEntries = syncAdapter.pull(profileId = profileId)
        if (!isActiveOperation(profileId, operationGeneration)) return
        applyPull(profileId, operationGeneration, "snapshot", marks = true) {
            if (cursorAfter != null) { deltaCursorEventId = cursorAfter; deltaInitialized = true }
            applySnapshotPull(profileId, serverEntries, resetDeltaState, preserveLocalEntries)
        }
    }

    private fun applySnapshotPull(
        profileId: Int,
        serverEntries: List<ProgressSyncRecord>,
        resetDeltaState: Boolean,
        preserveLocalEntries: Boolean,
    ) {
        log.d {
            "Watch progress snapshot fetched ${serverEntries.size} entries for profile $profileId " +
                "resetDeltaState=$resetDeltaState preserveLocalEntries=$preserveLocalEntries"
        }
        val localBeforePull = localEntriesSnapshot()
        val reconciliation = reconcileLocalProgressKeysWithSnapshot(
            serverEntries = serverEntries,
            localEntries = localBeforePull,
        )
        migrateDirtyProgressKeys(reconciliation.migratedKeys)
        val dirtyBeforeApply = dirtyProgressKeysSnapshot()
        val updatedEntries = if (preserveLocalEntries) {
            mergeWatchProgressEntriesPreservingUnsynced(
                serverEntries = serverEntries,
                localEntries = reconciliation.entries,
                dirtyProgressKeys = dirtyBeforeApply,
            )
        } else {
            val newestRemoteByKey = linkedMapOf<String, WatchProgressEntry>()
            serverEntries.forEach { record ->
                val key = record.resolvedProgressKey()
                val candidate = record.toWatchProgressEntry(cached = null)
                val existing = newestRemoteByKey[key]
                if (existing == null || candidate.isFresherThan(existing)) {
                    newestRemoteByKey[key] = candidate
                }
            }
            newestRemoteByKey
        }
        replaceLocalEntries(updatedEntries)
        acknowledgeDirtyProgressFromSnapshot(
            serverEntries = serverEntries,
            localEntriesBeforeApply = reconciliation.entries,
            dirtyKeysBeforeApply = dirtyBeforeApply,
        )
        if (resetDeltaState) {
            deltaCursorEventId = 0L
            deltaInitialized = false
        }
        hasLoaded = true
        hasLoadedNuvioRemoteProgress = true
        publish()
        persist()
        resolveRemoteMetadata()
        log.d {
            "Watch progress snapshot applied for profile $profileId: entries=${localEntryCount()} " +
                "deltaInitialized=$deltaInitialized cursor=$deltaCursorEventId"
        }
    }

    private fun applyWatchProgressDeltaEvents(
        events: Collection<ProgressDeltaEvent>,
    ): WatchProgressDeltaApplyResult {
        var changed = false
        var appliedUpserts = 0
        var appliedDeletes = 0
        var preservedLocalItems = false
        val latestEventByProgressKey = linkedMapOf<String, ProgressDeltaEvent>()
        events.sortedBy(ProgressDeltaEvent::eventId).forEach { event ->
            val progressKey = event.resolvedProgressKey()
            if (progressKey.isBlank()) {
                return@forEach
            }
            when (event.operation.lowercase()) {
                WATCH_PROGRESS_DELTA_OPERATION_DELETE -> {
                    latestEventByProgressKey[progressKey] = event
                }
                WATCH_PROGRESS_DELTA_OPERATION_UPSERT -> {
                    if (event.videoId.isNotBlank()) {
                        latestEventByProgressKey[progressKey] = event
                    }
                }
                else -> Unit
            }
        }

        latestEventByProgressKey.forEach { (progressKey, event) ->
            val current = localEntry(progressKey)
            val decision = decideWatchProgressDeltaEvent(
                current = current,
                event = event,
                isLocalDirty = progressKey in dirtyProgressKeysSnapshot(),
            )
            when (decision.type) {
                WatchProgressDeltaDecisionType.UPSERT -> {
                    upsertLocalEntry(requireNotNull(decision.updatedEntry))
                    changed = true
                    appliedUpserts += 1
                }
                WatchProgressDeltaDecisionType.DELETE -> {
                    if (removeLocalEntry(progressKey) != null) {
                        changed = true
                        appliedDeletes += 1
                    }
                }
                WatchProgressDeltaDecisionType.PRESERVE_LOCAL -> {
                    preservedLocalItems = true
                }
                WatchProgressDeltaDecisionType.IGNORE -> Unit
            }
            if (decision.clearsDirtyProgress) {
                clearProgressDirty(progressKey)
            }
        }
        return WatchProgressDeltaApplyResult(
            appliedUpserts = appliedUpserts,
            appliedDeletes = appliedDeletes,
            preservedLocalItems = preservedLocalItems,
            changed = changed,
        )
    }

    fun decideWatchProgressDeltaEvent(
        current: WatchProgressEntry?,
        event: ProgressDeltaEvent,
        isLocalDirty: Boolean,
    ): WatchProgressDeltaDecision = when (event.operation.lowercase()) {
        WATCH_PROGRESS_DELTA_OPERATION_UPSERT -> {
            if (event.videoId.isBlank()) {
                WatchProgressDeltaDecision(WatchProgressDeltaDecisionType.IGNORE)
            } else {
                val updated = event.toProgressSyncRecord().toWatchProgressEntry(cached = current)
                when {
                    current == null ->
                        WatchProgressDeltaDecision(
                            type = WatchProgressDeltaDecisionType.UPSERT,
                            updatedEntry = updated,
                            clearsDirtyProgress = true,
                        )
                    isLocalDirty && current.isFresherThan(updated) ->
                        WatchProgressDeltaDecision(WatchProgressDeltaDecisionType.PRESERVE_LOCAL)
                    current == updated ->
                        WatchProgressDeltaDecision(
                            type = WatchProgressDeltaDecisionType.IGNORE,
                            clearsDirtyProgress = true,
                        )
                    else -> WatchProgressDeltaDecision(
                        type = WatchProgressDeltaDecisionType.UPSERT,
                        updatedEntry = updated,
                        clearsDirtyProgress = true,
                    )
                }
            }
        }
        WATCH_PROGRESS_DELTA_OPERATION_DELETE -> when {
            current == null -> WatchProgressDeltaDecision(WatchProgressDeltaDecisionType.IGNORE)
            isLocalDirty -> WatchProgressDeltaDecision(WatchProgressDeltaDecisionType.PRESERVE_LOCAL)
            else -> WatchProgressDeltaDecision(
                type = WatchProgressDeltaDecisionType.DELETE,
                clearsDirtyProgress = true,
            )
        }
        else -> WatchProgressDeltaDecision(WatchProgressDeltaDecisionType.IGNORE)
    }

    private fun ProgressSyncRecord.toWatchProgressEntry(cached: WatchProgressEntry?): WatchProgressEntry =
        WatchProgressEntry(
            contentType = contentType,
            parentMetaId = contentId,
            parentMetaType = cached?.parentMetaType ?: contentType,
            videoId = videoId,
            title = cached?.title?.takeIf { it.isNotBlank() } ?: contentId,
            logo = cached?.logo,
            poster = cached?.poster,
            background = cached?.background,
            seasonNumber = season,
            episodeNumber = episode,
            episodeTitle = cached?.episodeTitle,
            episodeThumbnail = cached?.episodeThumbnail,
            lastPositionMs = position,
            durationMs = duration,
            lastUpdatedEpochMs = lastWatched,
            providerName = cached?.providerName,
            providerAddonId = cached?.providerAddonId,
            lastStreamTitle = cached?.lastStreamTitle,
            lastStreamSubtitle = cached?.lastStreamSubtitle,
            pauseDescription = cached?.pauseDescription,
            lastSourceUrl = cached?.lastSourceUrl,
            isCompleted = isWatchProgressComplete(position, duration, false),
            progressKey = resolvedProgressKey(),
        )

    private fun ProgressDeltaEvent.toProgressSyncRecord(): ProgressSyncRecord =
        ProgressSyncRecord(
            progressKey = progressKey,
            contentId = contentId,
            contentType = contentType,
            videoId = videoId,
            season = season,
            episode = episode,
            position = position,
            duration = duration,
            lastWatched = lastWatched,
        )

    fun mergeWatchProgressEntriesPreservingUnsynced(
        serverEntries: Collection<ProgressSyncRecord>,
        localEntries: Collection<WatchProgressEntry>,
        dirtyProgressKeys: Set<String>,
    ): Map<String, WatchProgressEntry> {
        val reconciliation = reconcileLocalProgressKeysWithSnapshot(
            serverEntries = serverEntries,
            localEntries = localEntries,
        )
        val effectiveDirtyKeys = dirtyProgressKeys.mapTo(mutableSetOf()) { key ->
            reconciliation.migratedKeys[key] ?: key
        }
        val localByProgressKey = reconciliation.entries.newestByProgressKey()
        val merged = linkedMapOf<String, WatchProgressEntry>()
        serverEntries.forEach { record ->
            val progressKey = record.resolvedProgressKey()
            val candidate = record.toWatchProgressEntry(cached = localByProgressKey[progressKey])
            val existing = merged[progressKey]
            if (existing == null || candidate.isFresherThan(existing)) {
                merged[progressKey] = candidate
            }
        }

        localByProgressKey.forEach { (progressKey, localEntry) ->
            val remoteEntry = merged[progressKey]
            if (progressKey !in effectiveDirtyKeys) return@forEach
            if (remoteEntry == null || localEntry.isFresherThan(remoteEntry)) {
                merged[progressKey] = localEntry
            }
        }

        return merged
    }

    private fun retryMetadataResolutionWhenAddonMetaProvidersReady(state: AddonsUiState) {
        if (!hasLoaded || activeProgressProvider()?.providesCompleteMetadata == true) return

        val readiness = state.metadataProviderReadiness()
        if (!readiness.isReady) return

        val fingerprint = readiness.fingerprint
        if (!metadataResolutionRetryCoordinator.requestForProviders(fingerprint)) return
        resolveRemoteMetadata()
    }

    private fun cancelMetadataResolution(resetProviderHistory: Boolean) {
        if (resetProviderHistory) {
            metadataResolutionRetryCoordinator.reset()
        } else {
            metadataResolutionRetryCoordinator.invalidateActiveResolution()
        }
        metadataResolutionJob?.cancel()
        metadataResolutionJob = null
    }

    private fun resolveRemoteMetadata() {
        // This prefix runs on the CALLER'S thread — during profile selection that is the Swift
        // main thread, where an escaped Kotlin exception aborts at the KMP boundary. Metadata
        // enrichment is best-effort, so degrade to a log instead (tester crash-loop 2026-07-21:
        // account-add pull → persisted entries needing enrichment → crash on every profile select).
        try {
            resolveRemoteMetadataUnsafe()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "Failed to start remote metadata resolution" }
        }
    }

    private fun resolveRemoteMetadataUnsafe() {
        // Barrier mode: a resolution started inside a section starts after its unlock (2.11).
        if (IdentityGate.barrierMode && IdentityLocks.commitDepth > 0) {
            IdentityLocks.afterCommitUnlock { resolveRemoteMetadata() }
            return
        }
        val targetProfileId = currentProfileId
        val targetGeneration = if (IdentityGate.barrierMode) WatchStateOwner.loadedSeq() ?: return else profileGeneration
        val targetSource = activeSource
        val targetProvider = activeProgressProvider()
        // Fork: a provider that already ships display-ready metadata (Trakt) must not pull the
        // whole continue-watching list through MetaDetailsRepository on every profile load — that
        // is network the shipped build never issued. Only rows the provider cannot represent
        // (`kitsu:`, `mal:`, …), which come from local storage, stay in the candidate set.
        val displayReadyProvider = targetProvider
            ?.takeIf(TrackingProgressProvider::providesCompleteMetadata)
        val missingMetadataEntries = currentEntries()
            .filter(WatchProgressEntry::needsRemoteMetadataEnrichment)
            .filter { entry ->
                displayReadyProvider?.canRepresentContentId(entry.parentMetaId) != true
            }
            .let(metadataEnrichmentBackoff::withoutBackedOff)
        val entriesToResolve = missingMetadataEntries.continueWatchingEntries(
            limit = WATCH_PROGRESS_METADATA_RESOLUTION_LIMIT,
        )
        val needsResolution = entriesToResolve
            .groupBy(WatchProgressEntry::metadataKey)

        if (needsResolution.isEmpty()) return

        val providersAtStart = AddonRepository.uiState.value.metadataProviderReadiness()
        val resolutionGeneration = metadataResolutionRetryCoordinator.beginResolution(
            providerFingerprint = providersAtStart.fingerprint.takeIf { providersAtStart.isReady },
        )
        metadataResolutionJob?.cancel()
        metadataResolutionJob = syncScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!isActiveMetadataTarget(targetProfileId, targetGeneration, targetSource)) return@launch
                AddonRepository.initialize()
                val providerReadiness = AddonRepository.uiState.value.metadataProviderReadiness()
                if (providerReadiness.isReady) {
                    metadataResolutionRetryCoordinator.providersObservedBeforeFetch(
                        resolutionGeneration = resolutionGeneration,
                        providerFingerprint = providerReadiness.fingerprint,
                    )
                }
                val semaphore = Semaphore(WATCH_PROGRESS_METADATA_RESOLUTION_CONCURRENCY)
                val resolutionResults = Channel<RemoteMetadataResolutionResult>(Channel.UNLIMITED)
                needsResolution.forEach { (key, entries) ->
                    launch {
                        val result = semaphore.withPermit {
                            fetchRemoteMetadataGroup(key = key, entries = entries)
                        }
                        resolutionResults.send(result)
                    }
                }

                var resolvedEntries = 0
                var persistedEntries = 0
                repeat(needsResolution.size) {
                    val result = resolutionResults.receive()
                    ensureActive()
                    if (IdentityGate.barrierMode) {
                        val applied = applyMetadataResultOwned(result, targetProfileId, targetGeneration, targetSource, providerReadiness.isReady)
                            ?: return@launch
                        resolvedEntries += applied.first
                        persistedEntries += applied.second
                        return@repeat
                    }
                    if (!isActiveMetadataTarget(targetProfileId, targetGeneration, targetSource)) return@launch
                    val meta = result.meta
                    if (meta == null) {
                        metadataEnrichmentBackoff.recordFailure(
                            entries = result.entries,
                            providersReady = providerReadiness.isReady,
                        )
                        return@repeat
                    }
                    metadataEnrichmentBackoff.recordSuccess(result.entries)

                    // Rows backed by local storage keep the shipped path: enrich in place and
                    // persist. Rows that exist only inside a provider projection are read-only, so
                    // their metadata lands in the overlay and is re-applied on every read instead.
                    var appliedLocalEntries = 0
                    var providerOwnedEntries = 0
                    for (entry in result.entries) {
                        val current = localEntry(entry.resolvedProgressKey())
                        if (current == null) {
                            providerOwnedEntries += 1
                            continue
                        }
                        val enriched = enrichWatchProgressEntry(current = current, meta = meta)
                        if (enriched == current) continue
                        upsertLocalEntry(enriched)
                        appliedLocalEntries += 1
                    }
                    var appliedEntries = appliedLocalEntries
                    if (
                        targetSource.providerId != null &&
                        providerOwnedEntries > 0 &&
                        providerMetadataOverlay.put(targetSource, result.key, meta)
                    ) {
                        appliedEntries += providerOwnedEntries
                    }
                    if (appliedEntries == 0) return@repeat

                    resolvedEntries += appliedEntries
                    persistedEntries += appliedLocalEntries

                    if (isActiveMetadataTarget(targetProfileId, targetGeneration, targetSource)) {
                        publish()
                    }
                }
                resolutionResults.close()
                if (IdentityGate.barrierMode) {
                    if (persistedEntries > 0) {
                        WatchStateOwner.section(Binding.Load(targetGeneration), "metadataPersist") {
                            if (activeSource == targetSource && currentProfileId == targetProfileId) persist()
                        }
                    }
                } else if (
                    persistedEntries > 0 &&
                    isActiveMetadataTarget(targetProfileId, targetGeneration, targetSource)
                ) {
                    persist()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Escaping here would reach the scope's uncaught handler; enrichment is
                // best-effort, so log and let the retry coordinator decide in `finally`.
                log.e(error) { "Remote metadata resolution failed" }
            } finally {
                runCatching {
                    val currentReadiness = AddonRepository.uiState.value.metadataProviderReadiness()
                    val shouldRetry = metadataResolutionRetryCoordinator.finishResolution(
                        resolutionGeneration = resolutionGeneration,
                        currentProviderFingerprint = currentReadiness.fingerprint.takeIf { currentReadiness.isReady },
                    )
                    if (shouldRetry && hasLoaded && activeProgressProvider()?.providesCompleteMetadata != true) {
                        resolveRemoteMetadata()
                    }
                }.onFailure { error ->
                    if (error is CancellationException) return@onFailure
                    log.e(error) { "Remote metadata resolution retry bookkeeping failed" }
                }
            }
        }
        metadataResolutionJob?.start()
    }

    private suspend fun fetchRemoteMetadataGroup(
        key: WatchProgressMetadataKey,
        entries: List<WatchProgressEntry>,
    ): RemoteMetadataResolutionResult {
        var meta: MetaDetails? = null
        for (attempt in 1..WATCH_PROGRESS_METADATA_FETCH_ATTEMPTS) {
            if (attempt > 1) {
                val retryDelayMs = WATCH_PROGRESS_METADATA_RETRY_BASE_DELAY_MS *
                    (1L shl (attempt - 2))
                delay(retryDelayMs)
            }
            meta = try {
                metaFetcher(key.metaType, key.metaId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                null
            }
            if (meta != null) break
        }
        return RemoteMetadataResolutionResult(
            key = key,
            entries = entries,
            meta = meta,
        )
    }

    fun upsertPlaybackProgress(
        session: WatchProgressPlaybackSession,
        snapshot: PlayerPlaybackSnapshot,
        syncRemote: Boolean = true,
    ) {
        ensureLoaded()
        upsert(session = session, snapshot = snapshot, persist = true, syncRemote = syncRemote)
    }

    fun flushPlaybackProgress(
        session: WatchProgressPlaybackSession,
        snapshot: PlayerPlaybackSnapshot,
        syncRemote: Boolean = true,
    ) {
        ensureLoaded()
        upsert(session = session, snapshot = snapshot, persist = true, syncRemote = syncRemote)
    }

    /**
     * O2 Stage A, A5: a built-in player's save, bound to the viewing's [owner]. One top-level section on
     * `Binding.Profile(owner.ref)` writes the row (and a completing final's watched mark) into the owner's
     * slot, or nothing; only a signed-in `Final` sends ([FinalSaveDecision]). Refused, deferred or
     * phase-rejected: nothing written or sent, one `player save dropped` line.
     *
     * Callable inside an owner section too (the section nests in the caller's commit hold; its pushes
     * start after the outermost unlock). There it must never wait on a section it is itself inside, nor
     * suspend on the profile lane; it does neither, and it loads no inputs (`ensureLoaded` skips inside a
     * section, which is how a test reaches "tracking settings not loaded"). So the owner's inputs must have
     * been loaded before the section: nested with them unloaded, it throws as every owner section does.
     */
    fun savePlayback(
        owner: PlaybackOwner,
        kind: PlayerSaveKind,
        session: WatchProgressPlaybackSession,
        snapshot: PlayerPlaybackSnapshot,
    ) {
        ensureLoaded()
        val slot = owner.ref.slot
        val sends = FinalSaveDecision.sends(kind, owner.ref.account)
        val result = WatchStateOwner.section(Binding.Profile(owner.ref), "savePlayback") {
            val pushed = upsert(
                session = session.copy(profileId = slot), snapshot = snapshot, persist = true, syncRemote = sends,
                remoteDedup = false, player = kind,
            )
            if (kind != PlayerSaveKind.Final) return@section
            val provider = activeProgressProvider()
            when {
                owner.ref.account is AccountKey.Guest -> log.i { "[WatchState] final local slot=$slot reason=guest" }
                sends && pushed -> log.i { "[WatchState] final queued slot=$slot" }
            }
            if (sends && provider != null && isWatchProgressComplete(snapshot.positionMs, snapshot.durationMs, snapshot.isEnded)) {
                val watched = if (provider.ownsCompletedHistoryProjection) "provider" else "source"
                log.i { "[WatchState] final completed slot=$slot watched=$watched" }
            }
        }
        val reason = when (result) {
            is SectionResult.Done -> return
            is SectionResult.Refused -> result.reason.name
            is SectionResult.Deferred -> result.reason.name
            is SectionResult.PhaseRejected -> result.reason.name
        }
        log.i { "[WatchState] player save dropped kind=${kind.name.lowercase()} slot=$slot reason=$reason" }
    }

    fun clearProgress(videoId: String, parentMetaId: String? = null) {
        clearProgress(videoIds = listOf(videoId), parentMetaId = parentMetaId)
    }

    fun clearProgress(
        videoIds: Collection<String>,
        parentMetaId: String? = null,
    ) {
        ensureLoaded()
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            WatchStateOwner.sectionCurrent("clearProgress") { clearProgress(videoIds, parentMetaId) }
            return
        }
        if (videoIds.isEmpty()) return

        activeProgressProvider()?.let { provider ->
            val entriesToRemove = currentEntries().filter { entry ->
                entry.videoId in videoIds &&
                    (parentMetaId == null || entry.parentMetaId == parentMetaId)
            }
            clearRows(provider, entriesToRemove.map(::RowClear), byVideoId = videoIds.takeIf { parentMetaId == null })
            return
        }

        val removedEntries = removeLocalEntriesForVideoIds(
            videoIds = videoIds,
            parentMetaId = parentMetaId,
        )
        if (removedEntries.isNotEmpty()) {
            publish()
            persist()
            pushDeleteToServer(removedEntries)
        }
    }

    fun removeProgress(
        contentId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ) {
        ensureLoaded()
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            WatchStateOwner.sectionCurrent("removeProgress") { removeProgress(contentId, seasonNumber, episodeNumber) }
            return
        }
        val normalizedContentId = contentId.trim()
        if (normalizedContentId.isBlank()) return

        val entriesToRemove = currentEntries().filter { entry ->
            if (entry.parentMetaId != normalizedContentId) {
                false
            } else if (seasonNumber != null && episodeNumber != null) {
                entry.seasonNumber == seasonNumber && entry.episodeNumber == episodeNumber
            } else {
                true
            }
        }
        if (entriesToRemove.isEmpty()) return

        activeProgressProvider()?.let { provider ->
            val locallyRemovedEntries = removeStoredLocalEntries(entriesToRemove)
            provider.applyOptimisticRemoval(entriesToRemove)
            if (locallyRemovedEntries.isNotEmpty()) persist()
            publish()
            launchProviderRemoval(provider, entriesToRemove, "remove playback progress")
            return
        }
        removeLocalRows(entriesToRemove)
    }

    /** Clears the rows [select] picks from the current ones, in one pass; the tracker's half is [trackerRowClears]. */
    internal fun removeRows(select: (List<WatchProgressEntry>) -> Collection<RowClear>) {
        ensureLoaded()
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            WatchStateOwner.sectionCurrent("removeRows") { removeRows(select) }
            return
        }
        val clears = select(currentEntries()).distinct()
        if (clears.isEmpty()) return
        val provider = activeProgressProvider() ?: return removeLocalRows(clears.map { it.row })
        clearRows(provider, clears)
    }

    /** [byVideoId]: the caller named video ids without a title, so the tracker's rows held here go by those. */
    private fun clearRows(provider: TrackingProgressProvider, clears: List<RowClear>, byVideoId: Collection<String>? = null) {
        val locallyRemovedEntries = removeStoredLocalEntries(clears.map { it.row })
        val tracker = trackerRowClears(clears, provider::removalNamesOneItem)
        if (byVideoId == null) provider.applyOptimisticRemoval(tracker.send)
        provider.applyOptimisticRemovalByVideoIds(byVideoId ?: tracker.videoIds)
        if (locallyRemovedEntries.isNotEmpty()) persist()
        publish()
        if (tracker.send.isNotEmpty()) launchProviderRemoval(provider, tracker.send, "clear playback progress")
    }

    private fun removeLocalRows(rows: List<WatchProgressEntry>) {
        rows.forEach { entry -> removeLocalEntry(entry.resolvedProgressKey()) }
        publish()
        persist()
        pushDeleteToServer(rows)
    }

    fun progressForVideo(
        videoId: String,
        parentMetaId: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ): WatchProgressEntry? {
        ensureLoaded()
        return currentEntries().resolveProgressForVideo(
            videoId = videoId,
            parentMetaId = parentMetaId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )
    }

    /**
     * The local entries for [videoId] as stored now, under every parent id. Read before a playback
     * session's first save so [restoreLocalEntriesForVideo] can put them back.
     */
    fun localEntriesForVideo(videoId: String): List<WatchProgressEntry> {
        ensureLoaded()
        return localEntriesSnapshot().filter { it.videoId == videoId }
    }

    /**
     * Puts [videoId]'s local entries back to [entries] (from [localEntriesForVideo]): each written
     * as it was, own timestamp kept, no watched cascade and no scrobble; any other local entry for
     * the video is dropped (a server delete only without a tracker source). Restored keys are
     * re-dirtied: the dirty mark keeps the restored entry until the next pull reconciles it (the
     * server copy is not pushed from tvOS). A tracker's own remote progress is never touched.
     * For the tvOS mpv player undoing the resume saves of a stream that turned live.
     */
    /** O2 A7: [localEntriesForVideo] read in `Binding.Profile(owner.ref)`; refused, null (no baseline). */
    fun localEntriesForVideo(owner: PlaybackOwner, videoId: String): List<WatchProgressEntry>? {
        ensureLoaded()
        val result = WatchStateOwner.section(Binding.Profile(owner.ref), "liveUndoBaseline") {
            localEntriesSnapshot().filter { it.videoId == videoId }
        }
        return (result as? SectionResult.Done)?.value
    }

    /** O2 A7: the late-live undo into the owner's profile only; a null baseline (a refused read) does nothing. */
    fun restoreLocalEntriesForVideo(owner: PlaybackOwner, videoId: String, entries: List<WatchProgressEntry>?) {
        if (entries == null) {
            log.i { "[WatchState] live undo skipped slot=${owner.ref.slot} reason=baseline" }
            return
        }
        ensureLoaded()
        WatchStateOwner.section(Binding.Profile(owner.ref), "restoreLocalEntries") { restoreLocalEntriesForVideo(videoId, entries) }
    }

    fun restoreLocalEntriesForVideo(videoId: String, entries: List<WatchProgressEntry>) {
        ensureLoaded()
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            WatchStateOwner.sectionCurrent("restoreLocalEntries") { restoreLocalEntriesForVideo(videoId, entries) }
            return
        }
        val plan = planLocalProgressRestore(current = localEntriesSnapshot(), videoId = videoId, captured = entries)
        if (plan.upserts.isEmpty() && plan.removals.isEmpty()) return
        val provider = activeProgressProvider()
        if (plan.removals.isNotEmpty()) {
            plan.removals.forEach { removeLocalEntry(it.resolvedProgressKey()) }
            provider?.applyOptimisticRemoval(plan.removals)
            pushDeleteToServer(plan.removals)
        }
        plan.upserts.forEach { entry ->
            upsertLocalEntry(entry)
            markProgressDirty(entry)
            provider?.applyOptimisticProgress(entry)
        }
        publish()
        persist()
    }

    fun resumeEntryForSeries(metaId: String): WatchProgressEntry? {
        ensureLoaded()
        return currentEntries().resumeEntryForSeries(metaId)
    }

    /**
     * Legacy 20-item row, deliberately retained with no callers as the rollback path for
     * [continueWatchingRow] (BUG-75's product decision) — remove once the provider-aware row
     * has survived a release in the wild.
     */
    fun continueWatching(): List<WatchProgressEntry> {
        ensureLoaded()
        return currentEntries().continueWatchingEntries()
    }

    /**
     * Provider-aware Continue Watching row. [continueWatching] stays as the unfiltered legacy path.
     */
    fun continueWatchingRow(limit: Int = ContinueWatchingRowScanLimit): List<WatchProgressEntry> {
        ensureLoaded()
        TraktSettingsRepository.ensureLoaded()
        val cutoffEpochMs = activeProviderContinueWatchingCutoffEpochMs(
            daysCap = TraktSettingsRepository.uiState.value.continueWatchingDaysCap,
            nowEpochMs = WatchProgressClock.nowEpochMs(),
        )
        return buildContinueWatchingRowEntries(
            entries = currentEntries(),
            isDroppedShow = ::isDroppedShow,
            recencyCutoffEpochMs = cutoffEpochMs,
            limit = limit,
        )
    }

    fun refreshEpisodeProgress(contentId: String, forceRefresh: Boolean = false) {
        ensureLoaded()
        val provider = activeProgressProvider() ?: return
        syncScope.launch {
            runCatching {
                provider.refreshEpisodeProgress(
                    contentId = contentId,
                    forceRefresh = forceRefresh,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w {
                    "Failed to refresh ${provider.providerId.storageId} episode progress " +
                        "for $contentId: ${error.message}"
                }
            }
        }
    }

    /**
     * Returns whether the progress push was launched. [remoteDedup] false (O2, `savePlayback` only): a player
     * final never takes the 5 s remote dedup, so no path writes locally, marks the key dirty and sends nothing
     * (Codex code r2, P2 4). At the base no player save reached the dedup (all passed `syncRemote = false`);
     * every other caller keeps its early return.
     * [player] (O2 code r3, `savePlayback` only; null for every other caller, whose stamp and write are the base's):
     * [PlayerSaveWrite] decides on the row this write would replace, after the identity resolution below: an unchanged
     * periodic writes nothing, and the stamp is strictly past a stored stamp of the same clock second.
     */
    private fun upsert(
        session: WatchProgressPlaybackSession,
        snapshot: PlayerPlaybackSnapshot,
        persist: Boolean,
        syncRemote: Boolean,
        remoteDedup: Boolean = true,
        player: PlayerSaveKind? = null,
    ): Boolean {
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            var pushed = false
            WatchStateOwner.sectionCurrent("upsert") { txn ->
                // 2.7 / 2.14: bound to the loaded profile; a save for another slot is not written
                // (the cross-profile branch is not used in barrier mode; owed finals arrive with O1c).
                if (txn.ref?.slot != session.profileId) {
                    log.i { "[WatchState] save dropped key=${session.videoId} slot=${session.profileId} loaded=${txn.ref?.slot}" }
                } else {
                    pushed = upsert(session, snapshot, persist, syncRemote, remoteDedup, player)
                }
            }
            return pushed
        }
        val targetProfileId = session.profileId
        val positionMs = snapshot.positionMs.coerceAtLeast(0L)
        val durationMs = snapshot.durationMs.coerceAtLeast(0L)
        val isCompleted = isWatchProgressComplete(
            positionMs = positionMs,
            durationMs = durationMs,
            isEnded = snapshot.isEnded,
        )
        if (!isCompleted && !shouldStoreWatchProgress(positionMs = positionMs, durationMs = durationMs)) {
            return false
        }

        val progressProvider = activeProgressProvider()

        // If a tracker is the active CW source and parentMetaId is not resolvable by it, but
        // videoId contains an id the provider understands, use the resolved id to avoid duplicate
        // CW entries (one local with a garbage id, one from the provider with the real id).
        val effectiveParentMetaId = progressProvider?.normalizeParentContentId(
            parentContentId = session.parentMetaId,
            videoId = session.videoId,
        ) ?: session.parentMetaId

        val candidateEntry = WatchProgressEntry(
            contentType = session.contentType,
            parentMetaId = effectiveParentMetaId,
            parentMetaType = session.parentMetaType,
            videoId = session.videoId,
            title = session.title,
            logo = session.logo,
            poster = session.poster,
            background = session.background,
            seasonNumber = session.seasonNumber,
            episodeNumber = session.episodeNumber,
            episodeTitle = session.episodeTitle,
            episodeThumbnail = session.episodeThumbnail,
            lastPositionMs = if (isCompleted && durationMs > 0L) durationMs else positionMs,
            durationMs = durationMs,
            lastUpdatedEpochMs = WatchProgressClock.nowEpochMs(),
            providerName = session.providerName,
            providerAddonId = session.providerAddonId,
            lastStreamTitle = session.lastStreamTitle,
            lastStreamSubtitle = session.lastStreamSubtitle,
            pauseDescription = session.pauseDescription,
            lastSourceUrl = session.lastSourceUrl,
            isCompleted = isCompleted,
        ).normalizedCompletion()

        if (targetProfileId != currentProfileId || ProfileRepository.activeProfileId != targetProfileId) {
            if (IdentityGate.barrierMode) {
                log.i { "[WatchState] cross-profile save dropped key=${session.videoId} slot=$targetProfileId" }
                return false
            }
            val shouldWrite = { resolvedEntry: WatchProgressEntry ->
                !syncRemote ||
                    remoteWriteDeduplicator.shouldSend(
                        profileId = targetProfileId,
                        entry = resolvedEntry,
                        nowEpochMs = candidateEntry.lastUpdatedEpochMs,
                    )
            }
            // With persist, the identity is resolved once, against update()'s base: a second
            // resolve through latest() would decode the stored payload twice on this thread.
            val entry = if (persist) {
                upsertStoredProfileProgress(
                    profileId = targetProfileId,
                    entry = candidateEntry,
                    shouldWrite = shouldWrite,
                )
            } else {
                resolveStoredProfileProgressIdentity(profileId = targetProfileId, entry = candidateEntry)
                    .takeIf(shouldWrite)
            } ?: return false
            if (syncRemote) {
                pushScrobbleToServer(entry = entry, profileId = targetProfileId)
            }
            return syncRemote
        }

        val resolved = localEntriesSnapshot().resolveIdentityForUpsert(candidateEntry)
        // The candidate's stamp is the clock reading (one read); the stored row is the one upsertLocalEntry replaces.
        val write = player?.let { PlayerSaveWrite.decide(it, localEntry(resolved.resolvedProgressKey()), resolved, candidateEntry.lastUpdatedEpochMs) }
        if (write == PlayerSaveWrite.Skip) return false
        val entry = if (write is PlayerSaveWrite.Write) resolved.copy(lastUpdatedEpochMs = write.stampMs) else resolved
        if (
            syncRemote && remoteDedup &&
            !remoteWriteDeduplicator.shouldSend(
                profileId = targetProfileId,
                entry = entry,
                nowEpochMs = candidateEntry.lastUpdatedEpochMs,
            )
        ) {
            return false
        }

        if (entry.parentMetaType.equals("series", ignoreCase = true)) {
            afterOwnedUnlock { ContinueWatchingPreferencesRepository.removeDismissedNextUpKeysForContent(entry.parentMetaId) }
        }

        upsertLocalEntry(entry)
        markProgressDirty(entry)
        progressProvider?.applyOptimisticProgress(entry)
        publish()
        if (persist) persist()
        if (entry.needsRemoteMetadataEnrichment() && !metadataEnrichmentBackoff.isBackedOff(entry)) {
            resolveRemoteMetadata()
        }
        if (syncRemote) {
            pushScrobbleToServer(entry = entry, profileId = targetProfileId)
        }
        if (
            shouldCascadeCompletedProgressToWatchedHistory(
                entry = entry,
                providerOwnsCompletedHistory = progressProvider?.ownsCompletedHistoryProjection == true,
            )
        ) {
            if (IdentityGate.barrierMode) {
                // O1b D5 (spec 2.7): the cascade's watched write is a sibling leaf in this section, after
                // the progress leaf above returned; its push and series reconcile follow the unlock.
                WatchStateOwner.loadedTxnLocked()?.let { WatchingActions.onProgressEntryCompletedLocked(entry, syncRemote, it) }
            } else {
                WatchingActions.onProgressEntryUpdated(entry, syncRemote = syncRemote)
            }
        }
        return syncRemote
    }

    /**
     * Writes [entry], resolved against the stored payload's identities, into [profileId]'s
     * storage and returns it; returns null and writes nothing when [shouldWrite] turns the
     * resolved entry down (the remote-write dedup).
     */
    private fun upsertStoredProfileProgress(
        profileId: Int,
        entry: WatchProgressEntry,
        shouldWrite: (WatchProgressEntry) -> Boolean,
    ): WatchProgressEntry? {
        // Through the persist queue, not straight to storage: the profile's own last persist may
        // still be in flight (it was current a moment ago), and it must neither be the stale base
        // here nor land on top of this write (see WatchProgressPersistQueue).
        var written: WatchProgressEntry? = null
        persistQueue.update(profileId) { stored ->
            val storedPayload = stored ?: StoredWatchProgressPayload()
            val resolvedEntry = storedPayload.entries.resolveIdentityForUpsert(entry)
            if (!shouldWrite(resolvedEntry)) return@update null
            written = resolvedEntry
            val progressKey = resolvedEntry.resolvedProgressKey()
            storedPayload.copy(
                entries = storedPayload.entries
                    .filterNot { it.resolvedProgressKey() == progressKey } + resolvedEntry,
                dirtyProgressKeys = storedPayload.dirtyProgressKeys + progressKey,
            )
        }
        return written
    }

    private fun resolveStoredProfileProgressIdentity(
        profileId: Int,
        entry: WatchProgressEntry,
    ): WatchProgressEntry =
        persistQueue.latest(profileId)?.entries.orEmpty().resolveIdentityForUpsert(entry)

    /**
     * The freshest entry to re-push for [failedEntry]'s progress key, or null to skip the retry.
     *
     * - Active profile: the in-memory entries are authoritative. Key present → retry that entry
     *   (it is the failed one, or something newer recorded during the delay). Key absent → the
     *   progress was removed (removals push their own delete) — skip.
     * - Other profiles: the stored payload is authoritative when it has the key (cross-profile
     *   scrobbles with `persist` land there; there is no cross-profile delete path to respect).
     *   A non-persisted cross-profile scrobble leaves no local trace, so the captured entry is
     *   all there is — retry it.
     */
    private fun latestScrobbleForRetry(profileId: Int, failedEntry: WatchProgressEntry): WatchProgressEntry? {
        val progressKey = failedEntry.resolvedProgressKey()
        if (profileId == currentProfileId) {
            return localEntriesSnapshot().firstOrNull { it.resolvedProgressKey() == progressKey }
        }
        val storedMatch = persistQueue.latest(profileId)
            ?.entries
            ?.firstOrNull { it.resolvedProgressKey() == progressKey }
        return storedMatch?.takeIf { it.lastUpdatedEpochMs >= failedEntry.lastUpdatedEpochMs } ?: failedEntry
    }

    private fun pushScrobbleToServer(entry: WatchProgressEntry, profileId: Int, isRetry: Boolean = false) {
        val operationGeneration = profileGeneration.takeIf { profileId == currentProfileId }
        // Round 5 #2: the account's scope is captured with the work; a wipe cancels it before the next account's scope exists.
        val scope = accountScopeSnapshot()
        if (IdentityGate.barrierMode && IdentityLocks.commitDepth > 0) {
            // 2.14 O1a: the legacy push with the section's slot, launched after the outermost unlock.
            IdentityLocks.afterCommitUnlock { launchScrobblePush(scope, entry, profileId, isRetry, operationGeneration) }
            return
        }
        launchScrobblePush(scope, entry, profileId, isRetry, operationGeneration)
    }

    private fun launchScrobblePush(
        scope: CoroutineScope,
        entry: WatchProgressEntry,
        profileId: Int,
        isRetry: Boolean,
        operationGeneration: Long?,
    ) {
        scope.launch {
            runCatching {
                syncAdapter.push(profileId = profileId, entries = listOf(entry))
                // O2 A8: the push's outcome, for the box pass (barrier mode: a built-in player's final or the external return).
                if (IdentityGate.barrierMode) log.d { "[WatchState] final push ok slot=$profileId" }
                recordSuccessfulPush(
                    profileId = profileId,
                    operationGeneration = operationGeneration,
                    entries = listOf(entry),
                )
            }.onFailure { e ->
                log.e(e) { "Failed to push watch progress scrobble" }
                if (IdentityGate.barrierMode) {
                    log.d { "[WatchState] final push failed slot=$profileId" }
                    // The rollback and the retry read and write the loaded profile's rows: bound to the push's load, a switch drops them.
                    val seq = operationGeneration ?: return@onFailure
                    WatchStateOwner.section(Binding.Load(seq), "scrobbleRollback") {
                        remoteWriteDeduplicator.clearEntry(profileId = profileId, progressKey = entry.resolvedProgressKey())
                    }
                    if (isRetry) return@onFailure
                    delay(WATCH_PROGRESS_REMOTE_WRITE_DEDUP_WINDOW_MS)
                    WatchStateOwner.section(Binding.Load(seq), "scrobbleRetry") {
                        latestScrobbleForRetry(profileId = profileId, failedEntry = entry)?.let { pushScrobbleToServer(it, profileId, isRetry = true) }
                    }
                    return@onFailure
                }
                // The deduplicator recorded this entry at send time; a failed push must not keep
                // suppressing identical rewrites (a terminal flush may already have been absorbed
                // inside the window — see RemoteProgressWriteDeduplicator). Roll the key back and
                // retry the same entry once; a second failure leaves the key rolled back so any
                // later identical write pushes again.
                remoteWriteDeduplicator.clearEntry(
                    profileId = profileId,
                    progressKey = entry.resolvedProgressKey(),
                )
                if (!isRetry) {
                    delay(WATCH_PROGRESS_REMOTE_WRITE_DEDUP_WINDOW_MS)
                    // Never re-send the captured snapshot blindly: playback may have recorded (and
                    // even successfully pushed) NEWER progress for this key during the delay, and
                    // a stale re-push would regress the backend. Retry whatever is authoritative
                    // for the key NOW; a null means the entry was removed locally — retrying
                    // would resurrect deleted progress remotely, so drop the retry instead.
                    val latestEntry = latestScrobbleForRetry(profileId = profileId, failedEntry = entry)
                    if (latestEntry != null) {
                        pushScrobbleToServer(entry = latestEntry, profileId = profileId, isRetry = true)
                    }
                }
            }
        }
    }

    private fun pushDeleteToServer(entries: Collection<WatchProgressEntry>) {
        if (activeSource.providerId != null) return
        // 2.14 O1a: the section's slot, explicit, and the launch after the outermost unlock.
        val profileId = if (IdentityGate.barrierMode) WatchStateOwner.loadedTxnLocked()?.ref?.slot ?: return else currentProfileId
        val scope = accountScopeSnapshot() // Round 5 #2, as the scrobble push.
        afterOwnedUnlock {
            scope.launch {
                runCatching {
                    if (entries.isEmpty()) return@runCatching
                    syncAdapter.delete(profileId = profileId, entries = entries)
                }.onFailure { e ->
                    log.e(e) { "Failed to push watch progress delete" }
                }
            }
        }
    }

    private fun publish() {
        // _uiState and followedShows are copies of the loaded profile's rows: in barrier mode only an owner section publishes them.
        OwnerGuard.check("publish")
        val entries = currentEntries()
        val sortedEntries = entries.sortedByDescending { it.lastUpdatedEpochMs }
        val providerSnapshot = activeProgressProvider()?.let(::providerSnapshot)
        publishFollowedShows()
        _uiState.value = projectWatchProgressUiState(
            source = activeSource,
            entries = sortedEntries,
            providerSnapshot = providerSnapshot,
            hasLoadedNuvioRemoteProgress = hasLoadedNuvioRemoteProgress,
        )
        // Ownership spec 2.15: barrier mode publishes under the section's ref; base mode mirrors.
        WatchStateOwner.publishProgress(null, _uiState.value)
    }

    private fun persist() {
        if (IdentityGate.barrierMode) {
            persistOwned()
            return
        }
        // The JSON encode and the storage write run on syncScope (see WatchProgressPersistQueue):
        // the player persists progress ticks from the main thread.
        persistQueue.enqueue(
            profileId = currentProfileId,
            snapshot = PendingWatchProgressPayload(
                entries = localEntriesSnapshot(),
                lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
                deltaCursorEventId = deltaCursorEventId,
                deltaInitialized = deltaInitialized,
                dirtyProgressKeys = dirtyProgressKeysSnapshot(),
            ),
        )
    }

    private fun recordSuccessfulPush(
        profileId: Int,
        operationGeneration: Long?,
        entries: Collection<WatchProgressEntry>,
    ) {
        if (IdentityGate.barrierMode && IdentityLocks.ownerSectionDepth == 0) {
            // The push's load (its seq) or nothing: another profile's file is not written (G2 unused).
            val seq = operationGeneration ?: return
            WatchStateOwner.section(Binding.Load(seq), "recordPush") {
                if (profileId == currentProfileId) recordSuccessfulPush(profileId, operationGeneration, entries)
            }
            return
        }
        if (profileId != currentProfileId) {
            acknowledgeStoredProfilePush(profileId = profileId, pushedEntries = entries)
            return
        }
        if (operationGeneration != profileGeneration) return
        val dirtyChanged = acknowledgeCurrentProfilePush(entries)
        val latestPushed = entries
            .asSequence()
            .map { entry -> entry.lastUpdatedEpochMs }
            .maxOrNull()
            ?: 0L
        val watermarkChanged = latestPushed > lastSuccessfulPushEpochMs
        if (watermarkChanged) {
            lastSuccessfulPushEpochMs = latestPushed
        }
        if (dirtyChanged || watermarkChanged) persist()
    }

    private fun acknowledgeCurrentProfilePush(entries: Collection<WatchProgressEntry>): Boolean =
        synchronized(entriesLock) {
            OwnerGuard.check("acknowledgeCurrentProfilePush")
            var changed = false
            entries.forEach { pushed ->
                val key = pushed.resolvedProgressKey()
                val current = entriesByProgressKey[key]
                if (
                    (current == null || current.lastUpdatedEpochMs <= pushed.lastUpdatedEpochMs) &&
                    dirtyProgressKeys.remove(key)
                ) {
                    changed = true
                }
            }
            changed
        }

    private fun acknowledgeStoredProfilePush(
        profileId: Int,
        pushedEntries: Collection<WatchProgressEntry>,
    ) {
        // Through the persist queue for the same reason as upsertStoredProfileProgress.
        persistQueue.update(profileId) { storedPayload ->
            if (storedPayload == null) return@update null
            val storedByKey = storedPayload.entries.newestByProgressKey()
            val acknowledgedKeys = pushedEntries.mapNotNullTo(mutableSetOf()) { pushed ->
                val key = pushed.resolvedProgressKey()
                val current = storedByKey[key]
                key.takeIf { current == null || current.lastUpdatedEpochMs <= pushed.lastUpdatedEpochMs }
            }
            val remainingDirtyKeys = storedPayload.dirtyProgressKeys - acknowledgedKeys
            val latestPushed = pushedEntries.maxOfOrNull(WatchProgressEntry::lastUpdatedEpochMs) ?: 0L
            if (
                remainingDirtyKeys == storedPayload.dirtyProgressKeys &&
                latestPushed <= storedPayload.lastSuccessfulPushEpochMs
            ) {
                return@update null
            }
            storedPayload.copy(
                lastSuccessfulPushEpochMs = maxOf(storedPayload.lastSuccessfulPushEpochMs, latestPushed),
                dirtyProgressKeys = remainingDirtyKeys,
            )
        }
    }

    // ===================================================== Ownership spec (O1a), barrier mode helpers

    /** Work a section starts (a launch, a file write of another store): after the outermost unlock (2.11). */
    private fun afterOwnedUnlock(start: () -> Unit) {
        if (IdentityGate.barrierMode && IdentityLocks.commitDepth > 0) IdentityLocks.afterCommitUnlock(start) else start()
    }

    /**
     * 2.6.2 / 2.14: the provider removal on today's transport. Barrier mode: the provider's request
     * id is captured here, in the requesting section, and the job runs after the outermost unlock.
     */
    private fun launchProviderRemoval(
        provider: TrackingProgressProvider,
        entries: List<WatchProgressEntry>,
        reason: String,
    ) {
        if (!IdentityGate.barrierMode) {
            syncScope.launch { removeProviderProgress(provider, entries, reason) }
            return
        }
        val captured = provider.captureLabel(currentProfileId)
        afterOwnedUnlock { syncScope.launch { removeProviderProgress(provider, entries, reason, captured) } }
    }

    /** 2.6 Pulls step 1: a ticket bound to the loaded load, registered under an operation id. */
    private fun takePullTicket(profileId: Int, loadSeq: Long? = null): Long? {
        val ticket = WatchStateOwner.pullTicket("progressPull") ?: return null
        if (loadSeq != null && ticket.seq != loadSeq) return null.also { log.d { "[WatchState] pull for load $loadSeq not started: load ${ticket.seq} is current" } }
        if (ticket.ref?.slot != profileId) {
            log.d { "[WatchState] pull for slot $profileId not started: loaded slot ${ticket.ref?.slot}" }
            return null
        }
        return synchronized(barrierPullsLock) {
            barrierPullCounter += 1
            barrierPulls[barrierPullCounter] = BarrierPull(ticket, profileId)
            barrierPullCounter
        }
    }

    private fun releasePullTicket(id: Long) {
        synchronized(barrierPullsLock) { barrierPulls.remove(id) }
    }

    /** A pre-check only (no lock held after it returns); the apply section decides. */
    private fun barrierPullIsCurrent(profileId: Int, id: Long): Boolean {
        val pull = synchronized(barrierPullsLock) { barrierPulls[id] } ?: return false
        return pull.slot == profileId && WatchStateOwner.loadedSeq() == pull.ticket.seq
    }

    /**
     * A pull's apply (2.6 step 3). Barrier mode: one owner section bound to the ticket's load and
     * source generation ([cursor]: the delta page's start). Base mode: today's check, then [block].
     * 4.22 K: with [marks], the same section marks the store pulled with the pull's own ticket.
     */
    private fun <T> applyPull(
        profileId: Int,
        operationGeneration: Long,
        site: String,
        cursor: Long? = null,
        marks: Boolean = false,
        block: () -> T,
    ): T? {
        if (!IdentityGate.barrierMode) return if (isActiveOperation(profileId, operationGeneration)) block() else null
        val pull = synchronized(barrierPullsLock) { barrierPulls[operationGeneration] } ?: return null
        val applied = WatchStateOwner.applyTicket(pull.ticket, cursor, storedCursor = { deltaCursorEventId }, site) {
            block().also { if (marks) WatchStateOwner.markPulledLocked(pull.ticket) }
        }
        // L2 (4.23): the data applies (each marking apply and each delta page) are recorded for the exit.
        if (marks || cursor != null) synchronized(barrierPullsLock) { pull.applies += applied; pull.markRan = pull.markRan || marks }
        return (applied as? TicketApply.Applied<T>)?.value
    }

    /** As [applyPull] in barrier mode; base mode runs [block] unconditionally (today's unchecked step). */
    private fun <T> applyOwned(profileId: Int, operationGeneration: Long, site: String, marks: Boolean = false, block: () -> T): T? =
        if (IdentityGate.barrierMode) applyPull(profileId, operationGeneration, site, marks = marks, block = block) else block()

    /** W-12: the activation, bound to the load [seq] the runner started with (T13). */
    internal fun activateSourceFor(seq: Long, source: WatchProgressSource): Boolean {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::ensureLoaded)
        val result = WatchStateOwner.section(Binding.Load(seq), "activateSource") {
            if (activeSource == source) {
                publish()
                return@section
            }
            WatchStateOwner.bumpSourceGenerationLocked("activateSource", OwnedStoreId.Progress)
            updateActiveSource(source)
            cancelMetadataResolution(resetProviderHistory = false)
            providerMetadataOverlay.clear()
            activeProgressProvider()?.onActivated() ?: run { hasLoadedNuvioRemoteProgress = false }
            publish()
            if (activeProgressProvider()?.providesCompleteMetadata != true) {
                resolveRemoteMetadata()
            }
        }
        return result is SectionResult.Done
    }

    private suspend fun refreshForSourceOwned(
        profileId: Int,
        source: WatchProgressSource,
        sourceChanged: Boolean,
        force: Boolean,
        loadSeq: Long?,
    ): Boolean {
        ensureTrackingProvidersRegistered()
        // Round 5 #1: only the active profile's tracker credentials are loaded here. A per-slot load
        // for a stale refresh would swap the live credentials under the active profile's sends.
        TrackingProviderRegistry.ensureLoaded()
        // Round 4 #5: a transition refreshes only the load it was built for, never a newer one.
        val seq = loadSeq ?: WatchStateOwner.loadedSeq()
        if (seq == null || currentProfileId != profileId) {
            log.d { "Skipping watch progress refresh for slot $profileId: not the loaded profile" }
            return false
        }
        if (!activateSourceFor(seq, source)) return false
        val operationGeneration = takePullTicket(profileId, seq) ?: run {
            log.d { "Skipping watch progress refresh for inactive profile $profileId" }
            return false
        }
        // 4.22 K (C1), L2 (4.23): a pull whose exit is `Failed`, or that threw (not a cancellation), records the owner's `Failed`.
        var failed = true
        try {
            val result = activeProgressProvider()?.let { provider ->
                refreshProviderSource(
                    provider = provider,
                    profileId = profileId,
                    operationGeneration = operationGeneration,
                    sourceChanged = sourceChanged,
                    force = force,
                )
            } ?: refreshNuvioSource(
                profileId = profileId,
                operationGeneration = operationGeneration,
                force = force,
            )
            // The record is absent only when the load moved (its install clears every record): a stale load, not refreshed, no failure.
            val exit = synchronized(barrierPullsLock) { barrierPulls[operationGeneration]?.let { ProgressPullExit.decide(result, it.applies, it.markRan) } }
                ?: ProgressPullExit.NotApplied
            failed = exit == ProgressPullExit.Failed
            return exit == ProgressPullExit.Applied
        } catch (c: CancellationException) {
            failed = false
            throw c
        } finally {
            if (failed) synchronized(barrierPullsLock) { barrierPulls[operationGeneration] }?.let { WatchStateOwner.progressPullFailed(it.ticket) }
            releasePullTicket(operationGeneration)
        }
    }

    /** G18 in barrier mode: one result's writes in one section bound to the resolution's load. */
    private fun applyMetadataResultOwned(
        result: RemoteMetadataResolutionResult,
        targetProfileId: Int,
        targetSeq: Long,
        targetSource: WatchProgressSource,
        providersReady: Boolean,
    ): Pair<Int, Int>? {
        val section = WatchStateOwner.section(Binding.Load(targetSeq), "metadata") {
            if (activeSource != targetSource || currentProfileId != targetProfileId) return@section null
            val meta = result.meta
            if (meta == null) {
                metadataEnrichmentBackoff.recordFailure(entries = result.entries, providersReady = providersReady)
                return@section 0 to 0
            }
            metadataEnrichmentBackoff.recordSuccess(result.entries)
            var appliedLocalEntries = 0
            var providerOwnedEntries = 0
            for (entry in result.entries) {
                val current = localEntry(entry.resolvedProgressKey())
                if (current == null) {
                    providerOwnedEntries += 1
                    continue
                }
                val enriched = enrichWatchProgressEntry(current = current, meta = meta)
                if (enriched == current) continue
                upsertLocalEntry(enriched)
                appliedLocalEntries += 1
            }
            var appliedEntries = appliedLocalEntries
            if (
                targetSource.providerId != null &&
                providerOwnedEntries > 0 &&
                providerMetadataOverlay.put(targetSource, result.key, meta)
            ) {
                appliedEntries += providerOwnedEntries
            }
            if (appliedEntries > 0) publish()
            appliedEntries to appliedLocalEntries
        }
        return (section as? SectionResult.Done)?.value
    }

    /** 2.6.1: a persist request of the loaded load, stamped with its ref. */
    private fun persistOwned() {
        OwnerGuard.check("persist")
        val txn = WatchStateOwner.loadedTxnLocked()
        val ref = txn?.ref
        if (ref == null) {
            log.e { "[WatchState] persist with nothing loaded: dropped" }
            return
        }
        ownedPersistQueue.enqueue(
            PersistRequest(
                key = ref.slot,
                account = ref.account,
                seq = txn.seq,
                payload = StoredWatchProgressPayload(
                    entries = localEntriesSnapshot(),
                    lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
                    deltaCursorEventId = deltaCursorEventId,
                    deltaInitialized = deltaInitialized,
                    dirtyProgressKeys = dirtyProgressKeysSnapshot(),
                    owner = ref.toStoredStamp(),
                ),
                owner = ref,
            ).also { OwnerGuard.checkStamp("persist", it.payload.owner, it.owner) },
        )
    }

    /** 2.6 load step 4 (install section): swap the staged payload in; returns the published rows. */
    private fun installOwnedLocked(txn: OwnerTxn, payload: StoredWatchProgressPayload, source: WatchProgressSource): WatchProgressUiState {
        val ref = txn.ref ?: error("[WatchState] install without a ref")
        cancelMetadataResolution(resetProviderHistory = true)
        currentProfileId = ref.slot
        profileGeneration = txn.seq
        hasLoaded = true
        hasLoadedNuvioRemoteProgress = false
        providerMetadataOverlay.clear()
        clearLocalEntries()
        metadataEnrichmentBackoff.clear()
        synchronized(barrierPullsLock) { barrierPulls.clear() }
        lastSuccessfulPushEpochMs = payload.lastSuccessfulPushEpochMs
        deltaCursorEventId = payload.deltaCursorEventId
        deltaInitialized = payload.deltaInitialized
        replaceLocalEntries(payload.entries)
        replaceDirtyProgressKeys(payload.dirtyProgressKeys)
        updateActiveSource(source)
        log.d {
            "Installed watch progress for $ref seq=${txn.seq}: entries=${localEntryCount()} " +
                "deltaInitialized=$deltaInitialized cursor=$deltaCursorEventId lastPush=$lastSuccessfulPushEpochMs"
        }
        publish()
        resolveRemoteMetadata()
        return _uiState.value
    }

    /** Nothing loaded (clear step, abandoned or held load): memory emptied, an empty publication. */
    private fun clearOwnedMemoryLocked() {
        cancelMetadataResolution(resetProviderHistory = true)
        hasLoaded = false
        hasLoadedNuvioRemoteProgress = false
        updateActiveSource(WatchProgressSource.NUVIO_SYNC)
        providerMetadataOverlay.clear()
        clearLocalEntries()
        metadataEnrichmentBackoff.clear()
        // Keyed by slot, not account: the next account's slot must not inherit this one's recent sends.
        remoteWriteDeduplicator.clear()
        _followedShows.value = emptyList()
        synchronized(barrierPullsLock) { barrierPulls.clear() }
        lastSuccessfulPushEpochMs = 0L
        deltaCursorEventId = 0L
        deltaInitialized = false
        _uiState.value = WatchProgressUiState()
    }

    /** The account wipe in barrier mode: the owner's clear step (2.6) plus today's non-owned resets. */
    private fun clearLocalStateOwned() {
        // Round 5 #2: the old account's scope is cancelled first and the next one is created only
        // after the owner's clear step, so a section admitted for the old load can only capture a
        // cancelled scope, never the next account's.
        synchronized(accountScopeLock) { accountScopeJob }.cancel()
        try {
            WatchStateOwner.clear()
        } finally {
            synchronized(accountScopeLock) {
                accountScopeJob = SupervisorJob()
                accountScope = CoroutineScope(
                    accountScopeJob + Dispatchers.Default + uncaughtCoroutineLogger("WatchProgressRepository"),
                )
            }
        }
        remoteWriteDeduplicator.clear()
        TrackingProviderRegistry.progressProviders().forEach(TrackingProgressProvider::clearLocalState)
        TrackingSettingsRepository.clearLocalState()
    }

    private fun accountScopeSnapshot(): CoroutineScope = synchronized(accountScopeLock) {
        accountScope
    }

    private fun updateActiveSource(source: WatchProgressSource) {
        activeSource = source
        _activeSourceState.value = source
    }

    private fun removeStoredLocalEntries(entries: Collection<WatchProgressEntry>): List<WatchProgressEntry> =
        synchronized(entriesLock) {
            OwnerGuard.check("removeStoredLocalEntries")
            val targetKeys = entries.mapTo(mutableSetOf()) { entry -> entry.resolvedProgressKey() }
            val keysToRemove = entriesByProgressKey
                .filterValues { localEntry ->
                    localEntry.resolvedProgressKey() in targetKeys || entries.any { target ->
                        localEntry.parentMetaId == target.parentMetaId &&
                            localEntry.seasonNumber == target.seasonNumber &&
                            localEntry.episodeNumber == target.episodeNumber
                    }
                }
                .keys
                .toList()
            dirtyProgressKeys.removeAll(keysToRemove.toSet())
            keysToRemove.mapNotNull(entriesByProgressKey::remove)
        }

    private fun currentEntries(): List<WatchProgressEntry> {
        val provider = activeProgressProvider()
        val projectedEntries = projectWatchProgressSourceEntries(
            source = activeSource,
            nuvioEntries = localEntriesSnapshot(),
            providerEntries = provider?.let(::providerSnapshot)?.entries.orEmpty(),
            canProviderRepresent = { contentId ->
                provider?.canRepresentContentId(contentId) ?: true
            },
        )
        return if (activeSource.providerId == null) {
            projectedEntries
        } else {
            providerMetadataOverlay.project(source = activeSource, entries = projectedEntries)
        }
    }

    /**
     * Recomputes [followedShows] from every REGISTERED provider, not just the active one:
     * Trakt-imported history lives in Trakt's snapshot and never in the local store, so a
     * Trakt→Simkl flip would otherwise drop it. `snapshot()` is a StateFlow read per provider —
     * no I/O.
     *
     * KNOWN RESIDUAL (Codex round 4, deliberately not fixed here): only providers whose snapshot
     * is already populated in THIS process contribute. On a cold start with Simkl active and Trakt
     * merely connected, Trakt's snapshot is never loaded, so a show the user has Trakt progress on
     * but never saved to their Library is missing from the sweep until Trakt is activated in the
     * same session. The row does not empty — the Library half still seeds it, and the Library
     * source is independent — so this is a narrower gap than the bug this fixes. Closing it needs
     * either eager loads of inactive connected providers at startup (network for a provider the
     * user is not using) or a small persisted followed-id set; both are their own decision.
     *
     * Called from [publish] AND from an inactive provider's change: on a profile switch,
     * `loadFromDisk()` publishes before the inactive providers clear their snapshots, so without
     * the second call this flow would keep serving the previous profile's titles to the Upcoming
     * row. `uiState` and metadata resolution stay correctly active-only.
     */
    /** Codex round 2 #2: barrier mode recomputes in a section bound to the current load, so a copy of one load's rows cannot publish after the next installs. */
    private fun publishFollowedShowsFromCollector() {
        if (IdentityGate.barrierMode) {
            WatchStateOwner.sectionCurrentOrOwe("followedShows", Publication.FollowedShows, ::publishFollowedShows)
        } else {
            publishFollowedShows()
        }
    }

    private fun publishFollowedShows() {
        OwnerGuard.check("followedShows")
        followedShowsRecomputedForTest?.invoke()
        _followedShows.value = unionFollowedShowEntries(
            nuvioEntries = localEntriesSnapshot(),
            // CONNECTED providers only. Disconnecting Trakt clears its credentials but not
            // `TraktProgressRepository`, so an unfiltered union would keep serving that history to
            // the Upcoming row for the rest of the session.
            // O1b (B): the PUBLISHED sign-in, with no load (the fan-out loads each provider before
            // the owner's load; the `connectedProviderIds` collector republishes on every flip).
            providerEntries = TrackingProviderRegistry.progressProviders()
                .filter { provider -> TrackingProviderRegistry.authProvider(provider.providerId)?.isAuthenticated?.value == true }
                .flatMap { provider -> providerSnapshot(provider).entries },
        )
    }

    /**
     * 2.6.2 Reads: barrier mode takes a provider's rows only under the label of the loaded profile,
     * captured here (inside the publishing section), so a provider cache that still holds another
     * profile's rows publishes none. Base mode: the provider's snapshot as today.
     */
    private fun providerSnapshot(provider: TrackingProgressProvider): TrackingProgressSnapshot =
        if (IdentityGate.barrierMode) provider.snapshotFor(provider.captureLabel(currentProfileId)) else provider.snapshot()

    private fun localEntriesSnapshot(): List<WatchProgressEntry> =
        synchronized(entriesLock) {
            entriesByProgressKey.values.toList()
        }

    private fun localEntry(progressKey: String): WatchProgressEntry? =
        synchronized(entriesLock) {
            entriesByProgressKey[progressKey]
        }

    private fun localEntryCount(): Int =
        synchronized(entriesLock) {
            entriesByProgressKey.size
        }

    private fun clearLocalEntries() {
        synchronized(entriesLock) {
            OwnerGuard.check("clearLocalEntries")
            entriesByProgressKey.clear()
            dirtyProgressKeys.clear()
        }
    }

    private fun dirtyProgressKeysSnapshot(): Set<String> =
        synchronized(entriesLock) {
            dirtyProgressKeys.toSet()
        }

    private fun replaceDirtyProgressKeys(keys: Collection<String>) {
        synchronized(entriesLock) {
            OwnerGuard.check("replaceDirtyProgressKeys")
            dirtyProgressKeys = keys
                .filterTo(mutableSetOf()) { key -> key in entriesByProgressKey }
        }
    }

    private fun markProgressDirty(entry: WatchProgressEntry) {
        synchronized(entriesLock) {
            OwnerGuard.check("markProgressDirty")
            dirtyProgressKeys += entry.resolvedProgressKey()
        }
    }

    private fun clearProgressDirty(progressKey: String) {
        synchronized(entriesLock) {
            OwnerGuard.check("clearProgressDirty")
            dirtyProgressKeys -= progressKey
        }
    }

    private fun migrateDirtyProgressKeys(migrations: Map<String, String>) {
        if (migrations.isEmpty()) return
        synchronized(entriesLock) {
            OwnerGuard.check("migrateDirtyProgressKeys")
            migrations.forEach { (oldKey, newKey) ->
                if (dirtyProgressKeys.remove(oldKey)) {
                    dirtyProgressKeys += newKey
                }
            }
        }
    }

    private fun acknowledgeDirtyProgressFromSnapshot(
        serverEntries: Collection<ProgressSyncRecord>,
        localEntriesBeforeApply: Collection<WatchProgressEntry>,
        dirtyKeysBeforeApply: Set<String>,
    ) {
        if (dirtyKeysBeforeApply.isEmpty()) return
        val localByKey = localEntriesBeforeApply.newestByProgressKey()
        val remoteByKey = linkedMapOf<String, WatchProgressEntry>()
        serverEntries.forEach { record ->
            val key = record.resolvedProgressKey()
            val candidate = record.toWatchProgressEntry(cached = localByKey[key])
            val existing = remoteByKey[key]
            if (existing == null || candidate.isFresherThan(existing)) {
                remoteByKey[key] = candidate
            }
        }
        synchronized(entriesLock) {
            OwnerGuard.check("acknowledgeDirtyProgressFromSnapshot")
            dirtyKeysBeforeApply.forEach { key ->
                val local = localByKey[key]
                val remote = remoteByKey[key]
                if (remote != null && (local == null || !local.isFresherThan(remote))) {
                    dirtyProgressKeys -= key
                }
            }
        }
    }

    private fun replaceLocalEntries(entries: Collection<WatchProgressEntry>) {
        synchronized(entriesLock) {
            OwnerGuard.check("replaceLocalEntries")
            entriesByProgressKey = entries.newestByProgressKey().toMutableMap()
        }
    }

    private fun replaceLocalEntries(entries: Map<String, WatchProgressEntry>) {
        synchronized(entriesLock) {
            OwnerGuard.check("replaceLocalEntries")
            entriesByProgressKey = entries.values.newestByProgressKey().toMutableMap()
        }
    }

    private fun upsertLocalEntry(entry: WatchProgressEntry) {
        synchronized(entriesLock) {
            OwnerGuard.check("upsertLocalEntry")
            val resolvedEntry = entry.withResolvedProgressKey()
            entriesByProgressKey[resolvedEntry.resolvedProgressKey()] = resolvedEntry
        }
    }

    private fun removeLocalEntry(progressKey: String): WatchProgressEntry? =
        synchronized(entriesLock) {
            OwnerGuard.check("removeLocalEntry")
            dirtyProgressKeys -= progressKey
            entriesByProgressKey.remove(progressKey)
        }

    private fun removeLocalEntriesForVideoIds(
        videoIds: Collection<String>,
        parentMetaId: String?,
    ): List<WatchProgressEntry> =
        synchronized(entriesLock) {
            OwnerGuard.check("removeLocalEntriesForVideoIds")
            if (videoIds.isEmpty()) return@synchronized emptyList()
            val ids = videoIds.toSet()
            val keysToRemove = entriesByProgressKey
                .filterValues { entry ->
                    entry.videoId in ids &&
                        (parentMetaId == null || entry.parentMetaId == parentMetaId)
                }
                .keys
                .toList()
            dirtyProgressKeys.removeAll(keysToRemove.toSet())
            keysToRemove.mapNotNull(entriesByProgressKey::remove)
        }

    fun isDroppedShow(contentId: String): Boolean =
        activeProgressProvider()?.isHiddenFromProgress(contentId) == true

    fun activeProviderOwnsCompletedHistoryProjection(): Boolean =
        activeProgressProvider()?.ownsCompletedHistoryProjection == true

    fun activeProviderContinueWatchingCutoffEpochMs(
        daysCap: Int,
        nowEpochMs: Long,
    ): Long? = activeProgressProvider()?.continueWatchingCutoffEpochMs(daysCap, nowEpochMs)

    fun shouldUseAsNextUpSeed(entry: WatchProgressEntry, nowEpochMs: Long): Boolean =
        activeProgressProvider()?.shouldUseAsNextUpSeed(entry, nowEpochMs)
            ?: entry.shouldUseAsCompletedSeedForContinueWatching()

    suspend fun prepareNextUpProgressEntries(
        entries: List<WatchProgressEntry>,
        contentId: String,
    ): List<WatchProgressEntry> = activeProgressProvider()
        ?.prepareNextUpProgressEntries(entries, contentId)
        ?: entries

    private fun AddonsUiState.metadataProviderReadiness(): MetadataProviderReadiness {
        val enabled = addons.enabledAddons()
        val providers = enabled
            .mapNotNull { addon -> addon.manifest }
            .filter { manifest -> manifest.hasMetaResource() }
        return MetadataProviderReadiness(
            providers = providers,
        )
    }

    private fun AddonManifest.hasMetaResource(): Boolean =
        resources.any { resource -> resource.name == "meta" }

}
