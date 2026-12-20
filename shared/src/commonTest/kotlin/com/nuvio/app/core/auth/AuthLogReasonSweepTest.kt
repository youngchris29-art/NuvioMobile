package com.nuvio.app.core.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * O3a-log I1 (brief section 1.1, 2.2.1): every `AuthOutput.Drop` reason emitted at the six edited
 * reducer sites (`AuthSessionModel` 467, 474, 502, 577, 625, 782) carries no user id, guest id,
 * e-mail or token, and still classifies in the trace as the old text did. Each script feeds made-up
 * `SECRET` markers through the events, **requires its Drop to occur** (so the sweep cannot pass with
 * no Drop at all), and asserts every reason the script collected is clean.
 */
class AuthLogReasonSweepTest {

    /** A reducer run that answers gates and wipes like the driver, unless [answerGates] is false. */
    private class Run {
        var state: AuthModelState = AuthModelState.Initial
        val reasons = mutableListOf<String>()
        var ownerWriteOk = true
        var guestSaveOk = true
        var answerGates = true

        fun send(event: AuthEvent) {
            var next: AuthEvent? = event
            var reductions = 0
            while (next != null) {
                check(++reductions <= 20) { "event did not settle" }
                val step = reduce(state, next)
                state = step.state
                reasons += step.outputs.filterIsInstance<AuthOutput.Drop>().map { it.reason }
                val gate = step.outputs.lastOrNull()?.takeIf { it.isGate }
                next = when {
                    gate != null && answerGates -> if (gateOk(gate)) AuthEvent.GatePassed(gate) else AuthEvent.GateFailed(gate)
                    AuthOutput.WipeAccountData in step.outputs -> AuthEvent.WipeFinished(true)
                    else -> null
                }
            }
        }

        private fun gateOk(output: AuthOutput): Boolean = when (output) {
            is AuthOutput.PersistOwner -> ownerWriteOk
            is AuthOutput.SaveGuestId -> guestSaveOk
            else -> true
        }

        /** A library session for [user], validated Valid: the reducer accepts it. */
        fun signIn(user: String) {
            send(
                Snap.Account(
                    userId = user,
                    email = "mail.$user@example.test",
                    accessToken = "access-$user",
                    refreshToken = "refresh-$user",
                    refreshedFrom = null,
                ),
            )
            val ticket = AuthTicket(state.live.serial)
            send(AuthEvent.ValidationFinished(ticket, SessionVerdict.Valid))
        }
    }

    private val user = "user7f3aSECRET"
    private val owner = "owner2c1dSECRET"
    private val guest = "guest91bcSECRET"

    private fun assertClean(reasons: List<String>) {
        reasons.forEach { reason ->
            listOf("SECRET", "@", "http", "access-", "refresh-").forEach { marker ->
                assertFalse(reason.contains(marker), "a Drop reason carries $marker: ${reason.take(60).replace("SECRET", "<marker>")}")
            }
        }
    }

    /** The site's Drop occurred: a reason that starts with [prefix] (and contains [also], when given). */
    private fun assertOccurred(reasons: List<String>, prefix: String, also: String? = null) {
        assertTrue(
            reasons.any { it.startsWith(prefix) && (also == null || it.contains(also)) },
            "the expected Drop ($prefix…${also ?: ""}) did not occur; ${reasons.size} reason(s) collected",
        )
    }

    /** The trace category of every reason with [prefix] is [expected] (the old text's category). */
    private fun assertCategory(reasons: List<String>, prefix: String, expected: String?) {
        reasons.filter { it.startsWith(prefix) }.forEach {
            assertEquals(expected, describeOutput(AuthOutput.Drop(it)), "category of the $prefix Drop")
        }
    }

    /** AM:577: an account whose data another account owns is accepted after a wipe. */
    @Test
    fun anAccountReplacingAnotherOwnerLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = owner, notice = false))
        run.signIn(user)
        assertOccurred(run.reasons, "wipe: ", also = "replaces the previous local data")
        assertCategory(run.reasons, "wipe: ", null)
        assertClean(run.reasons)
    }

    /** AM:625: a saved guest id next to a recorded account owner is stale at boot. */
    @Test
    fun aStaleGuestIdAtBootLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = guest, owner = owner, notice = false))
        assertOccurred(run.reasons, "boot: guest id", also = "is stale")
        assertCategory(run.reasons, "boot: guest id", null)
        assertClean(run.reasons)
    }

    /** AM:782: a guest chosen while an account owns the data wipes first. */
    @Test
    fun aGuestStartAfterAnAccountLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = owner, notice = false))
        run.send(AuthEvent.GuestChosen(guest))
        assertOccurred(run.reasons, "wipe: before")
        assertCategory(run.reasons, "wipe: ", null)
        assertClean(run.reasons)
    }

    /** AM:474 through a failed owner write (the accept's PersistOwner gate). */
    @Test
    fun aFailedOwnerWriteLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = null, notice = false))
        run.ownerWriteOk = false
        run.signIn(user)
        assertOccurred(run.reasons, "durable write failed", also = "PersistOwner")
        assertCategory(run.reasons, "durable write failed", null)
        assertClean(run.reasons)
    }

    /** AM:474 through a failed guest-id save (the guest start's SaveGuestId gate). */
    @Test
    fun aFailedGuestIdSaveLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = null, notice = false))
        run.guestSaveOk = false
        run.send(AuthEvent.GuestChosen(guest))
        assertOccurred(run.reasons, "durable write failed", also = "SaveGuestId")
        assertCategory(run.reasons, "durable write failed", null)
        assertClean(run.reasons)
    }

    /** AM:467: a passed gate that does not match the pending one (here the pending guest id). */
    @Test
    fun aPassedGateMismatchLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = null, notice = false))
        run.answerGates = false
        run.send(AuthEvent.GuestChosen(guest)) // ends in the SaveGuestId gate: pending GuestId(guest)
        run.send(AuthEvent.GatePassed(AuthOutput.PersistOwner(user)))
        assertOccurred(run.reasons, "gate outcome", also = "guest id")
        assertCategory(run.reasons, "gate outcome", "gate outcome mismatch")
        assertClean(run.reasons)
    }

    /** AM:502 (and AM:474 before it): a failed gate that does not match the pending one. */
    @Test
    fun aFailedGateMismatchLogsNoId() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = null, notice = false))
        run.answerGates = false
        run.send(AuthEvent.GuestChosen(guest))
        run.send(AuthEvent.GateFailed(AuthOutput.PersistOwner(user)))
        assertOccurred(run.reasons, "gate outcome", also = "guest id")
        assertOccurred(run.reasons, "durable write failed")
        assertCategory(run.reasons, "gate outcome", "gate outcome mismatch")
        assertClean(run.reasons)
    }

    /** AM:467 with no pending gate at all: the fixed word `none`. */
    @Test
    fun aGateOutcomeWithNoPendingGateSaysNone() {
        val run = Run()
        run.send(AuthEvent.Boot(guestId = null, owner = null, notice = false))
        run.send(AuthEvent.GatePassed(AuthOutput.SaveGuestId(guest)))
        assertOccurred(run.reasons, "gate outcome", also = "pending gate none")
        assertClean(run.reasons)
    }
}
