package com.nuvio.app.features.watchstate

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.watchstate.rules.CredentialContextInput
import com.nuvio.app.features.watchstate.rules.CredentialLoad
import com.nuvio.app.features.watchstate.rules.CredentialLoadDecision
import com.nuvio.app.features.watchstate.rules.CredentialPhase
import kotlin.time.TimeSource

/**
 * Spec 2.6.2 (O1a code round 5): the one place Trakt's and MDBList's sign-in stores ask whether a
 * slot's credentials may become the live ones ([CredentialLoadDecision]). The decision and the load
 * run in one commit section, so no phase change or context end falls between them. Base mode loads
 * as before.
 */
internal object CredentialLoadGate {
    private val log = Logger.withTag("WatchState")
    private var loggedEpoch: IdentityEpoch = IdentityEpoch.Initial
    private val logged = mutableSetOf<String>()
    private const val SLOW_LOAD_MS = 50L

    /** The clock the slow-load line is timed on; tests install a fake. */
    internal var clock: TimeSource = TimeSource.Monotonic

    /** Loads through [load] when admitted; true when loaded or already held, false when refused. */
    fun load(provider: String, asked: Int, context: CredentialContext?, loaded: () -> Boolean, load: () -> Unit): Boolean {
        if (!IdentityGate.barrierMode) {
            load()
            return true
        }
        return IdentityLocks.withCommit {
            val model = IdentityRuntime.snapshot()
            val phase = when (model.phase) {
                IdentityPhase.Open, is IdentityPhase.Draining -> CredentialPhase.Open
                is IdentityPhase.Applying -> CredentialPhase.Applying
                is IdentityPhase.Closed -> CredentialPhase.Closed
                is IdentityPhase.Recovery -> CredentialPhase.Recovery
            }
            val input = when {
                context == null -> CredentialContextInput.None
                CredentialContext.isLiveLocked(context) -> CredentialContextInput.Current(context.account, context.slot)
                else -> CredentialContextInput.Stale
            }
            val active = IdentityRuntime.activeSlot()
            when (val decision = CredentialLoadDecision.decide(asked, active, model.latestAccount, phase, input, loaded())) {
                CredentialLoad.Load -> {
                    // A stalled storage read (MDBList's Keychain) holds the commit lock: make it visible.
                    timed(provider, "load") { load() }
                    true
                }
                CredentialLoad.Keep -> true
                is CredentialLoad.Refuse -> {
                    if (firstThisEpoch(model.epoch, "$provider|$asked|${decision.why}")) {
                        log.i { "[WatchState] credential load refused provider=$provider asked=$asked active=$active phase=$phase reason=${decision.why}" }
                    }
                    false
                }
            }
        }
    }

    /**
     * Under the commit lock: runs [block] and logs, once per epoch and site, a run over 50 ms. Every
     * storage read or write that runs under the identity lock goes through it (the credential load;
     * O1a r6: a completion's watched save, a disconnect's stop clear).
     */
    fun <T> timed(provider: String, site: String, block: () -> T): T = IdentityLocks.withCommit {
        val started = clock.markNow()
        val result = block()
        val ms = started.elapsedNow().inWholeMilliseconds
        if (ms > SLOW_LOAD_MS && firstThisEpoch(IdentityRuntime.snapshot().epoch, "$provider|$site|slow")) {
            log.i { "[WatchState] credential load slow provider=$provider site=$site ms=$ms" }
        }
        result
    }

    /** Under the commit lock: true the first time [key] is seen in [epoch] (the log lines' rate limit). */
    private fun firstThisEpoch(epoch: IdentityEpoch, key: String): Boolean {
        if (epoch != loggedEpoch) { loggedEpoch = epoch; logged.clear() }
        return logged.add(key)
    }
}
