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
        WatchStateOwner.resetForTest()
        // The owner's seq restarts at 0; the process-wide queues must not remember a higher one.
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
            WatchStateOwner.resetForTest()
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
