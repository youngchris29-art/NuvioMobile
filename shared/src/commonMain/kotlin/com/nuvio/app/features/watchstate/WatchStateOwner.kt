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
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.features.profiles.DisplayedProfile
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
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
import com.nuvio.app.features.watchstate.rules.HeldAction
import com.nuvio.app.features.watchstate.rules.HeldEvent
import com.nuvio.app.features.watchstate.rules.HeldReload
import com.nuvio.app.features.watchstate.rules.HeldRequest
import com.nuvio.app.features.watchstate.rules.KeyRead
import com.nuvio.app.features.watchstate.rules.ReloadKey
import com.nuvio.app.features.watchstate.rules.HoldExit
import com.nuvio.app.features.watchstate.rules.HoldExitAction
import com.nuvio.app.features.watchstate.rules.InstallView
import com.nuvio.app.features.watchstate.rules.ListChange
import com.nuvio.app.features.watchstate.rules.ListChangeDecision
import com.nuvio.app.features.watchstate.rules.CallerBinding
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.OwedPullsState
import com.nuvio.app.features.watchstate.rules.PullEnd
import com.nuvio.app.features.watchstate.rules.PullView
import com.nuvio.app.features.watchstate.rules.PullsEvent
import com.nuvio.app.features.watchstate.rules.PullsOutput
import com.nuvio.app.features.watchstate.rules.PullTicketStamp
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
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
import kotlin.time.Duration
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

/** 4.24: a watched caller's admission ([WatchStateOwner.requestWatchedLocked]). */
internal sealed interface WatchedAdmission {
    data object Refused : WatchedAdmission
    data object Served : WatchedAdmission
    data class Joined(val handle: CompletableDeferred<PullJobEnd?>, val binding: CallerBinding) : WatchedAdmission
}

object WatchStateOwner {
    private val log = Logger.withTag("WatchState")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("WatchStateOwner"))

    // ---- Owned state: read and written only under the commit lock in barrier mode (2.2).
    private var load: LoadState = LoadState.Unloaded(0)

    // O1b D4: per store (indexed by OwnedStoreId.ordinal): the source generation.
    private val sourceGeneration = LongArray(2)

    /** 4.22: both stores' owed pulls (the `OwedPulls` machine); its counter is the owner's one counter (tickets, debts, tokens). */
    private var pulls = OwedPullsState()

    /** 4.22: each launched job's handle by token, created at its `Launch` and settled only by its own `JobEnded`. */
    private val handles = mutableMapOf<Long, CompletableDeferred<PullJobEnd?>>()
    /** BUG-304: the held episode's reload requests (rules/HeldReload), its one pending refusal backoff, the tickets (never reset). */
    private var heldRequest = HeldRequest()
    private var backoffJob: Job? = null
    private var reloadTicket = 0L

    private val _view = MutableStateFlow(WatchView.empty(seq = 0, baseMode = true))

    /**
     * D8 (4.21): set while an install's stores install, so their own publishes write no interim view
     * (the new seq with one part empty); the install assigns the view once with both parts. Every
     * barrier-mode publish holds the commit lock the install holds, so only the install's own are skipped.
     */
    @Volatile private var installing = false

    /** The one publication of rows (2.15); screens read it only through [WatchView.progressRows]. */
    val view: StateFlow<WatchView> = _view.asStateFlow()

    private val _installedSeq = MutableStateFlow(0L)

    /** The seq of the last installed load (0 before the first): the source coordinator's trigger (W-12, 2.6). */
    val installedSeq: StateFlow<Long> = _installedSeq.asStateFlow()

    // ---- Wiring (set by the tvOS installer; tests replace them).
    internal var stores: OwnedStores? = null
    internal var profileState: () -> ProfileState = { ProfileRepository.state.value }
    /** BUG-304: the scope the default reload launch uses; a test seam (R11c). Production never cancels it. */
    internal var reloadScope: CoroutineScope = scope
    internal var launchReload: (SelectRequest, Long) -> Unit = ::launchReloadDefault

    /** BUG-304: launches a refusal backoff of [Long] ms; tests capture it and fire it themselves. */
    internal var scheduleBackoff: (Long, suspend () -> Unit) -> Job = { delayMs, body -> scope.launch { delay(delayMs); body() } }

    /** BUG-304 test seam (R12, R13): false leaves a superseded backoff job pending, so only the gen check decides. */
    internal var cancelBackoffOnBump = true
    internal val heldRequestForTest: HeldRequest get() = heldRequest
    internal val backoffJobForTest: Job? get() = backoffJob

    /** BUG-304: the select of reload [ticket]. ATOMIC: its `finally` reports the end even if cancelled before dispatch; a throw or a cancel is refused. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchReloadDefault(request: SelectRequest, ticket: Long) {
        reloadScope.launch(start = CoroutineStart.ATOMIC) {
            var refused = true
            try {
                refused = IdentityBarrier.selectProfile(request)
                    .let { it is TransitionResult.Preempted || it is TransitionResult.Failed || it is TransitionResult.Requested }
            } finally { reportReloadEnded(ticket, refused) }
        }
    }

    /** BUG-304: how the select of reload [ticket] ended: the end alone decides a refusal's re-request (section 2). */
    internal fun reportReloadEnded(ticket: Long, refused: Boolean) = IdentityLocks.withCommit {
        IdentityLocks.inOwnerSection { stepLocked(HeldEvent.Ended(ticket, refused, held = load is LoadState.Held), "request ended") }
    }

    /** Run by the apply-start hook under the commit lock (TPR's request-id bump, 2.6.2); nonblocking. */
    internal var applyStartTargets: List<() -> Unit> = emptyList()

    @OptIn(ExperimentalTime::class)
    internal var nowEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }

    /** D4: one owed-pull runner per store, given the job's launch seq, generation and snapshot flag; a runner that knows its ticket returns how its job ended. */
    @Volatile
    private var owedPullRunners: Map<OwnedStoreId, suspend (Long, Long?, Boolean) -> PullJobEnd?> = emptyMap()

    // ---- O1s K1: refused publications, read and written only under the commit lock.
    private var owed: Set<Publication> = emptySet()
    private val publishers = mutableMapOf<Publication, () -> Unit>()
    private var draining = false
    private var driverJob: Job? = null

    /** Tests: runs inside the load step between the read and the install section (T16, T26). */
    internal var beforeInstallForTest: () -> Unit = {}

    /** Tests (D13, IT8): runs in the load step between a store's ReadThrough and its file read, with the store's name. */
    @kotlin.concurrent.Volatile
    internal var betweenReadThroughAndReadSlotForTest: ((String) -> Unit)? = null

    /** Tests (4.24 P18): runs after [applyTicket]'s phase refusal, with the site: outside the section; under the commit hold when reached through [observerApply]. */
    @kotlin.concurrent.Volatile
    internal var afterPhaseRefusalForTest: ((String) -> Unit)? = null

    /**
     * tvOS, once, where the barrier router is installed: registers the apply-start hook and the
     * list-publication hook, and starts the owed-pull driver (2.6). [owedPull] runs one pull bound
     * to the given load seq. O1b D1: both stores from the first install on; there is no one-store path.
     * D4: [watchedPull] is the watched store's own owed pull (its own job), given the job's launch seq,
     * generation and snapshot flag; null runs none.
     */
    internal fun install(stores: OwnedStores, watchedPull: (suspend (Long, Long?, Boolean) -> PullJobEnd?)? = null, owedPull: suspend (Long) -> Unit) {
        this.stores = stores
        owedPullRunners = buildMap {
            put(OwnedStoreId.Progress) { seq, _, _ -> owedPull(seq); null }
            watchedPull?.let { put(OwnedStoreId.Watched, it) }
        }
        IdentityRuntime.applyStartHooks = IdentityRuntime.applyStartHooks + ::onApplyStartLocked
        IdentityRuntime.departureHooks = IdentityRuntime.departureHooks + ::onDepartLocked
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
            AdmissionChange.RequestReload -> selfHealLocked(token.scope.slot, "settled elsewhere ($site)")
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
        val result = section(Binding.Load(currentSeqForTicket()), site, kind = CommitKind.Start) { txn -> ticketLocked(txn, OwnedStoreId.Progress) }
    ) {
        is SectionResult.Done -> result.value
        else -> null
    }

    /** Inside a ticket section (kind `Start`): [store]'s ticket for the section's load, `issuedAt` the next debt count (D4). */
    fun ticketLocked(txn: OwnerTxn, store: OwnedStoreId): LoadTicket =
        LoadTicket(txn.seq, txn.ref, sourceGeneration[store.ordinal], store, issuedAt = pulls.draw().also { pulls = it.first }.second)

    /** A pre-check between a pull's fetches (no lock held after it returns; the apply section decides): why [ticket] would drop, or null. */
    fun ticketDrop(ticket: LoadTicket): PullDropReason? = IdentityLocks.withCommit {
        when {
            load !is LoadState.Loaded || load.seq != ticket.seq -> PullDropReason.StaleLoad
            sourceGeneration[ticket.store.ordinal] != ticket.sourceGeneration -> PullDropReason.SourceChanged
            else -> null
        }
    }

    /** The seq a ticket binds to: the loaded seq (read once; the ticket section re-decides on it). */
    private fun currentSeqForTicket(): Long =
        if (!IdentityGate.barrierMode) 0 else IdentityLocks.withCommit { load.seq }

    // ======================================================= state the store's sections read/write

    /** Inside a section: [store]'s source generation (2.2; bumped by its activations and every install). */
    fun sourceGenerationLocked(store: OwnedStoreId): Long = sourceGeneration[store.ordinal]

    /** Inside a section: a source activation (W-12) bumps [store]'s generation, so its earlier tickets drop; returns it. */
    fun bumpSourceGenerationLocked(site: String, store: OwnedStoreId): Long {
        OwnerGuard.check(site)
        return ++sourceGeneration[store.ordinal]
    }

    /** Inside a pull's apply section (2.6 step 3): [ticket]'s store is pulled for its load (4.22 `Applied`: the forward-only mark). */
    fun markPulledLocked(ticket: LoadTicket) {
        if (!IdentityGate.barrierMode) return
        OwnerGuard.check("markPulled")
        pullsLocked(ticket.store, PullsEvent.Applied(ticket.store, ticket.stamp))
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
    ): T? = (applyTicket(ticket, cursor, storedCursor, site, block) as? TicketApply.Applied<T>)?.value

    /**
     * D4: an observer emission's apply, decided as a pull's for its (seq, source generation) [ticket].
     * 4.22 C: a phase refusal is applied as `Refused` in the same commit hold as the refused section
     * (stale load and a changed source win over the phase: no debt). Returns null when not applied.
     */
    fun <T> observerApply(ticket: LoadTicket, site: String, block: (OwnerTxn) -> T): T? = IdentityLocks.withCommit {
        val applied = applyTicket(ticket, null, { 0L }, site, block)
        if ((applied as? TicketApply.Dropped)?.phaseRefused == true) {
            pullsLocked(OwnedStoreId.Watched, PullsEvent.Refused(OwnedStoreId.Watched, ticket.seq, ticket.sourceGeneration))
            log.i { "[WatchState] observer emission refused by the phase site=$site seq=${ticket.seq}" }
        }
        (applied as? TicketApply.Applied<T>)?.value
    }

    /** 2.6 step 3 and D4: [pullApply]'s decision with its outcome (the owed-pull job's end reads it). */
    fun <T> applyTicket(
        ticket: LoadTicket,
        cursor: Long?,
        storedCursor: () -> Long,
        site: String,
        block: (OwnerTxn) -> T,
    ): TicketApply<T> {
        val result = section(Binding.Load(ticket.seq), site) { txn ->
            val view = PullApplyView(AdmissionVerdict.Admit, sourceGeneration[ticket.store.ordinal], providerLabel = null, storedCursor = if (cursor == null) 0L else storedCursor())
            when (val outcome = PullApplyDecision.decide(ticket.facts(cursor), view)) {
                is PullApplyOutcome.Drop -> {
                    log.i { "[WatchState] pull dropped (${outcome.reason}) site=$site seq=${ticket.seq}" }
                    TicketApply.Dropped(outcome.reason)
                }
                // Backstop: unreachable through WatchProgressRepository today, because every writer of
                // the stored delta cursor runs under nuvioPullMutex, so no write lands while a page is
                // held. Pinned by `a forced snapshot started while a delta page is held waits for the
                // page` (WatchProgressBarrierSweepTest); the rule itself by PullApplyDecisionTest.
                is PullApplyOutcome.Apply -> if (cursor != null && !outcome.advanceCursor) {
                    log.i { "[WatchState] pull page dropped: the cursor moved site=$site seq=${ticket.seq} (pull owed again)" }
                    TicketApply.Dropped(PullDropReason.StaleLoad)
                } else {
                    TicketApply.Applied(block(txn))
                }
            }
        }
        return when (result) {
            is SectionResult.Done -> result.value
            else -> {
                log.i { "[WatchState] pull dropped (${PullDropReason.StaleLoad}) site=$site seq=${ticket.seq}: $result" }
                if (result is SectionResult.PhaseRejected) afterPhaseRefusalForTest?.invoke(site)
                TicketApply.Dropped(PullDropReason.StaleLoad, phaseRefused = result is SectionResult.PhaseRejected)
            }
        }
    }

    /** Suspends until the identity phase is `Open` (observers start on the next return to `Open`, 2.6). */
    suspend fun awaitOpen() {
        IdentityGate.state.first { it.phase is IdentityPhase.Open }
    }

    /**
     * SM's profile pulls (w4p #14): in barrier mode a refresh of [store] that did not run is not a
     * failure when the owner will run it. 4.22 (C1): no recorded failure of the loaded seq, and the
     * phase is not `Open` (the driver runs it on the return), nothing is loaded, or [store] is owed.
     */
    fun pullCovered(store: OwnedStoreId): Boolean {
        if (!IdentityGate.barrierMode) return false
        return IdentityLocks.withCommit { OwedPulls.covered(pulls[store], store, pullViewLocked(store)) }
    }

    /** Whether the current load still owes [store]'s pull (tests and the driver). */
    fun isPullOwed(store: OwnedStoreId = OwnedStoreId.Progress): Boolean =
        IdentityLocks.withCommit { OwedPulls.owed(pulls[store], store, pullViewLocked(store)) != null }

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
        if (installing) return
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

    /**
     * D13's read order: (1) the queue's retained payload of [ref], captured and kept unchanged; (2) the
     * file, which LoadDecision alone decides; (3) the store stages (1) when there is one (SlotRead).
     */
    private fun <U> readStore(store: OwnedStore<U>, ref: ProfileRef, underRecovery: Boolean): StoreRead<U> {
        store.sweepQuarantine(nowEpochMs())
        val captured = store.persistControl.readThrough(ref.slot, ref)
        betweenReadThroughAndReadSlotForTest?.invoke(store.name)
        val read = store.readSlot(ref.slot)
        return StoreRead(store, SlotRead(read.found, read.decoded, captured), LoadDecision.decide(read.found, ref, underRecovery))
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
            HoldExitAction.Retry -> stepLocked(HeldEvent.Retry(keyReadLocked(ref.slot)), "the quarantine left the live file: one retry")
            HoldExitAction.Exhausted -> {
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
                load = LoadState.Loaded(ref, reservation.seq, listStamped = now.listAccount != null)
                // D4: generations first, so the watched install binds its observer to the new one; 4.22 `Install` drops the older load's debt, failure and retry.
                for (i in sourceGeneration.indices) sourceGeneration[i] += 1
                pullsLocked(OwnedStoreId.Watched, PullsEvent.Install(reservation.seq))
                // D1 step 5: both staged parts in this one section, under the one txn, then both queues opened.
                installing = true
                val (progress, watched) = try {
                    stagedProgress.installLocked(txn) to stagedWatched.installLocked(txn)
                } finally { installing = false }
                stepLocked(HeldEvent.Cleared, "installed")
                for (store in stores.all) {
                    store.persistControl.reopen(ref.account)
                    store.persistControl.open(slot, reservation.seq, ref)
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
                stepLocked(HeldEvent.Ask(keyReadLocked(slot)), "row changed during the load")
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
     * closed for every account either has work or a retained request for (D1, B1), outside the
     * commit lock, waiting for a write in flight; (4) the file erase follows in the wipe.
     */
    fun clear() {
        val stores = stores ?: return
        val accounts = IdentityLocks.withCommit {
            IdentityLocks.inOwnerSection {
                val accounts = stores.all.flatMapTo(mutableSetOf()) { it.persistControl.accountsToClose() }
                when (val current = load) {
                    is LoadState.Loaded -> accounts += current.ref.account
                    is LoadState.Held -> accounts += current.account
                    is LoadState.Unloaded -> Unit
                }
                setNotLoadedLocked(stores, LoadState.Unloaded(load.seq + 1))
                pullsLocked(OwnedStoreId.Watched, PullsEvent.Clear)
                stepLocked(HeldEvent.Cleared, "cleared")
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
     * O1b2 option D (decision DL): a held slot takes these landed exits under any account's list, its rows read under the
     * list's account; a stamp never decides it. The landed gaps (a PIN-only change, a serial bump, a guest row replaced, a
     * row gone and back, a refused select with an equal key) are BUG-304, the parked held-reload wave.
     */
    internal fun onListPublishedLocked() {
        if (!IdentityGate.barrierMode || stores == null) return
        // O1b2 D11: before the early return for another account's list.
        if (onListStampedLocked()) return
        val state = profileState()
        val current = load
        val loadAccount = when (current) {
            is LoadState.Loaded -> current.ref.account
            is LoadState.Held -> current.account
            is LoadState.Unloaded -> return
        }
        val listAccount = state.listToken?.account
        if (current is LoadState.Loaded && listAccount != null && listAccount != loadAccount) return // its window loads it
        val rows = state.profiles.map { ListedRow.of(listAccount ?: loadAccount, it) }
        when (ListChangeDecision.decide(current, rows)) {
            ListChange.Replaced -> markReplacedLocked("list published")
            ListChange.StampedOther -> Unit // decided by onListStampedLocked above (no list account passed here)
            ListChange.SlotGone -> {
                val loaded = current as LoadState.Loaded
                log.i { "[WatchState] loaded slot ${loaded.ref.slot} removed from the list: held" }
                load = LoadState.Held(loaded.ref.account, loaded.ref.slot, loaded.seq)
            }
            ListChange.None -> if (current is LoadState.Held) stepLocked(HeldEvent.Changed(keyReadLocked(current.slot)), "list published")
        }
    }

    /**
     * O1b2 D11, in a commit section that stamps the list: a load installed under an unstamped list is held once the
     * list is stamped for another account (StampedOther), with a reload after the unlock when [reload]; the account
     * hook passes false, its window's fan-out being the load. A same-account stamp sets the flag only. True when held.
     * BUG-304: a held load asks again on a stamp that changed the list's token ([changed]), never on a first or unchanged one.
     */
    internal fun onListStampedLocked(reload: Boolean = true, changed: Boolean = true): Boolean {
        if (!IdentityGate.barrierMode || stores == null) return false
        (load as? LoadState.Held)?.let { held ->
            if (reload && changed) stepLocked(HeldEvent.Changed(keyReadLocked(held.slot)), "list stamped")
            return false
        }
        val current = load as? LoadState.Loaded ?: return false
        val listAccount = profileState().listToken?.account ?: return false
        if (listAccount == current.ref.account) {
            if (!current.listStamped) load = current.copy(listStamped = true)
            return false
        }
        if (ListChangeDecision.decide(current, emptyList(), listAccount) != ListChange.StampedOther) return false
        // The reload below is never deduped: every install clears the held request (Cleared), so nothing is in flight.
        markReplacedLocked("list stamped for another account", reload)
        return true
    }

    private fun markReplacedLocked(why: String, reload: Boolean = true) {
        val loaded = load as? LoadState.Loaded ?: return
        log.i { "[WatchState] profile replaced ($why): ${loaded.ref} held" }
        load = LoadState.Held(loaded.ref.account, loaded.ref.slot, loaded.seq)
        if (reload) stepLocked(HeldEvent.Ask(keyReadLocked(loaded.ref.slot)), why)
    }

    /**
     * A2, the self-heal of a Loaded load whose settled scope is [slot]: the landed rule of 79dd5b36d3's requestReloadLocked,
     * kept apart from the held path's account-sensitive read (Codex code r1, P2). It asks for the displayed row of
     * [slot] whenever its list is stamped, a blank id included, deduped on (slot, incarnation); only the dedup field
     * and the ticket are new.
     */
    private fun selfHealLocked(slot: Int, why: String) {
        val displayed = profileState().displayedRow(slot)
        val landed = slot to displayed?.toIdentity()?.incarnation
        val token = displayed?.listToken
        val read = when {
            displayed == null -> KeyRead.Absent
            token == null -> KeyRead.Unstamped
            else -> KeyRead.Key(ReloadKey(token, slot, displayed.profile.id, displayed.profile.pinEnabled))
        }
        if (read !is KeyRead.Key) log.i { "[WatchState] reload of slot $slot not requested ($why): no stamped row" }
        stepLocked(HeldEvent.SelfHeal(read, landed), why, defect = true)
    }

    /** BUG-304 (section 4): [slot]'s row as a reload reads it, account-sensitive: a signed-in row with a blank id has no ref. */
    private fun keyReadLocked(slot: Int): KeyRead {
        val state = profileState()
        val row = state.profiles.firstOrNull { it.profileIndex == slot } ?: return KeyRead.Absent
        val token = state.listToken ?: return KeyRead.Unstamped
        if (ProfileRef.of(token.account, row) == null) return KeyRead.Absent
        return KeyRead.Key(ReloadKey(token, slot, row.id, row.pinEnabled))
    }

    /**
     * BUG-304: one HeldReload decision, under the commit lock. A new gen cancels the pending backoff (the gen check in
     * T6 is what decides; the cancel only keeps stale jobs asleep). A request is launched after the outermost unlock.
     * [defect]: the A2 self-heal, a defect signal after a clean publication: logged at warning.
     */
    private fun stepLocked(event: HeldEvent, why: String, defect: Boolean = false) {
        val prev = heldRequest
        val (next, action) = HeldReload.next(prev, event, reloadTicket + 1)
        heldRequest = next
        if (next.gen != prev.gen) backoffJob?.also { if (cancelBackoffOnBump) it.cancel() }.also { backoffJob = null }
        when (action) {
            HeldAction.None -> if (event is HeldEvent.Ended && event.ticket == prev.ticket && event.refused && event.held && prev.retriesLeft == 0) {
                log.w { "[WatchState] reload of slot ${prev.asked?.slot} refused; retries spent, waiting for a list change, a select or a launch" }
            }
            is HeldAction.Request -> {
                val ticket = ++reloadTicket
                val request = profileState().displayedRow(action.key.slot)?.selectRequest(SelectOrigin.IncarnationChanged) ?: return
                if (defect) log.w { "[WatchState] reload requested slot=${action.key.slot} ($why)" } else log.i { "[WatchState] reload requested slot=${action.key.slot} ($why)" }
                IdentityLocks.afterCommitUnlock {
                    try { launchReload(request, ticket) } catch (e: Throwable) { if (e is CancellationException) throw e; reportReloadEnded(ticket, refused = true) }
                }
            }
            is HeldAction.Backoff -> backoffJob = scheduleBackoff(action.delayMs) {
                IdentityLocks.withCommit {
                    IdentityLocks.inOwnerSection {
                        stepLocked(HeldEvent.Rearm(action.key, action.gen, keyReadLocked(action.key.slot), load is LoadState.Held), "refused: backoff")
                    }
                }
            }
        }
    }

    // =========================================================================== apply-start hook

    /** 2.6: in the reducing section that moves the phase to Applying or Closed. Field writes only. */
    private fun onApplyStartLocked() {
        applyStartTargets.forEach { it() }
    }

    /** O1b L2 (4.23): the phase left `Open`; a departure owes each store a pull of the loaded seq (no output, nothing with no load). */
    private fun onDepartLocked() {
        OwnedStoreId.entries.forEach { pullsLocked(it, PullsEvent.Departed(it)) }
    }

    // ================================================================================== owed pulls

    /** 2.6 Pulls step 4: on each return to Open (the driver) and from WPSC, `Request(Owed)` for each store in one commit hold. */
    fun runOwedPullIfNeeded() {
        IdentityLocks.withCommit { OwnedStoreId.entries.forEach { pullsLocked(it, PullsEvent.RequestOwed(it)) } }
    }

    /**
     * 4.22 F: a watched caller's `Request(Caller)`, inside WR's commit hold (it compares its source there).
     * Returns the joined or launched job's handle and the caller's binding, [WatchedAdmission.Served] for an
     * owed run's caller of a store that owes nothing (4.24 P17), or [WatchedAdmission.Refused].
     */
    internal fun requestWatchedLocked(seq: Long, sourceMatches: Boolean, snapshot: Boolean, owedRun: Boolean = false): WatchedAdmission {
        val outputs = pullsLocked(OwnedStoreId.Watched, PullsEvent.RequestCaller(OwnedStoreId.Watched, seq, sourceMatches, snapshot, owedRun))
        if (PullsOutput.Served in outputs) return WatchedAdmission.Served
        val join = outputs.filterIsInstance<PullsOutput.Join>().firstOrNull() ?: return WatchedAdmission.Refused
        return WatchedAdmission.Joined(handles.getValue(join.token), join.binding)
    }

    /** 4.22: a watched pull of [ticket] failed with [cause]; returns the retry's wait when one is scheduled (D7). */
    fun watchedPullFailed(ticket: LoadTicket, cause: TraktTokenUnavailableCause?): Duration? = IdentityLocks.withCommit {
        pullsLocked(ticket.store, PullsEvent.Failed(ticket.store, ticket.stamp, cause)).filterIsInstance<PullsOutput.ScheduleRetry>().firstOrNull()?.delay
    }

    /** 4.22 K: a progress pull of [ticket] took its ticket and then failed (C1 for progress). */
    fun progressPullFailed(ticket: LoadTicket) {
        IdentityLocks.withCommit { pullsLocked(ticket.store, PullsEvent.Failed(ticket.store, ticket.stamp, null)) }
    }

    /** 4.22: the D7 retry's wait for load [seq] and source [generation] ended; it pulls what the watched store owes (F3: as a `Request(Owed)`). */
    fun retryFired(seq: Long, generation: Long) {
        IdentityLocks.withCommit { pullsLocked(OwnedStoreId.Watched, PullsEvent.RetryFired(OwnedStoreId.Watched, seq, generation)) }
    }

    private fun pullViewLocked(store: OwnedStoreId) = PullView(
        (load as? LoadState.Loaded)?.seq, sourceGeneration[store.ordinal], IdentityRuntime.snapshot().phase is IdentityPhase.Open,
        owedPullRunners[store] != null, IdentityLocks.strictLockOrder,
    )

    /**
     * Under the commit lock: one `OwedPulls` event and its outputs. A `Launch` stores its handle here and
     * starts its body after the unlock; a `Settle` removes the handle here and completes it with [end]
     * after the unlock (finding 5: never under the lock). The `Join` and `ScheduleRetry` are returned.
     */
    private fun pullsLocked(store: OwnedStoreId, event: PullsEvent, end: PullJobEnd? = null): List<PullsOutput> {
        val step = OwedPulls.reduce(pulls, event, pullViewLocked(store))
        pulls = step.state
        for (out in step.outputs) when (out) {
            is PullsOutput.Launch -> {
                handles[out.token] = CompletableDeferred()
                IdentityLocks.afterCommitUnlock { launchPull(out) }
            }
            is PullsOutput.Settle -> handles.remove(out.token)?.let { handle -> IdentityLocks.afterCommitUnlock { handle.complete(end) } }
            is PullsOutput.Join, is PullsOutput.ScheduleRetry, PullsOutput.Served -> Unit
        }
        return step.outputs
    }

    /** 4.22 A: the launched body starts even if [scope] is cancelled before dispatch, so its `finally` always applies `JobEnded`. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchPull(launch: PullsOutput.Launch) {
        IdentityLocks.withCommit {
            // Always true in production (only this job's own JobEnded removes its handle); [resetForTest] drops it.
            if (launch.token !in handles) return@withCommit
            val runner = owedPullRunners[launch.store]
            scope.launch(start = CoroutineStart.ATOMIC) {
                var end = PullEnd.Threw
                var value: PullJobEnd? = null
                try {
                    value = checkNotNull(runner) { "[WatchState] a pull launched with no runner" }(launch.seq, launch.generation, launch.snapshot)
                    end = when (value?.outcome) {
                        null -> PullEnd.NoTicket
                        OwedPullJobOutcome.Succeeded -> PullEnd.Succeeded
                        is OwedPullJobOutcome.Obsolete -> PullEnd.Obsolete
                        OwedPullJobOutcome.Failed -> PullEnd.Failed
                    }
                } catch (c: CancellationException) {
                    end = PullEnd.Cancelled
                    throw c
                } finally {
                    IdentityLocks.withCommit {
                        pullsLocked(launch.store, PullsEvent.JobEnded(launch.store, launch.token, launch.seq, launch.generation, end, value?.ticket), value)
                    }
                }
            }
        }
    }

    // ======================================================================================== tests

    internal fun loadStateForTest(): LoadState = loadState()

    /** Tests (commonTest): the pull jobs launched and not yet ended (a launch adds its handle in the same hold an end removes one). */
    internal fun pullJobsInFlightForTest(): Int = IdentityLocks.withCommit { handles.size }

    /**
     * Tests: the owner back to nothing loaded. O1b flake isolation (reading 2026-12-18, D1): the
     * counters never repeat across resets. The seq moves to the next multiple of 1000 past the last
     * one, and the source generations and the debt counter are kept, so a ticket, binding or stamp a
     * job from an earlier class still holds can never match one of the next class. Returns every job
     * it cancelled (the driver, the owed pulls, the reload launches: all of [scope]'s children), for
     * the caller to join (commonTest `resetOwnerJobsForTest`). Every pull handle is dropped and completed
     * with null after the unlock (test-only: in production only a job's own `JobEnded` settles one).
     */
    internal fun resetForTest(): List<Job> {
        // One hold: a pull launch decided before it either started (a child, collected here) or finds its handle gone.
        val (cancelled, dropped) = IdentityLocks.withCommit {
            val cancelled = buildList {
                driverJob?.let { add(it) }
                addAll(scope.coroutineContext[Job]?.children.orEmpty())
            }.distinct()
            val dropped = handles.values.toList()
            handles.clear()
            load = LoadState.Unloaded((load.seq / SEQ_STRIDE_FOR_TEST + 1) * SEQ_STRIDE_FOR_TEST)
            pulls = OwedPullsState(counter = pulls.counter)
            stepLocked(HeldEvent.Cleared, "reset")
            _view.value = WatchView.empty(0, baseMode = true)
            _installedSeq.value = 0
            owed = emptySet()
            publishers.clear()
            draining = false
            cancelled to dropped
        }
        // After the unlock: cancellation handlers and the dropped handles' waiters never run under the commit lock.
        cancelled.forEach { it.cancel() }
        dropped.forEach { it.complete(null) }
        driverJob = null
        stores = null
        owedPullRunners = emptyMap()
        profileState = { ProfileRepository.state.value }
        reloadScope = scope
        launchReload = ::launchReloadDefault
        scheduleBackoff = { delayMs, body -> scope.launch { delay(delayMs); body() } }
        cancelBackoffOnBump = true
        applyStartTargets = emptyList()
        beforeInstallForTest = {}
        betweenReadThroughAndReadSlotForTest = null
        afterPhaseRefusalForTest = null
        return cancelled
    }

    /** Tests: the seq step of [resetForTest] (a class's first load is `k * 1000 + 1`). */
    internal const val SEQ_STRIDE_FOR_TEST: Long = 1000
}

/**
 * A pull's ticket (2.6): the load it is bound to and [store]'s source generation at the ticket. O1b D4:
 * [issuedAt] is the owner's debt counter at issue (the watched store's source and cursor stay with its pull).
 */
data class LoadTicket(
    val seq: Long,
    val ref: ProfileRef?,
    val sourceGeneration: Long,
    val store: OwnedStoreId = OwnedStoreId.Progress,
    val issuedAt: Long = 0,
) {
    val stamp: PullTicketStamp get() = PullTicketStamp(seq, issuedAt, sourceGeneration)

    internal fun facts(cursor: Long?) = PullTicketFacts(seq, sourceGeneration, cursor ?: 0L, providerLabel = null)
}

/** D4: how a ticketed pull ended: applied, or dropped (stale seq, changed source, moved cursor, or refused by the phase). */
sealed interface TicketApply<out T> {
    data class Applied<T>(val value: T) : TicketApply<T>
    data class Dropped(val reason: PullDropReason, val phaseRefused: Boolean = false) : TicketApply<Nothing>
}

/** D4: an owed-pull job's end (4.22 `JobEnded`, and a caller's result): its ticket and outcome. */
data class PullJobEnd(val ticket: PullTicketStamp, val outcome: OwedPullJobOutcome)
