package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.SelectRejection
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.features.profiles.ProfileRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * BUG-304 (docs/batch-open-reports-spec-bug304.md, revision 4, section 9): the real-barrier rows R1 to R13. Each held
 * slot's reload request runs through the real `IdentityBarrier.selectProfile` on the real lane (admission, the apply,
 * its load, the settle to Open with the production settle callback `ProfileRepository.stampListIfCurrent`), queued
 * when the owner asks and run when the test says; the end is reported as the production default will report it
 * ([HeldReloadRealBarrierRig.runNext]). Backoffs are recorded and fired by the test, so "at once" means before any
 * request ends and before any backoff fires. Written before the production change (step 1): the dead-end rows are red
 * at the stub, the landed pins green. Every row not about exhaustion ends with the replacement select admitted and a
 * load installed for the expected ref.
 *
 * R8 is O1b2 Codex code round 3 finding 1, the landed pin for option D (decision DL): a quarantine that keeps failing
 * gets its one retry and then stays held, the production settle callback running at every Open.
 */
class HeldReloadRealBarrierTest {
    private val rig = HeldReloadRealBarrierRig()
    private val h get() = rig.h
    private val rowB get() = h.row(1, "srv-b")

    @AfterTest
    fun tearDown() = rig.tearDown()

    /** Loaded srv-h-1, then the slot replaced by srv-b: held, request 1 queued for srv-b. */
    private fun heldOnB(tag: String) {
        rig.startSignedIn()
        rig.publish(rowB)
        assertIs<LoadState.Held>(h.loaded(), "$tag fixture: the replaced slot is held")
        assertEquals(1, rig.requests, "$tag fixture: markReplaced requested srv-b")
    }

    // ============================================================== D1, D2: key changes while queued (R1, R2)

    @Test
    fun r1_aPinFlipWhileTheRequestIsQueuedRequestsTheNewKeyAtOnceAndItInstalls() {
        heldOnB("R1")
        rig.publish(rowB.copy(pinEnabled = true))
        assertEquals(2, rig.requests, "R1 (D1): the PIN-flip publication requests the new key at once, before the first request ends")

        val first = assertIs<TransitionResult.Preempted>(rig.runNext(), "R1: the first request is refused")
        assertEquals(SelectRejection.RowChanged, first.rejection, "R1: refused RowChanged (LockChanged)")
        rig.assertNoBackoff("R1 after the stale first end")

        assertIs<TransitionResult.Done>(rig.runNext(), "R1: the PIN-flip request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R1")
        assertEquals(2, rig.requests, "R1: no further request")
    }

    @Test
    fun r2_aSerialBumpWhileTheRequestIsQueuedRequestsTheNewTokenAtOnceAndItInstalls() {
        heldOnB("R2")
        IdentityRuntime.authSerial = { 2 }
        val token2 = AccountToken(rig.account, 2)
        rig.settle(token2) // the production settle callback: the list's token changes
        assertEquals(token2, ProfileRepository.state.value.listToken, "R2 fixture: the stamp changed the list's token")
        assertEquals(2, rig.requests, "R2 (D2): the changed-token stamp requests the new key at once, before the first request ends")
        rig.settle(token2)
        assertEquals(2, rig.requests, "R2: a second identical stamp requests nothing")

        val first = assertIs<TransitionResult.Preempted>(rig.runNext(), "R2: the first request is refused")
        assertEquals(SelectRejection.AccountChanged, first.rejection, "R2: refused AccountChanged")
        rig.assertNoBackoff("R2 after the stale first end")

        assertIs<TransitionResult.Done>(rig.runNext(), "R2: the new-token request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R2")
        assertEquals(2, rig.requests, "R2: no further request")
    }

    // ================================================================================= guest rows (R3a to R3d)

    /** A guest slot held by a quarantine that left the live file: its one retry (T10) is queued. */
    private fun guestHeldWithRetryQueued(tag: String) {
        rig.startGuest()
        rig.foreignFile()
        h.store.quarantineFails = true
        assertIs<TransitionResult.Done>(rig.userSelect(1), "$tag fixture: the user's select ran its load")
        val held = assertIs<LoadState.Held>(h.loaded(), "$tag fixture: the guest slot is held")
        assertEquals(HoldCause.QuarantineLeftLive, held.cause, "$tag fixture: by the quarantine")
        assertEquals(1, rig.requests, "$tag: the quarantine's Retry requested the blank guest row")
        val request = rig.launched.single().request
        assertEquals("", request.row?.id, "$tag: for the blank-id row")
        assertEquals(rig.guestToken, request.displayedUnder, "$tag: under the guest list's token")
    }

    @Test
    fun r3a_aHeldGuestSlotsQuarantineRetryIsRequestedAdmittedAndInstalls() {
        guestHeldWithRetryQueued("R3a")
        h.store.quarantineFails = false
        assertIs<TransitionResult.Done>(rig.runNext(), "R3a: the retry is admitted")
        rig.assertInstalled(rig.guestRef, "R3a")
        assertEquals(1, rig.requests, "R3a: no further request")
    }

    @Test
    fun r3b_aHeldGuestSlotsBlankRowGoneAndBackIsRequestedOnceOnTheReturnAndInstalls() {
        guestHeldWithRetryQueued("R3b")
        rig.pushGuest() // the guest list without slot 1
        val gone = assertIs<TransitionResult.Preempted>(rig.runNext(), "R3b: the queued retry is refused")
        assertEquals(SelectRejection.SlotGone, gone.rejection, "R3b: refused SlotGone")
        rig.assertNoBackoff("R3b after the SlotGone end")

        rig.pushGuest(rig.payload(1)) // the blank row is back
        assertEquals(2, rig.requests, "R3b: the returning blank guest row is requested once")
        h.store.quarantineFails = false
        assertIs<TransitionResult.Done>(rig.runNext(), "R3b: the return's request is admitted")
        rig.assertInstalled(rig.guestRef, "R3b")
        assertEquals(2, rig.requests, "R3b: no further request")
    }

    @Test
    fun r3c_aGuestRowReplacedLocallyWhileQueuedStaysBlankAndTheQueuedSelectIsAdmitted() {
        guestHeldWithRetryQueued("R3c")
        rig.pushGuest(rig.payload(1, name = "G1-replaced"))
        assertEquals("", ProfileRepository.state.value.profiles.single().id, "R3c fixture: the replacement is blank too")
        assertEquals(1, rig.requests, "R3c: the blank replacement's key is the queued one: no second request")
        h.store.quarantineFails = false
        assertIs<TransitionResult.Done>(rig.runNext(), "R3c: the queued select is admitted (D3 does not arise for blank rows)")
        rig.assertInstalled(rig.guestRef, "R3c")
    }

    @Test
    fun r3d_aSignedInRowWithABlankIdIsNotRequestedAndItsLaterIdIs() {
        rig.startSignedIn(listed = listOf(h.row(1, id = "")), load = false)
        h.loadInApply(1)
        assertIs<LoadState.Held>(h.loaded(), "R3d fixture: a signed-in blank row holds at reserve (AM)")
        rig.publish(h.row(1, id = ""))
        assertEquals(0, rig.requests, "R3d: a signed-in blank-id row is Absent: no request")

        rig.publish(h.row(1, id = "srv-c"))
        assertEquals(1, rig.requests, "R3d: the row's id arrives: one request")
        assertIs<TransitionResult.Done>(rig.runNext(), "R3d: admitted")
        rig.assertInstalled(rig.ref(1, "srv-c"), "R3d")
    }

    // ============================================================================= D4: gone and back (R4a, R4b)

    /** R4's start (the parked red test, a0ee3fc821): srv-b queued, the row gone, the old request refused SlotGone. */
    private fun rowGoneAndOldEndRefused(tag: String) {
        heldOnB(tag)
        rig.publish(null)
        assertEquals(1, rig.requests, "$tag: the slot's absence requests nothing")
        val gone = assertIs<TransitionResult.Preempted>(rig.runNext(), "$tag: the old request is refused")
        assertEquals(SelectRejection.SlotGone, gone.rejection, "$tag: refused SlotGone")
        assertIs<LoadState.Held>(h.loaded(), "$tag: still held")
    }

    @Test
    fun r4a_aRequestRefusedBecauseItsRowWentAwaySpendsNothingAndTheReturnIsRequestedAndInstalls() {
        rowGoneAndOldEndRefused("R4a")
        rig.assertNoBackoff("R4a right after the SlotGone end (T8 cleared the ticket)")

        rig.publish(rowB)
        assertEquals(2, rig.requests, "R4a (D4): the returning row is requested again")
        assertIs<TransitionResult.Done>(rig.runNext(), "R4a: the return's request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R4a")
    }

    @Test
    fun r4b_afterTheSlotGoneEndTheReturnGetsAllThreeRefusalRetries() {
        rowGoneAndOldEndRefused("R4b")
        rig.holdWindow()
        rig.publish(rowB)
        assertEquals(2, rig.requests, "R4b (D4): the returning row is requested again")
        assertIs<TransitionResult.Failed>(rig.runNext(), "R4b: the return's request is refused at the deadline")
        for ((i, delay) in listOf(2_000L, 5_000L, 10_000L).withIndex()) {
            assertEquals(i + 1, rig.backoffs.size, "R4b: refusal ${i + 1} schedules a backoff (delays ${rig.delays})")
            rig.fire(rig.backoffs.last(), delay, "R4b backoff ${i + 1}")
            assertEquals(3 + i, rig.requests, "R4b: backoff ${i + 1} re-requests")
            assertIs<TransitionResult.Failed>(rig.runNext(), "R4b: re-request ${i + 1} is refused at the deadline")
        }
        assertEquals(5, rig.requests, "R4b: exactly 3 re-requests after the return's request (the SlotGone end spent none)")
        assertEquals(listOf(2_000L, 5_000L, 10_000L), rig.delays, "R4b: no fourth backoff")
        assertEquals(0, WatchStateOwner.heldRequestForTest.retriesLeft, "R4b: the retries are spent")
        rig.assertSpentWarning("R4b")
    }

    // ===================================================================== D5: the deadline (R5a to R5c)

    @Test
    fun r5a_aDeadlineRefusalSettledBeforeItsEndReportIsReRequestedOnceAndInstalls() {
        heldOnB("R5a")
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(
            rig.runNext(beforeReport = { rig.releaseWindow(); rig.settle() }),
            "R5a: the request is refused at the deadline",
        )
        assertEquals(listOf(2_000L), rig.delays, "R5a (D5): the refused end schedules one backoff of 2000 ms")
        assertEquals(1, rig.requests, "R5a: no request before the backoff fires")
        rig.fire(rig.backoffs.single(), 2_000, "R5a")
        assertEquals(2, rig.requests, "R5a: one re-request")
        assertIs<TransitionResult.Done>(rig.runNext(), "R5a: the re-request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R5a")
    }

    @Test
    fun r5b_aDeadlineRefusalReportedBeforeTheWindowsSettleIsReRequestedOnceAndInstalls() {
        heldOnB("R5b")
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(rig.runNext(), "R5b: the request is refused at the deadline")
        assertEquals(listOf(2_000L), rig.delays, "R5b (D5): the refused end schedules one backoff of 2000 ms")
        rig.releaseWindow()
        rig.settle()
        assertEquals(1, rig.requests, "R5b: the settle requests nothing")
        rig.fire(rig.backoffs.single(), 2_000, "R5b")
        assertEquals(2, rig.requests, "R5b: one re-request")
        assertIs<TransitionResult.Done>(rig.runNext(), "R5b: the re-request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R5b")
    }

    @Test
    fun r5c_aWindowHeldThroughAllThreeBackoffsGetsExactlyThreeThenALaterPublicationInstalls() {
        heldOnB("R5c")
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(rig.runNext(), "R5c: the request is refused at the deadline")
        for ((i, delay) in listOf(2_000L, 5_000L, 10_000L).withIndex()) {
            assertEquals(i + 1, rig.backoffs.size, "R5c (D5): refusal ${i + 1} schedules a backoff (delays ${rig.delays})")
            rig.fire(rig.backoffs.last(), delay, "R5c backoff ${i + 1}")
            assertEquals(2 + i, rig.requests, "R5c: backoff ${i + 1} re-requests")
            assertIs<TransitionResult.Failed>(rig.runNext(), "R5c: re-request ${i + 1} is refused")
        }
        assertEquals(4, rig.requests, "R5c: exactly 3 re-requests")
        assertEquals(listOf(2_000L, 5_000L, 10_000L), rig.delays, "R5c: then none")
        rig.assertSpentWarning("R5c")

        rig.releaseWindow()
        rig.publish(rowB)
        assertEquals(5, rig.requests, "R5c: a later publication requests")
        assertIs<TransitionResult.Done>(rig.runNext(), "R5c: admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R5c")
    }

    // =========================================================================== D5: Recovery (R6a, R6b)

    @Test
    fun r6a_aRecoveryThatEndsBeforeTheSecondBackoffIsLeftByItsReRequest() {
        heldOnB("R6a")
        rig.enterRecovery()
        assertIs<TransitionResult.Failed>(rig.runNext(), "R6a: refused in Recovery (B20)")
        assertEquals(listOf(2_000L), rig.delays, "R6a (D5): the refused end schedules a backoff")
        rig.fire(rig.backoffs.last(), 2_000, "R6a backoff 1")
        assertIs<TransitionResult.Failed>(rig.runNext(), "R6a: the first re-request is refused too")
        assertEquals(listOf(2_000L, 5_000L), rig.delays, "R6a: a second backoff")
        rig.leaveRecovery()
        rig.fire(rig.backoffs.last(), 5_000, "R6a backoff 2")
        assertEquals(3, rig.requests, "R6a: the second re-request")
        assertIs<TransitionResult.Done>(rig.runNext(), "R6a: admitted after the Recovery")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R6a")
    }

    @Test
    fun r6b_aRecoveryThatOutlastsTheThreeIsLeftByItsOwnExit() {
        heldOnB("R6b")
        rig.enterRecovery()
        assertIs<TransitionResult.Failed>(rig.runNext(), "R6b: refused in Recovery (B20)")
        for ((i, delay) in listOf(2_000L, 5_000L, 10_000L).withIndex()) {
            assertEquals(i + 1, rig.backoffs.size, "R6b (D5): refusal ${i + 1} schedules a backoff (delays ${rig.delays})")
            rig.fire(rig.backoffs.last(), delay, "R6b backoff ${i + 1}")
            assertIs<TransitionResult.Failed>(rig.runNext(), "R6b: re-request ${i + 1} is refused")
        }
        assertEquals(4, rig.requests, "R6b: 3 refused re-requests")
        assertEquals(3, rig.backoffs.size, "R6b: then none")
        rig.assertSpentWarning("R6b")

        // The recovery's own exit (N4, inferred: PIR:244-250): the publish clears it and its window's fan-out loads.
        rig.leaveRecovery()
        h.loadInWindow(1)
        rig.assertInstalled(rig.ref(1, "srv-b"), "R6b")
    }

    // ===================================================================================== stale end (R7)

    @Test
    fun r7_aStaleEndAfterANewerRequestSchedulesNothingAndTheNewerOneInstalls() {
        heldOnB("R7")
        rig.publish(h.row(1, "srv-c"))
        assertEquals(2, rig.requests, "R7: the new row is requested while the first is queued")
        val first = assertIs<TransitionResult.Preempted>(rig.runNext(), "R7: the first request is refused")
        assertEquals(SelectRejection.RowChanged, first.rejection, "R7: refused RowChanged")
        rig.assertNoBackoff("R7 after the stale first end")
        assertIs<TransitionResult.Done>(rig.runNext(), "R7: the newer request is admitted")
        rig.assertInstalled(rig.ref(1, "srv-c"), "R7")
        assertEquals(2, rig.requests, "R7: no further request")
    }

    // =============================================================================== landed pin (R8)

    /**
     * Finding 1: a quarantine that always fails gets its one retry and then stays held. The retry's apply settles to
     * Open, whose production callback re-stamps the unchanged list; that no-op stamp must not request another select.
     * Codex round 5 finding 1: the pin first shows the retry ran to its end and its Open reached the callback, with the
     * current token, so "no further request" is not met by a retry that failed before the callback could run.
     */
    @Test
    fun aLastingQuarantineFailureGetsOneRetryEvenWithTheProductionSettleCallback() {
        val refA = assertNotNull(rig.startSignedIn())
        h.store.seedFile(1, refA, listOf("a-1"))
        ProfileRepository.setStateForTest(rig.rows(h.row(1, "srv-b")), rig.userId)
        h.store.quarantineFails = true

        h.loadInApply(1) // meets A's file under srv-b: the quarantine fails, the slot holds and asks its one retry
        assertEquals(1, rig.requests, "the hold's one retry")
        val settledBefore = rig.settledTokens.size
        rig.runQueued()

        assertEquals(1, rig.results.size, "the retry's select ran, once")
        assertIs<TransitionResult.Done>(rig.results.single(), "the retry's select completed")
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase, "the retry settled to Open")
        val current = assertNotNull(IdentityGate.currentAccountToken(), "an Open barrier has a current account token")
        val settledByRetry = rig.settledTokens.drop(settledBefore)
        assertEquals(listOf(current), settledByRetry, "the settle callback's calls for the retry's Open, with the current token")
        assertEquals(
            1, rig.requests,
            "an exhausted hold asks for no further select (requests ${rig.requests}, selects run ${rig.results.size}, " +
                "quarantine attempts ${h.store.quarantineAttempts.size}, all Done: ${rig.results.all { it is TransitionResult.Done }})",
        )
        assertEquals(2, h.store.quarantineAttempts.size, "the quarantine was tried twice, no more")
        val held = assertIs<LoadState.Held>(h.loaded())
        assertEquals(HoldCause.QuarantineLeftLive, held.cause)
        rig.assertNoBackoff("R8: the refusal counter is untouched (the retry's end is Done)")
    }

    // ===================================================================== after Exhausted (R9)

    /**
     * Mutation 11's direct killer: the stamp reports a change only when the stored token went from one token to a
     * different one. R8 cannot see an always-true stamp, because its retry settles while its own request is still in
     * flight (T13); R5b sees it through an unchanged settle after a refused end.
     */
    @Test
    fun r8b_theStampReportsOnlyAChangeFromOneTokenToAnother() {
        val user = "user-stamp-test"
        val account = com.nuvio.app.core.identity.AccountKey.Account(user)
        ProfileRepository.setStateForTest(com.nuvio.app.features.profiles.ProfileState(isLoaded = true), user)
        kotlin.test.assertFalse(ProfileRepository.stampListForToken(AccountToken(account, 1)), "a first stamp is not a change")
        kotlin.test.assertFalse(ProfileRepository.stampListForToken(AccountToken(account, 1)), "an unchanged restamp is not a change")
        kotlin.test.assertTrue(ProfileRepository.stampListForToken(AccountToken(account, 2)), "a new token is a change")
        ProfileRepository.setStateForTest(com.nuvio.app.features.profiles.ProfileState(isLoaded = true), "user-other")
        kotlin.test.assertFalse(ProfileRepository.stampListForToken(AccountToken(account, 3)), "a list loaded for another user is not stamped")
    }

    @Test
    fun r9_aNoOpGuestPublicationAfterExhaustedRequestsOnceAndInstalls() {
        guestHeldWithRetryQueued("R9")
        assertIs<TransitionResult.Done>(rig.runNext(), "R9: the retry ran its load")
        assertEquals(1, assertIs<LoadState.Held>(h.loaded(), "R9: still held").retries, "R9 fixture: the quarantine retry is spent (Exhausted)")
        assertEquals(1, rig.requests, "R9: Exhausted requests nothing")

        rig.pushGuest(rig.payload(1))
        assertEquals(2, rig.requests, "R9: a no-op guest publication after Exhausted requests once (B4)")
        rig.pushGuest(rig.payload(1))
        assertEquals(2, rig.requests, "R9: a second one while that request is queued requests nothing")
        h.store.quarantineFails = false
        assertIs<TransitionResult.Done>(rig.runNext(), "R9: admitted")
        rig.assertInstalled(rig.guestRef, "R9")
    }

    // ===================================================================== A2 on a Loaded load (R10a to R10e)

    /** Loaded slot 1 of three listed rows; the settled scope then moves to [slot] (an apply settled elsewhere). */
    private fun loadedWithScopeAt(slot: Int) {
        rig.startSignedIn(listed = listOf(h.row(1), h.row(2), h.row(3)))
        settleScopeAt(slot)
    }

    private fun settleScopeAt(slot: Int) {
        h.activeSlot = slot
        h.setRuntime(h.open(slot))
    }

    /** An owner section: A2 fires (OwnerAdmission) while the loaded ref is not the settled scope's. */
    private fun ownerSection() = WatchStateOwner.sectionCurrent("bug304-a2") {}

    /** A2's request for slot 2 queued, then refused at the deadline on the Loaded load. */
    private fun a2RefusedOnLoaded(tag: String) {
        loadedWithScopeAt(2)
        ownerSection()
        assertEquals(1, rig.requests, "$tag fixture: A2 requested slot 2's row")
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(rig.runNext(), "$tag fixture: A2's request is refused at the deadline")
        rig.releaseWindow()
        assertIs<LoadState.Loaded>(h.loaded(), "$tag fixture: slot 1 stays loaded")
    }

    private fun userSelectInstalls(slot: Int, tag: String) {
        assertIs<TransitionResult.Done>(rig.userSelect(slot), "$tag: the user's select is admitted")
        rig.assertInstalled(rig.ref(slot, "srv-h-$slot"), tag)
    }

    @Test
    fun r10a_a2TwiceWithOneRowOnALoadedLoadRequestsOnceAndItInstalls() {
        loadedWithScopeAt(2)
        ownerSection()
        ownerSection()
        assertEquals(1, rig.requests, "R10a: A2 twice with one row requests once (the landed dedup)")
        assertEquals(2, rig.launched.single().request.slot, "R10a: for the settled scope's slot")
        assertIs<TransitionResult.Done>(rig.runNext(), "R10a: admitted")
        rig.assertInstalled(rig.ref(2, "srv-h-2"), "R10a")
    }

    @Test
    fun r10b_a2RefusedOnALoadedLoadIsNotAskedAgainAndSpendsNothing() {
        a2RefusedOnLoaded("R10b")
        ownerSection()
        assertEquals(1, rig.requests, "R10b: A2 again with the same (slot, incarnation) requests nothing")
        rig.assertNoBackoff("R10b: a Loaded refusal (T3b)")
        userSelectInstalls(2, "R10b")
    }

    @Test
    fun r10c_a2RefusedThenAPinFlipOfItsRowDoesNotAskAgain() {
        a2RefusedOnLoaded("R10c")
        rig.publish(h.row(1), h.row(2).copy(pinEnabled = true), h.row(3))
        ownerSection()
        assertEquals(1, rig.requests, "R10c: the landed key (slot, incarnation) is unchanged by a PIN flip: no request")
        rig.assertNoBackoff("R10c")
        userSelectInstalls(2, "R10c")
    }

    @Test
    fun r10d_a2RefusedThenASameAccountTokenChangeDoesNotAskAgain() {
        a2RefusedOnLoaded("R10d")
        IdentityRuntime.authSerial = { 2 }
        val token2 = AccountToken(rig.account, 2)
        rig.settle(token2)
        assertEquals(token2, ProfileRepository.state.value.listToken, "R10d fixture: the list's token changed")
        ownerSection()
        assertEquals(1, rig.requests, "R10d: the landed key is unchanged by a same-account token change: no request")
        rig.assertNoBackoff("R10d")
        userSelectInstalls(2, "R10d")
    }

    @Test
    fun r10e_a2RequestsTheSettledScopesRowEachTimeNeverTheLoadedOnes() {
        loadedWithScopeAt(2)
        ownerSection()
        settleScopeAt(3) // slot 1 stays loaded
        ownerSection()
        assertEquals(listOf(2, 3), rig.launched.map { it.request.slot }, "R10e: A2 requests B's row, then C's (not deduped against B)")
        assertEquals(listOf("srv-h-2", "srv-h-3"), rig.launched.map { it.request.row?.id }, "R10e: the settled scope's displayed rows, never A's")

        val b = assertIs<TransitionResult.Preempted>(rig.runNext(), "R10e: B's request meets SA's current-slot rule (active is 3)")
        assertEquals(SelectRejection.SlotGone, b.rejection, "R10e: B's refused")
        assertIs<TransitionResult.Done>(rig.runNext(), "R10e: C's request is admitted")
        rig.assertInstalled(rig.ref(3, "srv-h-3"), "R10e")
    }

    /**
     * R10f (Codex code r2, P3): the chain round 1's P2 was about, run end to end. A2 on a blank signed-in row requests it
     * (the landed rule); the select is admitted and B is held (a blank id has nothing to load); B's completed row is then
     * published, the held slot requests it, and that select installs B.
     */
    @Test
    fun r10f_a2OnABlankSignedInRowHoldsBThenItsCompletedRowIsRequestedAndInstalls() {
        rig.startSignedIn(listed = listOf(h.row(1), h.row(2, id = "")))
        settleScopeAt(2) // slot 1 stays loaded
        ownerSection()
        assertEquals(1, rig.requests, "R10f: A2 requests B's blank row")
        assertEquals("", rig.launched.single().request.row?.id, "R10f: the request carries the blank row")
        val first = rig.runNext()
        val held = assertIs<LoadState.Held>(h.loaded(), "R10f: B's blank select leaves B held (result $first)")
        assertEquals(2, held.slot, "R10f: the held slot is B's")

        rig.publish(h.row(1), h.row(2, id = "srv-b"))
        assertEquals(2, rig.requests, "R10f: B's completed row is requested by the held slot")
        assertEquals("srv-b", rig.launched.last().request.row?.id, "R10f: for the completed row")
        assertIs<TransitionResult.Done>(rig.runNext(), "R10f: admitted")
        rig.assertInstalled(rig.ref(2, "srv-b"), "R10f")
    }

    // ===================================================================== the end report (R11a to R11c)

    @Test
    fun r11a_aSynchronousThrowFromTheLaunchSeamIsReportedRefusedAndBacksOff() {
        rig.startSignedIn()
        val calls = AtomicInteger()
        WatchStateOwner.launchReload = { request, ticket ->
            if (calls.getAndIncrement() == 0) error("launch seam threw (test)")
            rig.queue(request, ticket)
        }
        rig.publish(rowB)
        assertEquals(1, calls.get(), "R11a fixture: markReplaced called the seam once")
        assertEquals(listOf(2_000L), rig.delays, "R11a: the seam's synchronous throw is reported Ended(refused): a backoff")
        rig.fire(rig.backoffs.single(), 2_000, "R11a")
        assertEquals(1, rig.requests, "R11a: the backoff re-requests")
        assertIs<TransitionResult.Done>(rig.runNext(), "R11a: admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R11a")
    }

    /** The production default launchReload, captured before the harness replaces it (BootPublishLoadOrderTest's way). */
    private fun startWithProductionLaunch() {
        resetOwnerJobsForTest()
        val production = WatchStateOwner.launchReload
        rig.startSignedIn()
        WatchStateOwner.launchReload = production
    }

    private fun awaitBackoffAndInstall(tag: String, beforeFire: () -> Unit = {}) {
        assertTrue(rig.waitFor(3_000) { rig.backoffs.isNotEmpty() }, "$tag: the default launch reports Ended(refused): a backoff (got none in 3 s)")
        assertEquals(listOf(2_000L), rig.delays, "$tag: one backoff of 2000 ms")
        beforeFire()
        rig.fire(rig.backoffs.single(), 2_000, tag)
        assertTrue(rig.waitFor(10_000) { h.loaded() is LoadState.Loaded }, "$tag: the re-request installs (state ${h.loaded()})")
        rig.assertInstalled(rig.ref(1, "srv-b"), tag)
    }

    @Test
    fun r11b_aSelectThatThrowsInsideTheDefaultLaunchIsReportedRefusedAndBacksOff() {
        startWithProductionLaunch()
        // A throw out of selectProfile itself: beforeApplyLock runs outside applyProfile's catch, so the lane completes
        // the request exceptionally (a throwing profile-ops fake is caught there and becomes TransitionResult.Failed).
        val throws = AtomicInteger()
        IdentityBarrier.beforeApplyLock = { if (throws.getAndIncrement() == 0) error("apply seam threw (test)") }
        rig.publish(rowB)
        assertTrue(rig.waitFor(10_000) { throws.get() >= 1 }, "R11b fixture: the default launch's select reached the throwing seam")
        awaitBackoffAndInstall("R11b")
    }

    /**
     * R11c: the owner's reload scope is cancelled before the launched body runs. The default launch is ATOMIC, so the
     * body starts anyway; its select is cancelled at its first suspension and the `finally` reports a refused end: a
     * backoff. Codex code r1 P3: the original select may still have reached the lane before the cancellation, so the
     * lane's apply is gated: an apply before the backoff fires (the original) waits until the refused end is reported
     * and is then refused itself; only the re-request, after the backoff fires, may apply. The test then asserts it is
     * the re-request that installs.
     */
    @Test
    fun r11c_aReloadScopeCancelledBeforeTheBodyRunsIsReportedRefusedAndBacksOff() {
        startWithProductionLaunch()
        val fired = java.util.concurrent.atomic.AtomicBoolean(false)
        val originalApplies = AtomicInteger()
        val reApplies = AtomicInteger()
        IdentityBarrier.beforeApplyLock = {
            if (!fired.get()) {
                originalApplies.incrementAndGet()
                rig.waitFor(5_000) { rig.backoffs.isNotEmpty() } // the original's refused end is reported first
                error("R11c: the original select is refused at the gate (test)")
            }
            reApplies.incrementAndGet()
        }
        WatchStateOwner.reloadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
        rig.publish(rowB)
        assertTrue(rig.waitFor(3_000) { rig.backoffs.isNotEmpty() }, "R11c: the cancelled launch reports Ended(refused): a backoff (got none in 3 s)")
        assertEquals(listOf(2_000L), rig.delays, "R11c: one backoff of 2000 ms")
        // The barrier enqueues a select before its first suspension, so the cancelled original is on the lane: it applies
        // once, is refused at the gate, and the lane settles to Open before the backoff fires.
        assertTrue(rig.waitFor(5_000) { originalApplies.get() == 1 }, "R11c: the original select reached the lane's apply once")
        assertTrue(rig.waitFor(5_000) { IdentityRuntime.snapshot().phase is IdentityPhase.Open }, "R11c fixture: the lane settled after the original")
        assertIs<LoadState.Held>(h.loaded(), "R11c: the original installed nothing")

        WatchStateOwner.reloadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        fired.set(true)
        rig.fire(rig.backoffs.single(), 2_000, "R11c")
        assertTrue(rig.waitFor(10_000) { h.loaded() is LoadState.Loaded }, "R11c: the re-request installs (state ${h.loaded()})")
        assertEquals(1, reApplies.get(), "R11c: the install is the re-request's apply, the one after the backoff fired")
        rig.assertInstalled(rig.ref(1, "srv-b"), "R11c")
    }

    // ===================================================================== overlapping timers (R12)

    @Test
    fun r12_overlappingTimersForOneKeyAsBuilt() = overlappingTimers(cancel = true)

    @Test
    fun r12_overlappingTimersForOneKeyWithTheCancelDisabled() = overlappingTimers(cancel = false)

    private fun overlappingTimers(cancel: Boolean) {
        val tag = if (cancel) "R12 as built" else "R12 cancel disabled"
        heldOnB(tag)
        WatchStateOwner.cancelBackoffOnBump = cancel
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(rig.runNext(), "$tag: A is refused at the deadline")
        assertEquals(listOf(2_000L), rig.delays, "$tag: job 1")
        val job1 = rig.backoffs.single()

        rig.publish(rowB) // a publication of the same row: the same key, requested again (T14)
        assertEquals(2, rig.requests, "$tag: the publication requests the key again")
        assertIs<TransitionResult.Failed>(rig.runNext(), "$tag: B is refused at the deadline")
        assertEquals(listOf(2_000L, 5_000L), rig.delays, "$tag: job 2")
        val job2 = rig.backoffs.last()
        if (cancel) {
            assertTrue(job1.job.isCancelled, "$tag: job 1 was cancelled by the newer decision")
            assertSame(job2.job, WatchStateOwner.backoffJobForTest, "$tag: one pending backoff job, job 2")
        } else {
            assertFalse(job1.job.isCancelled, "$tag fixture: job 1 is still pending")
            rig.fire(job1, 2_000, "$tag job 1")
            assertEquals(2, rig.requests, "$tag: job 1 fires and does nothing (T6 on gen)")
        }

        rig.releaseWindow()
        rig.fire(job2, 5_000, "$tag job 2")
        assertEquals(3, rig.requests, "$tag: exactly one re-request, from job 2")
        assertIs<TransitionResult.Done>(rig.runNext(), "$tag: admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), tag)
    }

    // ===================================================================== a timer across a clear (R13)

    @Test
    fun r13_aTimerAcrossAClearAsBuilt() = timerAcrossAClear(cancel = true)

    @Test
    fun r13_aTimerAcrossAClearWithTheCancelDisabled() = timerAcrossAClear(cancel = false)

    /**
     * Mutation 15's schedule (spec section 9): request, refusal and backoff (job 1), install, the same key's request
     * (the later hold's quarantine retry) and its Done end, then job 1. From a fresh owner (gen 0 at the reset) a T1
     * that resets gen makes job 1's gen equal the current one at that instant.
     */
    private fun timerAcrossAClear(cancel: Boolean) {
        val tag = if (cancel) "R13 as built" else "R13 cancel disabled"
        heldOnB(tag)
        WatchStateOwner.cancelBackoffOnBump = cancel
        rig.holdWindow()
        assertIs<TransitionResult.Failed>(rig.runNext(), "$tag: A is refused at the deadline")
        assertEquals(listOf(2_000L), rig.delays, "$tag: job 1")
        val job1 = rig.backoffs.single()
        rig.releaseWindow()

        userSelectInstallsB(tag) // Cleared: the episode ends
        assertEquals(cancel, job1.job.isCancelled, "$tag: job 1 cancelled by the clear only as built")

        rig.foreignFile()
        h.store.quarantineFails = true
        assertIs<TransitionResult.Done>(rig.userSelect(1), "$tag: a later select's load holds (the quarantine left the file)")
        assertEquals(2, rig.requests, "$tag: the later hold requests the same key (its quarantine retry)")
        assertEquals("srv-b", rig.launched.last().request.row?.id, "$tag: the same row")
        assertIs<TransitionResult.Done>(rig.runNext(), "$tag: that request ends Done (the slot stays held, Exhausted)")
        assertIs<LoadState.Held>(h.loaded(), "$tag: held")
        if (!cancel) {
            rig.fire(job1, 2_000, "$tag job 1")
            assertEquals(2, rig.requests, "$tag: job 1 makes no request in the new episode")
        }

        rig.holdWindow()
        rig.publish(rowB)
        assertEquals(3, rig.requests, "$tag: a publication requests the key again")
        assertIs<TransitionResult.Failed>(rig.runNext(), "$tag: refused at the deadline")
        for ((i, delay) in listOf(2_000L, 5_000L, 10_000L).withIndex()) {
            assertEquals(i + 2, rig.backoffs.size, "$tag: refusal ${i + 1} of the new episode schedules a backoff (delays ${rig.delays})")
            rig.fire(rig.backoffs.last(), delay, "$tag backoff ${i + 1}")
            assertIs<TransitionResult.Failed>(rig.runNext(), "$tag: re-request ${i + 1} is refused")
        }
        assertEquals(6, rig.requests, "$tag: the new episode gets exactly 3 re-requests, not 4")
        assertEquals(listOf(2_000L, 2_000L, 5_000L, 10_000L), rig.delays, "$tag: then none")
        rig.assertSpentWarning(tag)

        rig.releaseWindow()
        h.store.quarantineFails = false
        rig.publish(rowB)
        assertEquals(7, rig.requests, "$tag: a later publication requests")
        assertIs<TransitionResult.Done>(rig.runNext(), "$tag: admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), tag)
    }

    private fun userSelectInstallsB(tag: String) {
        assertIs<TransitionResult.Done>(rig.userSelect(1), "$tag: the user's select is admitted")
        rig.assertInstalled(rig.ref(1, "srv-b"), "$tag install")
    }
}
