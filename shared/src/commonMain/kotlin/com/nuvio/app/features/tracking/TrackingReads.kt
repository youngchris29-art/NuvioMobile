package com.nuvio.app.features.tracking

import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibrarySection
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.isOneTrackerItem
import com.nuvio.app.features.watchprogress.shouldUseAsCompletedSeedForContinueWatching
import kotlinx.coroutines.flow.Flow

enum class TrackingLibraryTabKind {
    WATCHLIST,
    PERSONAL,
    STATUS,
    // Upstream 3913a140b (PR #2172): read-only MDBList external, dynamic and liked lists.
    EXTERNAL,
}

data class TrackingLibraryTab(
    val key: String,
    val title: String,
    val providerId: TrackingProviderId?,
    val kind: TrackingLibraryTabKind,
    val selectionGroup: String? = null,
    val supportedContentTypes: Set<String>? = null,
    val isMembershipDestination: Boolean = true,
    val description: String? = null,
    val privacy: LibraryListPrivacy? = null,
)

fun TrackingLibraryTab.supportsContentType(contentType: String): Boolean =
    supportedContentTypes == null || supportedContentTypes.any { supported ->
        supported.equals(contentType, ignoreCase = true)
    }

fun TrackingLibraryTab.membershipTitle(): String =
    providerId?.let { "${it.displayName} · $title" } ?: title

// Fork: public (upstream: internal) — consumed by shared tests cross-module.
fun trackingMembershipDestinations(
    tabs: List<TrackingLibraryTab>,
): List<TrackingLibraryTab> = tabs.filter(TrackingLibraryTab::isMembershipDestination)

fun toggleTrackingLibraryMembership(
    tabs: List<TrackingLibraryTab>,
    membership: Map<String, Boolean>,
    key: String,
): Map<String, Boolean> {
    val target = tabs.firstOrNull { tab -> tab.key == key } ?: return membership
    val selecting = membership[key] != true
    return membership.toMutableMap().apply {
        if (selecting && target.selectionGroup != null) {
            tabs.filter { tab ->
                tab.providerId == target.providerId && tab.selectionGroup == target.selectionGroup
            }.forEach { tab -> this[tab.key] = false }
        }
        this[key] = selecting
    }
}

data class TrackingLibrarySnapshot(
    val items: List<LibraryItem> = emptyList(),
    val sections: List<LibrarySection> = emptyList(),
    val tabs: List<TrackingLibraryTab> = emptyList(),
    val hasLoaded: Boolean = false,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

/** Why a provider refresh was requested. Providers own the matching cache policy. */
enum class TrackingRefreshIntent {
    /** Lifecycle, startup, reconnect, or other application-driven refresh. */
    AUTOMATIC,

    /** An explicit user action, such as Sync now or pull-to-refresh. */
    USER_INITIATED,

    /** A successful write or authentication change made the local snapshot stale. */
    INVALIDATED,
}

/**
 * Provider-owned projection of remote library state into application models.
 *
 * Application repositories consume this port through [TrackingProviderRegistry]; provider DTOs,
 * list semantics, cache policy, and mutation details stay inside the provider package.
 */
interface TrackingLibraryProvider {
    val providerId: TrackingProviderId
    val listSorter: TrackingLibrarySorter? get() = null
    val listManager: TrackingListManager?
        get() = null
    val changes: Flow<Unit>
    val connectionRefreshIntent: TrackingRefreshIntent

    fun ensureLoaded()
    fun prepare() = Unit
    fun onProfileChanged() = Unit
    fun clearLocalState() = Unit
    suspend fun refresh(intent: TrackingRefreshIntent)
    fun snapshot(): TrackingLibrarySnapshot
    fun contains(contentId: String, contentType: String? = null): Boolean
    fun find(contentId: String): LibraryItem?

    /**
     * Whether [item] is in the list [toggledDefaultMembership] flips, from memory, so a label says
     * what its press does. Null when the source has no separate default list.
     */
    fun isInDefaultList(item: LibraryItem): Boolean? = null
    suspend fun membership(item: LibraryItem): Map<String, Boolean>
    fun toggledDefaultMembership(currentMembership: Map<String, Boolean>): Map<String, Boolean>
    fun membershipRemovalConfirmation(
        item: LibraryItem,
        desiredMembership: Map<String, Boolean>,
    ): TrackingMembershipRemovalConfirmation? = null
    suspend fun applyMembership(
        profileId: Int,
        item: LibraryItem,
        desiredMembership: Map<String, Boolean>,
        destructiveRemovalConfirmed: Boolean = false,
    ): TrackingMembershipResolution?
}

/** Provider adapter for watched-history projection and explicit history mutations. */
interface TrackingWatchedProvider : WatchedSyncAdapter {
    val providerId: TrackingProviderId
}

data class TrackingProgressSnapshot(
    val entries: List<WatchProgressEntry> = emptyList(),
    val hiddenContentIds: Set<String> = emptySet(),
    val hasLoadedRemoteProgress: Boolean = false,
    val errorMessage: String? = null,
)

/** Provider-owned projection and policy for remote playback progress. */
interface TrackingProgressProvider {
    val providerId: TrackingProviderId
    val changes: Flow<Unit>
    fun showIdSiblings(): Map<String, Set<String>> = emptyMap()

    /** True when the provider projection already contains display-ready metadata. */
    val providesCompleteMetadata: Boolean
        get() = false

    /** True when completed progress is already reconciled into watched history by the provider. */
    val ownsCompletedHistoryProjection: Boolean
        get() = false

    /** Optional age cutoff applied to continue-watching entries and completed next-up seeds. */
    fun continueWatchingCutoffEpochMs(daysCap: Int, nowEpochMs: Long): Long? = null

    /** Provider policy for deciding whether a progress row is a valid completed next-up seed. */
    fun shouldUseAsNextUpSeed(entry: WatchProgressEntry, nowEpochMs: Long): Boolean =
        entry.shouldUseAsCompletedSeedForContinueWatching()

    /**
     * Fork-local seam. tvOS keeps local-only progress rows whose ids the active provider can never
     * return (`kitsu:`, `mal:`, `anilist:` …) visible in continue watching alongside the provider
     * projection. Upstream dropped that merge when Simkl took over anime ids; with Trakt as the
     * only registered provider the merge is still load-bearing, so the predicate lives here
     * instead of hard-coding `isTraktCompatibleId` in `WatchProgressRepository`.
     */
    fun canRepresentContentId(contentId: String): Boolean = true

    /** Maps provider episode numbering into the application's metadata numbering when needed. */
    suspend fun prepareNextUpProgressEntries(
        entries: List<WatchProgressEntry>,
        contentId: String,
    ): List<WatchProgressEntry> = entries

    fun ensureLoaded()
    fun onProfileChanged() = Unit
    fun clearLocalState() = Unit
    fun onActivated() = Unit
    suspend fun refresh(force: Boolean, sourceChanged: Boolean)
    fun snapshot(): TrackingProgressSnapshot
    suspend fun removeProgress(entries: Collection<WatchProgressEntry>)

    /**
     * Ownership spec 2.6.2: the identity this provider's cache and sends are bound to, read by the
     * owner inside a section of the profile loaded at [slot]. Null when the provider's state is not
     * that profile's (a switch not yet seen by the provider, a phase that is not Open).
     */
    fun captureLabel(slot: Int): ProviderLabel? = null

    /**
     * The provider's rows only while they still belong to [label] (2.6.2 Reads); barrier mode passes
     * the label captured in the publishing section. A provider without its own label returns
     * [snapshot] (Trakt: its cache is reset at every apply start and its writes go through publishIf).
     */
    fun snapshotFor(label: ProviderLabel?): TrackingProgressSnapshot = snapshot()

    /**
     * Removal bound to the label captured in the requesting section (2.14: identity-safe, a single
     * attempt as today). A null or stale label sends nothing.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun removeProgress(entries: Collection<WatchProgressEntry>, captured: ProviderLabel?) {
        removeProgress(entries)
    }
    fun applyOptimisticRemoval(entries: Collection<WatchProgressEntry>) = Unit

    /**
     * Whether a removal of [entry] names one episode or film to this tracker. When false, a clear of that
     * row alone sends nothing: the tracker would read it as the whole title.
     */
    fun removalNamesOneItem(entry: WatchProgressEntry): Boolean = entry.isOneTrackerItem()

    /**
     * Fork-local seam mirroring `WatchProgressRepository.clearProgress(videoIds)` with no parent
     * id: the fork removes optimistically by playback video id so rows the provider projection has
     * not surfaced yet still disappear from continue watching immediately.
     */
    fun applyOptimisticRemovalByVideoIds(videoIds: Collection<String>) = Unit
    fun applyOptimisticProgress(entry: WatchProgressEntry) = Unit
    fun normalizeParentContentId(parentContentId: String, videoId: String?): String = parentContentId
    suspend fun refreshEpisodeProgress(contentId: String, forceRefresh: Boolean) = Unit
    fun isHiddenFromProgress(contentId: String): Boolean = false
}

/**
 * Ownership spec 2.6.2: the label of a provider's per-profile state, captured inside an owner section
 * and checked by the provider before it publishes rows or sends. Trakt: its request id. Simkl: the
 * identity stamp of the loaded slot (wave 4, `snapshotIfLive`, `beginCapture`). MDBList: its scope,
 * which names the profile and the account generation (`MdbListAuthScope`).
 */
sealed interface ProviderLabel {
    data class TraktRequest(val id: Long) : ProviderLabel
    data class SimklStamp(val stamp: com.nuvio.app.core.identity.WorkStamp, val slot: Int) : ProviderLabel
    data class MdbListScope(val scope: com.nuvio.app.features.mdblist.MdbListAuthScope) : ProviderLabel
}
