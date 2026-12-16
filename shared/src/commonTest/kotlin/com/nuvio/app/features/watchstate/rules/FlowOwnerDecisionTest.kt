package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Spec 2.6.2 (O1a r6, BJ): every input combination of [FlowOwnerDecision.decide], against an
 * independent oracle written from the documented order (refused, slot, account, then the spent
 * token when one is given, else the generation), plus named rows for the documented cases.
 */
class FlowOwnerDecisionTest {
    private val acctA = AccountKey.Account("a")
    private val acctB = AccountKey.Account("b")
    private val guest = AccountKey.Guest("g")
    private val accounts: List<AccountKey> = listOf(acctA, acctB, guest, AccountKey.None)
    private val slots = listOf(1, 2)
    private val generations = listOf(3L, 4L)
    private val tokenHeld: List<Boolean?> = listOf(null, true, false)

    private val captured = FlowOwnerKey(slot = 1, generation = 3L, account = acctA)

    private fun drop(why: FlowOwnerDrop) = FlowOwnerVerdict.Drop(why)

    private fun oracle(c: FlowOwnerKey?, live: FlowOwnerKey, held: Boolean?): FlowOwnerVerdict {
        if (c == null) return drop(FlowOwnerDrop.Refused)
        if (c.slot != live.slot) return drop(FlowOwnerDrop.OtherSlot)
        if (c.account != live.account) return drop(FlowOwnerDrop.OtherAccount)
        if (held != null) return if (held) FlowOwnerVerdict.Act else drop(FlowOwnerDrop.NewSignIn)
        return if (c.generation != live.generation) drop(FlowOwnerDrop.NewSignIn) else FlowOwnerVerdict.Act
    }

    @Test
    fun everyCombinationMatchesTheDocumentedOrder() {
        var cases = 0
        val captures: List<FlowOwnerKey?> = listOf(null) + slots.flatMap { s ->
            generations.flatMap { g -> accounts.map { a -> FlowOwnerKey(s, g, a) } }
        }
        for (c in captures) {
            for (ls in slots) for (lg in generations) for (la in accounts) for (held in tokenHeld) {
                val live = FlowOwnerKey(ls, lg, la)
                assertEquals(oracle(c, live, held), FlowOwnerDecision.decide(c, live, held), "captured=$c live=$live spentTokenHeld=$held")
                cases++
            }
        }
        assertEquals((1 + slots.size * generations.size * accounts.size) * slots.size * generations.size * accounts.size * tokenHeld.size, cases)
    }

    @Test
    fun aNullCaptureIsRefusedWhateverElseIsTrue() {
        for (held in tokenHeld) {
            assertEquals(drop(FlowOwnerDrop.Refused), FlowOwnerDecision.decide(null, captured, held))
            assertEquals(drop(FlowOwnerDrop.Refused), FlowOwnerDecision.decide(null, FlowOwnerKey(9, 9L, AccountKey.None), held))
        }
    }

    @Test
    fun anotherSlotIsOtherSlotEvenWhenAccountAndGenerationDiffer() {
        val live = FlowOwnerKey(slot = 2, generation = 4L, account = acctB)
        for (held in tokenHeld) assertEquals(drop(FlowOwnerDrop.OtherSlot), FlowOwnerDecision.decide(captured, live, held))
    }

    @Test
    fun anotherAccountOnTheSameSlotIsOtherAccountForAccountGuestAndNone() {
        for (other in listOf(acctB, guest, AccountKey.None)) {
            for (generation in generations) for (held in tokenHeld) {
                val live = FlowOwnerKey(1, generation, other)
                assertEquals(drop(FlowOwnerDrop.OtherAccount), FlowOwnerDecision.decide(captured, live, held), "live account $other generation $generation held $held")
            }
        }
    }

    @Test
    fun aGuestCaptureAgainstAnAccountOrNoneIsAnotherAccount() {
        val guestOwner = FlowOwnerKey(1, 3L, guest)
        assertEquals(drop(FlowOwnerDrop.OtherAccount), FlowOwnerDecision.decide(guestOwner, FlowOwnerKey(1, 3L, acctA)))
        assertEquals(drop(FlowOwnerDrop.OtherAccount), FlowOwnerDecision.decide(guestOwner, FlowOwnerKey(1, 3L, AccountKey.None)))
        assertEquals(FlowOwnerVerdict.Act, FlowOwnerDecision.decide(guestOwner, FlowOwnerKey(1, 3L, guest)))
    }

    @Test
    fun aDifferentGenerationOnTheSameSlotAndAccountIsANewSignIn() {
        assertEquals(drop(FlowOwnerDrop.NewSignIn), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 4L, acctA)))
        assertEquals(drop(FlowOwnerDrop.NewSignIn), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 2L, acctA)))
    }

    @Test
    fun theSameKeyActs() {
        assertEquals(FlowOwnerVerdict.Act, FlowOwnerDecision.decide(captured, captured))
    }

    @Test
    fun aHeldSpentTokenIgnoresTheGenerationEitherWay() {
        assertEquals(FlowOwnerVerdict.Act, FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 3L, acctA), spentTokenHeld = true))
        assertEquals(FlowOwnerVerdict.Act, FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 99L, acctA), spentTokenHeld = true))
    }

    @Test
    fun aSpentTokenNoLongerHeldIsANewSignInEvenAtTheSameGeneration() {
        assertEquals(drop(FlowOwnerDrop.NewSignIn), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 3L, acctA), spentTokenHeld = false))
        assertEquals(drop(FlowOwnerDrop.NewSignIn), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 99L, acctA), spentTokenHeld = false))
    }

    @Test
    fun theTokenPathStillChecksSlotAndAccountFirst() {
        assertEquals(drop(FlowOwnerDrop.OtherSlot), FlowOwnerDecision.decide(captured, FlowOwnerKey(2, 3L, acctA), spentTokenHeld = true))
        assertEquals(drop(FlowOwnerDrop.OtherAccount), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 3L, acctB), spentTokenHeld = true))
        assertEquals(drop(FlowOwnerDrop.OtherSlot), FlowOwnerDecision.decide(captured, FlowOwnerKey(2, 3L, acctB), spentTokenHeld = true))
    }

    @Test
    fun theOrderIsRefusedThenSlotThenAccountThenTokenOrGeneration() {
        // Everything differs: the first rule in the order names the drop.
        val live = FlowOwnerKey(2, 4L, acctB)
        assertEquals(drop(FlowOwnerDrop.OtherSlot), FlowOwnerDecision.decide(captured, live))
        // Slot equal, account and generation differ: account first.
        assertEquals(drop(FlowOwnerDrop.OtherAccount), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 4L, acctB)))
        // Slot and account equal: the generation (or the token) decides.
        assertEquals(drop(FlowOwnerDrop.NewSignIn), FlowOwnerDecision.decide(captured, FlowOwnerKey(1, 4L, acctA)))
    }
}
