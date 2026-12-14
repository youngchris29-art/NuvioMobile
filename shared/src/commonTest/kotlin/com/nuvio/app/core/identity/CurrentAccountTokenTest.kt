package com.nuvio.app.core.identity

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 9f round 2 #1: `IdentityGate.isCurrentAccountToken`, the account half of `holdsForSelection`. A PIN pad
 *  for a token that is not the current account and auth serial is stale; a window or recovery on the
 *  same account is not a reason to close it. */
class CurrentAccountTokenTest {

    private val serial = 9L
    private val open = BarrierState.initial(2).copy(scope = IdentityScope(accountA, 2), latestAccount = accountA)

    @BeforeTest
    fun reset() {
        resetIdentityForTest(slot = 2, serial = serial)
        IdentityRuntime.setForTest(open)
    }

    @Test
    fun theCurrentAccountAndSerialHold() {
        assertTrue(IdentityGate.isCurrentAccountToken(AccountToken(accountA, serial)))
    }

    @Test
    fun nullAnotherAccountOrAnotherSerialDoNot() {
        assertFalse(IdentityGate.isCurrentAccountToken(null))
        assertFalse(IdentityGate.isCurrentAccountToken(AccountToken(accountB, serial)))
        assertFalse(IdentityGate.isCurrentAccountToken(AccountToken(accountA, serial + 1)))
        assertFalse(IdentityGate.isCurrentAccountToken(AccountToken(AccountKey.None, serial)))
    }

    @Test
    fun aNewAuthSerialMakesTheOldTokenStale() {
        val token = AccountToken(accountA, serial)
        IdentityRuntime.authSerial = { serial + 1 }
        assertFalse(IdentityGate.isCurrentAccountToken(token))
        assertTrue(IdentityGate.isCurrentAccountToken(AccountToken(accountA, serial + 1)))
    }

    @Test
    fun anAccountChangeMakesTheOldTokenStale() {
        IdentityRuntime.setForTest(open.copy(latestAccount = accountB))
        assertFalse(IdentityGate.isCurrentAccountToken(AccountToken(accountA, serial)))
        assertTrue(IdentityGate.isCurrentAccountToken(AccountToken(accountB, serial)))
    }

    @Test
    fun aWindowOrRecoveryOnTheSameAccountStillHolds() {
        val token = AccountToken(accountA, serial)
        for (kind in TransitionKind.entries) {
            IdentityRuntime.setForTest(open.copy(window = kind))
            assertTrue(IdentityGate.isCurrentAccountToken(token), "window $kind")
            assertFalse(IdentityGate.holdsForSelection(token), "holdsForSelection closes for window $kind")
        }
        for (reason in RecoveryReason.entries) {
            IdentityRuntime.setForTest(open.copy(recovery = reason))
            assertTrue(IdentityGate.isCurrentAccountToken(token), "recovery $reason")
        }
    }
}
