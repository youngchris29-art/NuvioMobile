package com.nuvio.app.core.identity

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.watchstate.WatchStateOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/*
 * Auth windows (fork-only): one closed window per top-level auth step chain, from the first
 * identity effect in it (a serial change, a wipe or an account-changing publish) to the end of the
 * chain. All calls come from the auth lane, which serializes them. Nothing calls this in W1; W2
 * wires AuthRepository's RealAuthEffects and the two AuthSessionDriver hooks to it.
 *
 * Design: docs/batch-scope-identity-spec.md, section 4.5 (revision 7).
 */
internal object IdentityImmediate {
    private val log = Logger.withTag("Identity")

    /** tvOS installs TvOsIdentityHooks.accountPublished (W2): ensureLoaded, add-on reset, fan-out. */
    @Volatile
    var onAccountPublished: (AccountKey) -> Unit = {}

    /**
     * Audit #3: run (synchronously, outside every lock) after any settle to Open under a new account
     * token, account or serial: tvOS re-stamps the displayed profile list (one place,
     * ProfileRepository.stampListForToken), so a same-account session change never leaves the list
     * under the old serial.
     */
    @Volatile
    var onAccountTokenSettled: (AccountToken) -> Unit = {}

    /** Run after any settle to Open with a changed account (5.7; revision 8: fired from IdentityRuntime). */
    @Volatile
    var afterAccountOpen: () -> Unit = {}

    /**
     * Review r3-3: the recovery run, under the same window and the apply lock, when a publish's hook
     * or auth write threw part-way (it may have loaded [failed]'s profiles). [shown] is the account
     * AuthRepository.state still shows. Default: re-run the publish hook for [shown], which reloads
     * its profiles, resets add-ons and fans out (5.7). W2 may install a stronger recovery.
     */
    @Volatile
    var recoverAfterFailedPublish: (failed: AccountKey, shown: AccountKey) -> Unit = { _, shown -> onAccountPublished(shown) }

    /** Set when a publish in the open window threw; read and cleared by [chainEnded]. Auth lane only. */
    @Volatile
    private var failedPublish: AccountKey? = null

    /** Where [afterAccountOpen] is launched: Default, fire-and-forget, outside every lock. */
    internal var afterOpenScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("IdentityImmediate"))

    /** Wraps AuthRepository.RealAuthEffects.wipeAccountData. */
    fun accountWipe(wipe: () -> Unit) {
        openOrRetarget(WindowCause.Wipe) // the wipe cover is up before the wipe body runs (P13a)
        try {
            IdentityLocks.withApply { ActiveProfileProvider.changing { IdentityLocks.inWindowBody { wipe() } } }
        } catch (t: Throwable) {
            // Rule B: a part-wiped store is a recovery state, cleared only by a completed wipe.
            IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.RecoveryRequired(RecoveryReason.FailedWipe)))
            throw t
        }
        IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WipeSucceeded))
    }

    /** Wraps AuthRepository.RealAuthEffects.publish: [write] is `_state.value = state`. */
    fun publishAuth(state: AuthState, write: () -> Unit) {
        val account = AccountKey.of(state)
        val model = IdentityRuntime.snapshot()
        // A publish during Recovery always goes through a window: only a successful one clears it (B18).
        if (model.window == null && model.recovery == null && account == model.latestAccount) {
            write()
            return
        }
        openOrRetarget(WindowCause.Publish)
        try {
            IdentityLocks.withApply { underHook(account) { ActiveProfileProvider.changing { IdentityLocks.inWindowBody { onAccountPublished(account) } } } }
            IdentityLocks.inWindowBody { write() }
        } catch (t: Throwable) {
            // The hook may have mutated profile state for [account] before it threw: chainEnded
            // must recover before the gate opens (review r3-3).
            failedPublish = account
            throw t
        }
        failedPublish = null
        // Review r2-1: the window's account is recorded only after the hook and the auth write
        // succeeded. If either throws, the window still holds (no token exists) and chainEnded
        // settles it on the account AuthRepository.state still shows.
        IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WindowAccount(account)))
    }

    /** Spec r8 (B24, B25): loads and credential contexts inside [hook] run under [account] (WorkAccountRule). */
    private inline fun underHook(account: AccountKey, recovery: Boolean = false, hook: () -> Unit) {
        IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.HookStarted(account, recovery)))
        try {
            hook()
        } finally {
            IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.HookEnded))
        }
    }

    /** Called by the auth driver before it updates its ticket whenever a reduction changes the live serial. */
    fun serialChanging() {
        openOrRetarget(WindowCause.SerialChange)
    }

    /** Called by the auth driver when a top-level step chain returns (also when it threw). */
    fun chainEnded() {
        val model = IdentityRuntime.snapshot()
        if (model.window == null) return
        val failed = failedPublish
        if (failed != null) {
            failedPublish = null
            recover(failed, model.latestAccount)
        }
        IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WindowClosed(SLOT_UNSET)))
    }

    /**
     * The gate never opens on an account whose hook failed part-way (reviews r3-3, r4-1). Recovery
     * runs once, inside the still-open window; if it succeeds the window settles on [shown] with
     * its state reloaded; if it also throws, the barrier enters Recovery(FailedPublish) (rule B):
     * the window closes, no token is minted and every commit is refused until a later publish
     * succeeds (B18) or a wipe completes (B19). P3: the barrier reaches Open or Recovery in this
     * same chainEnded.
     */
    private fun recover(failed: AccountKey, shown: AccountKey) {
        val recovered = try {
            IdentityLocks.withApply {
                underHook(shown, recovery = true) {
                    try {
                        ActiveProfileProvider.changing { IdentityLocks.inWindowBody { recoverAfterFailedPublish(failed, shown) } }
                    } finally {
                        WatchStateOwner.unloadUnless(shown) // R-REC: no load or rows of the failed account, even if recovery threw
                    }
                }
            }
            true
        } catch (t: Throwable) {
            log.e(t) { "[Identity] recovery after a failed publish threw; recovery required" }
            false
        }
        // W2 review r5 #1: the cleanup above only undoes the failed account's half-loaded memory.
        // The intended publish did not happen (the auth reducer keeps it as its pending target), so
        // the barrier stays in Recovery(FailedPublish) until that publish succeeds (the retry), or
        // another publish or a wipe supersedes it; it never reopens on the old account meanwhile.
        if (recovered) log.w { "[Identity] publish failed part-way; shown account restored, recovery required until the publish succeeds" }
        IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.RecoveryRequired(RecoveryReason.FailedPublish)))
    }

    /**
     * IdentityRuntime detects every settle to Open whose account differs from the last Open
     * period's (B12 here, or B7 when a drained account transition outlives its window) and the
     * effect runner calls this after the lock: [afterAccountOpen] on Default, fire-and-forget.
     */
    internal fun launchAfterAccountOpen() {
        val hook = afterAccountOpen
        afterOpenScope.launch {
            try {
                hook()
            } catch (t: Throwable) {
                log.e(t) { "[Identity] afterAccountOpen threw" }
            }
        }
    }

    /**
     * Opens a window of the kind WindowKindRule gives [cause], or retargets the open one (publish →
     * wipe); either revokes synchronously (result ignored: windows proceed closed). Auth lane only.
     */
    private fun openOrRetarget(cause: WindowCause) {
        val model = IdentityRuntime.snapshot()
        val open = model.window
        if (open == null) {
            IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WindowOpened(WindowKindRule.opening(cause, model.latestAccount))))
            return
        }
        val kind = WindowKindRule.within(open, cause, model.latestAccount)
        if (kind != open) IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WindowKindChanged(kind)))
    }

    /** Tests only. */
    internal fun resetForTest() {
        onAccountPublished = {}
        onAccountTokenSettled = {}
        afterAccountOpen = {}
        recoverAfterFailedPublish = { _, shown -> onAccountPublished(shown) }
        failedPublish = null
        afterOpenScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("IdentityImmediate"))
    }
}
