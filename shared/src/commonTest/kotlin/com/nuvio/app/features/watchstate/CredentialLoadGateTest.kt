package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** Spec 2.6.2 (O1a code round 5): the credential context ends on every exit path, tested through the real gate in barrier mode. */
class CredentialLoadGateTest {
    private val a = AccountKey.Account("a")
    private val b = AccountKey.Account("b")

    private fun open(account: AccountKey, slot: Int = 1): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(1),
    )

    private fun closed(s: BarrierState) = s.copy(window = TransitionKind.AccountWipe)
    private fun applying(s: BarrierState) =
        s.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 1))
    private fun recovery(s: BarrierState) = s.copy(recovery = RecoveryReason.FailedApply)

    @BeforeTest
    fun enter() {
        resetIdentityForTest(slot = 1, serial = 1, activeSlot = { 1 })
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true
        IdentityRuntime.setForTest(open(a))
    }

    private var savedWriters: List<LogWriter>? = null
    private val lines = mutableListOf<String>()

    private fun captureLogs() {
        savedWriters = Logger.config.logWriterList
        lines.clear()
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (tag == "WatchState") lines += message
            }
        })
    }

    private fun slowLines() = lines.filter { "credential load slow" in it }
    private fun refusedLines() = lines.filter { "credential load refused" in it }

    // The gate's rate limit is process-global and keyed by epoch, so each test names its own provider.
    /** A load of [provider] for slot 1 that advances [time] by [ms] inside the admitted load. */
    private fun slowLoad(time: TestTimeSource, ms: Long, provider: String = "trakt", asked: Int = 1): Boolean =
        CredentialLoadGate.load(provider, asked, null, loaded = { false }) { time.plusAssign(ms.milliseconds) }

    @Test
    fun aLoadOverFiftyMsLogsTheSlowLineOnce() {
        captureLogs()
        val time = TestTimeSource()
        CredentialLoadGate.clock = time
        assertTrue(slowLoad(time, 51, "p-once"))
        assertEquals(listOf("[WatchState] credential load slow provider=p-once site=load ms=51"), slowLines())
    }

    @Test
    fun aSecondSlowLoadForTheSameProviderInTheEpochLogsNothingNew() {
        captureLogs()
        val time = TestTimeSource()
        CredentialLoadGate.clock = time
        assertTrue(slowLoad(time, 51, "p-twice"))
        assertTrue(slowLoad(time, 80, "p-twice"))
        assertEquals(1, slowLines().size, lines.toString())
    }

    @Test
    fun aLoadOfExactlyFiftyMsLogsNoSlowLine() {
        captureLogs()
        val time = TestTimeSource()
        CredentialLoadGate.clock = time
        assertTrue(slowLoad(time, 50, "p-exact"))
        assertEquals(emptyList(), slowLines())
    }

    @Test
    fun aRefusedLoadStillLogsItsRefusalLineOnce() {
        captureLogs()
        val time = TestTimeSource()
        CredentialLoadGate.clock = time
        assertFalse(slowLoad(time, 51, "p-refused", asked = 2))
        assertFalse(slowLoad(time, 51, "p-refused", asked = 2))
        assertEquals(1, refusedLines().size, lines.toString())
        assertEquals(emptyList(), slowLines())
    }

    @AfterTest
    fun exit() {
        CredentialLoadGate.clock = TimeSource.Monotonic
        savedWriters?.let { Logger.setLogWriters(it) }
        savedWriters = null
        IdentityGate.barrierMode = false
        resetIdentityForTest()
    }

    /** Runs a gate load with [ctx] for slot 1; returns (admitted, ranTheLoad). */
    private fun tryLoad(ctx: CredentialContext?, asked: Int = 1): Pair<Boolean, Boolean> {
        var ran = false
        val admitted = CredentialLoadGate.load("trakt", asked, ctx, loaded = { false }) { ran = true }
        return admitted to ran
    }

    @Test
    fun controlWithoutAContextInOpenLoadsTheActiveSlot() {
        assertEquals(true to true, tryLoad(null))
        assertEquals(false to false, tryLoad(null, asked = 2))
    }

    @Test
    fun baseModeAlwaysLoads() {
        IdentityGate.barrierMode = false
        assertEquals(true to true, tryLoad(null, asked = 2))
    }

    @Test
    fun contextEndsWhenTheFanOutBodyThrows() {
        var captured: CredentialContext? = null
        assertFailsWith<IllegalStateException> {
            CredentialContext.during(1) { ctx -> captured = ctx; throw IllegalStateException("boom") }
        }
        assertNotNull(captured)
        // A fresh no-context load of slot 1 would load in Open; the stale context must refuse it instead.
        assertEquals(false to false, tryLoad(captured))
        // Control: a new live context for the same slot loads again.
        CredentialContext.during(1) { ctx -> assertEquals(true to true, tryLoad(ctx)) }
    }

    @Test
    fun contextEndsWhenTheFanOutBodyIsCancelled() {
        var captured: CredentialContext? = null
        assertFailsWith<CancellationException> {
            CredentialContext.during(1) { ctx -> captured = ctx; throw CancellationException("cancelled") }
        }
        assertNotNull(captured)
        assertEquals(false to false, tryLoad(captured))
    }

    @Test
    fun contextEndsWhenTheFanOutReturnsNormally() {
        var captured: CredentialContext? = null
        CredentialContext.during(1) { ctx -> captured = ctx }
        assertEquals(false to false, tryLoad(captured))
    }

    @Test
    fun liveContextLoadsItsSlotInAnyPhaseAndOnlyItsSlot() {
        val base = open(a)
        for (state in listOf(base, closed(base), applying(base), recovery(base))) {
            IdentityRuntime.setForTest(state)
            CredentialContext.during(1) { ctx ->
                assertEquals(true to true, tryLoad(ctx, asked = 1), "phase=${state.phase}")
                assertEquals(false to false, tryLoad(ctx, asked = 2), "other slot, phase=${state.phase}")
            }
        }
    }

    @Test
    fun callerWithoutAContextIsRefusedInClosedApplyingAndRecovery() {
        val base = open(a)
        for (state in listOf(closed(base), applying(base), recovery(base))) {
            IdentityRuntime.setForTest(state)
            assertEquals(false to false, tryLoad(null), "phase=${state.phase}")
        }
    }

    @Test
    fun oldAccountContextWithTheSameSlotIsRefusedAfterTheBarrierSwitchesAccount() {
        CredentialContext.during(1) { ctx ->
            assertEquals(a, ctx.account)
            assertTrue(IdentityLocks.withCommit { CredentialContext.isLiveLocked(ctx) })
            assertEquals(true to true, tryLoad(ctx))
            // The barrier moves to account B (slot 1 again) while the old fan-out's context is still live.
            IdentityRuntime.setForTest(applying(open(b)))
            assertEquals(false to false, tryLoad(ctx))
            IdentityRuntime.setForTest(open(b))
            assertEquals(false to false, tryLoad(ctx))
            // Control: a context minted under B loads.
            CredentialContext.during(1) { ctxB ->
                assertEquals(b, ctxB.account)
                assertFalse(ctxB === ctx)
                IdentityRuntime.setForTest(applying(open(b)))
                assertEquals(true to true, tryLoad(ctxB))
            }
        }
    }
}
