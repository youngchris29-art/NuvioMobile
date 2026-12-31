package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The pull claim. The table is written here a second time, one guard and one effect per row; over
 * every combination of two keys exactly one row applies, and the code does what that row says.
 */
class PluginPullClaimTest {

    private val k1 = PluginPullKey(AccountKey.Account("a"), 1, 1)

    /** The second key: another account, a new sign-in of the same account, or another slot. */
    private val secondKeys = listOf(
        k1.copy(account = AccountKey.Account("b")),
        k1.copy(authSerial = 2),
        k1.copy(slot = 2),
    )

    private sealed interface Event {
        data class PullEnded(val id: Long, val end: PluginPullEnd) : Event
        data class PushEnded(val id: Long) : Event
        data object Read : Event
        data object Wanted : Event
    }

    private data class Case(val pulls: PluginPullState, val now: PluginPullNow, val event: Event)

    private class Row(val name: String, val applies: (Case) -> Boolean, val step: (Case) -> PluginPullStep)

    private val localPush = PluginPush(77, k1.account, k1.slot)

    private fun Case.pull() = pulls.currentPull!!
    private fun Case.blocked(key: PluginPullKey?, without: Long? = null) =
        pulls.pendingPushes.any { it.id != without && it.account == key?.account && it.slot == key.slot }
    private fun Case.ends(vararg ends: PluginPullEnd) =
        event is Event.PullEnded && event.end in ends && pulls.currentPull?.id == event.id
    private fun Case.start(from: PluginPullState): PluginPullStep {
        val pull = PluginPull(now.newId, now.key!!, from.listRevision, blocked(now.key))
        return PluginPullStep(from.copy(currentPull = pull, pullOwed = null), pull)
    }

    /** No push pending, the debt is the live key's, and no current pull of that key. */
    private fun Case.debtDue(without: Long? = null) =
        now.key != null && pulls.pullOwed == now.key && pulls.currentPull?.key != now.key && !blocked(now.key, without)
    private fun Case.withoutPush(): PluginPullState =
        pulls.copy(pendingPushes = pulls.pendingPushes.filter { it.id != (event as Event.PushEnded).id })

    private val rows = listOf(
        Row("a pull returns and is not current",
            { it.event is Event.PullEnded && (it.pulls.currentPull?.id != it.event.id || it.event.end == PluginPullEnd.Ignored) },
            { PluginPullStep(it.pulls) }),
        Row("applies, fails or is cancelled",
            { it.ends(PluginPullEnd.Applied, PluginPullEnd.Failed) },
            { PluginPullStep(it.pulls.copy(currentPull = null)) }),
        Row("uploads this TV's list",
            { it.ends(PluginPullEnd.UploadLocal) },
            { PluginPullStep(it.pulls.copy(currentPull = null, pendingPushes = it.pulls.pendingPushes + localPush)) }),
        Row("discarded, push pending",
            { it.ends(PluginPullEnd.Discarded) && it.blocked(it.pull().key) },
            { PluginPullStep(it.pulls.copy(currentPull = null, pullOwed = it.pull().key)) }),
        Row("discarded, no push, its key is live, gate open",
            { it.ends(PluginPullEnd.Discarded) && !it.blocked(it.pull().key) && it.now.key == it.pull().key && it.now.gateOpen },
            { it.start(it.pulls) }),
        Row("discarded, no push, its key is live, gate not open",
            { it.ends(PluginPullEnd.Discarded) && !it.blocked(it.pull().key) && it.now.key == it.pull().key && !it.now.gateOpen },
            { PluginPullStep(it.pulls.copy(currentPull = null, pullOwed = it.pull().key)) }),
        Row("discarded, no push, another key is live",
            { it.ends(PluginPullEnd.Discarded) && !it.blocked(it.pull().key) && it.now.key != it.pull().key },
            { PluginPullStep(it.pulls.copy(currentPull = null)) }),
        Row("refused, its key is still live",
            { it.ends(PluginPullEnd.Refused) && it.now.key == it.pull().key },
            { PluginPullStep(it.pulls.copy(currentPull = null, pullOwed = it.pull().key)) }),
        Row("refused, another key is live",
            { it.ends(PluginPullEnd.Refused) && it.now.key != it.pull().key },
            { PluginPullStep(it.pulls.copy(currentPull = null)) }),
        Row("a push ends, a pull is owed, gate open",
            { it.event is Event.PushEnded && it.debtDue(it.event.id) && it.now.gateOpen },
            { c -> val s = c.withoutPush(); val p = PluginPull(c.now.newId, c.now.key!!, s.listRevision, false)
                PluginPullStep(s.copy(currentPull = p, pullOwed = null), p) }),
        Row("a push ends, nothing starts",
            { it.event is Event.PushEnded && !(it.debtDue(it.event.id) && it.now.gateOpen) },
            { PluginPullStep(it.withoutPush()) }),
        Row("a read finds a debt, gate open",
            { it.event == Event.Read && it.debtDue() && it.now.gateOpen },
            { it.start(it.pulls) }),
        Row("a read finds nothing to start",
            { it.event == Event.Read && !(it.debtDue() && it.now.gateOpen) },
            { PluginPullStep(it.pulls) }),
        Row("a pull should start, gate open",
            { it.event == Event.Wanted && it.now.key != null && it.now.gateOpen },
            { it.start(it.pulls) }),
        Row("a pull should start, gate not open",
            { it.event == Event.Wanted && it.now.key != null && !it.now.gateOpen },
            { PluginPullStep(it.pulls.copy(pullOwed = it.now.key)) }),
        Row("a pull should start, nobody there",
            { it.event == Event.Wanted && it.now.key == null },
            { PluginPullStep(it.pulls) }),
    )

    private fun run(c: Case): PluginPullStep = when (val e = c.event) {
        is Event.PullEnded -> PluginPullClaim.pullEnded(
            c.pulls, e.id, e.end, c.now, if (e.end == PluginPullEnd.UploadLocal) localPush else null,
        )
        is Event.PushEnded -> PluginPullClaim.pushEnded(c.pulls, e.id, c.now)
        Event.Read -> PluginPullClaim.payDebt(c.pulls, c.now)
        Event.Wanted -> PluginPullClaim.wanted(c.pulls, c.now)
    }

    @Test
    fun everyRowOverTwoKeys() {
        val used = mutableSetOf<String>()
        var cases = 0
        for (k2 in secondKeys) {
            val keys = listOf(null, k1, k2)
            val pushes = listOf(PluginPush(21, k1.account, k1.slot), PluginPush(22, k2.account, k2.slot))
            val pending = listOf(emptyList(), pushes.take(1), pushes.drop(1), pushes)
            val events = buildList {
                for (id in listOf(1L, 2L)) for (end in PluginPullEnd.entries) add(Event.PullEnded(id, end))
                for (id in listOf(21L, 22L, 23L)) add(Event.PushEnded(id))
                add(Event.Read)
                add(Event.Wanted)
            }
            for (current in keys) for (owed in keys) for (pushList in pending) for (live in keys)
                for (open in listOf(true, false)) for (event in events) {
                    cases += 1
                    val pull = current?.let { PluginPull(1, it, 3, false) }
                    val case = Case(PluginPullState(3, pull, owed, pushList), PluginPullNow(live, open, 50), event)
                    val row = rows.filter { it.applies(case) }
                    assertEquals(1, row.size, "rows ${row.map { it.name }} for $case")
                    used += row.single().name
                    assertEquals(row.single().step(case), run(case), "${row.single().name}: $case")
                }
        }
        assertEquals(3 * 3 * 3 * 4 * 3 * 2 * 17, cases)
        assertEquals(rows.map { it.name }.toSet(), used, "every row is reached")
    }

    @Test
    fun anEditMovesTheRevisionAndAddsItsUpload() {
        val before = PluginPullState(3, PluginPull(1, k1, 3, false), null, listOf(PluginPush(20, k1.account, 1)))
        val push = PluginPush(21, k1.account, 1)
        assertEquals(before.copy(listRevision = 4, pendingPushes = before.pendingPushes + push), PluginPullClaim.edited(before, push))
    }

    @Test
    fun nothingStartsOrIsOwedForAGuest() {
        val guest = k1.copy(account = AccountKey.Guest("g"))
        for (open in listOf(true, false)) for (owed in listOf(null, k1, guest)) {
            val pulls = PluginPullState(pullOwed = owed)
            val now = PluginPullNow(guest, open, 50)
            assertEquals(PluginPullStep(pulls), PluginPullClaim.wanted(pulls, now))
            assertEquals(PluginPullStep(pulls), PluginPullClaim.payDebt(pulls, now))
        }
    }

    private fun end(pulls: PluginPullState, pull: PluginPull, live: PluginPullKey = k1, serverEmpty: Boolean = false, pulledBefore: Boolean = true) =
        PluginResultRule.pullEnd(pulls, pull.id, true, live, serverEmpty, localEmpty = false, pulledBefore)

    private fun now(id: Long, key: PluginPullKey = k1, open: Boolean = true) = PluginPullNow(key, open, id)

    @Test
    fun anEditDuringAPullLeadsToOnePullAfterItsUpload() {
        val first = PluginPullClaim.wanted(PluginPullState(), now(1))
        var pulls = PluginPullClaim.edited(first.pulls, PluginPush(2, k1.account, 1))
        val ended = end(pulls, first.started!!)
        assertEquals(PluginPullEnd.Discarded, ended)
        val discarded = PluginPullClaim.pullEnded(pulls, 1, ended, now(3))
        assertNull(discarded.started, "the upload is still running")
        assertNull(PluginPullClaim.payDebt(discarded.pulls, now(4)).started, "a read does not start one either")
        val after = PluginPullClaim.pushEnded(discarded.pulls, 2, now(5))
        assertEquals(5L, after.started?.id)
        pulls = after.pulls
        assertEquals(PluginPullEnd.Applied, end(pulls, after.started!!))
        val done = PluginPullClaim.pullEnded(pulls, 5, PluginPullEnd.Applied, now(6))
        assertEquals(PluginPullStep(PluginPullState(listRevision = 1)), done)
    }

    @Test
    fun aPullThatStartedDuringAnUploadIsDiscardedEvenIfTheUploadEndsFirst() {
        val edited = PluginPullClaim.edited(PluginPullState(), PluginPush(1, k1.account, 1))
        val pull = PluginPullClaim.wanted(edited, now(2))
        val uploaded = PluginPullClaim.pushEnded(pull.pulls, 1, now(3))
        assertNull(uploaded.started, "one is running")
        val ended = end(uploaded.pulls, pull.started!!)
        assertEquals(PluginPullEnd.Discarded, ended)
        assertEquals(4L, PluginPullClaim.pullEnded(uploaded.pulls, 2, ended, now(4)).started?.id)
    }

    @Test
    fun theUploadOfThisTvsListIsFollowedByNoPull() {
        val pull = PluginPullClaim.wanted(PluginPullState(), now(1))
        val ended = end(pull.pulls, pull.started!!, serverEmpty = true, pulledBefore = false)
        assertEquals(PluginPullEnd.UploadLocal, ended)
        val uploading = PluginPullClaim.pullEnded(pull.pulls, 1, ended, now(2), PluginPush(3, k1.account, 1))
        assertEquals(PluginPullStep(PluginPullState(pendingPushes = listOf(PluginPush(3, k1.account, 1)))), uploading)
        assertEquals(PluginPullStep(PluginPullState()), PluginPullClaim.pushEnded(uploading.pulls, 3, now(4)))
    }

    @Test
    fun anUploadHoldsBackThePullOfANewSignInButNotOfAnotherAccount() {
        val edited = PluginPullClaim.edited(PluginPullState(), PluginPush(1, k1.account, 1))
        val again = k1.copy(authSerial = 2)
        val same = PluginPullClaim.wanted(edited, now(2, again))
        assertEquals(PluginPullEnd.Discarded, end(same.pulls, same.started!!, again))
        val other = k1.copy(account = AccountKey.Account("b"), authSerial = 3)
        val fresh = PluginPullClaim.wanted(edited, now(2, other))
        assertEquals(PluginPullEnd.Applied, end(fresh.pulls, fresh.started!!, other))
    }
}
