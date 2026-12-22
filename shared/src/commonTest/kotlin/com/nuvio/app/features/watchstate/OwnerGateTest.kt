package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * O2 B1a (docs/batch-open-reports-spec-o2.md section 4, 2.5.5): [OwnerGate.holds] over the captured ref
 * (equal, another account, another slot, another incarnation, none) × the phase (Open, Closed, Applying,
 * Recovery), on the real owner ([OwnerFixture]: slot 1 loaded, slot 2 listed). It holds only for the
 * loaded ref while the barrier is Open. Accounts and ids are made up.
 */
class OwnerGateTest {
    private lateinit var loaded: ProfileRef

    @BeforeTest
    fun enter() {
        loaded = OwnerFixture.enter(slot = 1, rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
    }

    @AfterTest
    fun leave() = OwnerFixture.exit()

    private fun holds(ref: ProfileRef): Boolean = IdentityLocks.withCommit { OwnerGate.holds(PlaybackOwner(ref)) }

    private val refs: Map<String, (ProfileRef) -> ProfileRef> = mapOf(
        "equal" to { it },
        "another account" to { it.copy(account = AccountKey.Account("user-fake-other")) },
        "another slot" to { it.copy(slot = 2) },
        "another incarnation" to { it.copy(incarnation = Incarnation.Server("srv-fake-replaced")) },
    )

    @Test
    fun holdsOnlyForTheLoadedRefWhileOpen() {
        val open = IdentityRuntime.snapshot()
        val phases = mapOf(
            "Open" to open,
            "Closed" to open.copy(window = TransitionKind.ProfileSelect),
            "Applying" to open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
            "Recovery" to open.copy(recovery = RecoveryReason.FailedApply),
        )
        for ((phaseName, state) in phases) for ((refName, make) in refs) {
            IdentityRuntime.setForTest(state)
            val expected = phaseName == "Open" && refName == "equal"
            assertEquals(expected, holds(make(loaded)), "phase=$phaseName ref=$refName")
            IdentityRuntime.setForTest(open)
        }
    }

    @Test
    fun nothingCapturedHoldsNothing() {
        IdentityGate.barrierMode = false
        try {
            assertFalse(holds(loaded), "base mode captures nothing, so no owner holds")
        } finally {
            IdentityGate.barrierMode = true
        }
    }

    @Test
    fun aSwitchToAnotherSlotEndsTheHold() {
        assertEquals(true, holds(loaded))
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.row(2))
        OwnerFixture.loadInApply(2)
        assertFalse(holds(loaded), "slot 2 is loaded: slot 1's owner no longer holds")
    }
}
