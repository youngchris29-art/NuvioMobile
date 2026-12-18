package com.nuvio.app.features.watchstate

import co.touchlab.kermit.Logger
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.RejectReason
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.features.profiles.DisplayedProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watchprogress.QuarantineCopy
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchstate.rules.AdmissionChange
import com.nuvio.app.features.watchstate.rules.AdmissionReason
import com.nuvio.app.features.watchstate.rules.AdmissionVerdict
import com.nuvio.app.features.watchstate.rules.AdmissionView
import com.nuvio.app.features.watchstate.rules.DrainTrigger
import com.nuvio.app.features.watchstate.rules.ApplyContext
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.HoldExit
import com.nuvio.app.features.watchstate.rules.HoldExitAction
import com.nuvio.app.features.watchstate.rules.InstallView
import com.nuvio.app.features.watchstate.rules.ListChange
import com.nuvio.app.features.watchstate.rules.ListChangeDecision
import com.nuvio.app.features.watchstate.rules.LoadDecision
import com.nuvio.app.features.watchstate.rules.LoadOutcome
import com.nuvio.app.features.watchstate.rules.LoadReservation
import com.nuvio.app.features.watchstate.rules.OwedEvent
import com.nuvio.app.features.watchstate.rules.OwedPublications
import com.nuvio.app.features.watchstate.rules.OwnerAdmission
import com.nuvio.app.features.watchstate.rules.Publication
import com.nuvio.app.features.watchstate.rules.PullApplyDecision
import com.nuvio.app.features.watchstate.rules.PullApplyOutcome
import com.nuvio.app.features.watchstate.rules.PullApplyView
import com.nuvio.app.features.watchstate.rules.PullDropReason
import com.nuvio.app.features.watchstate.rules.PullTicketFacts
import com.nuvio.app.features.watchstate.rules.Reservation
import com.nuvio.app.features.watchstate.rules.ReservationOutcome
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/*
 * Ownership spec (docs/batch-open-reports-spec-ownership.md, revision 7), O1a: the one owner of the
 * progress store; O1b (D1) adds the watched store, loaded and cleared with it. In barrier mode
 * (tvOS) every change to the owned state happens in an owner section (commit lock, admitted by
 * OwnerAdmission in the same section), or in the load or clear step's install section (2.1).
 * Network work never runs inside a section; a pull applies in a second section bound to the load
 * it was read for (2.6). composeApp never sets barrier mode: every entry runs its block at once,
 * unlocked (OW16).
 *
 * Lock order (2.11): apply → commit → (outbox, O1c) → TPR.publishLock → persist-queue locks →
 * store-internal locks. Nothing under the commit lock waits.
 */

/** The outcome of an owner section (2.4, 2.7). */
sealed interface SectionResult<out T> {
    data class Done<T>(val value: T) : SectionResult<T>

    /** OwnerAdmission deferred it (a deferrable final; O1a has none). */
    data class Deferred(val reason: AdmissionReason) : SectionResult<Nothing>

    /** OwnerAdmission refused it (another profile, a stale load, nothing loaded). */
    data class Refused(val reason: AdmissionReason) : SectionResult<Nothing>

    /** CommitDecision refused it: a transition is applying, a window is open, recovery holds. */
    data class PhaseRejected(val reason: RejectReason) : SectionResult<Nothing>
}

object WatchStateOwner {
    private val log = Logger.withTag("WatchState")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("WatchStateOwner"))

    // ---- Owned state: read and written only under the commit lock in barrier mode (2.2).
    private var load: LoadState = LoadState.Unloaded(0)
    private var lastPulledSeq: Long = -1
    private var sourceGeneration: Long = 0
    private var reloadRequestedFor: Pair<Int, Incarnation?>? = null

    private val _view = MutableStateFlow(WatchView.empty(seq = 0, baseMode = true))

    /** The one publication of rows (2.15); screens read it only through [WatchView.progressRows]. */
    val view: StateFlow<WatchView> = _view.asStateFlow()

    private val _installedSeq = MutableStateFlow(0L)

    /** The seq of the last installed load (0 before the first): the source coordinator's trigger (W-12, 2.6). */
    val installedSeq: StateFlow<Long> = _installedSeq.asStateFlow()

    // ---- Wiring (set by the tvOS installer; tests replace them).
    internal var stores: OwnedStores? = null
    internal var profileState: () -> ProfileState = { ProfileRepository.state.value }
    internal var launchReload: (SelectRequest) -> Unit = { request -> scope.launch { IdentityBarrier.selectProfile(request) } }

    /** Run by the apply-start hook under the commit lock (TPR's request-id bump, 2.6.2); nonblocking. */
    internal var applyStartTargets: List<() -> Unit> = emptyList()

    @OptIn(ExperimentalTime::class)
    internal var nowEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }

    @Volatile
    private var owedPullRunner: (suspend (Long) -> Unit)? = null
    private val owedPullLock = SynchronizedObject()
    private var owedPullJob: Pair<Long, Job>? = null

    // ---- O1s K1: refused publications, read and written only under the commit lock.
    private var owed: Set<Publication> = emptySet()
    private val publishers = mutableMapOf<Publication, () -> Unit>()
    private var draining = false
    private var driverJob: Job? = null

    /** Tests: runs inside the load step between the read and the install section (T16, T26). */
    internal var beforeInstallForTest: () -> Unit = {}

    /**
     * tvOS, once, where the barrier router is installed: registers the apply-start hook and the
     * list-publication hook, and starts the owed-pull driver (2.6). [owedPull] runs one pull bound
     * to the given load seq. O1b D1: both stores from the first install on; there is no one-store path.
     */
    internal fun install(stores: OwnedStores, owedPull: suspend (Long) -> Unit) {
        this.stores = stores
        owedPullRunner = owedPull
        IdentityRuntime.applyStartHooks = IdentityRuntime.applyStartHooks + ::onApplyStartLocked
        IdentityLocks.withCommit { _view.value = WatchView.empty(load.seq, baseMode = false) }
        driverJob?.cancel()
        driverJob = scope.launch {
            launch {
                ProfileRepository.state.map { it.activeRowRevision }.distinctUntilChanged()
                    .collect { drainOwed(DrainTrigger.ActiveRowChanged) }
            }
            IdentityGate.state.collect { state ->
                if (state.phase is IdentityPhase.Open) {
                    runOwedPullIfNeeded()
                    drainOwed(DrainTrigger.OpenReturned)
                }
            }
        }
    }

    // ===================================================================================== sections

    /**
     * One owner section (2.4): CommitDecision, then OwnerAdmission on [binding], its state change,
     * and [block] on Admit, all under one commit lock hold. Base mode: [block] at once, unlocked.
     */
    fun <T> section(
        binding: Binding,
        site: String,
        deferrable: Boolean = false,
        kind: CommitKind = CommitKind.LocalWrite,
        block: (OwnerTxn) -> T,
    ): SectionResult<T> {
        if (!IdentityGate.barrierMode) return baseSection(block)
        val result = IdentityGate.ownerSection(kind, site) { token -> admitLocked(binding, deferrable, token, site, block) }
        return when (result) {
            is CommitResult.Committed -> result.value
            is CommitResult.Rejected -> SectionResult.PhaseRejected(result.reason)
        }.also { if (it !is SectionResult.Done) log.i { "[WatchState] section $site: $it" } else drainOwed(DrainTrigger.SectionAdmitted) }
    }

    /**
     * A synchronous caller's section (2.7): capture and run in one nested call, that is, bound to
     * `Profile(ref)` with `ref` the load read in the same commit lock hold. Base mode: at once.
     */
    fun <T> sectionCurrent(
        site: String,
        kind: CommitKind = CommitKind.LocalWrite,
        block: (OwnerTxn) -> T,
    ): SectionResult<T> = currentSection(site, kind, block).also {
        if (it is SectionResult.Done && IdentityGate.barrierMode) drainOwed(DrainTrigger.SectionAdmitted)
    }

    /**
     * O1s K1: a collector's [publication] in a `sectionCurrent`; refused, it is owed, in the same
     * commit lock hold as the decision, and drained by the trigger its outcome meets.
     */
    fun sectionCurrentOrOwe(site: String, publication: Publication, publish: () -> Unit): SectionResult<Unit> {
        val result = IdentityLocks.withCommit {
            publishers[publication] = publish
            currentSection(site, CommitKind.LocalWrite) { publish() }.also { recordLocked(publication, it) }
        }
        if (result is SectionResult.Done) drainOwed(DrainTrigger.SectionAdmitted)
        return result
    }

    private fun recordLocked(publication: Publication, result: SectionResult<*>) {
        val event = if (result is SectionResult.Done) OwedEvent.Done(publication) else OwedEvent.Refused(publication)
        if (event is OwedEvent.Refused && publication !in owed) {
            log.i { "[WatchState] owed $publication reason=$result triggers=${OwedPublications.trigger(result)}" }
        }
        owed = OwedPublications.next(owed, event).next
    }

    /** K1's drain, in its own commit lock hold: each owed publication through the same admission. */
    private fun drainOwed(trigger: DrainTrigger) = IdentityLocks.withCommit {
        if (draining || owed.isEmpty()) return@withCommit
        draining = true
        try {
            for (publication in OwedPublications.next(owed, OwedEvent.Trigger(trigger)).drain) {
                val publish = publishers[publication] ?: continue
                val result = currentSection("owed$publication", CommitKind.LocalWrite) { publish() }
                recordLocked(publication, result)
                if (result is SectionResult.Done) log.i { "[WatchState] owed drained $publication by=$trigger" }
            }
        } finally {
            draining = false
        }
    }

    private fun <T> currentSection(site: String, kind: CommitKind, block: (OwnerTxn) -> T): SectionResult<T> {
        if (!IdentityGate.barrierMode) return baseSection(block)
        val result = IdentityGate.ownerSection(kind, site) { token ->
            val binding = (load as? LoadState.Loaded)?.let { Binding.Profile(it.ref) } ?: Binding.Load(load.seq)
            admitLocked(binding, deferrable = false, token, site, block)
        }
        return when (result) {
            is CommitResult.Committed -> result.value
            is CommitResult.Rejected -> SectionResult.PhaseRejected(result.reason)
        }.also { if (it !is SectionResult.Done) log.i { "[WatchState] section $site: $it" } }
    }

    /** Inside a section (commit lock held): the admitted load as a transaction, or null when nothing is loaded. */
    fun loadedTxnLocked(): OwnerTxn? = (load as? LoadState.Loaded)?.let { OwnerTxn(it.ref, it.seq) }

    /** The load as it is now (one commit lock hold): what a store's refused operation logs (O1b D3). */
    fun loadState(): LoadState = IdentityLocks.withCommit { load }

    /** The loaded seq, or null when nothing is loaded (one commit lock hold; a value to bind a later section to). */
    fun loadedSeq(): Long? = IdentityLocks.withCommit { (load as? LoadState.Loaded)?.seq }

    private fun <T> baseSection(block: (OwnerTxn) -> T): SectionResult<T> {
        val txn = OwnerTxn(null, 0)
        val value = IdentityLocks.inOwnerSection { block(txn) }
        txn.runBaseQueue()
        return SectionResult.Done(value)
    }

    private fun <T> admitLocked(
        binding: Binding,
        deferrable: Boolean,
        token: IdentityToken,
        site: String,
        block: (OwnerTxn) -> T,
    ): SectionResult<T> {
        val active = profileState().activeProfile?.let { ListedRow.of(token.scope.account, it) }
        val outcome = OwnerAdmission.decide(binding, deferrable, load, AdmissionView(token.scope, active))
        when (outcome.change) {
            AdmissionChange.None -> Unit
            AdmissionChange.MarkReplaced -> markReplacedLocked("admission $site")
            AdmissionChange.RequestReload -> requestReloadLocked(token.scope.slot, "settled elsewhere ($site)", defect = true)
        }
        return when (val verdict = outcome.verdict) {
            AdmissionVerdict.Admit -> {
                val loaded = load as LoadState.Loaded
                SectionResult.Done(block(OwnerTxn(loaded.ref, loaded.seq)))
            }
            is AdmissionVerdict.Defer -> SectionResult.Deferred(verdict.reason)
            is AdmissionVerdict.Refuse -> SectionResult.Refused(verdict.reason)
        }
    }

    /**
     * 2.3: a read-only section; the loaded ref if its profile is current, else null. User actions
     * and (O2) player sessions capture before their first suspension. Base mode: null.
     */
    fun capture(): ProfileRef? {
        if (!IdentityGate.barrierMode) return null
        val result = IdentityGate.ownerSection(CommitKind.LocalWrite, "capture") { token ->
            val loaded = load as? LoadState.Loaded ?: return@ownerSection null
            when (admitLocked(Binding.Profile(loaded.ref), deferrable = false, token, "capture") { it.ref }) {
                is SectionResult.Done -> loaded.ref
                else -> null
            }
        }
        return (result as? CommitResult.Committed)?.value
    }

    /**
     * A pull's ticket section (2.6 Pulls step 1): `Load(load.seq)` admitted, as `Start` (refused
     * while draining, R7). Returns the seq, ref and source generation to bind the pull to.
     */
    fun pullTicket(site: String): LoadTicket? = when (
        val result = section(Binding.Load(currentSeqForTicket()), site, kind = CommitKind.Start) { txn ->
            LoadTicket(txn.seq, txn.ref, sourceGeneration)
        }
    ) {
        is SectionResult.Done -> result.value
        else -> null
    }

    /** The seq a ticket binds to: the loaded seq (read once; the ticket section re-decides on it). */
    private fun currentSeqForTicket(): Long =
        if (!IdentityGate.barrierMode) 0 else IdentityLocks.withCommit { load.seq }

    // ======================================================= state the store's sections read/write

    /** Inside a section: the source generation (2.2; bumped by every activation and install). */
    fun sourceGenerationLocked(): Long = sourceGeneration

    /** Inside a section: a source activation (W-12) bumps the generation, so earlier pull tickets drop. */
    fun bumpSourceGenerationLocked(site: String) {
        OwnerGuard.check(site)
        sourceGeneration += 1
    }

    /** Inside a pull's apply section (2.6 step 3): the loaded load (the one the pull was bound to) is pulled. */
    fun markPulledLocked() {
        if (!IdentityGate.barrierMode) return
        OwnerGuard.check("markPulled")
        (load as? LoadState.Loaded)?.let { lastPulledSeq = it.seq }
    }

    /**
     * A pull's apply section (2.6 step 3): `OwnerAdmission` on `Load(ticket.seq)` and
     * `PullApplyDecision`, then [block] on `Apply`. [cursor] is the delta cursor the fetched page
     * started from (null for a snapshot or a provider refresh); when the stored cursor no longer
     * equals it, the page is dropped and the pull stays owed. Returns null when dropped.
     */
    fun <T> pullApply(
        ticket: LoadTicket,
        cursor: Long?,
        storedCursor: () -> Long,
        site: String,
        block: (OwnerTxn) -> T,
    ): T? {
        val result = section(Binding.Load(ticket.seq), site) { txn ->
            val facts = PullTicketFacts(ticket.seq, ticket.sourceGeneration, cursor ?: 0L, providerLabel = null)
            val view = PullApplyView(AdmissionVerdict.Admit, sourceGeneration, providerLabel = null, storedCursor = if (cursor == null) 0L else storedCursor())
            when (val outcome = PullApplyDecision.decide(facts, view)) {
                is PullApplyOutcome.Drop -> {
                    log.i { "[WatchState] pull dropped (${outcome.reason}) site=$site seq=${ticket.seq}" }
                    PullApplied.Dropped
                }
                // Backstop: unreachable through WatchProgressRepository today, because every writer of
                // the stored delta cursor runs under nuvioPullMutex, so no write lands while a page is
                // held. Pinned by `a forced snapshot started while a delta page is held waits for the
                // page` (WatchProgressBarrierSweepTest); the rule itself by PullApplyDecisionTest.
                is PullApplyOutcome.Apply -> if (cursor != null && !outcome.advanceCursor) {
                    log.i { "[WatchState] pull page dropped: the cursor moved site=$site seq=${ticket.seq} (pull owed again)" }
                    PullApplied.Dropped
                } else {
                    PullApplied.Done(block(txn))
                }
            }
        }
        return when (result) {
            is SectionResult.Done -> (result.value as? PullApplied.Done<T>)?.value
            else -> {
                log.i { "[WatchState] pull dropped (${PullDropReason.StaleLoad}) site=$site seq=${ticket.seq}: $result" }
                null
            }
        }
    }

    private sealed interface PullApplied<out T> {
        data class Done<T>(val value: T) : PullApplied<T>
        data object Dropped : PullApplied<Nothing>
    }

    /** Suspends until the identity phase is `Open` (observers start on the next return to `Open`, 2.6). */
    suspend fun awaitOpen() {
        IdentityGate.state.first { it.phase is IdentityPhase.Open }
    }

    /**
     * SM's profile pulls (w4p #14): in barrier mode a refresh of [store] that did not run is not a
     * failure when the owner will run it, that is when the phase is not `Open` (the driver runs it
     * on the return) or the load still owes its pull. Watched pulls are not ticketed until O1b W4,
     * so a watched refresh must still succeed: never covered here.
     */
    fun pullCovered(store: OwnedStoreId): Boolean {
        if (!IdentityGate.barrierMode || store == OwnedStoreId.Watched) return false
        return IdentityLocks.withCommit {
            val current = load
            IdentityRuntime.snapshot().phase !is IdentityPhase.Open ||
                current !is LoadState.Loaded ||
                lastPulledSeq != current.seq
        }
    }

    /** Whether the current load still owes its pull (tests and the driver). */
    fun isPullOwed(): Boolean = IdentityLocks.withCommit { load is LoadState.Loaded && lastPulledSeq != load.seq }

    /**
     * Inside a section (or base mode, from the store's publish): the progress rows changed. Barrier
     * mode: published under the section's ref and seq (2.15). Base mode: the view mirrors with a null ref.
     */
    fun publishProgress(txn: OwnerTxn?, progress: WatchProgressUiState) = publishPart(txn, "publishProgress") { it.copy(progress = progress) }

    /** O1b D8: the watched part, as [publishProgress]; the other part is kept when it belongs to the same ref and seq. */
    fun publishWatched(txn: OwnerTxn?, watched: WatchedUiState) = publishPart(txn, "publishWatched") { it.copy(watched = watched) }

    private fun publishPart(txn: OwnerTxn?, site: String, part: (WatchView) -> WatchView) {
        if (!IdentityGate.barrierMode) {
            // Unlocked in base mode: a compare-and-set, so a progress and a watched mirror never drop each other's part.
            _view.update { part(it.copy(ref = null, seq = 0, baseMode = true)) }
            return
        }
        OwnerGuard.check(site)
        val t = txn ?: (load as? LoadState.Loaded)?.let { OwnerTxn(it.ref, it.seq) }
        if (t?.ref == null) return
        val current = _view.value
        val same = current.ref == t.ref && current.seq == t.seq && !current.baseMode
        _view.value = part(if (same) current else WatchView.empty(t.seq, baseMode = false).copy(ref = t.ref))
    }

    /**
     * A display read through the accessor (2.15): [read] runs under the commit lock only when the
     * published view names [displayed]; otherwise [empty]. Base mode: [read] at once.
     */
    fun <T> readFor(displayed: DisplayedProfile?, empty: T, read: () -> T): T {
        if (!IdentityGate.barrierMode) return read()
        return IdentityLocks.withCommit { if (_view.value.shows(displayed)) read() else empty }
    }

    /** The profile the active screens display: the active row of one value of the profile state. */
    fun displayedActive(state: ProfileState = profileState()): DisplayedProfile? =
        state.activeProfile?.let { state.displayedRow(it.profileIndex) }

    // ====================================================================================== load step

    /** One store's read in the load step: what it found and what LoadDecision made of it. */
    private class StoreRead<U>(val store: OwnedStore<U>, val read: SlotRead, val outcome: LoadOutcome) {
        fun stage(ref: ProfileRef): StagedLoad<U> = store.stage(ref, read, outcome)
    }

    private fun <U> readStore(store: OwnedStore<U>, ref: ProfileRef, underRecovery: Boolean): StoreRead<U> {
        store.sweepQuarantine(nowEpochMs())
        val read = store.readSlot(ref.slot)
        return StoreRead(store, read, LoadDecision.decide(read.found, ref, underRecovery))
    }

    /**
     * 2.6 load step, from the fan-out's `watchProgress` step: under the apply lock, phase Applying
     * (a profile apply) or Closed (an account window). O1b D1: reserve once, read and decide both
     * stores, quarantine in two phases across both, stage both, install both in one section; an
     * exception in either store's read or stage installs `Unloaded(seq + 1)` for both and is
     * rethrown (the step is must-succeed).
     */
    fun load() {
        val stores = stores ?: error("[WatchState] load before install")
        val reservation = IdentityLocks.withCommit { IdentityLocks.inOwnerSection { reserveLocked(stores) } } ?: return
        val ref = reservation.ref
        var installed = false
        try {
            val underRecovery = IdentityRuntime.snapshot().hookRecovery
            val progress = readStore(stores.progress, ref, underRecovery)
            val watched = readStore(stores.watched, ref, underRecovery)
            val recovery = progress.outcome == LoadOutcome.Hold || watched.outcome == LoadOutcome.Hold
            // Spec r8, 2.10, D1: a quarantine that left a live file (a copy failed, or a file changed) holds the slot like R-REC.
            val leftLive = !recovery && !quarantineAcross(ref, listOf(progress, watched))
            if (recovery || leftLive) {
                log.i {
                    if (leftLive) "[WatchState] held: the quarantine left a live file in place slot=${ref.slot} (copy failed or the file changed)"
                    else "[WatchState] held under recovery (R-REC) slot=${ref.slot}: a live file is another owner's, left in place"
                }
                val cause = if (leftLive) HoldCause.QuarantineLeftLive else HoldCause.Recovery
                IdentityLocks.withCommit {
                    IdentityLocks.inOwnerSection { if (load.seq < reservation.seq) holdLocked(stores, ref, reservation.seq, cause) }
                }
                installed = true
                return
            }
            for (read in listOf(progress, watched)) {
                if (read.outcome == LoadOutcome.Adopt) log.i { "[WatchState] adopt unstamped ${read.store.name} file slot=${ref.slot} for $ref" }
            }
            val stagedProgress = progress.stage(ref)
            val stagedWatched = watched.stage(ref)
            beforeInstallForTest()
            IdentityLocks.withCommit { IdentityLocks.inOwnerSection { installLocked(stores, reservation, stagedProgress, stagedWatched) } }
            installed = true
        } finally {
            if (!installed) {
                IdentityLocks.withCommit {
                    IdentityLocks.inOwnerSection { if (load.seq < reservation.seq) setNotLoadedLocked(stores, LoadState.Unloaded(reservation.seq)) }
                }
            }
        }
    }

    /**
     * D1 steps 3 and 4, outside every lock: phase A (copy and confirm) for every L1/L3 store, then
     * phase B (re-read and remove) only when every copy is confirmed. The first failure removes
     * nothing more; false holds the slot as one episode.
     */
    private fun quarantineAcross(ref: ProfileRef, reads: List<StoreRead<*>>): Boolean {
        val copies = mutableListOf<Pair<OwnedStore<*>, QuarantineCopy>>()
        for (read in reads) {
            if (read.outcome != LoadOutcome.Quarantine) continue
            copies += read.store to (read.store.copyAndConfirm(ref, (read.read.found as FileFound.Stamped).stamp, read.read) ?: return false)
        }
        return copies.all { (store, copy) -> store.removeIfUnchanged(copy) }
    }

    /** Spec r8 (Codex r8 P2): installs the load step's Held and takes HoldExit's one retry per episode (one per slot, D1). */
    private fun holdLocked(stores: OwnedStores, ref: ProfileRef, seq: Long, cause: HoldCause) {
        val prev = load
        val used = if (prev is LoadState.Held && prev.cause == cause && prev.account == ref.account && prev.slot == ref.slot) prev.retries + 1 else 0
        setNotLoadedLocked(stores, LoadState.Held(ref.account, ref.slot, seq, cause, used))
        when (HoldExit.decide(cause, used)) {
            HoldExitAction.Stay -> Unit
            HoldExitAction.Retry -> {
                reloadRequestedFor = null
                requestReloadLocked(ref.slot, "the quarantine left the live file: one retry")
            }
            HoldExitAction.Exhausted -> {
                reloadRequestedFor = null
                log.e { "[WatchState] slot ${ref.slot} stays held: the quarantine retry is spent; saves are refused until a select, list event or launch" }
            }
        }
    }

    private fun reserveLocked(stores: OwnedStores): Reservation? {
        val phase = IdentityRuntime.snapshot().phase
        if (IdentityLocks.applyDepth == 0 || (phase !is IdentityPhase.Applying && phase !is IdentityPhase.Closed)) {
            val message = "[WatchState] load outside an apply (phase=$phase applyDepth=${IdentityLocks.applyDepth})"
            log.e { message }
            if (IdentityLocks.strictLockOrder) error(message)
            return null
        }
        val snapshot = IdentityRuntime.snapshot()
        val state = profileState()
        val context = ApplyContext(phase, snapshot.workAccount, IdentityRuntime.authSerial(), IdentityRuntime.activeSlot(), state.listToken?.account)
        val seq = load.seq + 1
        if (context.account == AccountKey.None) {
            // N1 (spec r8): no load runs under no account; nothing is read, adopted or quarantined.
            val message = "[WatchState] load under no account refused (N1) slot=${context.slot}"
            log.e { message }
            setNotLoadedLocked(stores, LoadState.Unloaded(seq))
            if (IdentityLocks.strictLockOrder) error(message)
            return null
        }
        if (LoadReservation.listOfOtherAccount(context.listAccount, context.account)) {
            log.w { "[WatchState] load refused (ListOfOtherAccount): the profile list of slot ${context.slot} belongs to another account" }
            setNotLoadedLocked(stores, LoadState.Unloaded(seq))
            return null
        }
        val row = state.profiles.firstOrNull { it.profileIndex == context.slot }
        if (row == null) {
            log.i { "[WatchState] load: slot ${context.slot} not listed, nothing loaded" }
            setNotLoadedLocked(stores, LoadState.Unloaded(seq))
            return null
        }
        val ref = ProfileRef.of(context.account, row)
        if (ref == null) {
            // 2.10, AM: a signed-in row with no server id never loads.
            log.i { "[WatchState] load: slot ${context.slot} has no server id, held" }
            setNotLoadedLocked(stores, LoadState.Held(context.account, context.slot, seq))
            return null
        }
        return Reservation(context, ref, seq)
    }

    private fun installLocked(
        stores: OwnedStores,
        reservation: Reservation,
        stagedProgress: StagedLoad<WatchProgressUiState>,
        stagedWatched: StagedLoad<WatchedUiState>,
    ) {
        val snapshot = IdentityRuntime.snapshot()
        val slot = reservation.context.slot
        val state = profileState()
        val row = state.profiles.firstOrNull { it.profileIndex == slot }
        val now = InstallView(
            phase = snapshot.phase,
            account = snapshot.workAccount,
            authSerial = IdentityRuntime.authSerial(),
            activeSlot = IdentityRuntime.activeSlot(),
            rowListed = row != null,
            rowIncarnation = row?.let { Incarnation.of(reservation.context.account, it) },
            listAccount = state.listToken?.account,
        )
        val ref = reservation.ref
        when (val outcome = LoadReservation.decide(reservation, now)) {
            ReservationOutcome.Install -> {
                val txn = OwnerTxn(ref, reservation.seq)
                load = LoadState.Loaded(ref, reservation.seq)
                // D1 step 5: both staged parts in this one section, under the one txn, then both queues opened.
                val progress = stagedProgress.installLocked(txn)
                val watched = stagedWatched.installLocked(txn)
                sourceGeneration += 1
                reloadRequestedFor = null
                for (store in stores.all) {
                    store.persistControl.reopen(ref.account)
                    store.persistControl.open(slot, reservation.seq)
                }
                _view.value = WatchView(ref, reservation.seq, progress, baseMode = false, watched = watched)
                _installedSeq.value = reservation.seq
                log.i { "[WatchState] installed $ref seq=${reservation.seq}" }
            }
            is ReservationOutcome.Abandon -> {
                log.i { "[WatchState] load abandoned (${outcome.reason}) for $ref" }
                setNotLoadedLocked(stores, LoadState.Unloaded(reservation.seq))
            }
            ReservationOutcome.Retry -> {
                log.i { "[WatchState] load retry: the row at slot $slot changed" }
                setNotLoadedLocked(stores, LoadState.Held(ref.account, slot, reservation.seq))
                requestReloadLocked(slot, "row changed during the load")
            }
        }
    }

    /** Nothing loaded or shown: both stores' memory emptied, an empty view (both parts) under no ref. */
    private fun setNotLoadedLocked(stores: OwnedStores, state: LoadState) {
        load = state
        stores.all.forEach { it.clearLocked() }
        _view.value = WatchView.empty(state.seq, baseMode = false)
    }

    // ===================================================================================== clear step

    /**
     * 2.6 clear step (the account wipe, in its window body): (1) the outbox (O1c); (2) a commit
     * section: `Unloaded(seq + 1)`, both stores' memory cleared, an empty view; (3) both queues
     * closed for every account either has work for (D1), outside the commit lock, waiting for a
     * write in flight; (4) the file erase follows in the wipe.
     */
    fun clear() {
        val stores = stores ?: return
        val accounts = IdentityLocks.withCommit {
            IdentityLocks.inOwnerSection {
                val accounts = stores.all.flatMapTo(mutableSetOf()) { it.persistControl.accountsWithWork() }
                when (val current = load) {
                    is LoadState.Loaded -> accounts += current.ref.account
                    is LoadState.Held -> accounts += current.account
                    is LoadState.Unloaded -> Unit
                }
                setNotLoadedLocked(stores, LoadState.Unloaded(load.seq + 1))
                lastPulledSeq = -1
                reloadRequestedFor = null
                accounts
            }
        }
        for (account in accounts) for (store in stores.all) {
            if (!store.persistControl.close(account)) log.e { "[WatchState] clear: ${store.name} close of ${account.logName()} did not complete" }
        }
    }

    /** R-REC (spec r8): after a failed publish's recovery, no load of any account but [shown]; memory and view only. */
    fun unloadUnless(shown: AccountKey) {
        val stores = stores ?: return
        if (!IdentityGate.barrierMode) return
        IdentityLocks.withCommit {
            IdentityLocks.inOwnerSection {
                val holder = when (val current = load) {
                    is LoadState.Loaded -> current.ref.account
                    is LoadState.Held -> current.account
                    is LoadState.Unloaded -> null
                }
                if (holder != null && holder != shown) {
                    log.i { "[WatchState] recovery unloads a load of another account (R-REC)" }
                    setNotLoadedLocked(stores, LoadState.Unloaded(load.seq + 1))
                }
            }
        }
    }

    // ============================================================================= list publication

    /**
     * 2.10: inside every commit section that publishes the profile list. Replaced or gone: `Held`
     * at once, so no later section writes into the old profile's memory; a replacement requests a
     * reload after the unlock. A held slot whose row gains an id requests its reload too.
     */
    internal fun onListPublishedLocked() {
        if (!IdentityGate.barrierMode || stores == null) return
        val state = profileState()
        val current = load
        val loadAccount = when (current) {
            is LoadState.Loaded -> current.ref.account
            is LoadState.Held -> current.account
            is LoadState.Unloaded -> return
        }
        val listAccount = state.listToken?.account
        if (listAccount != null && listAccount != loadAccount) return // another account's list: its window loads it
        val rows = state.profiles.map { ListedRow.of(loadAccount, it) }
        when (ListChangeDecision.decide(current, rows)) {
            ListChange.Replaced -> markReplacedLocked("list published")
            ListChange.SlotGone -> {
                val loaded = current as LoadState.Loaded
                log.i { "[WatchState] loaded slot ${loaded.ref.slot} removed from the list: held" }
                load = LoadState.Held(loaded.ref.account, loaded.ref.slot, loaded.seq)
            }
            ListChange.None -> if (current is LoadState.Held) {
                val row = rows.firstOrNull { it.slot == current.slot }
                if (row?.incarnation != null) requestReloadLocked(current.slot, "held slot gained an id")
            }
        }
    }

    private fun markReplacedLocked(why: String) {
        val loaded = load as? LoadState.Loaded ?: return
        log.i { "[WatchState] profile replaced ($why): ${loaded.ref} held" }
        load = LoadState.Held(loaded.ref.account, loaded.ref.slot, loaded.seq)
        requestReloadLocked(loaded.ref.slot, why)
    }

    /** Y: a select of [slot]'s current row, origin IncarnationChanged, launched after the outermost unlock; once per row. */
    /** [defect]: the NotLoaded self-heal, a defect signal after a clean publication (note 1b): logged at warning. */
    private fun requestReloadLocked(slot: Int, why: String, defect: Boolean = false) {
        val state = profileState()
        val displayed = state.displayedRow(slot)
        val key = slot to displayed?.toIdentity()?.incarnation
        if (reloadRequestedFor == key) return
        val request = displayed?.selectRequest(SelectOrigin.IncarnationChanged)
        if (request == null) {
            log.i { "[WatchState] reload of slot $slot not requested ($why): no stamped row" }
            return
        }
        reloadRequestedFor = key
        if (defect) log.w { "[WatchState] reload requested slot=$slot ($why)" } else log.i { "[WatchState] reload requested slot=$slot ($why)" }
        IdentityLocks.afterCommitUnlock { launchReload(request) }
    }

    // =========================================================================== apply-start hook

    /** 2.6: in the reducing section that moves the phase to Applying or Closed. Field writes only. */
    private fun onApplyStartLocked() {
        applyStartTargets.forEach { it() }
    }

    // ================================================================================== owed pulls

    /** 2.6 Pulls step 4: one pull per load, on each return to Open and after each install. */
    fun runOwedPullIfNeeded() {
        val runner = owedPullRunner ?: return
        val seq = IdentityLocks.withCommit {
            (load as? LoadState.Loaded)?.seq?.takeIf { it != lastPulledSeq && IdentityRuntime.snapshot().phase is IdentityPhase.Open }
        } ?: return
        synchronized(owedPullLock) {
            val running = owedPullJob
            if (running != null && running.first == seq && running.second.isActive) return
            owedPullJob = seq to scope.launch { runner(seq) }
        }
    }

    // ======================================================================================== tests

    internal fun loadStateForTest(): LoadState = loadState()

    internal fun resetForTest() {
        driverJob?.cancel()
        driverJob = null
        synchronized(owedPullLock) {
            owedPullJob?.second?.cancel()
            owedPullJob = null
        }
        IdentityLocks.withCommit {
            load = LoadState.Unloaded(0)
            lastPulledSeq = -1
            sourceGeneration = 0
            reloadRequestedFor = null
            _view.value = WatchView.empty(0, baseMode = true)
            _installedSeq.value = 0
            owed = emptySet()
            publishers.clear()
            draining = false
        }
        stores = null
        owedPullRunner = null
        profileState = { ProfileRepository.state.value }
        launchReload = { request -> scope.launch { IdentityBarrier.selectProfile(request) } }
        applyStartTargets = emptyList()
        beforeInstallForTest = {}
    }
}

/** A pull's ticket (2.6): the load it is bound to and the source generation at the ticket. */
data class LoadTicket(val seq: Long, val ref: ProfileRef?, val sourceGeneration: Long)
