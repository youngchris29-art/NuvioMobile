package com.nuvio.app.features.plugins

import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionRpc
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.FollowUp
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.Verdict
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.storage.PeekedPayload
import com.nuvio.app.core.storage.StagedPayload
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tmdb.TmdbService
import com.nuvio.app.features.plugins.runtime.PluginRuntime
import com.nuvio.app.features.streams.StreamSearchSessions
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.OwnerPersistQueue
import com.nuvio.app.features.watchstate.PersistWriter
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.StagedWrite
import com.nuvio.app.features.watchstate.rules.PersistRequest
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// tvOS port of composeApp fullCommonMain PluginRepository (compose-resource strings replaced
// with literals; `actual` dropped - :shared has no expect). Same NSUserDefaults storage keys and
// Supabase plugins table/RPCs as mobile, so state and cloud sync are fully compatible.

@Serializable
private data class PluginRow(
    val url: String,
    val name: String? = null,
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0,
)

/** Everything the repository reaches outside its memory; tests replace it. None of it runs under a lock. */
internal class PluginPorts(
    val download: suspend (url: String) -> String = { httpGetText(it) },
    /** The addresses the server lists for one slot, in its order, under the live sign-in. */
    val readList: suspend (slot: Int) -> List<String> = { slot ->
        SupabaseProvider.client.postgrest
            .from("plugins")
            .select {
                filter { eq("profile_id", slot) }
                order("sort_order", Order.ASCENDING)
            }
            .decodeList<PluginRow>()
            .map { it.url }
    },
    val capture: suspend (IdentityToken) -> PushCapture? = { SessionBoundRpc.Default.capture(it) },
    val feedSession: suspend () -> Unit = { AuthRepository.feedLiveStatus() },
    val send: suspend (PushCapture, PluginPushSnapshot) -> Unit = { capture, list ->
        val params = buildJsonObject {
            put("p_profile_id", list.profileId)
            put("p_plugins", PluginRepository.json.encodeToJsonElement(list.items))
        }
        SessionBoundRpc.Default.post(capture, SessionRpc.PushPlugins, params, "slot=${list.profileId}")
    },
    val peek: (slot: Int) -> PeekedPayload? = PluginStorage::peekState,
    val stage: (slot: Int, tag: String, payload: String) -> StagedPayload? = PluginStorage::stageState,
    /** One upload, from its edit to the server's answer. */
    val pushClockMs: Long = 120_000L,
)

/**
 * Every operation takes its identity first ([IdentityGate.stamp]) and applies its result in one
 * section under the commit lock, where the pure rules (PluginRules.kt) decide. Downloads, server
 * reads and file work hold no lock. A section only changes memory, hands a write to the queue and
 * names the jobs that start or stop once the lock is free.
 */
object PluginRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("TvOsPluginRepository"))
    private val log = Logger.withTag("PluginRepository")
    internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _uiState = MutableStateFlow(PluginsUiState())
    val uiState: StateFlow<PluginsUiState> = _uiState.asStateFlow()

    /** Writes of the plugin state so far; lets a test assert that one action saved once. */
    internal var persistCount = 0
        private set

    internal var ports = PluginPorts()

    // ---- Everything from here to [Live] is read and written only under the commit lock.

    private var loadedOwner: String? = null

    /** Outlives a switch, so a change of sharing is also seen while nothing is loaded. */
    private var loadedSlot: Int? = null
    private var pulledFromServer = false
    private var resetId = 0L
    private var lastId = 0L
    private var pulls = PluginPullState()
    private var pullJob: Job? = null

    /** By address: the listed installation, its running refresh, and an add that has not ended. */
    private val installs = mutableMapOf<String, Long>()
    private val refreshes = mutableMapOf<String, Refresh>()
    private val adds = mutableMapOf<String, Long>()

    private class Refresh(val installId: Long, val id: Long) {
        var job: Job? = null
    }

    /** The identity as the section sees it, and the upload the section decides on. */
    private class Live(val stamp: WorkStamp?, val phase: IdentityPhase, val profile: Int, val key: PluginPullKey) {
        val owner: String? = PluginReadRule.fileOwner(key.account)
        var upload: Upload? = null
        val loaded: Boolean get() = owner != null && owner == loadedOwner && key.slot == loadedSlot
        fun pullNow() = PluginPullNow(key, phase is IdentityPhase.Open, ++lastId)
    }

    private fun live(stamp: WorkStamp? = null): Live {
        val model = IdentityRuntime.snapshot()
        val slot = model.scope.slot
        val row = ProfileRepository.state.value.activeProfile?.profileIndex
        val list = PluginReadRule.liveSlot(model.phase, slot, row, effectiveSlot(slot), loadedSlot)
        return Live(stamp, model.phase, slot, PluginPullKey(model.scope.account, IdentityRuntime.authSerial(), list))
    }

    private fun effectiveSlot(slot: Int): Int {
        val row = ProfileRepository.state.value.activeProfile
        return PluginReadRule.effectiveSlot(slot, row?.profileIndex, row?.id, row?.usesPrimaryPlugins == true)
    }

    /** One bound section; null when the gate refuses [stamp]. Its upload follows once the lock is free. */
    private fun <T> section(stamp: WorkStamp?, site: String, block: (Live) -> T): T? {
        var live: Live? = null
        val result = IdentityGate.commitBoundWithFollowUp(
            stamp, CommitKind.LocalWrite, "plugins.$site",
            block = { block(live(stamp).also { live = it }) },
            followUp = { _, _ -> live?.upload?.let(::takeSignIn) },
        )
        return (result as? CommitResult.Committed)?.value
    }

    private fun startAfterUnlock(job: Job?) {
        if (job != null) IdentityLocks.afterCommitUnlock { job.start() }
    }

    // ---- Resets

    fun onProfileChanged(profileId: Int) = IdentityLocks.withCommit {
        // The gate still has the old slot here; the active row is already the new one.
        val slot = effectiveSlot(profileId)
        reset(PluginResetRule.forSwitch(slot, loadedSlot), slot)
    }

    fun clearLocalState() {
        val owners = IdentityLocks.withCommit {
            (queue.accountsToClose() + listOfNotNull(loadedOwner).map(::queueAccount)).also { reset(PluginReset.Wipe, slot = 1) }
        }
        // The files are erased next: a write still on its data is dropped, only a running rename is waited for.
        owners.forEach { queue.close(it, timeoutMs = 0) }
    }

    private fun reset(reset: PluginReset, slot: Int) {
        val stopped = refreshes.values.mapNotNull { it.job } + listOfNotNull(pullJob)
        pulls = PluginResetRule.pullsAfter(reset, pulls)
        pulledFromServer = pulledFromServer && PluginResetRule.keepsPulledFromServer(reset)
        loadedSlot = PluginResetRule.loadedSlotAfter(reset, slot)
        loadedOwner = null
        pullJob = null
        resetId++
        installs.clear()
        refreshes.clear()
        adds.clear()
        _uiState.value = PluginsUiState()
        // Never on this thread: it holds the apply lock, and a completion handler may wait for that.
        IdentityLocks.afterCommitUnlock { scope.launch { stopped.forEach(Job::cancel) } }
    }

    /** A list of another slot or owner goes before this identity's is loaded. True: sharing changed. */
    private fun clearOthers(live: Live): Boolean {
        val sharingChanged = PluginResetRule.sharingChanged(live.key.slot, loadedSlot)
        if (sharingChanged || (loadedOwner != null && loadedOwner != live.owner)) reset(PluginReset.SharingChanged, live.key.slot)
        return sharingChanged
    }

    // ---- Loading and reading

    fun initialize() {
        readUiState(load = true)
    }

    /** The list the live identity may see. Without [load] it only copies: no file, pull or refresh. */
    internal fun readUiState(load: Boolean): PluginsUiState {
        val (read, state) = IdentityLocks.withCommit {
            val live = live()
            val read = PluginReadRule.read(live.phase, load, live.owner, live.key.slot, loadedOwner, loadedSlot)
            if (read == PluginRead.Copy && load) startAfterUnlock(claim(PluginPullClaim.payDebt(pulls, live.pullNow())))
            read to (if (read == PluginRead.Copy) _uiState.value else PluginsUiState())
        }
        if (read != PluginRead.Load) return state
        IdentityGate.stamp()?.let { load(it) }
        return readUiState(load = false)
    }

    private class LoadStart(val resetId: Long, val slot: Int, val owner: String, val queued: Save?)

    /**
     * True once the list of [stamp]'s identity is in memory. [pull] is the pull that needs it; a
     * read or an edit (null) also starts the due refreshes, and the pull a change of sharing needs.
     */
    private fun load(stamp: WorkStamp, pull: PluginPull? = null): Boolean {
        var loaded = false
        var pullAfter: Job? = null
        try {
            val start = section(stamp, "load") { live ->
                val owner = live.owner
                if (owner == null || (pull != null && pull.key != live.key)) return@section null
                loaded = live.loaded
                if (loaded) {
                    if (pull == null) startAfterUnlock(claim(PluginPullClaim.payDebt(pulls, live.pullNow())))
                    return@section null
                }
                if (pull == null && clearOthers(live)) pullAfter = claim(PluginPullClaim.wanted(pulls, live.pullNow()))
                val slot = live.key.slot
                LoadStart(resetId, slot, owner, queue.readThrough(slot, queueRef(owner, slot)) as Save?)
            } ?: return loaded
            val file = if (start.queued == null) ports.peek(start.slot) else null
            val decoded = file?.let { runCatching { json.decodeFromString<StoredPluginsState>(it.text) }.getOrNull() }
            val use = decoded?.let { PluginReadRule.fileUse(it.owner, start.owner) }
            return section(stamp, "loaded") { live ->
                if (live.loaded) return@section true
                if (resetId != start.resetId || live.owner != start.owner || live.key.slot != start.slot) return@section false
                queue.reopen(queueAccount(start.owner))
                queue.open(start.slot, ++lastId, queueRef(start.owner, start.slot))
                loadedOwner = start.owner
                loadedSlot = start.slot
                val state = toUiState(start.queued?.stored ?: decoded?.takeIf { use != PluginFileUse.Ignore })
                _uiState.value = state
                state.repositories.forEach { installs[it.manifestUrl] = ++lastId }
                if (use == PluginFileUse.UseAndName || (use == PluginFileUse.Use && file.old)) persist()
                if (pull == null) {
                    val now = currentEpochMillis()
                    state.repositories.filter { PluginResultRule.isDue(it, state.scrapers, now) }.forEach { startRefresh(it.manifestUrl, stamp) }
                    startAfterUnlock(claim(PluginPullClaim.payDebt(pulls, live.pullNow())))
                }
                true
            } ?: false
        } finally {
            pullAfter?.start()
        }
    }

    // ---- Pulls

    /** Keeps what the claim decided; the pull it started, if any, still has to be started. */
    private fun claim(step: PluginPullStep): Job? {
        pulls = step.pulls
        val pull = step.started ?: return null
        val stamp = IdentityGate.stamp() ?: return null
        return scope.launch(start = CoroutineStart.LAZY) { runPull(pull, stamp) }.also { pullJob = it }
    }

    suspend fun pullFromServer(profileId: Int) {
        val (pull, stamp) = IdentityLocks.withCommit {
            val live = live()
            if (!PluginResultRule.mayStartPull(profileId, live.profile, live.key.account)) return@withCommit null
            val stamp = IdentityGate.stamp()
            if (stamp != null) clearOthers(live)
            val step = PluginPullClaim.wanted(pulls, live.pullNow())
            pulls = step.pulls
            step.started?.let { it to stamp }
        } ?: return
        runPull(pull, stamp ?: return)
    }

    private suspend fun runPull(pull: PluginPull, stamp: WorkStamp) {
        try {
            if (!load(stamp, pull)) return pullEnded(pull, stamp, refused = true)
            val answer = attempt { ports.readList(pull.key.slot) }.onFailure { log.e(it) { "pullFromServer failed" } }
            pullEnded(pull, stamp, urls = answer.getOrNull()?.map(::ensureManifestSuffix)?.distinct())
        } catch (error: CancellationException) {
            scope.launch { pullEnded(pull, stamp) }
            throw error
        }
    }

    /** [urls] null and not [refused]: it failed or was cancelled. Whatever the gate says, the claim is released. */
    private fun pullEnded(pull: PluginPull, stamp: WorkStamp, urls: List<String>? = null, refused: Boolean = false) {
        if (!refused && section(stamp, "pull") { settle(it, pull, urls, admitted = true) } != null) return
        IdentityLocks.withCommit { settle(live(), pull, if (refused) emptyList() else urls, admitted = false) }
    }

    private fun settle(live: Live, pull: PluginPull, urls: List<String>?, admitted: Boolean) {
        val state = _uiState.value
        val end = if (urls == null) {
            PluginPullEnd.Failed
        } else {
            PluginResultRule.pullEnd(pulls, pull.id, admitted, live.key, urls.isEmpty(), state.repositories.isEmpty(), pulledFromServer)
        }
        val push = if (end == PluginPullEnd.UploadLocal) upload(live) else null
        val step = PluginPullClaim.pullEnded(pulls, pull.id, end, live.pullNow(), push)
        if (push != null || end == PluginPullEnd.Applied) pulledFromServer = true
        if (urls != null && end == PluginPullEnd.Applied) {
            val running = refreshes.filter { (url, refresh) -> installs[url] == refresh.installId }.keys.toSet()
            val update = PluginResultRule.pulled(state, urls, running, currentEpochMillis())
            installs.keys.retainAll(urls.toSet())
            urls.forEach { url -> if (url !in installs) installs[url] = ++lastId }
            _uiState.value = update.state
            persist()
            update.refresh.forEach { startRefresh(it, live.stamp) }
        }
        startAfterUnlock(claim(step))
    }

    // ---- Edits that upload

    suspend fun addRepository(rawUrl: String): AddPluginRepositoryResult {
        val stamp = IdentityGate.stamp()
        val ready = stamp != null && load(stamp)
        val manifestUrl = try {
            normalizeManifestUrl(rawUrl)
        } catch (error: IllegalArgumentException) {
            return AddPluginRepositoryResult.Error(error.message ?: "Enter a valid repository URL.")
        }
        val failed = AddPluginRepositoryResult.Error("Couldn't install the repository.")
        if (!ready) return failed
        val addId = section(stamp, "add") { live ->
            when {
                !live.loaded -> null
                manifestUrl in installs || manifestUrl in adds -> 0L
                else -> (++lastId).also { adds[manifestUrl] = it }
            }
        } ?: return failed
        if (addId == 0L) return AddPluginRepositoryResult.Error("This repository is already installed.")

        val download = try {
            attempt { fetchRepositoryData(manifestUrl) }
        } catch (error: CancellationException) {
            scope.launch { section(stamp, "addCancelled") { if (adds[manifestUrl] == addId) adds.remove(manifestUrl) } }
            throw error
        }
        val added = section(stamp, "added") { live ->
            val applies = live.loaded && PluginResultRule.addApplies(addId, adds[manifestUrl], manifestUrl in installs)
            if (adds[manifestUrl] == addId) adds.remove(manifestUrl)
            val (repo, scrapers) = download.getOrNull()?.takeIf { applies } ?: return@section null
            _uiState.value = PluginResultRule.added(_uiState.value, repo, scrapers)
            installs[manifestUrl] = ++lastId
            persist()
            pulls = PluginPullClaim.edited(pulls, upload(live))
            repo
        }
        if (added != null) return AddPluginRepositoryResult.Success(added)
        return download.exceptionOrNull()?.message?.let { AddPluginRepositoryResult.Error(it) } ?: failed
    }

    fun removeRepository(manifestUrl: String) = edit("remove") { live ->
        _uiState.update { state ->
            state.copy(
                repositories = state.repositories.filterNot { it.manifestUrl == manifestUrl },
                scrapers = state.scrapers.filterNot { it.repositoryUrl == manifestUrl },
            )
        }
        installs.remove(manifestUrl)
        pulls = PluginPullClaim.edited(pulls, upload(live))
    }

    /** Loads first if needed; without an admitted identity nothing is changed. Saves once. */
    private fun edit(site: String, change: (Live) -> Unit) {
        val stamp = IdentityGate.stamp() ?: return
        if (!load(stamp)) return
        section(stamp, site) { live ->
            if (!live.loaded) return@section
            change(live)
            persist()
        }
    }

    // ---- Refreshes

    fun refreshAll() {
        val stamp = IdentityGate.stamp() ?: return
        if (!load(stamp)) return
        section(stamp, "refreshAll") { live -> if (live.loaded) installs.keys.toList().forEach { startRefresh(it, stamp) } }
    }

    /** In a section: marks the repository and names its job, unless this installation has one running. */
    private fun startRefresh(manifestUrl: String, stamp: WorkStamp?) {
        val installId = installs[manifestUrl] ?: return
        if (refreshes[manifestUrl]?.installId == installId) return
        val refresh = Refresh(installId, ++lastId)
        refreshes[manifestUrl] = refresh
        updateRepository(manifestUrl) { it.copy(isRefreshing = true, errorMessage = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) { refresh(manifestUrl, refresh, stamp) }
        job.invokeOnCompletion { cause ->
            if (cause != null) scope.launch {
                section(stamp, "refreshCancelled") { live ->
                    if (ends(live, manifestUrl, refresh)) updateRepository(manifestUrl) { it.copy(isRefreshing = false) }
                }
            }
        }
        refresh.job = job
        startAfterUnlock(job)
    }

    /** Whether [refresh] still counts; if so it is over now. */
    private fun ends(live: Live, manifestUrl: String, refresh: Refresh): Boolean {
        val current = refreshes[manifestUrl]?.id
        val applies = live.loaded && PluginResultRule.refreshApplies(refresh.installId, installs[manifestUrl], refresh.id, current)
        if (applies) refreshes.remove(manifestUrl)
        return applies
    }

    private suspend fun refresh(manifestUrl: String, refresh: Refresh, stamp: WorkStamp?) {
        val download = attempt { fetchRepositoryData(manifestUrl) }
        val providersChanged = section(stamp, "refreshed") { live ->
            if (!ends(live, manifestUrl, refresh)) return@section false
            val update = download.getOrNull()?.let { (repo, scrapers) -> PluginResultRule.refreshed(_uiState.value, repo, scrapers) }
            if (update != null) {
                _uiState.value = update.state
            } else {
                val message = download.exceptionOrNull()?.message ?: "Couldn't refresh the repository."
                updateRepository(manifestUrl) { it.copy(isRefreshing = false, errorMessage = message) }
            }
            persist()
            update?.providersChanged == true
        }
        // Stage B review finding 6: a refresh can change a scraper's code or version under the same
        // id, which the search key does not see: held searches that run plugin scrapers are dropped.
        if (providersChanged == true) StreamSearchSessions.dropPluginSessions()
    }

    private fun updateRepository(manifestUrl: String, change: (PluginRepositoryItem) -> PluginRepositoryItem) =
        _uiState.update { state ->
            state.copy(repositories = state.repositories.map { if (it.manifestUrl == manifestUrl) change(it) else it })
        }

    // ---- Settings of this TV; none of them uploads

    fun toggleScraper(scraperId: String, enabled: Boolean) = edit("toggle") {
        _uiState.update { state ->
            state.copy(
                scrapers = state.scrapers.map { scraper ->
                    if (scraper.id == scraperId) {
                        scraper.copy(enabled = if (scraper.manifestEnabled) enabled else false)
                    } else {
                        scraper
                    }
                },
            )
        }
    }

    /**
     * Fork (tvOS Settings › Plugins): turns every provider of one repository on or off in a
     * single update and a single save. Providers the repository's manifest ships disabled stay
     * off, the same rule as [toggleScraper].
     */
    fun setRepositoryScrapersEnabled(manifestUrl: String, enabled: Boolean) = edit("toggleAll") {
        _uiState.update { state ->
            state.copy(
                scrapers = state.scrapers.map { scraper ->
                    if (scraper.repositoryUrl == manifestUrl) {
                        scraper.copy(enabled = if (scraper.manifestEnabled) enabled else false)
                    } else {
                        scraper
                    }
                },
            )
        }
    }

    fun setPluginsEnabled(enabled: Boolean) = edit("enabled") {
        _uiState.update { it.copy(pluginsEnabled = enabled) }
    }

    fun setGroupStreamsByRepository(enabled: Boolean) = edit("grouping") {
        _uiState.update { it.copy(groupStreamsByRepository = enabled) }
    }

    fun getEnabledScrapersForType(type: String): List<PluginScraper> {
        val state = readUiState(load = true)
        if (!state.pluginsEnabled) return emptyList()
        return state.scrapers.filter { scraper ->
            scraper.enabled && scraper.supportsType(type)
        }
    }

    suspend fun testScraper(scraperId: String): Result<List<PluginRuntimeResult>> {
        val scraper = readUiState(load = true).scrapers.find { it.id == scraperId }
            ?: return Result.failure(IllegalArgumentException("Provider not found."))

        val mediaType = if (scraper.supportsType("movie")) "movie" else "tv"
        val season = if (mediaType == "tv") 1 else null
        val episode = if (mediaType == "tv") 1 else null
        return executeScraper(
            scraper = scraper,
            tmdbId = "603",
            mediaType = mediaType,
            season = season,
            episode = episode,
        )
    }

    suspend fun executeScraper(
        scraper: PluginScraper,
        tmdbId: String,
        mediaType: String,
        season: Int?,
        episode: Int?,
    ): Result<List<PluginRuntimeResult>> {
        val resolvedTmdbId = resolvePluginTmdbId(
            tmdbId = tmdbId,
            mediaType = mediaType,
        )

        return attempt {
            PluginRuntime.executePlugin(
                code = scraper.code,
                tmdbId = resolvedTmdbId,
                // Upstream NuvioTV 8b60bdfe1: plugins that declare "series" get "series" back.
                mediaType = jsPluginMediaType(
                    mediaType = normalizePluginType(mediaType),
                    supportedTypes = scraper.supportedTypes,
                    season = season,
                    episode = episode,
                ),
                season = season,
                episode = episode,
                scraperId = scraper.id,
            )
        }
    }

    private suspend fun resolvePluginTmdbId(
        tmdbId: String,
        mediaType: String,
    ): String {
        val trimmed = tmdbId.trim()
        if (trimmed.isBlank()) return tmdbId

        return TmdbService.ensureTmdbId(
            videoId = trimmed,
            mediaType = mediaType,
        ) ?: trimmed
    }

    /** As [runCatching], but the caller's own cancellation is passed on. A timeout inside [block] is a failure. */
    private suspend inline fun <T> attempt(block: () -> T): Result<T> =
        runCatching { block() }.onFailure { currentCoroutineContext().ensureActive() }

    /** The switches are as shipped; the rules take over the live ones. */
    private suspend fun fetchRepositoryData(
        manifestUrl: String,
    ): Pair<PluginRepositoryItem, List<PluginScraper>> = withContext(Dispatchers.Default) {
        val payload = ports.download(manifestUrl)
        val manifest = PluginManifestParser.parse(payload)
        val baseUrl = manifestUrl.substringBefore("?").removeSuffix("/manifest.json")

        val scrapers = manifest.scrapers
            .filter { scraper -> scraper.isSupportedOnCurrentPlatform() }
            .mapNotNull { info ->
                val codeUrl = if (info.filename.startsWith("http://") || info.filename.startsWith("https://")) {
                    info.filename
                } else {
                    "$baseUrl/${info.filename.trimStart('/')}"
                }
                attempt {
                    val code = ports.download(codeUrl)
                    PluginScraper(
                        id = "${manifestUrl.lowercase()}:${info.id}",
                        repositoryUrl = manifestUrl,
                        name = info.name,
                        description = info.description.orEmpty(),
                        version = info.version,
                        filename = info.filename,
                        supportedTypes = info.supportedTypes,
                        enabled = info.enabled,
                        manifestEnabled = info.enabled,
                        hasSettings = info.hasSettings,
                        logo = info.logo,
                        contentLanguage = info.contentLanguage ?: emptyList(),
                        formats = info.formats ?: info.supportedFormats,
                        code = code,
                    )
                }.getOrNull()
            }

        val repo = PluginRepositoryItem(
            manifestUrl = manifestUrl,
            name = manifest.name,
            description = manifest.description,
            version = manifest.version,
            scraperCount = scrapers.size,
            lastUpdated = currentEpochMillis(),
            isRefreshing = false,
            errorMessage = null,
        )
        repo to scrapers
    }

    private fun PluginManifestScraper.isSupportedOnCurrentPlatform(): Boolean {
        val platform = currentPluginPlatform().lowercase()
        val supported = supportedPlatforms?.map { it.lowercase() }?.toSet().orEmpty()
        val disabled = disabledPlatforms?.map { it.lowercase() }?.toSet().orEmpty()
        if (supported.isNotEmpty() && platform !in supported) return false
        if (platform in disabled) return false
        return true
    }

    // ---- Uploads

    private class Upload(val id: Long, val stamp: WorkStamp, val list: PluginPushSnapshot, private val deadline: TimeMark) {
        var handedOn = false
        fun left() = -deadline.elapsedNow()
    }

    /** In the edit's section: list, slot and id are fixed here, and the clock starts. */
    private fun upload(live: Live): PluginPush {
        val push = PluginPush(++lastId, live.key.account, live.key.slot)
        val list = buildPluginPushSnapshot(push.slot, _uiState.value.repositories)
        live.upload = Upload(push.id, live.stamp!!, list, TimeSource.Monotonic.markNow() + ports.pushClockMs.milliseconds)
        return push
    }

    /** The one step a switch waits for; the rest is an ordinary job, which outlives it. */
    private fun takeSignIn(upload: Upload) = FollowUp(
        name = "pluginPushCapture",
        scope = scope,
        onCompletion = { if (!upload.handedOn) scope.launch { uploadEnded(upload) } },
    ) {
        val capture = withTimeoutOrNull(upload.left()) { ports.capture(upload.stamp.token) }
        upload.handedOn = true
        scope.launch { send(upload, capture) }.invokeOnCompletion { scope.launch { uploadEnded(upload) } }
    }

    private suspend fun send(upload: Upload, taken: PushCapture?) {
        withTimeoutOrNull(upload.left()) {
            val capture = taken ?: renewed(upload) ?: return@withTimeoutOrNull
            ports.send(capture, upload.list)
        }
    }

    /**
     * An expired sign-in is renewed by any library request, so one ordinary read is made and its
     * answer dropped. The clock ends the waiting, never the read: a renewal is not cut off halfway.
     */
    private suspend fun renewed(upload: Upload): PushCapture? {
        if (IdentityGate.check(upload.stamp.token, CommitKind.RemoteSend, "plugins.renew") != Verdict.Commit) return null
        scope.launch {
            attempt { ports.readList(upload.list.profileId) }
            ports.feedSession()
        }.join()
        return ports.capture(upload.stamp.token)
    }

    /** Whatever became of it, and whoever is signed in now. */
    private fun uploadEnded(upload: Upload) = IdentityLocks.withCommit {
        startAfterUnlock(claim(PluginPullClaim.pushEnded(pulls, upload.id, live().pullNow())))
    }

    // ---- The file, one per effective slot

    private class Save(val stored: StoredPluginsState, val at: TimeMark)

    private val queue = OwnerPersistQueue<Int, Save>(
        name = "plugins",
        scope = scope,
        writer = PersistWriter { request, writeId ->
            val text = json.encodeToString(request.payload.stored)
            ports.stage(request.key, "w$writeId", text)?.let { staged ->
                object : StagedWrite {
                    override suspend fun rename() = staged.rename().also {
                        log.i { "[Plugins] saved ms=${request.payload.at.elapsedNow().inWholeMilliseconds} chars=${text.length}" }
                    }
                    override fun discard() = staged.discard()
                }
            }
        },
        renameBoundMs = 1_000L,
        startsAfterCommit = true,
    )

    /** All guests are one owner, as in the file. */
    private fun queueAccount(owner: String): AccountKey = AccountKey.parse(owner) ?: AccountKey.Guest(owner)

    /** The file belongs to the slot, not to the profile using it: one fixed marker. */
    private fun queueRef(owner: String, slot: Int) = ProfileRef(queueAccount(owner), slot, Incarnation.Guest)

    /** In a section, for the loaded list. */
    private fun persist() {
        val owner = loadedOwner ?: return
        val slot = loadedSlot ?: return
        persistCount += 1
        val state = _uiState.value
        val payload = StoredPluginsState(
            owner = owner,
            pluginsEnabled = state.pluginsEnabled,
            groupStreamsByRepository = state.groupStreamsByRepository,
            repositories = state.repositories.map { repo ->
                StoredPluginRepository(
                    manifestUrl = repo.manifestUrl,
                    name = repo.name,
                    description = repo.description,
                    version = repo.version,
                    scraperCount = repo.scraperCount,
                    lastUpdated = repo.lastUpdated,
                )
            },
            scrapers = state.scrapers.map { scraper ->
                StoredPluginScraper(
                    id = scraper.id,
                    repositoryUrl = scraper.repositoryUrl,
                    name = scraper.name,
                    description = scraper.description,
                    version = scraper.version,
                    filename = scraper.filename,
                    supportedTypes = scraper.supportedTypes,
                    enabled = scraper.enabled,
                    manifestEnabled = scraper.manifestEnabled,
                    hasSettings = scraper.hasSettings,
                    logo = scraper.logo,
                    contentLanguage = scraper.contentLanguage,
                    formats = scraper.formats,
                    code = scraper.code,
                )            },
        )
        val save = Save(payload, TimeSource.Monotonic.markNow())
        queue.enqueue(PersistRequest(slot, queueAccount(owner), ++lastId, save, queueRef(owner, slot)))
    }

    private fun toUiState(stored: StoredPluginsState?): PluginsUiState {
        return PluginsUiState(
            pluginsEnabled = stored?.pluginsEnabled ?: true,
            groupStreamsByRepository = stored?.groupStreamsByRepository ?: false,
            repositories = stored?.repositories
                ?.map {
                    PluginRepositoryItem(
                        manifestUrl = it.manifestUrl,
                        name = it.name,
                        description = it.description,
                        version = it.version,
                        scraperCount = it.scraperCount,
                        lastUpdated = it.lastUpdated,
                        isRefreshing = false,
                        errorMessage = null,
                    )
                }
                ?: emptyList(),
            scrapers = stored?.scrapers
                ?.map {
                    PluginScraper(
                        id = it.id,
                        repositoryUrl = it.repositoryUrl,
                        name = it.name,
                        description = it.description,
                        version = it.version,
                        filename = it.filename,
                        supportedTypes = it.supportedTypes,
                        enabled = it.enabled,
                        manifestEnabled = it.manifestEnabled,
                        hasSettings = it.hasSettings,
                        logo = it.logo,
                        contentLanguage = it.contentLanguage,
                        formats = it.formats,
                        code = it.code,
                    )
                }
                ?: emptyList(),
        )
    }

    private fun ensureManifestSuffix(url: String): String {
        val path = url.substringBefore("?").trimEnd('/')
        val query = url.substringAfter("?", "")
        val withSuffix = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
        return if (query.isEmpty()) withSuffix else "$withSuffix?$query"
    }

    private fun normalizeManifestUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Enter a repository URL." }

        val normalizedScheme = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            else -> "https://$trimmed"
        }

        val withoutFragment = normalizedScheme.substringBefore("#")
        val query = withoutFragment.substringAfter("?", "")
        val path = withoutFragment.substringBefore("?").trimEnd('/')
        val manifestPath = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
        return if (query.isEmpty()) manifestPath else "$manifestPath?$query"
    }
}
