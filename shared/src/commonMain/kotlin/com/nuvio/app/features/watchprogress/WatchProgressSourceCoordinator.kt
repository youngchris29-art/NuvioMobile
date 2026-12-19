package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.tracking.DEFAULT_WATCH_PROGRESS_SOURCE
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.tracking.effectiveWatchProgressSource
import com.nuvio.app.features.tracking.providerId
import com.nuvio.app.features.watched.WatchedRepository
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class WatchProgressSourceTransitionState(
    val profileId: Int? = null,
    val requestedSource: WatchProgressSource = DEFAULT_WATCH_PROGRESS_SOURCE,
    val effectiveSource: WatchProgressSource = WatchProgressSource.NUVIO_SYNC,
    val isRefreshing: Boolean = false,
    val lastRefreshSucceeded: Boolean? = null,
)

data class WatchProgressSourceTransitionResult(
    val requestedSource: WatchProgressSource,
    val effectiveSource: WatchProgressSource,
    val progressRefreshed: Boolean,
    val watchedHistoryRefreshed: Boolean,
) {
    val succeeded: Boolean
        get() = progressRefreshed && watchedHistoryRefreshed
}

// Fork: public (not internal) — composeApp tests consume these
data class WatchProgressSourceContext(
    val profileId: Int,
    val requestedSource: WatchProgressSource,
    val effectiveSource: WatchProgressSource,
    val isNuvioAuthenticated: Boolean,
    /** Ownership spec W-12 (tvOS barrier mode): the load seq this context was built for; null elsewhere. */
    val loadSeq: Long? = null,
)

fun resolveSerializedWatchProgressContext(
    queuedContext: WatchProgressSourceContext,
    currentContext: WatchProgressSourceContext,
): WatchProgressSourceContext? = currentContext.takeIf {
    it.profileId == queuedContext.profileId
}

/**
 * O1b2 W4 (BUG-295, decision DD shape (ii)): the owed job's one follow-up. [current], read after the job's first
 * transition, when it differs from the context the job [attempted], is for the same profile and load, and transitions
 * are not [paused] (R-295c, best-effort); else null (R-295b: an equal context runs nothing; R-295d: never a retry).
 */
internal object OwedFollowUp {
    fun next(attempted: WatchProgressSourceContext, current: WatchProgressSourceContext, paused: Boolean): WatchProgressSourceContext? =
        current.takeIf { !paused && it != attempted && it.profileId == attempted.profileId && it.loadSeq == attempted.loadSeq }
}

class WatchProgressSourceTransitionRunner(
    private val currentAppliedSource: () -> WatchProgressSource? = { null },
    private val invalidateCache: (profileId: Int, source: WatchProgressSource) -> Unit,
    private val activateProgressSource: (WatchProgressSource) -> Unit,
    private val activateWatchedSource: (WatchProgressSource) -> Unit,
    /** Ownership spec W-12: when set, the progress activation of [transition]'s context (bound to its load seq). */
    private val activateProgressSourceFor: ((WatchProgressSourceContext) -> Unit)? = null,
    private val refreshProgress: suspend (
        profileId: Int,
        source: WatchProgressSource,
        sourceChanged: Boolean,
        force: Boolean,
    ) -> Boolean,
    private val refreshWatched: suspend (
        profileId: Int,
        source: WatchProgressSource,
        force: Boolean,
    ) -> Boolean,
    /** Round 4 #5: when set, the progress refresh of [transition]'s context (bound to its load seq). */
    private val refreshProgressFor: (suspend (WatchProgressSourceContext, Boolean, Boolean) -> Boolean)? = null,
    /** O1b D4: when set, the watched activation of the context's load; true when it changed the source. */
    private val activateWatchedSourceFor: ((WatchProgressSourceContext) -> Boolean)? = null,
    /** O1b D4: when set, the watched refresh of the context's load (the activation changed the source; force; 4.24: the owed run's seq). */
    private val refreshWatchedFor: (suspend (WatchProgressSourceContext, Boolean, Boolean, Long?) -> Boolean)? = null,
) {
    private val transitionMutex = Mutex()
    private val lifecycleLock = SynchronizedObject()
    private var lifecycleGeneration: Long = 0L
    private var lastAppliedContext: WatchProgressSourceContext? = null

    fun currentGeneration(): Long = synchronized(lifecycleLock) {
        lifecycleGeneration
    }

    suspend fun transition(
        context: WatchProgressSourceContext,
        refreshIfUnchanged: Boolean,
        forceSnapshot: Boolean,
        transitionGeneration: Long = currentGeneration(),
        owedSeq: Long? = null,
    ): WatchProgressSourceTransitionResult = transitionMutex.withLock {
        val (previousContext, sourceChanged, watchedSourceChanged) = synchronized(lifecycleLock) {
            ensureCurrentGeneration(transitionGeneration)
            val previous = lastAppliedContext
            val currentSourceDiffers = currentAppliedSource()
                ?.let { appliedSource -> appliedSource != context.effectiveSource }
                ?: false
            val lastSuccessfulContextDiffers = previous?.let { successfulContext ->
                successfulContext.profileId != context.profileId ||
                    successfulContext.effectiveSource != context.effectiveSource
            } ?: false
            val changed = currentSourceDiffers || lastSuccessfulContextDiffers

            if (changed) {
                invalidateCache(context.profileId, context.effectiveSource)
            }
            val watchedChanged = activateWatchedSourceFor?.invoke(context) ?: false.also { activateWatchedSource(context.effectiveSource) }
            activateProgressSourceFor?.invoke(context) ?: activateProgressSource(context.effectiveSource)
            // O1b 4.24 P20 (3a3-3): an activation that changed a source forgets the last success; only a transition that refreshes both legs after it sets it again.
            if (changed || watchedChanged) lastAppliedContext = null
            Triple(previous, changed, watchedChanged)
        }

        if (!refreshIfUnchanged && !sourceChanged && !watchedSourceChanged && previousContext == context) {
            return@withLock WatchProgressSourceTransitionResult(
                requestedSource = context.requestedSource,
                effectiveSource = context.effectiveSource,
                progressRefreshed = true,
                watchedHistoryRefreshed = true,
            )
        }

        val (progressRefreshed, watchedHistoryRefreshed) = coroutineScope {
            val progress = synchronized(lifecycleLock) {
                ensureCurrentGeneration(transitionGeneration)
                async(start = CoroutineStart.UNDISPATCHED) {
                    runRefresh {
                        refreshProgressFor?.invoke(context, sourceChanged, forceSnapshot) ?: refreshProgress(
                            context.profileId,
                            context.effectiveSource,
                            sourceChanged,
                            forceSnapshot,
                        )
                    }
                }
            }
            val watched = synchronized(lifecycleLock) {
                ensureCurrentGeneration(transitionGeneration)
                async(start = CoroutineStart.UNDISPATCHED) {
                    runRefresh {
                        refreshWatchedFor?.invoke(context, watchedSourceChanged, forceSnapshot, owedSeq) ?: refreshWatched(
                            context.profileId,
                            context.effectiveSource,
                            forceSnapshot,
                        )
                    }
                }
            }
            progress.await() to watched.await()
        }

        if (progressRefreshed && watchedHistoryRefreshed) {
            synchronized(lifecycleLock) {
                ensureCurrentGeneration(transitionGeneration)
                lastAppliedContext = context
            }
        } else {
            synchronized(lifecycleLock) {
                ensureCurrentGeneration(transitionGeneration)
            }
        }
        WatchProgressSourceTransitionResult(
            requestedSource = context.requestedSource,
            effectiveSource = context.effectiveSource,
            progressRefreshed = progressRefreshed,
            watchedHistoryRefreshed = watchedHistoryRefreshed,
        )
    }

    fun reset() = synchronized(lifecycleLock) {
        lifecycleGeneration += 1L
        lastAppliedContext = null
    }

    private fun ensureCurrentGeneration(expectedGeneration: Long) {
        if (expectedGeneration != lifecycleGeneration) {
            throw CancellationException("Watch progress source transition belongs to a cleared account")
        }
    }

    private suspend fun runRefresh(block: suspend () -> Boolean): Boolean =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            false
        }
}

object WatchProgressSourceCoordinator {
    private val log = Logger.withTag("ProgressSourceCoordinator")
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("ProgressSourceCoordinator"))
    private val startLock = SynchronizedObject()
    private val transitionStateMutex = Mutex()
    private var observeJob: Job? = null
    private var lifecycleGeneration: Long = 0L
    private val automaticTransitionPauseCount = atomic(0)

    private val _uiState = MutableStateFlow(WatchProgressSourceTransitionState())
    val uiState: StateFlow<WatchProgressSourceTransitionState> = _uiState.asStateFlow()

    private val runner = WatchProgressSourceTransitionRunner(
        currentAppliedSource = { WatchProgressRepository.activeSourceState.value },
        invalidateCache = ContinueWatchingEnrichmentCache::invalidate,
        activateProgressSource = WatchProgressRepository::activateSource,
        activateWatchedSource = { source -> WatchedRepository.activateSource(source) },
        activateProgressSourceFor = { context ->
            if (!IdentityGate.barrierMode) {
                WatchProgressRepository.activateSource(context.effectiveSource)
            } else {
                // W-12, T13: bound to the load the context was built for; a stale seq activates nothing.
                context.loadSeq?.let { seq -> WatchProgressRepository.activateSourceFor(seq, context.effectiveSource) }
            }
        },
        refreshProgress = { profileId, source, changed, force -> WatchProgressRepository.refreshForSource(profileId, source, changed, force) },
        refreshWatched = WatchedRepository::refreshForSource,
        refreshProgressFor = { context, changed, force ->
            WatchProgressRepository.refreshForSource(context.profileId, context.effectiveSource, changed, force, context.loadSeq)
        },
        activateWatchedSourceFor = { context ->
            if (!IdentityGate.barrierMode) {
                WatchedRepository.activateSource(context.effectiveSource)
                false
            } else {
                // O1b D4: bound to the load the context was built for; a stale seq activates nothing.
                context.loadSeq?.let { seq -> WatchedRepository.activateSourceFor(seq, context.effectiveSource) } == true
            }
        },
        refreshWatchedFor = { context, _, force, owedSeq ->
            if (!IdentityGate.barrierMode) {
                WatchedRepository.refreshForSource(context.profileId, context.effectiveSource, force)
            } else {
                refreshWatchedFor(context.loadSeq, context.effectiveSource, force, owedSeq)
            }
        },
    )

    /**
     * O1b 4.22 F: the transition's watched refresh is the owner's `Request(Caller)` for its load and
     * source (WR.requestPull): it joins or starts the store's one job, never a second pull beside it.
     */
    internal suspend fun refreshWatchedFor(loadSeq: Long?, source: WatchProgressSource, force: Boolean, owedSeq: Long? = null): Boolean =
        loadSeq?.let { WatchedRepository.requestPull(it, source, snapshot = force, owedSeq = owedSeq) } ?: false

    /** O1b 4.24 P17 (3a1-1): the owner's owed progress run of load [seq]: the loaded profile's source, forced, bound to [seq]. */
    internal suspend fun owedProgressPull(seq: Long) {
        val slot = WatchStateOwner.view.value.takeIf { it.seq == seq }?.ref?.slot ?: return
        refreshSource(profileId = slot, force = true, owedSeq = seq)
    }

    @kotlin.concurrent.Volatile internal var beforeOwedContextForTest: (suspend () -> Unit)? = null // tests: 4.24 case 6

    fun ensureStarted() {
        val expectedGeneration = synchronized(startLock) { lifecycleGeneration }
        ensureStartedForGeneration(expectedGeneration)
    }

    private fun ensureStartedForGeneration(expectedGeneration: Long) {
        val generationIsCurrent = synchronized(startLock) {
            expectedGeneration == lifecycleGeneration
        }
        if (!generationIsCurrent) return

        ensureSourceStateLoaded()

        synchronized(startLock) {
            if (expectedGeneration != lifecycleGeneration) return
            if (observeJob?.isActive == true) return
            if (IdentityGate.barrierMode) {
                observeJob = scope.launch { observeOwnedTransitions() }
                return
            }
            observeJob = scope.launch {
                combine(
                    TrackingSettingsRepository.uiState,
                    TrackingProviderRegistry.connectedProviderIds,
                    AuthRepository.state,
                    ProfileRepository.state,
                ) { settings, connectedProviderIds, authState, profileState ->
                    buildContext(
                        profileId = profileState.activeProfile?.profileIndex
                            ?: ProfileRepository.activeProfileId,
                        requestedSource = settings.watchProgressSource,
                        connectedProviderIds = connectedProviderIds,
                        authState = authState,
                    )
                }
                    .distinctUntilChanged()
                    .collectLatest { context ->
                        if (automaticTransitionPauseCount.value > 0) return@collectLatest
                        try {
                            runTransition(
                                context = context,
                                refreshIfUnchanged = false,
                                forceSnapshot = true,
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            // Mirrors resumeAutomaticTransitions: a failed automatic transition
                            // must not take down the observe job (or, uncaught, the process).
                            log.e(error) { "Automatic source transition failed" }
                        }
                    }
            }
        }
    }

    /**
     * Ownership spec 2.6 (W-12), barrier mode: triggered by the owner's installs (the load seq),
     * not by the profile id. Each context waits for `Open`; a new load's first pull is the owner's
     * owed pull, a later change (source setting, provider, auth) is a transition bound to the seq.
     */
    private suspend fun observeOwnedTransitions() {
        combine(
            TrackingSettingsRepository.uiState,
            TrackingProviderRegistry.connectedProviderIds,
            AuthRepository.state,
            WatchStateOwner.view,
        ) { settings, connectedProviderIds, authState, view ->
            val slot = view.ref?.slot ?: return@combine null
            buildContext(
                profileId = slot,
                requestedSource = settings.watchProgressSource,
                connectedProviderIds = connectedProviderIds,
                authState = authState,
            ).copy(loadSeq = view.seq)
        }
            .distinctUntilChanged()
            .collectLatest { context ->
                if (context == null) return@collectLatest
                if (automaticTransitionPauseCount.value > 0) return@collectLatest
                WatchStateOwner.awaitOpen()
                try {
                    if (WatchStateOwner.isPullOwed()) {
                        WatchStateOwner.runOwedPullIfNeeded()
                    } else {
                        runTransition(context = context, refreshIfUnchanged = false, forceSnapshot = true)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    log.e(error) { "Automatic source transition failed" }
                }
            }
    }

    private fun ensureSourceStateLoaded() {
        ensureTrackingProvidersRegistered()
        TrackingProviderRegistry.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
    }

    suspend fun selectSource(
        profileId: Int,
        source: WatchProgressSource,
    ): WatchProgressSourceTransitionResult {
        val operationGeneration = synchronized(startLock) { lifecycleGeneration }
        ensureSourceStateLoadedForGeneration(operationGeneration)
        synchronized(startLock) {
            ensureCoordinatorGeneration(operationGeneration)
            TrackingSettingsRepository.setWatchProgressSource(source, profileId)
        }
        val context = currentContext(profileId)
        return try {
            runTransition(
                context = context,
                refreshIfUnchanged = false,
                forceSnapshot = true,
                expectedCoordinatorGeneration = operationGeneration,
            )
        } finally {
            ensureStartedForGeneration(operationGeneration)
        }
    }

    suspend fun refreshActiveSource(
        profileId: Int,
        force: Boolean = true,
    ): WatchProgressSourceTransitionResult = refreshSource(profileId, force, owedSeq = null)

    /** [owedSeq] (4.24 P17): set only by [owedProgressPull] (private, so no demand can pass one); the context is bound to that load. */
    private suspend fun refreshSource(
        profileId: Int,
        force: Boolean,
        owedSeq: Long?,
    ): WatchProgressSourceTransitionResult {
        val operationGeneration = synchronized(startLock) { lifecycleGeneration }
        ensureSourceStateLoadedForGeneration(operationGeneration)
        if (owedSeq != null) beforeOwedContextForTest?.invoke()
        val context = currentContext(profileId).let { if (owedSeq != null) it.copy(loadSeq = owedSeq) else it }
        return try {
            runTransition(
                context = context,
                refreshIfUnchanged = true,
                forceSnapshot = force,
                expectedCoordinatorGeneration = operationGeneration,
                owedSeq = owedSeq,
            )
        } finally {
            ensureStartedForGeneration(operationGeneration)
        }
    }

    private fun ensureSourceStateLoadedForGeneration(expectedGeneration: Long) {
        synchronized(startLock) {
            ensureCoordinatorGeneration(expectedGeneration)
        }
        ensureSourceStateLoaded()
        synchronized(startLock) {
            ensureCoordinatorGeneration(expectedGeneration)
        }
    }

    private fun ensureCoordinatorGeneration(expectedGeneration: Long) {
        if (expectedGeneration != lifecycleGeneration) {
            throw CancellationException("Watch progress source operation belongs to a cleared account")
        }
    }

    fun clearLocalState() {
        synchronized(startLock) {
            observeJob?.cancel()
            observeJob = null
            lifecycleGeneration += 1L
            runner.reset()
            automaticTransitionPauseCount.value = 0
            _uiState.value = WatchProgressSourceTransitionState()
        }
    }

    internal fun pauseAutomaticTransitions() {
        automaticTransitionPauseCount.incrementAndGet()
    }

    internal fun resumeAutomaticTransitions() {
        while (true) {
            val current = automaticTransitionPauseCount.value
            if (current == 0) return
            if (automaticTransitionPauseCount.compareAndSet(current, current - 1)) {
                if (current == 1) {
                    scope.launch {
                        val profileId = ProfileRepository.state.value.activeProfile?.profileIndex
                            ?: ProfileRepository.activeProfileId
                        try {
                            runTransition(
                                context = currentContext(profileId),
                                refreshIfUnchanged = false,
                                forceSnapshot = true,
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            log.e(error) { "Failed to replay source transition after profile sync" }
                        }
                    }
                }
                return
            }
        }
    }

    private suspend fun runTransition(
        context: WatchProgressSourceContext,
        refreshIfUnchanged: Boolean,
        forceSnapshot: Boolean,
        expectedCoordinatorGeneration: Long? = null,
        owedSeq: Long? = null,
    ): WatchProgressSourceTransitionResult {
        currentCoroutineContext().ensureActive()
        val transitionToken = synchronized(startLock) {
            if (
                expectedCoordinatorGeneration != null &&
                expectedCoordinatorGeneration != lifecycleGeneration
            ) {
                throw CancellationException("Watch progress source operation belongs to a cleared account")
            }
            TransitionToken(
                coordinatorGeneration = lifecycleGeneration,
                runnerGeneration = runner.currentGeneration(),
            )
        }

        return transitionStateMutex.withLock {
            currentCoroutineContext().ensureActive()
            val activeProfileId = ProfileRepository.state.value.activeProfile?.profileIndex
                ?: ProfileRepository.activeProfileId
            val resolvedContext = resolveSerializedWatchProgressContext(
                queuedContext = context,
                currentContext = currentContext(activeProfileId),
            ) ?: throw CancellationException("Watch progress source transition belongs to an inactive profile")
            if (IdentityGate.barrierMode && context.loadSeq != null && resolvedContext.loadSeq != context.loadSeq) {
                throw CancellationException("Watch progress source transition belongs to an earlier load")
            }
            val started = synchronized(startLock) {
                if (transitionToken.coordinatorGeneration != lifecycleGeneration) {
                    false
                } else {
                    _uiState.value = WatchProgressSourceTransitionState(
                        profileId = resolvedContext.profileId,
                        requestedSource = resolvedContext.requestedSource,
                        effectiveSource = resolvedContext.effectiveSource,
                        isRefreshing = true,
                        lastRefreshSucceeded = null,
                    )
                    true
                }
            }
            if (!started) {
                throw CancellationException("Watch progress source transition belongs to a cleared account")
            }

            val result = try {
                runner.transition(
                    context = resolvedContext,
                    refreshIfUnchanged = refreshIfUnchanged,
                    forceSnapshot = forceSnapshot,
                    transitionGeneration = transitionToken.runnerGeneration,
                    owedSeq = owedSeq,
                )
            } catch (error: Throwable) {
                synchronized(startLock) {
                    if (transitionToken.coordinatorGeneration == lifecycleGeneration) {
                        _uiState.value = _uiState.value.copy(
                            isRefreshing = false,
                            lastRefreshSucceeded = false,
                        )
                    }
                }
                throw error
            }
            val completed = synchronized(startLock) {
                if (transitionToken.coordinatorGeneration != lifecycleGeneration) {
                    false
                } else {
                    _uiState.value = _uiState.value.copy(
                        profileId = resolvedContext.profileId,
                        requestedSource = result.requestedSource,
                        effectiveSource = result.effectiveSource,
                        isRefreshing = false,
                        lastRefreshSucceeded = result.succeeded,
                    )
                    true
                }
            }
            if (!completed) {
                throw CancellationException("Watch progress source transition belongs to a cleared account")
            }
            if (!result.succeeded) {
                log.w {
                    "Source refresh incomplete for profile ${resolvedContext.profileId}: " +
                        "source=${resolvedContext.effectiveSource} progress=${result.progressRefreshed} " +
                        "watched=${result.watchedHistoryRefreshed}"
                }
            }
            // O1b2 W4 (BUG-295): the owed job attempts, once and in this hold, a context that changed while it ran (R-295a).
            val followUp = owedSeq?.let { OwedFollowUp.next(resolvedContext, currentContext(activeProfileId), automaticTransitionPauseCount.value > 0) }
            if (followUp != null) {
                fun publish(state: (WatchProgressSourceTransitionState) -> WatchProgressSourceTransitionState) = synchronized(startLock) {
                    if (transitionToken.coordinatorGeneration != lifecycleGeneration) throw CancellationException("Watch progress source transition belongs to a cleared account")
                    _uiState.value = state(_uiState.value)
                }
                publish { WatchProgressSourceTransitionState(followUp.profileId, followUp.requestedSource, followUp.effectiveSource, isRefreshing = true) }
                val next = try {
                    runner.transition(followUp, refreshIfUnchanged = false, forceSnapshot = true, transitionGeneration = transitionToken.runnerGeneration)
                } catch (error: Throwable) {
                    runCatching { publish { it.copy(isRefreshing = false, lastRefreshSucceeded = false) } }
                    throw error
                }
                publish { it.copy(requestedSource = next.requestedSource, effectiveSource = next.effectiveSource, isRefreshing = false, lastRefreshSucceeded = next.succeeded) }
                log.i { "owed follow-up ran source=${followUp.effectiveSource} succeeded=${next.succeeded}" + if (currentContext(activeProfileId) != followUp) "; a later change waits for the next trigger" else "" }
            }
            result
        }
    }

    private data class TransitionToken(
        val coordinatorGeneration: Long,
        val runnerGeneration: Long,
    )

    private fun buildContext(
        profileId: Int,
        requestedSource: WatchProgressSource,
        connectedProviderIds: Set<TrackingProviderId>,
        authState: AuthState,
    ): WatchProgressSourceContext = WatchProgressSourceContext(
        profileId = profileId,
        requestedSource = requestedSource,
        effectiveSource = effectiveWatchProgressSource(
            requestedSource = requestedSource,
            isProviderAuthenticated = { providerId ->
                providerId in connectedProviderIds &&
                    TrackingProviderRegistry.progressProvider(providerId) != null &&
                    TrackingProviderRegistry.watchedProvider(providerId) != null
            },
        ),
        isNuvioAuthenticated = authState is AuthState.Authenticated && !authState.isAnonymous,
    )

    private fun currentContext(profileId: Int): WatchProgressSourceContext = buildContext(
        profileId = profileId,
        requestedSource = TrackingSettingsRepository.uiState.value.watchProgressSource,
        connectedProviderIds = TrackingProviderRegistry.connectedProviderIdsSnapshot(),
        authState = AuthRepository.state.value,
    ).let { context ->
        if (!IdentityGate.barrierMode) {
            context
        } else {
            val view = WatchStateOwner.view.value
            context.copy(loadSeq = view.seq.takeIf { view.ref?.slot == profileId })
        }
    }

    /**
     * Refreshes one provider and, when that provider currently owns the active source, the
     * application read models built on top of it. Ported from upstream's
     * `TrackingProviderRefreshCoordinator` seam; no caller in Phase 1 (the Simkl settings UI is
     * upstream's only user) but it keeps the coordination rule unit-testable.
     */
    suspend fun refreshProviderAndActiveSource(
        profileId: Int,
        providerId: TrackingProviderId,
        refreshProvider: suspend () -> Boolean,
    ): Boolean = coordinateTrackingProviderRefresh(
        providerId = providerId,
        refreshProvider = refreshProvider,
        activeProviderId = {
            ensureSourceStateLoaded()
            currentContext(profileId).effectiveSource.providerId
        },
        refreshActiveReadModels = {
            refreshActiveSource(profileId = profileId, force = false).succeeded
        },
    )
}
