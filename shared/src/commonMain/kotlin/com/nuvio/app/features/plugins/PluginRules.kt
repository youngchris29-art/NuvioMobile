package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityPhase

/*
 * The plugin repository's pure decisions (fork-only): no I/O, no coroutines, no locks, no time.
 * The repository calls them inside one section under the commit lock and carries out the result.
 * Whether the identity gate admits a piece of work is decided there and passed in.
 */

/** Whose pull: one sign-in of one account on one effective slot. */
internal data class PluginPullKey(val account: AccountKey, val authSerial: Long, val slot: Int)

/** A running pull, with what has to be unchanged when its answer comes back. */
internal data class PluginPull(
    val id: Long,
    val key: PluginPullKey,
    val listRevision: Long,
    val pushWasPending: Boolean,
)

/** An upload that has not ended. Without the sign-in serial: it also counts after signing in again. */
internal data class PluginPush(val id: Long, val account: AccountKey, val slot: Int)

internal data class PluginPullState(
    /** Moves on every add and remove, never back. */
    val listRevision: Long = 0L,
    val currentPull: PluginPull? = null,
    val pullOwed: PluginPullKey? = null,
    val pendingPushes: List<PluginPush> = emptyList(),
) {
    fun pushPending(key: PluginPullKey): Boolean =
        pendingPushes.any { it.account == key.account && it.slot == key.slot }
}

internal enum class PluginPullEnd {
    /** Not the current pull: nothing happens. */
    Ignored,

    /** The gate refused the stamp, or the pull's key is no longer the live one. */
    Refused,

    /** The list changed during the pull, or an upload was pending at its start or is now. */
    Discarded,

    /** First-pull rule: the server has no list and this TV does. */
    UploadLocal,
    Applied,

    /** Failed or cancelled. */
    Failed,
}

internal data class PluginListUpdate(val state: PluginsUiState, val refresh: List<String>)

internal data class PluginRefreshUpdate(val state: PluginsUiState, val providersChanged: Boolean)

/** May a result be applied, and what does the list look like afterwards? */
internal object PluginResultRule {

    fun mayStartPull(askedProfile: Int, stampSlot: Int, account: AccountKey): Boolean =
        askedProfile == stampSlot && account is AccountKey.Account

    fun addApplies(addId: Long, urlOwner: Long?, listed: Boolean): Boolean = urlOwner == addId && !listed

    fun refreshApplies(installId: Long, listedInstallId: Long?, refreshId: Long, currentRefreshId: Long?): Boolean =
        listedInstallId == installId && currentRefreshId == refreshId

    fun pullEnd(
        pulls: PluginPullState,
        pullId: Long,
        admitted: Boolean,
        liveKey: PluginPullKey?,
        serverEmpty: Boolean,
        localEmpty: Boolean,
        pulledFromServer: Boolean,
    ): PluginPullEnd {
        val pull = pulls.currentPull?.takeIf { it.id == pullId } ?: return PluginPullEnd.Ignored
        return when {
            !admitted || pull.key != liveKey -> PluginPullEnd.Refused
            pull.listRevision != pulls.listRevision || pull.pushWasPending || pulls.pushPending(pull.key) ->
                PluginPullEnd.Discarded
            serverEmpty && !localEmpty && !pulledFromServer -> PluginPullEnd.UploadLocal
            else -> PluginPullEnd.Applied
        }
    }

    fun isDue(repository: PluginRepositoryItem, scrapers: List<PluginScraper>, nowEpochMs: Long): Boolean =
        isPluginRepositoryRefreshDue(repository.lastUpdated, nowEpochMs) ||
            scrapers.count { it.repositoryUrl == repository.manifestUrl } < repository.scraperCount

    /**
     * An accepted pull. [serverUrls] are complete manifest addresses in the server's order;
     * [refreshing] holds the addresses whose current installation has a refresh running.
     */
    fun pulled(live: PluginsUiState, serverUrls: List<String>, refreshing: Set<String>, nowEpochMs: Long): PluginListUpdate {
        val urls = serverUrls.distinct()
        val listed = live.repositories.associateBy { it.manifestUrl }
        val refresh = mutableListOf<String>()
        val repositories = urls.map { url ->
            val existing = listed[url]
            when {
                existing == null -> {
                    refresh += url
                    PluginRepositoryItem(url, name = url.substringBefore("?").substringAfterLast('/'), isRefreshing = true)
                }
                url in refreshing -> existing
                isDue(existing, live.scrapers, nowEpochMs) -> {
                    refresh += url
                    existing.copy(isRefreshing = true, errorMessage = null)
                }
                else -> existing.copy(isRefreshing = false)
            }
        }
        val scrapers = live.scrapers.filter { it.repositoryUrl in urls }
        return PluginListUpdate(live.copy(repositories = repositories, scrapers = scrapers), refresh)
    }

    fun added(live: PluginsUiState, repository: PluginRepositoryItem, downloaded: List<PluginScraper>): PluginsUiState =
        live.copy(
            repositories = live.repositories + repository,
            scrapers = replaceProviders(live.scrapers, repository.manifestUrl, downloaded),
        )

    fun refreshed(live: PluginsUiState, repository: PluginRepositoryItem, downloaded: List<PluginScraper>): PluginRefreshUpdate {
        val url = repository.manifestUrl
        val scrapers = replaceProviders(live.scrapers, url, downloaded)
        return PluginRefreshUpdate(
            state = live.copy(
                repositories = live.repositories.map { if (it.manifestUrl == url) repository else it },
                scrapers = scrapers,
            ),
            providersChanged = scrapers.filter { it.repositoryUrl == url } != live.scrapers.filter { it.repositoryUrl == url },
        )
    }

    /** The new providers go to the end. Switches come from the live list; one shipped as disabled stays off. */
    private fun replaceProviders(live: List<PluginScraper>, url: String, downloaded: List<PluginScraper>): List<PluginScraper> {
        val liveById = live.associateBy { it.id }
        return live.filterNot { it.repositoryUrl == url } + downloaded.map { new ->
            new.copy(enabled = new.manifestEnabled && (liveById[new.id]?.enabled ?: true))
        }
    }
}

/** What is live in the section that decides. [newId] is used only if a pull starts. */
internal data class PluginPullNow(val key: PluginPullKey?, val gateOpen: Boolean, val newId: Long)

/** [started] is the pull the caller has to run; it is already the current one in [pulls]. */
internal data class PluginPullStep(val pulls: PluginPullState, val started: PluginPull? = null)

/** Which pull counts, which one is owed, and when one starts. */
internal object PluginPullClaim {

    /** An add or remove, and the upload it needs. */
    fun edited(pulls: PluginPullState, push: PluginPush): PluginPullState =
        pulls.copy(listRevision = pulls.listRevision + 1, pendingPushes = pulls.pendingPushes + push)

    /** A pull for the live key should start: it does, or it is owed while the gate is not open. */
    fun wanted(pulls: PluginPullState, now: PluginPullNow): PluginPullStep {
        val key = now.key?.takeIf { it.account is AccountKey.Account } ?: return PluginPullStep(pulls)
        if (!now.gateOpen) return PluginPullStep(pulls.copy(pullOwed = key))
        val pull = PluginPull(now.newId, key, pulls.listRevision, pulls.pushPending(key))
        return PluginPullStep(pulls.copy(currentPull = pull, pullOwed = null), pull)
    }

    /** [push] is the upload the first-pull rule decided on; only [PluginPullEnd.UploadLocal] has one. */
    fun pullEnded(
        pulls: PluginPullState,
        pullId: Long,
        end: PluginPullEnd,
        now: PluginPullNow,
        push: PluginPush? = null,
    ): PluginPullStep {
        val pull = pulls.currentPull
        if (pull == null || pull.id != pullId || end == PluginPullEnd.Ignored) return PluginPullStep(pulls)
        val released = pulls.copy(currentPull = null)
        return when (end) {
            PluginPullEnd.Refused ->
                PluginPullStep(if (pull.key == now.key) released.copy(pullOwed = pull.key) else released)
            PluginPullEnd.Discarded -> when {
                released.pushPending(pull.key) -> PluginPullStep(released.copy(pullOwed = pull.key))
                pull.key == now.key -> wanted(released, now)
                else -> PluginPullStep(released)
            }
            PluginPullEnd.UploadLocal ->
                PluginPullStep(released.copy(pendingPushes = released.pendingPushes + listOfNotNull(push)))
            else -> PluginPullStep(released)
        }
    }

    /** Whatever the outcome: the id goes, then the live key's debt is looked at. */
    fun pushEnded(pulls: PluginPullState, pushId: Long, now: PluginPullNow): PluginPullStep =
        payDebt(pulls.copy(pendingPushes = pulls.pendingPushes.filterNot { it.id == pushId }), now)

    /** Also run by every loading read and edit. A pull or a debt of another key counts as none. */
    fun payDebt(pulls: PluginPullState, now: PluginPullNow): PluginPullStep {
        val key = now.key
        val due = key != null && pulls.pullOwed == key && pulls.currentPull?.key != key && !pulls.pushPending(key)
        return if (due) wanted(pulls, now) else PluginPullStep(pulls)
    }
}

internal enum class PluginReset { OtherSlot, SameSlot, SharingChanged, Wipe }

/** What survives a reset. Whatever is not named here is cleared. */
internal object PluginResetRule {

    /** A switch, also to the profile that is already open. [loadedSlot] is null after a wipe and before the first load. */
    fun forSwitch(slot: Int, loadedSlot: Int?): PluginReset =
        if (slot == loadedSlot) PluginReset.SameSlot else PluginReset.OtherSlot

    fun sharingChanged(slot: Int, loadedSlot: Int?): Boolean = loadedSlot != null && loadedSlot != slot

    fun loadedSlotAfter(reset: PluginReset, slot: Int): Int? = if (reset == PluginReset.Wipe) null else slot

    fun keepsPulledFromServer(reset: PluginReset): Boolean = reset == PluginReset.SameSlot

    /** A debt is always younger than the current pull, because a pull that starts clears it. */
    fun pullsAfter(reset: PluginReset, pulls: PluginPullState): PluginPullState = pulls.copy(
        currentPull = null,
        pullOwed = if (reset == PluginReset.SameSlot) pulls.pullOwed ?: pulls.currentPull?.key else null,
    )
}

internal enum class PluginRead { Copy, Load, Empty }

internal enum class PluginFileUse { Use, UseAndName, Ignore }

/** Who may see which list. */
internal object PluginReadRule {

    /** [activeSlot], [rowId] and [usesPrimary] are the active profile's row; a row without an id never shares. */
    fun effectiveSlot(slot: Int, activeSlot: Int?, rowId: String?, usesPrimary: Boolean): Int =
        if (activeSlot == slot && !rowId.isNullOrBlank() && usesPrimary) 1 else slot

    /**
     * The list that is live now. While the gate admits nothing, the row can be ahead of its [slot] (a switch being applied,
     * one that failed): [loadedSlot] is the old list until the plugin step, then the new one. [byRow]: [effectiveSlot].
     */
    fun liveSlot(phase: IdentityPhase, slot: Int, activeSlot: Int?, byRow: Int, loadedSlot: Int?): Int =
        if (phase !is IdentityPhase.Open && phase !is IdentityPhase.Draining && activeSlot != slot) loadedSlot ?: byRow else byRow

    /** All guests share one owner, because every guest start makes a new id. Nobody signed in: null. */
    fun fileOwner(account: AccountKey): String? = when (account) {
        is AccountKey.Account -> account.storageKey()
        is AccountKey.Guest -> "guest"
        AccountKey.None -> null
    }

    /** A file from before owners were written names none. */
    fun fileUse(named: String?, owner: String): PluginFileUse = when (named) {
        owner -> PluginFileUse.Use
        null -> PluginFileUse.UseAndName
        else -> PluginFileUse.Ignore
    }

    /** [loading] is false for the search store's recheck, which only copies. */
    fun read(
        phase: IdentityPhase,
        loading: Boolean,
        owner: String?,
        slot: Int,
        loadedOwner: String?,
        loadedSlot: Int?,
    ): PluginRead {
        if (owner == null || (phase !is IdentityPhase.Open && phase !is IdentityPhase.Draining)) return PluginRead.Empty
        return when {
            loadedOwner == owner && loadedSlot == slot -> PluginRead.Copy
            loading && phase is IdentityPhase.Open -> PluginRead.Load
            else -> PluginRead.Empty
        }
    }
}
