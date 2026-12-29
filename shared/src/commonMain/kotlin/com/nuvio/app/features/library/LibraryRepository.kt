package com.nuvio.app.features.library

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.i18n.StringKey
import com.nuvio.app.core.i18n.resourceString
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.poster.CustomPosterScreen
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.withCustomPosterUrls
import com.nuvio.app.core.ui.ToastControllerProvider
import com.nuvio.app.features.library.sync.LibrarySyncAdapter
import com.nuvio.app.features.library.sync.SupabaseLibrarySyncAdapter
import com.nuvio.app.features.library.sync.consumeCursorPages
import com.nuvio.app.features.library.sync.libraryDeltaPageSize
import com.nuvio.app.features.library.sync.librarySnapshotPageSize
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.mdblist.isMdbListReadOnlyListKey
import com.nuvio.app.features.mdblist.localizedMdbListMessage
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingLibraryProvider
import com.nuvio.app.features.tracking.TrackingLibraryTab
import com.nuvio.app.features.tracking.TrackingLibraryTabKind
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.effectiveLibrarySourceMode as resolveEffectiveLibrarySourceMode
import com.nuvio.app.features.tracking.providerId
import com.nuvio.app.features.tracking.supportsContentType
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The pattern the LIBRARY screen effectively uses: blank when the screen is disabled. */
internal fun libraryPosterPatternKey(pattern: String, screens: Set<CustomPosterScreen>): String =
    if (CustomPosterScreen.LIBRARY in screens) pattern else ""

object LibraryRepository {
    private const val pushDebounceMs = 500L

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("LibraryRepository"))
    private val log = Logger.withTag("LibraryRepository")

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val localState = LibraryLocalState()
    private val loadLock = SynchronizedObject()
    private val nuvioSyncMutex = Mutex()
    private val persistenceLock = SynchronizedObject()
    private val lastPersistedRevisionByProfile = mutableMapOf<Int, Long>()
    internal var syncAdapter: LibrarySyncAdapter = SupabaseLibrarySyncAdapter

    init {
        ensureTrackingProvidersRegistered()
        syncScope.launch {
            // Fork: only library-capable connections matter here, and the ACTIVE library provider is
            // re-pulled only when it (re)appears. Upstream re-pulled it on every connect/disconnect of
            // any provider, so connecting MDBList while Trakt is the library source pulled Trakt again.
            var refreshedActiveProviderId: TrackingProviderId? = null
            TrackingProviderRegistry.connectedProviderIds
                .map { ids -> ids.filterTo(linkedSetOf()) { id -> TrackingProviderRegistry.libraryProvider(id) != null } }
                .distinctUntilChanged()
                .collectLatest {
                    TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
                    val provider = activeLibraryProvider()
                    if (provider != null && provider.providerId != refreshedActiveProviderId) {
                        refreshLibraryProvider(
                            provider = provider,
                            reason = "connection state change",
                            intent = provider.connectionRefreshIntent,
                        )
                    }
                    refreshedActiveProviderId = provider?.providerId
                    publish()
                }
        }
        syncScope.launch {
            TrackingSettingsRepository.uiState
                .map { it.librarySourceMode }
                .distinctUntilChanged()
                .collectLatest {
                    publish()
                    activeLibraryProvider()?.let { provider ->
                        provider.prepare()
                        refreshLibraryProviderAsync(provider)
                    }
                }
        }
        // Upstream db6c3128: republish when the effective library poster pattern changes. (Upstream
        // maps to Unit here, so distinctUntilChanged + drop(1) swallow every emission and the
        // collector never fires; the mapped key is a real value.) drop(1) skips the initial value.
        syncScope.launch {
            combine(
                CustomPosterUrlRepository.pattern,
                CustomPosterUrlRepository.enabledScreens,
            ) { pattern, screens -> libraryPosterPatternKey(pattern, screens) }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest {
                    // Before the local library has loaded (cold start, or the window in a profile
                    // switch where onProfileChanged() re-emits the pattern), publish() would push an
                    // empty unloaded state; loadFromDisk publishes with the current pattern itself.
                    if (localState.snapshot().hasLoaded) publish()
                }
        }
        TrackingProviderRegistry.libraryProviders().forEach { provider ->
            syncScope.launch {
                provider.changes.collectLatest {
                    if (TrackingProviderRegistry.isAuthenticated(provider.providerId)) {
                        publish()
                    }
                }
            }
        }
    }

    fun ensureLoaded() {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::ensureLoaded)
        while (true) {
            val activeProfileId = ProfileRepository.activeProfileId
            val snapshot = localState.snapshot()
            if (snapshot.hasLoaded && snapshot.token.profileId == activeProfileId) break
            loadFromDisk(activeProfileId)
        }
        TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
        activeLibraryProvider()?.let(::refreshLibraryProviderAsync)
    }

    fun onProfileChanged(profileId: Int) {
        val current = localState.snapshot()
        if (profileId == current.token.profileId && current.hasLoaded) return

        TrackingSettingsRepository.onProfileChanged()
        if (!loadFromDisk(profileId)) return
        // Fork: auth providers are reloaded for THIS profile id (per-profile credential
        // isolation) before the library providers project their state.
        TrackingProviderRegistry.ensureLoaded(profileId)
        TrackingProviderRegistry.onProfileChanged()
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::onProfileChanged)
        TrackingProviderRegistry.connectedLibraryProviders().forEach(TrackingLibraryProvider::prepare)
        activeLibraryProvider()?.let(::refreshLibraryProviderAsync)
    }

    fun clearLocalState() {
        val transition = synchronized(loadLock) { localState.reset() }
        transition.detachedPushJob?.cancel()
        TrackingProviderRegistry.clearLocalState()
        TrackingProviderRegistry.libraryProviders().forEach(TrackingLibraryProvider::clearLocalState)
        _uiState.value = LibraryUiState()
    }

    fun runAccountStorageWipe(wipeStorage: () -> Unit) {
        synchronized(loadLock) {
            val transition = localState.reset()
            transition.detachedPushJob?.cancel()
            synchronized(persistenceLock) {
                try {
                    wipeStorage()
                } finally {
                    lastPersistedRevisionByProfile.clear()
                }
            }
        }
    }

    private fun loadFromDisk(profileId: Int): Boolean {
        var shouldPublish = false
        val loaded = synchronized(loadLock) {
            if (ProfileRepository.activeProfileId != profileId) return@synchronized false
            val current = localState.snapshot()
            if (current.hasLoaded && current.token.profileId == profileId) {
                return@synchronized true
            }

            val transition = localState.beginProfileLoad(profileId)
            transition.detachedPushJob?.cancel()
            shouldPublish = completeLoadFromDisk(transition.snapshot.token)
            shouldPublish
        }
        if (shouldPublish) publish()
        return loaded
    }

    private fun completeLoadFromDisk(token: LibraryProfileToken): Boolean {
        val payload = LibraryStorage.loadPayload(token.profileId).orEmpty().trim()
        val storedPayload = if (payload.isNotEmpty()) {
            LibraryStoragePayloadCodec.decode(payload)
        } else {
            StoredLibraryPayload()
        }

        return localState.completeProfileLoad(
            token = token,
            activeProfileId = ProfileRepository.activeProfileId,
            items = storedPayload.items,
            deltaCursorEventId = storedPayload.deltaCursorEventId,
            deltaInitialized = storedPayload.deltaInitialized,
            pendingUpsertKeys = storedPayload.pendingUpsertKeys,
            pendingDeleteKeys = storedPayload.pendingDeleteKeys,
        ) != null
    }

    /**
     * Upstream c1022e2eb: a pull is AUTOMATIC unless the user asked for it. `SyncManager`'s
     * foreground / periodic / profile-entry pulls stay on the default, so a provider that treats
     * USER_INITIATED as "download every list again" (MDBList, `MdbListLibraryService.refresh`)
     * only does so from the Library screen's own Retry ([retryLoadAsync]).
     */
    suspend fun pullFromServer(
        profileId: Int,
        refreshIntent: TrackingRefreshIntent = TrackingRefreshIntent.AUTOMATIC,
    ) {
        val operationToken = activeOperationToken(profileId) ?: run {
            log.d { "Skipping library pull for inactive profile $profileId" }
            return
        }

        activeLibraryProvider()?.let { provider ->
            refreshLibraryProvider(
                provider = provider,
                reason = "explicit pull",
                intent = refreshIntent,
            )
            if (!isActiveOperation(operationToken)) return
            publish()
            return
        }

        nuvioSyncMutex.withLock {
            val serializedToken = activeOperationToken(profileId) ?: return@withLock
            val pullSnapshot = localState.markPullStarted(serializedToken) ?: return@withLock

            try {
                if (!pullSnapshot.deltaInitialized) {
                    val cursorBeforeSnapshot = syncAdapter.getDeltaCursor(profileId)
                    val serverItems = syncAdapter.pullSnapshot(
                        profileId = profileId,
                        pageSize = librarySnapshotPageSize,
                    )
                    val applyResult = localState.applyServerItems(
                        pullSnapshot = pullSnapshot,
                        serverItems = serverItems,
                        cursorEventId = cursorBeforeSnapshot,
                    ) ?: return@withLock
                    persist(applyResult.snapshot)
                    publish()
                    if (applyResult.preservedLocalItems) {
                        log.i {
                            "Merged pending local library changes during snapshot bootstrap " +
                                "profile=$profileId items=${applyResult.snapshot.items.size}"
                        }
                    }
                }
                pullLibraryDelta(serializedToken, profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Failed to pull library from server" }
            }
        }
        // Upstream 1854dfc3 removed the push that used to run here. A pull is a READ: pushing the
        // freshly-pulled snapshot straight back meant an automatic sync re-uploaded items the
        // user had deleted on another device. Real local edits still push through the ordinary
        // mutation paths.
        //
        // Fork: upstream 1854dfc3 removed the unconditional post-pull push (it re-uploaded the
        // whole pulled snapshot); this re-push runs only when local mutations are still pending,
        // so a failed push retries on the next pull instead of waiting for the next edit.
        if (isActiveOperation(operationToken)) {
            val current = localState.snapshot()
            if (current.hasPendingPush) {
                pushToServer(current, delayMs = 0L)
            }
        }
    }

    private suspend fun pullLibraryDelta(
        token: LibraryProfileToken,
        profileId: Int,
    ) {
        val initialSnapshot = localState.snapshot()
        if (initialSnapshot.token != token) return
        consumeCursorPages(
            initialCursor = initialSnapshot.deltaCursorEventId,
            pageSize = libraryDeltaPageSize,
            fetchPage = { cursor, limit ->
                if (isActiveOperation(token)) {
                    syncAdapter.pullDelta(
                        profileId = profileId,
                        sinceEventId = cursor,
                        limit = limit,
                    )
                } else {
                    emptyList()
                }
            },
            applyPage = { events, _ ->
                if (!isActiveOperation(token)) {
                    null
                } else {
                    localState.applyDeltaEvents(token, events)?.also { snapshot ->
                        persist(snapshot)
                        publish()
                    }?.deltaCursorEventId
                }
            },
        )
    }

    private fun activeOperationToken(profileId: Int): LibraryProfileToken? {
        if (ProfileRepository.activeProfileId != profileId) return null
        if (!loadFromDisk(profileId)) return null
        return localState.currentTokenIfLoaded(profileId)
            ?.takeIf { ProfileRepository.activeProfileId == profileId }
    }

    private fun isActiveOperation(token: LibraryProfileToken): Boolean =
        localState.isCurrent(token) && ProfileRepository.activeProfileId == token.profileId

    fun toggleSaved(item: LibraryItem) = toggleSavedReporting(item) { }

    /**
     * [toggleSaved] that also reports the outcome. Issue #17: the shared toast controller is a
     * no-op on tvOS, so the Detail page shows [onFinished]'s message itself. [onFinished] gets,
     * off the main thread for a connected provider, nil when the toggle went through, else the
     * failure's message (the provider's own words, or "Failed to update <provider> lists").
     */
    fun toggleSavedReporting(item: LibraryItem, onFinished: (String?) -> Unit) {
        ensureLoaded()

        activeLibraryProvider()?.let { provider ->
            // Issue #17 (review r2): the provider may hold the title under another of its ids (Simkl
            // or Trakt under the IMDb id, the page opened by an add-on id). Toggle the stored record,
            // so its membership is read and the + removes it (Simkl would otherwise add a second
            // status instead of removing the first).
            val target = libraryToggleTarget(item, provider::find) { provider.snapshot().items }
            val profileId = localState.snapshot().token.profileId
            log.i {
                "toggleSaved routed to ${provider.providerId.storageId} library source " +
                    "item=${target.id} type=${target.type} profile=$profileId"
            }
            // Kept non-suspending: `LibraryRepository.toggleSaved(item:)` is called straight from
            // SwiftUI (LibraryViewModel/DetailViewModel) and from composeApp click handlers.
            // Upstream's suspend + TrackingMembershipApplyResult signature exists to drive Simkl's
            // destructive-removal confirmation dialog, which Phase 1 does not ship.
            syncScope.launch {
                val failure = runCatching {
                    val currentMembership = provider.membership(target)
                    provider.applyMembership(
                        profileId = profileId,
                        item = target,
                        desiredMembership = provider.toggledDefaultMembership(currentMembership),
                    )
                }.exceptionOrNull()
                val message = failure?.let { e ->
                    log.e(e) { "Failed to toggle ${provider.providerId.storageId} watchlist item=${target.id} type=${target.type}" }
                    libraryToggleFailureMessage(e, provider.providerId).also(ToastControllerProvider.controller::show)
                }
                publish()
                onFinished(message)
            }
            return
        }

        // Issue #17 (review r1): a title already saved under another of its ids (its `tt` id from a
        // page opened by an add-on id, or the reverse) toggles that stored record, so the + removes
        // it, with its sync deletion key, instead of adding a second one next to it.
        val target = localState.findAnyId(item.id, item.type, item.imdbId, item.tmdbId) ?: item
        val result = localState.toggle(
            target.copy(savedAtEpochMs = LibraryClock.nowEpochMs()),
        )
        if (result.isSaved) {
            log.i {
                "Saving local library item item=${item.id} type=${item.type} " +
                    "profile=${result.snapshot.token.profileId}"
            }
        } else {
            log.i {
                "Removing local library item id=${item.id} type=${item.type} " +
                    "profile=${result.snapshot.token.profileId}"
            }
        }
        persist(result.snapshot)
        publish()
        pushToServer(result.snapshot)
        onFinished(null)
    }

    fun save(item: LibraryItem) {
        ensureLoaded()
        val snapshot = localState.upsert(item.copy(savedAtEpochMs = LibraryClock.nowEpochMs()))
        log.i {
            "Saving local library item item=${item.id} type=${item.type} profile=${snapshot.token.profileId}"
        }
        persist(snapshot)
        publish()
        pushToServer(snapshot)
    }

    fun remove(id: String) {
        ensureLoaded()
        val result = localState.removeById(id)
        if (result.affectedCount > 0) {
            log.i {
                "Removing local library item id=$id profile=${result.snapshot.token.profileId} " +
                    "removed=${result.affectedCount}"
            }
            persist(result.snapshot)
            publish()
            pushToServer(result.snapshot)
        }
    }

    private fun remove(id: String, type: String) {
        ensureLoaded()
        val result = localState.remove(id, type)
        if (result.affectedCount > 0) {
            log.i {
                "Removing local library item id=$id type=$type profile=${result.snapshot.token.profileId}"
            }
            persist(result.snapshot)
            publish()
            pushToServer(result.snapshot)
        }
    }

    /**
     * Issue #17: [isSaved] that also matches the title's IMDb/TMDB id, so a title a provider (or
     * the local library) saved under its `tt`/`tmdb:` id reads as saved when asked by an add-on
     * id, and the reverse.
     */
    fun isSavedMatchingIds(id: String, type: String?, imdbId: String?, tmdbId: Int?): Boolean {
        ensureLoaded()
        activeLibraryProvider()?.let { provider ->
            if (libraryLookupIds(id, imdbId, tmdbId).any { lookupId -> provider.contains(lookupId, type) }) return true
            // Review r3: a record the provider stores under a canonical id the page cannot know
            // (Simkl's Kitsu ids) still matches by its own IMDb/TMDB fields; same rule as the toggle.
            return providerStoredRecord(id, type, imdbId, tmdbId, provider::find) { provider.snapshot().items } != null
        }
        return localState.containsAnyId(id, type, imdbId, tmdbId)
    }

    /**
     * Issue #17 (review r5): resolves the same ids the toggle does for an item built from this
     * content id alone (`MetaPreview.toLibraryItem`: a `tt` id is its IMDb id, `tmdb:<n>` its TMDB
     * id), so the answer holds even when the library keeps the title under another of its ids.
     * "Saved" means in any list; a label for the toggle asks [isInDefaultList].
     */
    fun isSaved(id: String, type: String? = null): Boolean =
        isSavedMatchingIds(id, type, imdbId = imdbIdFromContentId(id), tmdbId = tmdbIdFromContentId(id))

    /**
     * The library + label. A connected provider's toggle flips only its default list, so a title
     * that is just in a custom list must not read as saved. Resolves [item] as
     * [toggleSavedReporting] does; [id] and [type] serve the sources without a default list.
     */
    fun isInDefaultList(id: String, type: String?, item: LibraryItem): Boolean {
        ensureLoaded()
        val providerAnswer = activeLibraryProvider()?.let { provider ->
            provider.isInDefaultList(libraryToggleTarget(item, provider::find) { provider.snapshot().items })
        }
        return libraryDefaultListAnswer(providerAnswer) {
            isSavedMatchingIds(id, type, item.imdbId, item.tmdbId)
        }
    }

    fun savedItem(id: String): LibraryItem? {
        ensureLoaded()

        activeLibraryProvider()?.let { provider -> return provider.find(id) }

        return localState.findById(id)
    }

    fun libraryListTabs(item: LibraryItem? = null): List<TrackingLibraryTab> =
        libraryTabsWithLocal(
            TrackingProviderRegistry.connectedLibraryProviders()
                .flatMap { provider -> provider.snapshot().tabs },
        ).filter { tab -> item == null || tab.supportsContentType(item.type) }

    internal fun listManagementContext(): LibraryManagementContext? {
        val source = effectiveLibrarySourceMode()
        val provider = activeLibraryProvider(source) ?: return null
        if (provider.listManager == null) return null
        val account = TrackingProviderRegistry.authProvider(provider.providerId) ?: return null
        return LibraryManagementContext(ProfileRepository.activeProfileId, source, account.accountGeneration)
    }

    internal fun listManager(context: LibraryManagementContext): com.nuvio.app.features.tracking.TrackingListManager {
        check(context == listManagementContext()) { "Library account changed" }
        return requireNotNull(activeLibraryProvider(context.source)?.listManager)
    }

    suspend fun getMembershipSnapshot(item: LibraryItem): Map<String, Boolean> {
        ensureLoaded()
        val inLocal = localState.contains(item.id, item.type)
        val memberships = linkedMapOf<String, Boolean>()
        TrackingProviderRegistry.connectedLibraryProviders().forEach { provider ->
            memberships += provider.membership(item)
        }
        return libraryMembershipWithLocal(inLocal = inLocal, providerMembership = memberships)
    }

    suspend fun applyMembershipChanges(item: LibraryItem, desiredMembership: Map<String, Boolean>) {
        ensureLoaded()
        val localDesired = desiredMembership[LOCAL_LIBRARY_LIST_KEY] == true
        val currentlyInLocal = localState.contains(item.id, item.type)
        val profileId = localState.snapshot().token.profileId
        val providerChanges = TrackingProviderRegistry.connectedLibraryProviders()
            .mapNotNull { provider ->
                val providerListKeys = provider.snapshot().tabs.mapTo(mutableSetOf(), TrackingLibraryTab::key)
                desiredMembership
                    .filterKeys(providerListKeys::contains)
                    .takeIf { membership -> membership.isNotEmpty() }
                    ?.let { membership -> provider to membership }
            }
        log.i {
            "Applying library membership item=${item.id} type=${item.type} profile=$profileId " +
                "localDesired=$localDesired currentlyInLocal=$currentlyInLocal " +
                "connectedProviders=${TrackingProviderRegistry.connectedProviderIdsSnapshot()}"
        }
        if (localDesired != currentlyInLocal) {
            if (localDesired) {
                save(item)
            } else {
                remove(item.id, item.type)
            }
        }

        var firstFailure: Throwable? = null
        providerChanges.forEach { (provider, providerMembership) ->
            try {
                provider.applyMembership(
                    profileId = profileId,
                    item = item,
                    desiredMembership = providerMembership,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (firstFailure == null) firstFailure = error
                log.e(error) { "Failed to update ${provider.providerId.storageId} library membership" }
            }
        }
        publish()
        firstFailure?.let { throw it }
    }

    suspend fun removeFromList(item: LibraryItem, listKey: String) {
        val desiredMembership = libraryMembershipWithRemovedList(
            currentMembership = getMembershipSnapshot(item),
            listKey = listKey,
        )
        applyMembershipChanges(item, desiredMembership)
    }

    /**
     * Fork (tvOS Library L1, 2026-10-04): whether the Library grid's "Remove from <list>" needs the
     * viewer's OK first. Only Simkl answers yes: taking a title out of a Simkl status also clears its
     * watched history and rating there, so `applyStatusMembership` refuses unless confirmed (mobile
     * never passes the confirmation, so it simply fails there). False for a list no connected
     * provider owns; [removeFromListAsync] reports that one.
     */
    fun removalNeedsConfirmation(item: LibraryItem, listKey: String): Boolean {
        ensureLoaded()
        val provider = libraryProviderOwning(listKey) ?: return false
        return provider.membershipRemovalConfirmation(item, mapOf(listKey to false)) != null
    }

    /**
     * Fork (tvOS Library L1, 2026-10-04): the Library grid's "Remove from <list>" hold action.
     *
     * Touches only the provider that owns [listKey]. [removeFromList] reads and re-applies the
     * membership of every connected provider, so one that failed to load (MDBList's snapshot
     * throws) would abort a Trakt removal, and every remove would refresh all of them.
     *
     * Non-suspending and failure-contained, like [toggleSaved]: a Kotlin exception that escapes a
     * suspend call into Swift without `@Throws` terminates the app. [onFinished] gets, off the main
     * thread, nil when the title was removed (or the remove was abandoned because the profile or
     * account changed), else the failure's message: MDBList's auth and sync failures mapped to its own
     * copy, other messages as thrown (possibly empty, which tvOS shows as a generic line). tvOS
     * shows it itself: the shared toast controller is a no-op there.
     */
    fun removeFromListAsync(
        item: LibraryItem,
        listKey: String,
        destructiveRemovalConfirmed: Boolean,
        onFinished: (String?) -> Unit,
    ) {
        ensureLoaded()
        val profileId = localState.snapshot().token.profileId
        syncScope.launch {
            val provider = libraryProviderOwning(listKey)
            val failure = try {
                // The list went away between the menu and the tap: the MDBList writer's own words.
                checkNotNull(provider) { "This list is no longer available" }
                provider.applyMembership(
                    profileId = profileId,
                    item = item,
                    desiredMembership = libraryMembershipWithRemovedList(provider.membership(item), listKey),
                    destructiveRemovalConfirmed = destructiveRemovalConfirmed,
                )
                null
            } catch (error: CancellationException) {
                // MDBList throws its own CancellationException when the profile or account changes
                // mid-write ("MDBList profile changed"); syncScope itself is never cancelled. That
                // remove is abandoned for a profile the viewer has left: nothing to report.
                if (!isActive) throw error
                log.w { "Abandoned remove item=${item.id} from list=$listKey: ${error.message}" }
                null
            } catch (error: Throwable) {
                log.e(error) { "Failed to remove item=${item.id} type=${item.type} from list=$listKey" }
                val isPlainRequireFailure = error::class == IllegalArgumentException::class
                if (provider?.providerId == TrackingProviderId.MDBLIST && !isPlainRequireFailure) {
                    // MDBList's auth and sync failures carry enum names or HTTP codes; its
                    // `require` failures ("This list is no longer available") are already copy.
                    // Exactly `require`'s class: subclasses (Ktor's illegal-header exception, whose
                    // message holds the header value, i.e. the bearer token) stay mapped.
                    error.localizedMdbListMessage()
                } else {
                    error.message?.trim().orEmpty()
                }
            }
            publish()
            onFinished(failure)
        }
    }

    /**
     * Fork (tvOS, Batch K): whether the Library grid's hold menu may offer "Remove from <list>" for
     * [listKey]. False only for MDBList's external, dynamic and liked lists (upstream 3913a140b /
     * 2cc2e6a61), whose writes the MDBList writer skips, so a Remove there would silently do
     * nothing. Review r1 (P2): not `isMembershipDestination` — Simkl's Completed is not an ADD
     * destination but removing from it works (L1's confirmed Simkl removal). A pure key check, so
     * the per-cell hold-menu builder pays nothing.
     */
    fun canRemoveFromList(listKey: String): Boolean = !isMdbListReadOnlyListKey(listKey)

    private fun libraryProviderOwning(listKey: String): TrackingLibraryProvider? =
        TrackingProviderRegistry.connectedLibraryProviders().firstOrNull { provider ->
            provider.snapshot().tabs.any { tab -> tab.key == listKey }
        }

    /**
     * Fork (tvOS Library L1, 2026-10-04): the Library screen's Retry after a failed provider or
     * server load. Mobile's `retryLibraryLoad`: force a network-status refresh, then pull, wrapped
     * so nothing can escape into Swift ([pullFromServer] already logs its own sync failures; this
     * only adds the guard).
     */
    fun retryLoadAsync() {
        NetworkStatusRepository.requestRefresh(force = true)
        val profileId = ProfileRepository.activeProfileId
        syncScope.launch {
            try {
                pullFromServer(profileId, refreshIntent = TrackingRefreshIntent.USER_INITIATED)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.e(error) { "Library retry failed profile=$profileId" }
            }
        }
    }

    private fun pushToServer(
        snapshot: LibraryLocalSnapshot,
        delayMs: Long = pushDebounceMs,
    ) {
        if (!snapshot.hasPendingPush) return
        val authState = AuthRepository.state.value
        val profileId = snapshot.token.profileId
        if (authState !is AuthState.Authenticated) {
            log.w { "Skipping library push: auth state is ${authState::class.simpleName} profile=$profileId" }
            return
        }
        if (authState.isAnonymous) {
            log.w { "Skipping library push: anonymous auth profile=$profileId" }
            return
        }
        val pushJob = syncScope.launch(start = CoroutineStart.LAZY) {
            delay(delayMs)
            nuvioSyncMutex.withLock {
                if (!localState.isCurrent(snapshot)) {
                    val current = localState.snapshot()
                    log.d {
                        "Skipping stale debounced library push scheduled=${snapshot.token} " +
                            "current=${current.token} scheduledRevision=${snapshot.revision} " +
                            "currentRevision=${current.revision}"
                    }
                    return@withLock
                }
                val currentAuthState = AuthRepository.state.value
                if (currentAuthState !is AuthState.Authenticated || currentAuthState.isAnonymous) {
                    return@withLock
                }
                runCatching {
                    val itemsByKey = snapshot.items.associateBy { item ->
                        libraryItemKey(item.id, item.type)
                    }
                    val upsertItems = snapshot.pendingUpsertKeys.mapNotNull { key ->
                        itemsByKey[libraryItemKey(key.contentId, key.contentType)]
                    }
                    syncAdapter.pushItems(profileId, upsertItems)
                    syncAdapter.deleteItems(profileId, snapshot.pendingDeleteKeys)
                    localState.markPushCompleted(snapshot)?.let(::persist)
                    log.i {
                        "Library delta push completed profile=$profileId " +
                            "upserts=${upsertItems.size} deletes=${snapshot.pendingDeleteKeys.size}"
                    }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    log.e(error) {
                        "Failed to push library delta profile=$profileId " +
                            "upserts=${snapshot.pendingUpsertKeys.size} deletes=${snapshot.pendingDeleteKeys.size}"
                    }
                }
            }
        }
        pushJob.invokeOnCompletion { localState.clearPushJob(pushJob) }

        val installResult = localState.installPushJob(snapshot, pushJob)
        if (!installResult.installed) {
            pushJob.cancel()
            return
        }
        installResult.detachedPushJob?.cancel()
        pushJob.start()
    }

    private fun publish() {
        val localSnapshot = localState.snapshot()
        val sourceMode = effectiveLibrarySourceMode()
        CustomPosterUrlRepository.ensureLoaded()
        val posterPattern = CustomPosterUrlRepository.patternForScreen(CustomPosterScreen.LIBRARY)
        activeLibraryProvider(sourceMode)?.let { provider ->
            val providerSnapshot = provider.snapshot()
            val newUiState = LibraryUiState(
                sourceMode = sourceMode,
                items = providerSnapshot.items.withCustomPosterUrls(posterPattern),
                sections = providerSnapshot.sections.map { section ->
                    section.copy(items = section.items.withCustomPosterUrls(posterPattern))
                },
                isLoaded = providerSnapshot.hasLoaded,
                isLoading = providerSnapshot.isLoading,
                errorMessage = providerSnapshot.errorMessage,
            )
            localState.runIfTokenCurrent(localSnapshot.token) {
                _uiState.value = newUiState
            }
            return
        }

        val items = localSnapshot.items
            .sortedByDescending { it.savedAtEpochMs }
        val sections = items
            .groupBy { it.type }
            .map { (type, typeItems) ->
                LibrarySection(
                    type = type,
                    displayTitle = type.toLibraryDisplayTitle(),
                    items = typeItems.sortedByDescending { it.savedAtEpochMs },
                )
            }
            .sortedBy { it.displayTitle }

        val newUiState = LibraryUiState(
            sourceMode = LibrarySourceMode.LOCAL,
            items = items.withCustomPosterUrls(posterPattern),
            sections = sections.map { section ->
                section.copy(items = section.items.withCustomPosterUrls(posterPattern))
            },
            isLoaded = localSnapshot.hasLoaded,
            isLoading = localSnapshot.isLoading,
            errorMessage = null,
        )
        localState.runIfCurrent(localSnapshot) {
            _uiState.value = newUiState
        }
    }

    private fun persist(snapshot: LibraryLocalSnapshot) {
        val payload = LibraryStoragePayloadCodec.encode(snapshot)
        synchronized(persistenceLock) {
            val profileId = snapshot.token.profileId
            val lastPersistedRevision = lastPersistedRevisionByProfile[profileId] ?: Long.MIN_VALUE
            if (snapshot.revision <= lastPersistedRevision) return@synchronized
            localState.runIfCurrent(snapshot) {
                LibraryStorage.savePayload(profileId, payload)
                lastPersistedRevisionByProfile[profileId] = snapshot.revision
            }
        }
    }

    private fun refreshLibraryProviderAsync(provider: TrackingLibraryProvider) {
        syncScope.launch {
            refreshLibraryProvider(
                provider = provider,
                reason = "background refresh",
                intent = TrackingRefreshIntent.AUTOMATIC,
            )
            publish()
        }
    }

    private suspend fun refreshLibraryProvider(
        provider: TrackingLibraryProvider,
        reason: String,
        intent: TrackingRefreshIntent,
    ) {
        try {
            provider.refresh(intent)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) {
                "Failed to refresh ${provider.providerId.storageId} library during $reason"
            }
        }
    }

    private fun selectedLibrarySourceMode(): LibrarySourceMode {
        TrackingSettingsRepository.ensureLoaded()
        return TrackingSettingsRepository.uiState.value.librarySourceMode
    }

    private fun effectiveLibrarySourceMode(): LibrarySourceMode =
        resolveEffectiveLibrarySourceMode(
            requestedSource = selectedLibrarySourceMode(),
            isProviderAuthenticated = { providerId ->
                TrackingProviderRegistry.libraryProvider(providerId) != null &&
                    TrackingProviderRegistry.isAuthenticated(providerId)
            },
        )

    private fun activeLibraryProvider(
        sourceMode: LibrarySourceMode = effectiveLibrarySourceMode(),
    ): TrackingLibraryProvider? =
        sourceMode.providerId?.let(TrackingProviderRegistry::libraryProvider)

    /**
     * Fork (tvOS Library, batch D review r1 F2): the provider order of one list under [sortOption],
     * the `providerOrders[listKey]` input of `buildLibraryVerticalProjection`. Mobile's grid
     * collects `observeLibraryProviderOrders` directly; Swift cannot, so this wraps it for the
     * active source's sorter (the provider [publish] projects). Emits once with null ranks when
     * the sort has no provider order (DEFAULT / TITLE_*) or the source has no sorter; `failed`
     * is set when the sorter's flow threw. A plain `Flow`, watched from Swift with `watchFlow`
     * (the bridge collects on `Dispatchers.Main`).
     */
    fun observeProviderOrder(listKey: String, sortOption: LibrarySortOption): Flow<LibraryProviderOrderResult> =
        observeLibraryProviderOrders(
            sorter = effectiveLibrarySourceMode().librarySorter(),
            listKeys = listOf(listKey),
            sortOption = sortOption,
        ).map { orders -> orders.forList(listKey) }.distinctUntilChanged()
}

internal const val LOCAL_LIBRARY_LIST_KEY = "local"
private const val DEFAULT_LOCAL_LIBRARY_TAB_TITLE = "Nuvio Library"
private const val DEFAULT_LIBRARY_OTHER_TITLE = "Other"

internal fun localLibraryListTab(): TrackingLibraryTab =
    TrackingLibraryTab(
        key = LOCAL_LIBRARY_LIST_KEY,
        title = resourceString(DEFAULT_LOCAL_LIBRARY_TAB_TITLE, StringKey.library_local_tab_title),
        providerId = null,
        kind = TrackingLibraryTabKind.WATCHLIST,
    )

fun libraryTabsWithLocal(providerTabs: List<TrackingLibraryTab>): List<TrackingLibraryTab> =
    listOf(localLibraryListTab()) + providerTabs

fun libraryMembershipWithLocal(
    inLocal: Boolean,
    providerMembership: Map<String, Boolean> = emptyMap(),
): Map<String, Boolean> =
    linkedMapOf<String, Boolean>(LOCAL_LIBRARY_LIST_KEY to inLocal).apply {
        putAll(providerMembership)
    }

internal fun libraryMembershipWithRemovedList(
    currentMembership: Map<String, Boolean>,
    listKey: String,
): Map<String, Boolean> =
    currentMembership.toMutableMap().apply {
        this[listKey] = false
    }

fun String.toLibraryDisplayTitle(): String {
    val normalized = trim()
    if (normalized.isBlank()) return localizedLibraryOtherTitle()

    return normalized
        .split('-', '_', ' ')
        .filter { it.isNotBlank() }
        .joinToString(" ") { token ->
            token.lowercase().replaceFirstChar { char -> char.uppercase() }
        }
        .ifBlank { localizedLibraryOtherTitle() }
}

private fun localizedLibraryOtherTitle(): String =
    resourceString(DEFAULT_LIBRARY_OTHER_TITLE, StringKey.library_other)

/**
 * Issue #17 (review r2/r3): the record a connected provider holds for a title, if any. By the
 * provider's own lookup ([find]) for each of the title's ids (own id, IMDb id, `tmdb:<n>`), else
 * by the stored records' IMDb/TMDB fields ([allItems]: Simkl stores an anime under a Kitsu id a
 * page opened by its IMDb id cannot know). Same type only ([type] null = any). The saved-state
 * read and the toggle both go through this, so what reads "In Library" is what the + removes.
 */
internal fun providerStoredRecord(
    id: String,
    type: String?,
    imdbId: String?,
    tmdbId: Int?,
    find: (String) -> LibraryItem?,
    allItems: () -> List<LibraryItem>,
): LibraryItem? {
    val wantedType = type?.trim()?.takeIf { it.isNotEmpty() }
    fun LibraryItem.sameType() = wantedType == null || this.type.trim().equals(wantedType, ignoreCase = true)
    libraryLookupIds(id, imdbId, tmdbId)
        .firstNotNullOfOrNull { lookupId -> find(lookupId)?.takeIf { it.sameType() } }
        ?.let { return it }
    val wantedImdb = imdbId?.trim()?.takeIf { it.startsWith("tt") }
    if (wantedImdb == null && tmdbId == null) return null
    return allItems().firstOrNull { stored ->
        stored.sameType() &&
            ((wantedImdb != null && stored.imdbId == wantedImdb) || (tmdbId != null && stored.tmdbId == tmdbId))
    }
}

/**
 * Issue #17 (review r2): the item a connected provider's toggle acts on — the record the provider
 * already holds ([providerStoredRecord]), its missing IMDb/TMDB ids filled from the page's item,
 * else the page's item.
 */
internal fun libraryToggleTarget(
    item: LibraryItem,
    find: (String) -> LibraryItem?,
    allItems: () -> List<LibraryItem>,
): LibraryItem {
    val stored = providerStoredRecord(item.id, item.type, item.imdbId, item.tmdbId, find, allItems) ?: return item
    return stored.copy(
        imdbId = stored.imdbId ?: item.imdbId,
        tmdbId = stored.tmdbId ?: item.tmdbId,
    )
}

/** A source without a default list (Simkl, the local library) keeps the plain saved rule. */
internal fun libraryDefaultListAnswer(providerAnswer: Boolean?, isSaved: () -> Boolean): Boolean =
    providerAnswer ?: isSaved()

/**
 * Issue #17: the library toggle's failure text — the error's own message, else a generic line
 * naming the provider (it used to say "Trakt" for Simkl and MDBList too).
 */
internal fun libraryToggleFailureMessage(error: Throwable, providerId: TrackingProviderId): String =
    error.message?.takeIf { it.isNotBlank() }
        ?: resourceString(
            "Failed to update ${providerId.displayName} lists",
            StringKey.library_provider_update_failed,
            providerId.displayName,
        )
