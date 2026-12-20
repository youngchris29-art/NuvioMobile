package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.tracking.ProviderLabel
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.progressApplyStartTargets
import com.nuvio.app.features.watchstate.resetOwnerJobsForTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

/*
 * Ownership spec O1a, Codex round 1 (ProviderLabel tests): shared pieces of the provider-label suites.
 */

/**
 * Wraps a real progress provider and holds `removeProgress(entries, captured)` on [gate]: the job
 * WatchProgressRepository launches after the outermost unlock calls this, so the test can move the
 * identity between the requesting section (where the label was captured) and the send. Everything
 * else, including `captureLabel` and `snapshotFor`, is the real provider's.
 */
internal class GatedProgressProvider(private val real: TrackingProgressProvider) : TrackingProgressProvider by real {
    val gate = CompletableDeferred<Unit>()

    /** The label each removal job arrived with (the one captured in its requesting section). */
    val entered = Channel<ProviderLabel?>(Channel.UNLIMITED)

    /** One signal per removal job that returned (sent or refused) or threw. */
    val finished = Channel<Unit>(Channel.UNLIMITED)

    override suspend fun removeProgress(entries: Collection<com.nuvio.app.features.watchprogress.WatchProgressEntry>, captured: ProviderLabel?) {
        entered.trySend(captured)
        gate.await()
        try {
            real.removeProgress(entries, captured)
        } finally {
            finished.trySend(Unit)
        }
    }
}

/**
 * The owner in barrier mode over two profile rows (slots 1 and 2, both stamped), loaded for slot 1,
 * with the identity's active slot following [ProfileRepository] (as the Simkl suites run it).
 * A copy of OwnerFixture.enter with that one difference and a second row; it reuses the fixture's
 * loadInApply and file writer.
 */
internal class ProviderOwnerRig {
    val rows: List<NuvioProfile> = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
    private var originalAdapter = WatchProgressRepository.syncAdapter

    /** The slot the identity reports as active; moves only in [loadOwner], not with ProfileRepository. */
    @kotlin.concurrent.Volatile
    var activeSlot: Int = 1
    private val restore = mutableListOf<() -> Unit>()

    private fun stateFor(slot: Int) = ProfileState(
        profiles = rows,
        activeProfile = rows.first { it.profileIndex == slot },
        isLoaded = true,
        hasEverSelectedProfile = true,
        listToken = AccountToken(OwnerFixture.account, 1),
    )

    fun enter(adapter: com.nuvio.app.features.watching.sync.ProgressSyncAdapter = RecordingSyncAdapter()) {
        // O1b isolation (addendum 3, C2), before the first profile select: no owner job of an earlier
        // class still runs, and the requested source is the default (TRAKT); the tests set their own.
        resetOwnerJobsForTest()
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings("ProviderLabelRig")
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        activeSlot = 1
        ProfileRepository.selectProfile(1)
        resetIdentityForTest(slot = 1, serial = 1, activeSlot = { activeSlot })
        resetOwnerJobsForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        WatchedRepository.ownedWatchedQueue.resetForTest()
        OwnerFixture.profiles = stateFor(1)
        WatchStateOwner.profileState = { OwnerFixture.profiles }
        WatchStateOwner.launchReload = { _, _ -> }
        for (slot in 1..2) {
            val ref = ProfileRef.of(OwnerFixture.account, rows.first { it.profileIndex == slot })!!
            OwnerFixture.writeFile(slot, emptyList(), ref.toStoredStamp())
        }
        WatchStateOwner.install(OwnerFixture.realStores) {}
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true
        OwnerFixture.loadInApply(1)
    }

    /**
     * The owner's load of [slot] (the profile apply), nothing else: provider singletons and
     * ProfileRepository are not moved (see [selectProfileRepository]).
     */
    fun loadOwner(slot: Int) {
        activeSlot = slot
        OwnerFixture.profiles = stateFor(slot)
        OwnerFixture.loadInApply(slot)
    }

    /** ProfileRepository's active profile, as the fan-out moves it (Simkl's loads follow it). */
    fun selectProfileRepository(slot: Int) {
        IdentityLocks.withCommit { ProfileRepository.selectProfile(slot) }
    }

    /** Registers [provider] as the progress provider for its id until [exit]. */
    fun register(original: TrackingProgressProvider, replacement: TrackingProgressProvider) {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.registerProgressProvider(replacement)
        restore += { TrackingProviderRegistry.registerProgressProvider(original) }
    }

    /** The coordinator's activation of [source] for the loaded load; returns whether it applied. */
    fun activate(source: WatchProgressSource): Boolean {
        val seq = checkNotNull(WatchStateOwner.loadedSeq()) { "nothing loaded" }
        return WatchProgressRepository.activateSourceFor(seq, source)
    }

    fun exit() {
        try {
            restore.reversed().forEach { it() }
            restore.clear()
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            WatchProgressRepository.syncAdapter = originalAdapter
            OwnerFixture.exit()
            WatchProgressStorage.removeKey(watchProgressPayloadKey(2))
        }
    }
}
