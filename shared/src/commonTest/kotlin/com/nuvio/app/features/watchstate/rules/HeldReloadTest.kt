package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.features.watchstate.Incarnation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * BUG-304 (docs/batch-open-reports-spec-bug304.md, revision 4, sections 3 and 9): the pure decision table of
 * [HeldReload]. Rows T1 to T14 and T3b, the key's four fields, the state x event x read enumeration against a
 * reference oracle that encodes the table directly, gen monotonicity, the alternating-rows retry bound and the two
 * timer schedules. Made-up values only.
 */
class HeldReloadTest {

    // ---- fixtures ---------------------------------------------------------------------------------------------

    private val tokenA = AccountToken(AccountKey.Account("acct-test"), 1)
    private val tokenB = AccountToken(AccountKey.Account("acct-test"), 2)

    private fun key(
        id: String = "srv-k",
        slot: Int = 2,
        pin: Boolean = false,
        token: AccountToken = tokenA,
    ) = ReloadKey(token, slot, id, pin)

    private val k = key("srv-k")
    private val k2 = key("srv-k2")

    private val landed1: LandedKey = 2 to Incarnation.Server("srv-k")
    private val landed2: LandedKey = 3 to Incarnation.Server("srv-other")

    private val newTicket = 42L
    private val inFlightTicket = 7L

    private fun state(
        asked: ReloadKey? = null,
        ticket: Long? = null,
        retries: Int = HeldReload.MAX_REFUSAL_RETRIES,
        gen: Long = 5,
        selfHeal: LandedKey? = null,
    ) = HeldRequest(asked = asked, ticket = ticket, retriesLeft = retries, gen = gen, selfHealAsked = selfHeal)

    private fun step(s: HeldRequest, e: HeldEvent, ticket: Long = newTicket) = HeldReload.next(s, e, ticket)

    private fun assertUnchanged(s: HeldRequest, e: HeldEvent, msg: String) {
        val (next, action) = step(s, e)
        assertEquals(s, next, "$msg: state must be identical")
        assertEquals(HeldAction.None, action, "$msg: no action")
    }

    /** "Request key": asked, this ticket, gen + 1; the rest as given. */
    private fun requested(s: HeldRequest, key: ReloadKey, ticket: Long = newTicket, selfHeal: LandedKey? = s.selfHealAsked) =
        s.copy(asked = key, ticket = ticket, gen = s.gen + 1, selfHealAsked = selfHeal)

    private val heldReads = listOf<KeyRead>(KeyRead.Absent, KeyRead.Unstamped, KeyRead.Key(k), KeyRead.Key(k2))

    // ---- the key ----------------------------------------------------------------------------------------------

    @Test
    fun flippingTokenAloneMakesADifferentKey() {
        assertNotEquals(k, key(token = tokenB), "a different token is a different key")
    }

    @Test
    fun flippingSlotAloneMakesADifferentKey() {
        assertNotEquals(k, key(slot = 3), "a different slot is a different key")
    }

    @Test
    fun flippingIdAloneMakesADifferentKey() {
        assertNotEquals(k, key(id = "srv-k2"), "two keys differing only by id are not equal")
    }

    @Test
    fun flippingPinAloneMakesADifferentKey() {
        assertNotEquals(k, key(pin = true), "a different PIN state is a different key")
    }

    @Test
    fun identicalFieldsMakeAnEqualKey() {
        assertEquals(k, key(), "the same four fields are the same key")
        assertEquals(k.hashCode(), key().hashCode(), "equal keys hash equal")
    }

    @Test
    fun aBlankIdIsAValidKey() {
        val guest = key(id = "")
        assertEquals(guest, key(id = ""), "blank-id keys compare by their other fields")
        assertNotEquals(guest, key(id = "srv-k"), "a blank id differs from a server id")
        val (next, action) = step(state(), HeldEvent.Changed(KeyRead.Key(guest)))
        assertEquals(HeldAction.Request(guest), action, "a guest row is requested like any other")
        assertEquals(guest, next.asked, "the guest key is the asked key")
    }

    @Test
    fun reloadKeyToStringIsRedacted() {
        assertEquals("ReloadKey(slot=2)", k.toString(), "toString shows the slot only")
        assertEquals("ReloadKey(slot=7)", key(slot = 7, id = "srv-secret").toString(), "slot 7")
        val text = key(id = "srv-secret").toString()
        assertFalse(text.contains("srv-secret"), "no id in toString")
        assertFalse(text.contains("acct-test"), "no token in toString")
    }

    @Test
    fun changedWithAnyFlippedKeyFieldRequestsWhileTheOldKeyIsInFlight() {
        val flips = listOf(key(token = tokenB), key(slot = 3), key(id = "srv-k2"), key(pin = true))
        for (flipped in flips) {
            val s = state(asked = k, ticket = inFlightTicket)
            val (next, action) = step(s, HeldEvent.Changed(KeyRead.Key(flipped)))
            assertEquals(HeldAction.Request(flipped), action, "a flipped key in flight asks (T14), not T13: $flipped")
            assertEquals(requested(s, flipped), next, "state for $flipped")
        }
    }

    // ---- T1 ---------------------------------------------------------------------------------------------------

    @Test
    fun t1_clearedResetsEverythingButGenWhichGoesUpByOne() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 1, gen = 5, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.Cleared)
        assertEquals(HeldRequest(gen = 6), next, "asked, ticket, selfHealAsked null, retries 3, gen + 1")
        assertEquals(HeldAction.None, action, "no action")
    }

    @Test
    fun t1_clearedFromAnEmptyStateStillBumpsGen() {
        val (next, action) = step(state(gen = 5), HeldEvent.Cleared)
        assertEquals(HeldRequest(gen = 6), next, "gen 5 -> 6 even from empty")
        assertEquals(HeldAction.None, action, "no action")
    }

    @Test
    fun t1_clearedRestoresRetriesToThree() {
        val (next, _) = step(state(asked = k, retries = 0, gen = 9), HeldEvent.Cleared)
        assertEquals(3, next.retriesLeft, "retries back to 3")
        assertEquals(10, next.gen, "gen 10")
    }

    // ---- T2 ---------------------------------------------------------------------------------------------------

    @Test
    fun t2_anEndWithAnotherTicketIsStaleInEveryFlavour() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2, selfHeal = landed1)
        for (refused in listOf(true, false)) for (held in listOf(true, false)) {
            assertUnchanged(s, HeldEvent.Ended(inFlightTicket + 1, refused, held), "T2 refused=$refused held=$held")
        }
    }

    @Test
    fun t2_anEndWhenNothingIsInFlightIsStale() {
        val s = state(asked = k, ticket = null)
        for (refused in listOf(true, false)) for (held in listOf(true, false)) {
            assertUnchanged(s, HeldEvent.Ended(inFlightTicket, refused, held), "T2 no ticket refused=$refused held=$held")
        }
    }

    @Test
    fun t2_beatsT3AndT5ForAStaleRefusedHeldEnd() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 3)
        assertUnchanged(s, HeldEvent.Ended(99, refused = true, held = true), "stale refused+held spends no retry and schedules nothing")
    }

    // ---- T3 / T3b ---------------------------------------------------------------------------------------------

    @Test
    fun t3_aNotRefusedEndClearsTheTicketOnly() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2, selfHeal = landed1)
        for (held in listOf(true, false)) {
            val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = false, held = held))
            assertEquals(s.copy(ticket = null, gen = 6), next, "T3 held=$held: ticket null, gen + 1, retries untouched")
            assertEquals(HeldAction.None, action, "T3 held=$held: no action")
        }
    }

    @Test
    fun t3b_aRefusalWhileLoadedSpendsNoRetryAndSchedulesNothing() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 3, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = false))
        assertEquals(s.copy(ticket = null, gen = 6), next, "T3b: ticket null, gen + 1, retries still 3, selfHealAsked kept")
        assertEquals(HeldAction.None, action, "T3b: no backoff")
    }

    @Test
    fun t3b_beatsT4ForALoadedRefusalWithNoRetriesLeft() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 0)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = false))
        assertEquals(s.copy(ticket = null, gen = 6), next, "T3b with 0 left is still just ticket null")
        assertEquals(HeldAction.None, action, "no action")
    }

    // ---- T4 / T5 ----------------------------------------------------------------------------------------------

    @Test
    fun t4_aHeldRefusalWithNoRetriesLeftGivesNoAction() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 0)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = true))
        assertEquals(s.copy(ticket = null, gen = 6), next, "T4: ticket null, gen + 1, retries stays 0")
        assertEquals(HeldAction.None, action, "T4: no backoff")
    }

    @Test
    fun t5_firstRefusalBacksOffTwoSecondsAndSpendsOne() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 3)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = true))
        assertEquals(s.copy(ticket = null, retriesLeft = 2, gen = 6), next, "T5 retries 3 -> 2")
        assertEquals(HeldAction.Backoff(k, 6, 2_000L), action, "backoff of asked at the new gen, 2000 ms")
    }

    @Test
    fun t5_secondRefusalBacksOffFiveSeconds() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = true))
        assertEquals(s.copy(ticket = null, retriesLeft = 1, gen = 6), next, "T5 retries 2 -> 1")
        assertEquals(HeldAction.Backoff(k, 6, 5_000L), action, "5000 ms")
    }

    @Test
    fun t5_thirdRefusalBacksOffTenSecondsAndLeavesNone() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 1)
        val (next, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = true))
        assertEquals(s.copy(ticket = null, retriesLeft = 0, gen = 6), next, "T5 retries 1 -> 0")
        assertEquals(HeldAction.Backoff(k, 6, 10_000L), action, "10000 ms")
    }

    @Test
    fun t5_backoffTableIsTwoFiveTenSeconds() {
        assertEquals(listOf(2_000L, 5_000L, 10_000L), HeldReload.BACKOFF_MS, "the schedule")
        assertEquals(3, HeldReload.MAX_REFUSAL_RETRIES, "three retries")
    }

    @Test
    fun t5_backoffCarriesTheAskedKeyNotTheOneInTheEvent() {
        val s = state(asked = k2, ticket = inFlightTicket, retries = 3)
        val (_, action) = step(s, HeldEvent.Ended(inFlightTicket, refused = true, held = true))
        assertEquals(HeldAction.Backoff(k2, 6, 2_000L), action, "asked is k2")
    }

    // ---- T6 / T7 ----------------------------------------------------------------------------------------------

    @Test
    fun t6_anOlderGenDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 4, KeyRead.Key(k), held = true), "T6 old gen")
    }

    @Test
    fun t6_aNewerGenDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 6, KeyRead.Key(k), held = true), "T6 gen ahead")
    }

    @Test
    fun t6_aLoadThatIsNotHeldDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = false), "T6 not held")
    }

    @Test
    fun t6_aRequestStillInFlightDoesNothing() {
        assertUnchanged(
            state(asked = k, ticket = inFlightTicket, gen = 5),
            HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = true),
            "T6 in flight",
        )
    }

    @Test
    fun t6_aBackoffForAnotherKeyThanAskedDoesNothing() {
        assertUnchanged(state(asked = k2, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = true), "T6 asked != key")
    }

    @Test
    fun t6_nothingAskedYetDoesNothing() {
        assertUnchanged(state(asked = null, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = true), "T6 asked null")
    }

    @Test
    fun t6_aReadOfAbsentDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Absent, held = true), "T6 Absent")
    }

    @Test
    fun t6_aReadOfUnstampedDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Unstamped, held = true), "T6 Unstamped")
    }

    @Test
    fun t6_aReadOfADifferentKeyDoesNothing() {
        assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Key(k2), held = true), "T6 read k2")
    }

    @Test
    fun t6_aReadThatDiffersInOneFieldOnlyDoesNothing() {
        for (flipped in listOf(key(token = tokenB), key(slot = 3), key(id = "srv-k2"), key(pin = true))) {
            assertUnchanged(state(asked = k, gen = 5), HeldEvent.Rearm(k, 5, KeyRead.Key(flipped), held = true), "T6 read $flipped")
        }
    }

    @Test
    fun t7_aMatchingRearmRequestsTheKey() {
        val s = state(asked = k, ticket = null, retries = 2, gen = 5, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = true))
        assertEquals(requested(s, k), next, "T7: asked k, new ticket, gen + 1, retries and selfHealAsked untouched")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t7_aRearmDoesNotResetTheRetries() {
        val s = state(asked = k, retries = 0, gen = 5)
        val (next, _) = step(s, HeldEvent.Rearm(k, 5, KeyRead.Key(k), held = true))
        assertEquals(0, next.retriesLeft, "retries stay at 0")
    }

    // ---- T8 / T9 ----------------------------------------------------------------------------------------------

    @Test
    fun t8_anAbsentReadWhileInFlightMakesThatRequestsEndStale() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2, selfHeal = landed1)
        for (e in listOf(HeldEvent.Changed(KeyRead.Absent), HeldEvent.Ask(KeyRead.Absent), HeldEvent.Retry(KeyRead.Absent))) {
            val (next, action) = step(s, e)
            assertEquals(s.copy(ticket = null, gen = 6), next, "T8 $e: ticket null, gen + 1, retries NOT reset")
            assertEquals(HeldAction.None, action, "T8 $e: no action")
        }
    }

    @Test
    fun t8_theOldEndAfterAnAbsentReadSpendsNothing() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 3)
        val (afterAbsent, _) = step(s, HeldEvent.Changed(KeyRead.Absent))
        assertUnchanged(afterAbsent, HeldEvent.Ended(inFlightTicket, refused = true, held = true), "the SlotGone refusal is stale (T2)")
    }

    @Test
    fun t8_beatsT10ForARetryWithAbsent() {
        val s = state(asked = k, ticket = inFlightTicket)
        val (next, action) = step(s, HeldEvent.Retry(KeyRead.Absent))
        assertEquals(HeldAction.None, action, "Retry(Absent) requests nothing")
        assertEquals(null, next.ticket, "the ticket is cleared")
    }

    @Test
    fun t8_anAbsentReadWithNothingInFlightStillBumpsGenAndKeepsTheRest() {
        // Spec section 3 lists T8 among the rows that bump gen, so the literal reading bumps it even when
        // the ticket was already null (the bump also invalidates a pending backoff made before the absence).
        val s = state(asked = k, ticket = null, retries = 2, gen = 5)
        val (next, action) = step(s, HeldEvent.Changed(KeyRead.Absent))
        assertEquals(s.copy(gen = 6), next, "T8: gen + 1, nothing else")
        assertEquals(HeldAction.None, action, "no action")
    }

    @Test
    fun t9_anUnstampedReadAsksForNothingForAllFourReadEvents() {
        val events = listOf(
            HeldEvent.Changed(KeyRead.Unstamped),
            HeldEvent.Ask(KeyRead.Unstamped),
            HeldEvent.Retry(KeyRead.Unstamped),
            HeldEvent.SelfHeal(KeyRead.Unstamped, landed1),
        )
        for (s in listOf(state(), state(asked = k, ticket = inFlightTicket, retries = 1), state(asked = k, selfHeal = landed1))) {
            for (e in events) assertUnchanged(s, e, "T9 $e")
        }
    }

    @Test
    fun t9_selfHealWithNoRowAsksForNothing() {
        for (s in listOf(state(), state(asked = k, ticket = inFlightTicket), state(asked = k, selfHeal = landed1))) {
            assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Absent, landed1), "T9 SelfHeal(Absent)")
            assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Absent, landed2), "T9 SelfHeal(Absent), another landed key")
        }
    }

    @Test
    fun t9_selfHealWithAbsentDoesNotClearTheInFlightTicketLikeT8Does() {
        val s = state(asked = k, ticket = inFlightTicket)
        val (next, _) = step(s, HeldEvent.SelfHeal(KeyRead.Absent, landed1))
        assertEquals(inFlightTicket, next.ticket, "ticket kept")
    }

    // ---- T10 --------------------------------------------------------------------------------------------------

    @Test
    fun t10_aRetryWithAKeyAlwaysRequestsEvenWhenThatKeyIsInFlight() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.Retry(KeyRead.Key(k)))
        assertEquals(requested(s, k), next, "T10 requests k past the dedup")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t10_aRetryAfterTheRequestEndedRequestsAgain() {
        val s = state(asked = k, ticket = null)
        val (next, action) = step(s, HeldEvent.Retry(KeyRead.Key(k)))
        assertEquals(requested(s, k), next, "T10 ended")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t10_aRetryWithADifferentKeyRequestsIt() {
        val s = state(asked = k, ticket = inFlightTicket)
        val (next, action) = step(s, HeldEvent.Retry(KeyRead.Key(k2)))
        assertEquals(requested(s, k2), next, "T10 k2")
        assertEquals(HeldAction.Request(k2), action, "Request(k2)")
    }

    @Test
    fun t10_aRetryDoesNotTouchTheSelfHealKeyOrTheRetries() {
        val s = state(asked = k, retries = 1, selfHeal = landed1)
        val (next, _) = step(s, HeldEvent.Retry(KeyRead.Key(k)))
        assertEquals(landed1, next.selfHealAsked, "selfHealAsked kept")
        assertEquals(1, next.retriesLeft, "retries kept")
    }

    // ---- T11 / T12 --------------------------------------------------------------------------------------------

    @Test
    fun t11_aSelfHealWithTheLandedKeyAlreadyAskedIsDeduped() {
        val s = state(asked = k, ticket = null, selfHeal = landed1)
        assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed1), "T11 same row")
    }

    @Test
    fun t11_theDedupIsOnTheLandedKeyNotOnTheReloadKey() {
        // A PIN flip or a same-account token change leaves the landed key the same: still deduped.
        val s = state(asked = k, ticket = null, selfHeal = landed1)
        assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Key(key(pin = true)), landed1), "T11 pin flipped")
        assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Key(key(token = tokenB)), landed1), "T11 token changed")
        assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Key(k2), landed1), "T11 another row, same landed key")
    }

    @Test
    fun t11_holdsWhileTheEarlierRequestIsStillInFlight() {
        val s = state(asked = k, ticket = inFlightTicket, selfHeal = landed1)
        assertUnchanged(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed1), "T11 in flight")
    }

    @Test
    fun t12_aSelfHealWithANewLandedKeyRequestsAndRemembersIt() {
        val s = state(asked = k, ticket = null, retries = 2, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed2))
        assertEquals(requested(s, k, selfHeal = landed2), next, "T12 selfHealAsked = landed2")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t12_aFirstSelfHealRequests() {
        val s = state()
        val (next, action) = step(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed1))
        assertEquals(requested(s, k, selfHeal = landed1), next, "T12 from empty")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t12_aSelfHealRequestsEvenWhileAnotherKeyIsInFlight() {
        val s = state(asked = k2, ticket = inFlightTicket, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed2))
        assertEquals(requested(s, k, selfHeal = landed2), next, "T12 in flight, new landed key")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t12_aSelfHealRequestsEvenWhenTheSameReloadKeyIsInFlight() {
        // T13 is for Changed/Ask only; SelfHeal splits on selfHealAsked alone.
        val s = state(asked = k, ticket = inFlightTicket, selfHeal = landed1)
        val (next, action) = step(s, HeldEvent.SelfHeal(KeyRead.Key(k), landed2))
        assertEquals(requested(s, k, selfHeal = landed2), next, "T12 not T13")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    // ---- T13 / T14 --------------------------------------------------------------------------------------------

    @Test
    fun t13_aListChangeOrAskForTheKeyInFlightIsDeduped() {
        val s = state(asked = k, ticket = inFlightTicket, retries = 2, selfHeal = landed1)
        assertUnchanged(s, HeldEvent.Changed(KeyRead.Key(k)), "T13 Changed")
        assertUnchanged(s, HeldEvent.Ask(KeyRead.Key(k)), "T13 Ask")
    }

    @Test
    fun t14_aChangedForAKeyThatEndedRequestsAgain() {
        val s = state(asked = k, ticket = null, retries = 1)
        for (e in listOf(HeldEvent.Changed(KeyRead.Key(k)), HeldEvent.Ask(KeyRead.Key(k)))) {
            val (next, action) = step(s, e)
            assertEquals(requested(s, k), next, "T14 $e")
            assertEquals(HeldAction.Request(k), action, "Request(k) for $e")
        }
    }

    @Test
    fun t14_aChangedForADifferentKeyWhileAnotherIsInFlightRequests() {
        val s = state(asked = k, ticket = inFlightTicket)
        for (e in listOf(HeldEvent.Changed(KeyRead.Key(k2)), HeldEvent.Ask(KeyRead.Key(k2)))) {
            val (next, action) = step(s, e)
            assertEquals(requested(s, k2), next, "T14 $e")
            assertEquals(HeldAction.Request(k2), action, "Request(k2) for $e")
        }
    }

    @Test
    fun t14_theFirstChangedFromEmptyRequests() {
        val s = state()
        val (next, action) = step(s, HeldEvent.Changed(KeyRead.Key(k)))
        assertEquals(requested(s, k), next, "T14 from empty")
        assertEquals(HeldAction.Request(k), action, "Request(k)")
    }

    @Test
    fun t14_doesNotResetRetriesOrSelfHealKey() {
        val s = state(asked = k, retries = 1, selfHeal = landed1)
        val (next, _) = step(s, HeldEvent.Changed(KeyRead.Key(k)))
        assertEquals(1, next.retriesLeft, "retries kept")
        assertEquals(landed1, next.selfHealAsked, "selfHealAsked kept")
    }

    // ---- gen --------------------------------------------------------------------------------------------------

    private class Sim(var state: HeldRequest = HeldRequest()) {
        var counter = 100L
        var lastTicket = 0L
        fun step(e: HeldEvent): HeldAction {
            lastTicket = ++counter
            val (n, a) = HeldReload.next(state, e, lastTicket)
            state = n
            return a
        }
    }

    @Test
    fun genGoesUpByOneAtEveryStateChangingEventOfALongMixedSequence() {
        val sim = Sim()
        val events = listOf<(Sim) -> HeldEvent>(
            { HeldEvent.Changed(KeyRead.Key(k)) },                            // T14
            { s -> HeldEvent.Ended(s.lastTicket, refused = true, held = true) }, // T5
            { HeldEvent.Rearm(k, 0, KeyRead.Key(k), true) },                  // placeholder, replaced below
            { HeldEvent.Cleared },                                            // T1
            { HeldEvent.SelfHeal(KeyRead.Key(k), landed1) },                  // T12
            { s -> HeldEvent.Ended(s.lastTicket, refused = false, held = true) }, // T3
            { HeldEvent.Retry(KeyRead.Key(k2)) },                             // T10
            { HeldEvent.Changed(KeyRead.Absent) },                            // T8
            { HeldEvent.Cleared },                                            // T1
            { HeldEvent.Ask(KeyRead.Key(k)) },                                // T14
            { s -> HeldEvent.Ended(s.lastTicket, refused = true, held = false) }, // T3b
            { HeldEvent.Cleared },                                            // T1
        )
        var gen = sim.state.gen
        for ((i, make) in events.withIndex()) {
            val e = if (i == 2) HeldEvent.Rearm(k, sim.state.gen, KeyRead.Key(k), held = true) else make(sim)
            sim.step(e)
            assertEquals(gen + 1, sim.state.gen, "event #$i ($e) must bump gen by exactly one")
            gen = sim.state.gen
        }
    }

    @Test
    fun clearedNeverResetsGen() {
        val sim = Sim(state(gen = 41))
        sim.step(HeldEvent.Cleared)
        assertEquals(42, sim.state.gen, "gen after Cleared is the old gen + 1, not 0 or 1")
        sim.step(HeldEvent.Cleared)
        assertEquals(43, sim.state.gen, "and again")
    }

    @Test
    fun clearedFromAFreshOwnerAfterSomeWorkIsOldGenPlusOne() {
        val sim = Sim()
        sim.step(HeldEvent.Changed(KeyRead.Key(k)))
        sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true))
        val before = sim.state.gen
        assertTrue(before >= 2, "two state-changing events happened")
        sim.step(HeldEvent.Cleared)
        assertEquals(before + 1, sim.state.gen, "gen is the old gen + 1")
        assertTrue(sim.state.gen > 1, "never back to 0 or 1")
    }

    @Test
    fun anOldBackoffNeverFiresIntoANewEpisodeThatReachedTheSameGenNumberUnderAGenReset() {
        // Mutation 15's pinned sequence: request (1), refusal+backoff (2, the job captures 2), Cleared,
        // the same key's request, its Done end. A resetting Cleared would be back at gen 2 here.
        val sim = Sim()
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "request")
        assertEquals(1, sim.state.gen, "gen 1")
        val backoff = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true))
        assertEquals(HeldAction.Backoff(k, 2, 2_000L), backoff, "the job captures gen 2")
        sim.step(HeldEvent.Cleared)
        assertEquals(3, sim.state.gen, "Cleared: gen 3")
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "the same key requested again")
        sim.step(HeldEvent.Ended(sim.lastTicket, refused = false, held = true))
        assertEquals(5, sim.state.gen, "gen 5 after the Done end")
        val old = sim.step(HeldEvent.Rearm(k, 2, KeyRead.Key(k), held = true))
        assertEquals(HeldAction.None, old, "the old job's Rearm (gen 2) does nothing")
    }

    // ---- alternating rows -------------------------------------------------------------------------------------

    private fun alternatingKey(i: Int) = if (i % 2 == 0) k else k2

    @Test
    fun alternatingRowsEachRefusedWhileHeldSpendExactlyThreeRetriesThenNothing() {
        val sim = Sim()
        val backoffs = mutableListOf<HeldAction>()
        val tail = mutableListOf<HeldAction>()
        for (i in 0 until 6) {
            val key = alternatingKey(i)
            assertEquals(HeldAction.Request(key), sim.step(HeldEvent.Changed(KeyRead.Key(key))), "round $i requests $key")
            val a = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true))
            if (a is HeldAction.Backoff) backoffs += a else tail += a
        }
        assertEquals(3, backoffs.size, "exactly three refusal retries")
        assertEquals(listOf(2_000L, 5_000L, 10_000L), backoffs.map { (it as HeldAction.Backoff).delayMs }, "the schedule")
        assertEquals(listOf<HeldAction>(HeldAction.None, HeldAction.None, HeldAction.None), tail, "T4: nothing after the third")
        assertEquals(0, sim.state.retriesLeft, "none left")
    }

    @Test
    fun alternatingRowsWithEachBackoffFiredAsARearmSpendExactlyThreeRetries() {
        val sim = Sim()
        // k: request, refused, backoff (2000), fired, re-requested
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "k requested")
        val b1 = sim.step(HeldEvent.Ended(sim.lastTicket, true, true)) as HeldAction.Backoff
        assertEquals(2_000L, b1.delayMs, "first backoff 2000")
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Rearm(b1.key, b1.gen, KeyRead.Key(k), true)), "fired: k again")
        val b2 = sim.step(HeldEvent.Ended(sim.lastTicket, true, true)) as HeldAction.Backoff
        assertEquals(5_000L, b2.delayMs, "second backoff 5000")
        // k': a list change requests the other row before the second backoff fires
        assertEquals(HeldAction.Request(k2), sim.step(HeldEvent.Changed(KeyRead.Key(k2))), "k2 requested")
        val k2Ticket = sim.lastTicket // the stale Rearm step below takes a ticket of its own
        assertEquals(HeldAction.None, sim.step(HeldEvent.Rearm(b2.key, b2.gen, KeyRead.Key(k), true)), "the stale second backoff does nothing")
        val b3 = sim.step(HeldEvent.Ended(k2Ticket, true, true)) as HeldAction.Backoff
        assertEquals(10_000L, b3.delayMs, "third backoff 10000")
        assertEquals(HeldAction.Request(k2), sim.step(HeldEvent.Rearm(b3.key, b3.gen, KeyRead.Key(k2), true)), "fired: k2 again")
        assertEquals(HeldAction.None, sim.step(HeldEvent.Ended(sim.lastTicket, true, true)), "T4: the fourth refusal gives nothing")
        assertEquals(0, sim.state.retriesLeft, "all three spent, no more")
    }

    @Test
    fun anAbsentReadBetweenTheAlternatingRowsDoesNotResetTheRetries() {
        val sim = Sim()
        val backoffs = mutableListOf<HeldAction.Backoff>()
        var finalActions = 0
        for (i in 0 until 6) {
            val key = alternatingKey(i)
            assertEquals(HeldAction.Request(key), sim.step(HeldEvent.Changed(KeyRead.Key(key))), "round $i requests")
            val a = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true))
            if (a is HeldAction.Backoff) backoffs += a else finalActions++
            assertEquals(HeldAction.None, sim.step(HeldEvent.Changed(KeyRead.Absent)), "the row goes away")
        }
        assertEquals(3, backoffs.size, "still exactly three retries: T8 must not reset retriesLeft")
        assertEquals(3, finalActions, "the rest give no action")
        assertEquals(0, sim.state.retriesLeft, "none left")
    }

    @Test
    fun anAbsentReadWhileInFlightKeepsTheRetriesAndTheOldRefusalSpendsNothing() {
        val sim = Sim()
        sim.step(HeldEvent.Changed(KeyRead.Key(k)))
        val old = sim.lastTicket
        sim.step(HeldEvent.Ended(old, refused = true, held = true))   // spends one: 2 left
        sim.step(HeldEvent.Changed(KeyRead.Key(k2)))
        val inFlight = sim.lastTicket
        assertEquals(2, sim.state.retriesLeft, "two left before the absence")
        sim.step(HeldEvent.Changed(KeyRead.Absent))
        assertEquals(HeldAction.None, sim.step(HeldEvent.Ended(inFlight, refused = true, held = true)), "SlotGone end is stale")
        assertEquals(2, sim.state.retriesLeft, "still two: the stale end spent nothing and nothing reset")
    }

    // ---- the two timer schedules ------------------------------------------------------------------------------

    @Test
    fun overlappingTimersGiveExactlyOneRequestFromTheSecondJob() {
        val sim = Sim()
        val a = k
        val b = k2
        assertEquals(HeldAction.Request(a), sim.step(HeldEvent.Changed(KeyRead.Key(a))), "A requested")
        val job1 = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true)) as HeldAction.Backoff
        assertEquals(a, job1.key, "job 1 is A's")
        assertEquals(HeldAction.Request(b), sim.step(HeldEvent.Changed(KeyRead.Key(b))), "a publication requests B (job 1 would be cancelled)")
        val job2 = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true)) as HeldAction.Backoff
        assertEquals(b, job2.key, "job 2 is B's")
        assertNotEquals(job1.gen, job2.gen, "the two jobs carry different gens")
        assertEquals(sim.state.gen, job2.gen, "the pending job carries the current gen")

        val requests = mutableListOf<HeldAction>()
        // Job 1 fires anyway (it could not be cancelled in time): it does nothing.
        requests += sim.step(HeldEvent.Rearm(job1.key, job1.gen, KeyRead.Key(a), held = true))
        // Job 2 fires: the one re-request.
        requests += sim.step(HeldEvent.Rearm(job2.key, job2.gen, KeyRead.Key(b), held = true))
        assertEquals(listOf<HeldAction>(HeldAction.None, HeldAction.Request(b)), requests, "exactly one Request, from job 2")
    }

    @Test
    fun overlappingTimersAlsoGiveOneRequestWhenTheOldJobFiresAfterTheNewOne() {
        val sim = Sim()
        sim.step(HeldEvent.Changed(KeyRead.Key(k)))
        val job1 = sim.step(HeldEvent.Ended(sim.lastTicket, true, true)) as HeldAction.Backoff
        sim.step(HeldEvent.Changed(KeyRead.Key(k2)))
        val job2 = sim.step(HeldEvent.Ended(sim.lastTicket, true, true)) as HeldAction.Backoff
        assertEquals(HeldAction.Request(k2), sim.step(HeldEvent.Rearm(job2.key, job2.gen, KeyRead.Key(k2), true)), "job 2 first")
        sim.step(HeldEvent.Ended(sim.lastTicket, refused = false, held = true))
        assertEquals(HeldAction.None, sim.step(HeldEvent.Rearm(job1.key, job1.gen, KeyRead.Key(k), true)), "job 1 after: nothing")
    }

    @Test
    fun aTimerAcrossAClearMakesNoRequestAndTheNewEpisodeGetsExactlyThree() {
        val sim = Sim()
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "A requested")
        val oldJob = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true)) as HeldAction.Backoff
        sim.step(HeldEvent.Cleared)
        assertEquals(HeldReload.MAX_REFUSAL_RETRIES, sim.state.retriesLeft, "the new episode starts with three")
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "a later hold requests the same key")
        assertEquals(HeldAction.None, sim.step(HeldEvent.Ended(sim.lastTicket, refused = false, held = true)), "it ends Done")

        // The old job fires into the new episode: nothing.
        assertEquals(
            HeldAction.None,
            sim.step(HeldEvent.Rearm(oldJob.key, oldJob.gen, KeyRead.Key(k), held = true)),
            "the old Rearm does nothing",
        )

        // Then a repeated deadline refusal: exactly three re-requests, not four.
        assertEquals(HeldAction.Request(k), sim.step(HeldEvent.Changed(KeyRead.Key(k))), "the hold requests again")
        var rearmRequests = 0
        var refusals = 0
        var guard = 0
        while (guard++ < 10) {
            val a = sim.step(HeldEvent.Ended(sim.lastTicket, refused = true, held = true))
            refusals++
            if (a !is HeldAction.Backoff) break
            val r = sim.step(HeldEvent.Rearm(a.key, a.gen, KeyRead.Key(k), held = true))
            if (r is HeldAction.Request) rearmRequests++ else break
        }
        assertEquals(3, rearmRequests, "exactly three re-requests in the new episode")
        assertEquals(4, refusals, "the fourth refusal gets no backoff")
    }

    // ---- the enumeration against a reference oracle -----------------------------------------------------------

    /** The table, first match wins, written out independently of the implementation. */
    private fun oracle(s: HeldRequest, e: HeldEvent, ticket: Long): Pair<HeldRequest, HeldAction> {
        fun request(key: ReloadKey, selfHeal: LandedKey? = s.selfHealAsked) =
            s.copy(asked = key, ticket = ticket, gen = s.gen + 1, selfHealAsked = selfHeal) to HeldAction.Request(key)
        val unchanged = s to HeldAction.None

        return when (e) {
            is HeldEvent.Cleared ->
                HeldRequest(gen = s.gen + 1) to HeldAction.None // T1
            is HeldEvent.Ended -> when {
                e.ticket != s.ticket -> unchanged // T2
                !e.refused -> s.copy(ticket = null, gen = s.gen + 1) to HeldAction.None // T3
                !e.held -> s.copy(ticket = null, gen = s.gen + 1) to HeldAction.None // T3b
                s.retriesLeft == 0 -> s.copy(ticket = null, gen = s.gen + 1) to HeldAction.None // T4
                else -> s.copy(ticket = null, retriesLeft = s.retriesLeft - 1, gen = s.gen + 1) to // T5
                    HeldAction.Backoff(s.asked!!, s.gen + 1, HeldReload.BACKOFF_MS[3 - s.retriesLeft])
            }
            is HeldEvent.Rearm -> when {
                e.gen != s.gen || !e.held || s.ticket != null || s.asked != e.key || e.read != KeyRead.Key(e.key) -> unchanged // T6
                else -> request(e.key) // T7
            }
            is HeldEvent.Changed -> readRow(s, e.read, unchanged, { key, sh -> request(key, sh) }, askOrChanged = true)
            is HeldEvent.Ask -> readRow(s, e.read, unchanged, { key, sh -> request(key, sh) }, askOrChanged = true)
            is HeldEvent.Retry -> when (val r = e.read) {
                KeyRead.Absent -> s.copy(ticket = null, gen = s.gen + 1) to HeldAction.None // T8
                KeyRead.Unstamped -> unchanged // T9
                is KeyRead.Key -> request(r.key) // T10
            }
            is HeldEvent.SelfHeal -> when (val r = e.read) {
                KeyRead.Absent -> unchanged // T9
                KeyRead.Unstamped -> unchanged // T9
                is KeyRead.Key ->
                    if (s.selfHealAsked == e.landed) unchanged // T11
                    else request(r.key, e.landed) // T12
            }
        }
    }

    private fun readRow(
        s: HeldRequest,
        read: KeyRead,
        unchanged: Pair<HeldRequest, HeldAction>,
        request: (ReloadKey, LandedKey?) -> Pair<HeldRequest, HeldAction>,
        @Suppress("UNUSED_PARAMETER") askOrChanged: Boolean,
    ): Pair<HeldRequest, HeldAction> = when (read) {
        KeyRead.Absent -> s.copy(ticket = null, gen = s.gen + 1) to HeldAction.None // T8
        KeyRead.Unstamped -> unchanged // T9
        is KeyRead.Key ->
            if (s.ticket != null && s.asked == read.key) unchanged // T13
            else request(read.key, s.selfHealAsked) // T14
    }

    private fun enumeratedStates(): List<Pair<String, HeldRequest>> = listOf(
        "empty" to state(gen = 5),
        "empty gen 0" to state(gen = 0),
        "asked(k) ended" to state(asked = k, ticket = null, retries = 3, gen = 5),
        "asked(k) ended, 2 left" to state(asked = k, ticket = null, retries = 2, gen = 5),
        "asked(k) ended, 1 left" to state(asked = k, ticket = null, retries = 1, gen = 5),
        "in flight(k,7)" to state(asked = k, ticket = inFlightTicket, retries = 3, gen = 5),
        "in flight(k,7), 2 left" to state(asked = k, ticket = inFlightTicket, retries = 2, gen = 5),
        "in flight(k,7), 1 left" to state(asked = k, ticket = inFlightTicket, retries = 1, gen = 5),
        "in flight(k2,7)" to state(asked = k2, ticket = inFlightTicket, retries = 3, gen = 5),
        "asked(k) retries 0" to state(asked = k, ticket = null, retries = 0, gen = 5),
        "in flight(k,7) retries 0" to state(asked = k, ticket = inFlightTicket, retries = 0, gen = 5),
        "selfHealAsked(l1)" to state(asked = null, ticket = null, retries = 3, gen = 5, selfHeal = landed1),
        "asked(k) ended, selfHealAsked(l1)" to state(asked = k, ticket = null, retries = 3, gen = 5, selfHeal = landed1),
        "in flight(k,7), selfHealAsked(l1)" to state(asked = k, ticket = inFlightTicket, retries = 2, gen = 5, selfHeal = landed1),
    )

    private fun enumeratedEvents(s: HeldRequest): List<HeldEvent> {
        val events = mutableListOf<HeldEvent>(HeldEvent.Cleared)
        for (read in heldReads) {
            events += HeldEvent.Changed(read)
            events += HeldEvent.Ask(read)
            events += HeldEvent.Retry(read)
            events += HeldEvent.SelfHeal(read, landed1)
            events += HeldEvent.SelfHeal(read, landed2)
            for (key in listOf(k, k2)) for (g in listOf(s.gen, s.gen - 1, s.gen + 1)) for (held in listOf(true, false)) {
                events += HeldEvent.Rearm(key, g, read, held)
            }
        }
        for (t in listOf(inFlightTicket, inFlightTicket + 1)) for (refused in listOf(true, false)) for (held in listOf(true, false)) {
            events += HeldEvent.Ended(t, refused, held)
        }
        return events
    }

    @Test
    fun theWholeStateEventReadEnumerationMatchesTheOracle() {
        var combos = 0
        for ((name, s) in enumeratedStates()) for (e in enumeratedEvents(s)) {
            val expected = oracle(s, e, newTicket)
            val actual = step(s, e)
            assertEquals(expected, actual, "state [$name] $s, event $e")
            combos++
        }
        assertTrue(combos > 1000, "the enumeration is wide ($combos combinations)")
    }

    @Test
    fun theEnumerationKeepsTheInvariants() {
        for ((name, s) in enumeratedStates()) for (e in enumeratedEvents(s)) {
            val (next, action) = step(s, e)
            val at = "state [$name] event $e"

            // gen never decreases, bumps by exactly 0 or 1, and changes iff the state changes.
            assertTrue(next.gen >= s.gen, "gen never decreases: $at")
            assertTrue(next.gen - s.gen <= 1, "gen moves by at most 1: $at")
            if (next.gen == s.gen) assertEquals(s, next, "an unchanged gen means an unchanged state: $at")
            if (next != s) assertEquals(s.gen + 1, next.gen, "a changed state bumps gen by exactly 1: $at")

            // retriesLeft: down by 1 only at T5 (the Backoff), back to 3 only at T1 (Cleared), else untouched.
            when {
                e is HeldEvent.Cleared -> assertEquals(HeldReload.MAX_REFUSAL_RETRIES, next.retriesLeft, "T1 resets retries: $at")
                action is HeldAction.Backoff -> assertEquals(s.retriesLeft - 1, next.retriesLeft, "T5 spends one: $at")
                else -> assertEquals(s.retriesLeft, next.retriesLeft, "retries untouched: $at")
            }

            // Actions: Request only from T7, T10, T12, T14; Backoff only from T5.
            when (action) {
                is HeldAction.Request -> {
                    val fromAllowedEvent = when (e) {
                        is HeldEvent.Rearm, is HeldEvent.Retry, is HeldEvent.SelfHeal, is HeldEvent.Changed, is HeldEvent.Ask -> true
                        is HeldEvent.Ended, is HeldEvent.Cleared -> false
                    }
                    assertTrue(fromAllowedEvent, "Request only from Rearm/Retry/SelfHeal/Changed/Ask: $at")
                    assertEquals(action.key, next.asked, "the requested key is the new asked: $at")
                    assertEquals(newTicket, next.ticket, "the request carries the ticket argument: $at")
                    assertEquals(s.gen + 1, next.gen, "a request bumps gen: $at")
                }
                is HeldAction.Backoff -> {
                    assertTrue(e is HeldEvent.Ended && e.refused && e.held, "Backoff only from a refused, held end: $at")
                    assertEquals(s.asked, action.key, "the backoff is for the asked key: $at")
                    assertEquals(next.gen, action.gen, "the backoff captures the new gen: $at")
                    assertEquals(HeldReload.BACKOFF_MS[3 - s.retriesLeft], action.delayMs, "the delay follows the retries left: $at")
                    assertEquals(null, next.ticket, "T5 clears the ticket: $at")
                }
                HeldAction.None -> Unit
            }

            // A request is never made from an Ended or Cleared, and never from an Absent/Unstamped read.
            if (action is HeldAction.Request) {
                val read = when (e) {
                    is HeldEvent.Changed -> e.read
                    is HeldEvent.Ask -> e.read
                    is HeldEvent.Retry -> e.read
                    is HeldEvent.SelfHeal -> e.read
                    is HeldEvent.Rearm -> e.read
                    else -> null
                }
                assertTrue(read is KeyRead.Key, "Request only on a Key read: $at")
            }
        }
    }

    @Test
    fun eventsThatTouchNeitherTicketNorAskedLeaveSelfHealAskedAloneExceptT1AndT12() {
        for ((name, s) in enumeratedStates()) for (e in enumeratedEvents(s)) {
            val (next, action) = step(s, e)
            val isT12 = e is HeldEvent.SelfHeal && action is HeldAction.Request
            when {
                e is HeldEvent.Cleared -> assertEquals(null, next.selfHealAsked, "T1 clears it: [$name] $e")
                e is HeldEvent.SelfHeal && isT12 -> assertEquals(e.landed, next.selfHealAsked, "T12 sets it: [$name] $e")
                else -> assertEquals(s.selfHealAsked, next.selfHealAsked, "untouched: [$name] $e")
            }
        }
    }

    @Test
    fun theUnchangedRowsReturnTheIdenticalStateAndNoAction() {
        // T2, T6, T9, T11, T13 across the enumeration: wherever the oracle says unchanged, so does HeldReload.
        var unchangedSeen = 0
        for ((name, s) in enumeratedStates()) for (e in enumeratedEvents(s)) {
            val expected = oracle(s, e, newTicket)
            if (expected.first == s) {
                unchangedSeen++
                val actual = step(s, e)
                assertEquals(s, actual.first, "unchanged state: [$name] $e")
                assertEquals(HeldAction.None, actual.second, "no action: [$name] $e")
            }
        }
        assertTrue(unchangedSeen > 100, "the unchanged rows are exercised ($unchangedSeen)")
    }
}
