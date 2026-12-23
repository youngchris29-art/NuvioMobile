package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals

/** O2 B2 (2.4.5, I8; HD = A, B10): whose a queued stop is, against the drain owner's queue stamp. */
class PendingStopOwnerRuleTest {
    private val accountA = AccountKey.Account("account-a-marker")
    private val accountB = AccountKey.Account("account-b-marker")
    private val owner = ProfileRef(accountA, 1, Incarnation.Server("server-1-marker")).queueStamp()

    private fun stamp(account: AccountKey = accountA, slot: Int = 1, incarnation: Incarnation = Incarnation.Server("server-1-marker")) =
        ProfileRef(account, slot, incarnation).queueStamp()

    @Test
    fun theSameOwnersEntryIsSame() = assertEquals(PendingStopOwnership.Same, PendingStopOwnerRule.decide(stamp(), owner))

    @Test
    fun anotherAccountsEntryIsOther() = assertEquals(PendingStopOwnership.Other, PendingStopOwnerRule.decide(stamp(account = accountB), owner))

    @Test
    fun anotherSlotsEntryIsOther() = assertEquals(PendingStopOwnership.Other, PendingStopOwnerRule.decide(stamp(slot = 2), owner))

    @Test
    fun anotherServerIdsEntryIsOther() =
        assertEquals(PendingStopOwnership.Other, PendingStopOwnerRule.decide(stamp(incarnation = Incarnation.Server("server-2-marker")), owner))

    @Test
    fun aGuestRowAgainstAServerRowIsOther() =
        assertEquals(PendingStopOwnership.Other, PendingStopOwnerRule.decide(stamp(incarnation = Incarnation.Guest), owner))

    @Test
    fun twoGuestRowsOfOneGuestAccountAtOneSlotAreSame_knownLimit_B10() {
        val guestAccount = AccountKey.Guest("guest-account-marker")
        val firstRow = stamp(account = guestAccount, incarnation = Incarnation.Guest)
        val replacingRow = stamp(account = guestAccount, incarnation = Incarnation.Guest)
        assertEquals(PendingStopOwnership.Same, PendingStopOwnerRule.decide(firstRow, replacingRow))
    }

    @Test
    fun anotherGuestAccountsEntryIsOther() {
        val owner = stamp(account = AccountKey.Guest("guest-account-marker"), incarnation = Incarnation.Guest)
        val other = stamp(account = AccountKey.Guest("guest-other-marker"), incarnation = Incarnation.Guest)
        assertEquals(PendingStopOwnership.Other, PendingStopOwnerRule.decide(other, owner))
    }

    @Test
    fun anEntryWithNoStampIsLegacy() = assertEquals(PendingStopOwnership.Legacy, PendingStopOwnerRule.decide(null, owner))
}
