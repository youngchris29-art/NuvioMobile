package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.WatchProgressCodec
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watching.application.WatchingActions
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * Ownership spec O1a, T11 (the coordinator's ruling of 2026-12-15): the barrier-mode fixture the
 * existing WPR and WPSC suites run under. Barrier mode on, `strictLockOrder` on, the runtime `Open`
 * for [account] at the test slot, and the owner installed over WatchProgressRepository's real store
 * and loaded for the slot's row through the REAL load step, over a stamped file. Test-only.
 */
internal object OwnerFixture {
    val account: AccountKey = AccountKey.Account("user-fixture")

    /** O1b D1: the two real stores, as TvOsProviderInstaller installs them. */
    val realStores: OwnedStores get() = OwnedStores(WatchProgressRepository.ownedProgressStore, WatchedRepository.ownedWatchedStore)

    fun row(slot: Int, id: String = "srv-fixture-$slot"): NuvioProfile =
        NuvioProfile(id = id, profileIndex = slot, name = "P$slot")

    /** The state the owner reads as `ProfileRepository.state` while the fixture is active (tests may replace it). */
    @kotlin.concurrent.Volatile
    var profiles: ProfileState = ProfileState()

    private fun openState(slot: Int): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(1),
    )

    /**
     * Enters barrier mode with [slot] loaded. [file] is what the slot's file holds before the load:
     * by default a file stamped with the row's ref and holding [entries]; pass [stamp] null for an
     * unstamped file, or a different stamp for one of another profile.
     */
    fun enter(
        slot: Int = 1,
        entries: List<WatchProgressEntry> = emptyList(),
        rows: List<NuvioProfile> = listOf(row(slot)),
        stamp: StoredOwnerStamp? = ProfileRef.of(account, rows.first { it.profileIndex == slot })?.toStoredStamp(),
        owedPull: suspend (Long) -> Unit = {},
        watchedPull: (suspend (Long) -> PullJobEnd?)? = null,
    ): ProfileRef {
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        resetOwnerJobsForTest()
        // The process-wide queues start fresh (the owner's seq moved on, so they remember none of it).
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        WatchedRepository.ownedWatchedQueue.resetForTest()
        val active = rows.first { it.profileIndex == slot }
        profiles = ProfileState(
            profiles = rows,
            activeProfile = active,
            isLoaded = true,
            hasEverSelectedProfile = true,
            listToken = AccountToken(account, 1),
        )
        WatchStateOwner.profileState = { profiles }
        WatchStateOwner.launchReload = {}
        val ref = checkNotNull(ProfileRef.of(account, active)) { "fixture row without a server id" }
        writeFile(slot, entries, stamp)

        WatchStateOwner.install(realStores, watchedPull, owedPull)
        // The same list TvOsProviderInstaller registers: Trakt's request-id bump runs at every apply start.
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true
        loadInApply(slot)
        val loaded = WatchStateOwner.loadStateForTest()
        check(loaded is LoadState.Loaded && loaded.ref == ref) { "fixture load did not install $ref: $loaded" }
        return ref
    }

    /**
     * A profile apply of [slot]: phase Applying under the apply lock, the real load step, then Open.
     * [open]: the Open state to apply from and return to (O1b W3: another account's, after a wipe).
     */
    fun loadInApply(slot: Int, transitionId: Long = 1, open: BarrierState = openState(slot)) {
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = transitionId)),
        )
        try {
            // A real apply runs the apply-start hooks in the section that moves the phase (2.6).
            IdentityLocks.withCommit { IdentityRuntime.applyStartHooks.forEach { it() } }
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    /** The slot's file as the load step reads it. */
    fun writeFile(slot: Int, entries: List<WatchProgressEntry>, stamp: StoredOwnerStamp?) {
        val key = watchProgressPayloadKey(slot)
        WatchProgressStorage.removeKey(key)
        if (entries.isEmpty() && stamp == null) return
        WatchProgressStorage.saveKey(
            key,
            WatchProgressCodec.encodePayload(
                entries = entries,
                lastSuccessfulPushEpochMs = 0L,
                deltaCursorEventId = 0L,
                deltaInitialized = false,
                owner = stamp,
            ),
        )
    }

    /** Leaves barrier mode: the owner's clear step (queues closed), then every singleton back to base. */
    fun exit(slot: Int = 1) {
        try {
            if (IdentityGate.barrierMode) WatchStateOwner.clear()
        } finally {
            IdentityGate.barrierMode = false
            try {
                resetOwnerJobsForTest()
            } finally {
                WatchProgressRepository.ownedPersistQueue.resetForTest()
                WatchedRepository.ownedWatchedQueue.resetForTest()
                WatchProgressRepository.nuvioSignedInForTest = null
                WatchProgressRepository.providerAuthenticatedForTest = null
                WatchProgressRepository.resetMetaFetcherForTest()
                WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
                resetIdentityForTest()
            }
        }
    }
}

/** O1b flake isolation (reading 2026-12-18, D5): how long a cancelled job or a busy writer may take to end. */
internal const val OWNER_JOB_JOIN_TIMEOUT_MS: Long = 5_000

/**
 * O1b flake isolation (the reading of 2026-12-18, section D, items 1 to 5), test-only: the owner and
 * the jobs around it back to rest, so nothing an earlier class started is still running (or mid-fetch)
 * when the next one begins.
 *  1. [WatchStateOwner.resetForTest]: nothing loaded, the counters moved on (never repeated);
 *  2. [WatchedRepository.resetJobsForTest]: the account scope (observer, sends) cancelled, the
 *     observer stopped and its binding cleared;
 *  3. the watched queue's writer on WR's owned scope left to go idle, then joined;
 *  4. [WatchingActions.cancelActionsForTest]: the action launches (series reconcile) cancelled;
 *  5. every cancelled job joined within [timeoutMs]; one still running fails loudly with its name.
 * Call it where the owner was reset before (the fixtures' enter and exit, a class's setUp).
 */
internal fun resetOwnerJobsForTest(timeoutMs: Long = OWNER_JOB_JOIN_TIMEOUT_MS) {
    val cancelled = buildList {
        addAll(WatchStateOwner.resetForTest())
        addAll(WatchedRepository.resetJobsForTest())
        addAll(WatchingActions.cancelActionsForTest())
    }
    runBlocking {
        val stuck = cancelled.filter { job -> job.cancel(); withTimeoutOrNull(timeoutMs) { job.join() } == null }
        check(stuck.isEmpty()) { "[O1b reset] cancelled jobs still running after $timeoutMs ms: ${stuck.joinToString { describeJobForTest(it) }}" }
        // D3: the queue's writer ends on its own (a write chains the next in its finally); wait for idle.
        val writer = WatchedRepository.ownedScopeJobForTest
        val start = TimeSource.Monotonic.markNow()
        while (writer.children.any { it.isActive }) {
            if (start.elapsedNow().inWholeMilliseconds > timeoutMs) {
                error("[O1b reset] the watched queue writer is still busy after $timeoutMs ms: ${writer.children.filter { it.isActive }.joinToString { describeJobForTest(it) }.ifEmpty { "-" }}")
            }
            writer.children.filter { it.isActive }.forEach { withTimeoutOrNull(50) { it.join() } }
            delay(1)
        }
    }
}

/** A job's coroutine name (and its active children's, for a scope's job), for the reset's failure message. */
internal fun describeJobForTest(job: Job): String {
    val name = (job as? CoroutineScope)?.coroutineContext?.get(CoroutineName)?.name ?: job.toString()
    val children = job.children.filter { it.isActive }.map(::describeJobForTest).toList()
    return if (children.isEmpty()) name else "$name[${children.joinToString()}]"
}

/**
 * O1b (2026-12-18): waits until the owned watched persist queue has nothing pending or in flight, so a
 * test that reads the watched file (WatchedStorage) after an owner commit, a mutation or a pull apply
 * reads that write. Until O1b the watched persist was synchronous (WatchedRepository.persist saved the
 * file in the call); O1b queues it (W1, W3), so a read at once can see the file from before the write.
 * Call it outside any owner section: the queue's writer reports back through the owner. Fails by [what].
 */
internal fun awaitWatchedPersisted(what: String, timeoutMs: Long = 5_000) {
    val start = kotlin.time.TimeSource.Monotonic.markNow()
    while (true) {
        val work = com.nuvio.app.features.watched.WatchedRepository.ownedWatchedQueue.accountsWithWork()
        if (work.isEmpty()) return
        check(start.elapsedNow().inWholeMilliseconds < timeoutMs) {
            "watched persist still queued after $timeoutMs ms ($what): accounts with work=$work"
        }
    }
}
