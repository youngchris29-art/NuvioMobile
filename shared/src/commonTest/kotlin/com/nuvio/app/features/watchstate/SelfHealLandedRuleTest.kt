package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.profiles.NuvioProfile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BUG-304 Codex code round 1, P2: the loaded-path self-heal (A2) keeps the landed rule of 79dd5b36d3, pinned against that
 * base rather than against the brief. Each schedule drives the real owner through the harness (its recording seam,
 * no select is run) and lists the requests the owner asked for, as `slot:id` (a blank id is `slot:`), at named points.
 *
 * The expected values were recorded by running this same file, unchanged, on a detached checkout of 79dd5b36d3 in the
 * ownership clone (the file uses only what both trees have: the harness's `reloads`, `sectionCurrent` and
 * `onListPublishedLocked`), then copied here; the fix must give the same requests.
 */
class SelfHealLandedRuleTest {
    private val h = OwnerHarness()

    @AfterTest
    fun tearDown() = h.stop()

    private fun requests() = h.reloads.map { "${it.slot}:${it.row?.id.orEmpty()}" }

    /** The apply settled on [slot] while the loaded slot stays loaded: A2 fires at the next owner section. */
    private fun settleAt(slot: Int) {
        h.setRows(h.profiles.profiles, active = slot, token = h.profiles.listToken)
        h.setRuntime(h.open(slot))
    }

    private fun section() = WatchStateOwner.sectionCurrent("self-heal-landed") {}

    private fun publish(rows: List<NuvioProfile>, token: AccountToken? = h.profiles.listToken) {
        h.setRows(rows, active = h.activeSlot, token = token)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
    }

    /** Slot 1 loaded from a list of [rows]. */
    private fun loadedAt1(rows: List<NuvioProfile>) {
        h.start(1, rows)
        h.load(1)
    }

    private fun schedule(name: String, run: (MutableList<String>) -> Unit): String {
        val points = mutableListOf<String>()
        run(points)
        return "$name | ${points.joinToString(" | ")}"
    }

    private fun MutableList<String>.mark(point: String) = add("$point ${requests()}")

    @Test
    fun aBlankSignedInRowThenItsIdArrives() = assertEquals(
        EXPECTED.getValue("blank-then-id"),
        schedule("blank-then-id") { p ->
            loadedAt1(listOf(h.row(1), h.row(2, id = "")))
            settleAt(2)
            section(); p.mark("A2 on the blank row")
            section(); p.mark("A2 again")
            publish(listOf(h.row(1), h.row(2, id = "srv-b"))); p.mark("the id arrives")
            section(); p.mark("A2 after the id")
        },
    )

    @Test
    fun differentLoadedAndSettledSlots() = assertEquals(
        EXPECTED.getValue("different-slots"),
        schedule("different-slots") { p ->
            loadedAt1(listOf(h.row(1), h.row(2), h.row(3)))
            settleAt(2)
            section(); p.mark("A2")
            section(); p.mark("A2 again")
            publish(listOf(h.row(1), h.row(2).copy(pinEnabled = true), h.row(3))); p.mark("PIN flip")
            section(); p.mark("A2 after the flip")
        },
    )

    @Test
    fun theSettledScopeMovesTwice() = assertEquals(
        EXPECTED.getValue("moves-twice"),
        schedule("moves-twice") { p ->
            loadedAt1(listOf(h.row(1), h.row(2), h.row(3)))
            settleAt(2); section(); p.mark("at 2")
            settleAt(3); section(); p.mark("at 3")
            settleAt(2); section(); p.mark("back at 2")
        },
    )

    @Test
    fun aGuestListsBlankRow() = assertEquals(
        EXPECTED.getValue("guest-row"),
        schedule("guest-row") { p ->
            loadedAt1(listOf(h.row(1), h.row(2, id = "")))
            // The list is now a guest account's (blank ids), read live by the owner; no publication.
            h.setRows(h.profiles.profiles, active = 1, token = AccountToken(AccountKey.Guest("guest-test"), 1))
            settleAt(2)
            section(); p.mark("A2 on the guest row")
            section(); p.mark("A2 again")
        },
    )

    @Test
    fun anAbsentRowThenItIsListed() = assertEquals(
        EXPECTED.getValue("absent-row"),
        schedule("absent-row") { p ->
            loadedAt1(listOf(h.row(1)))
            settleAt(2)
            section(); p.mark("A2 with no row")
            publish(listOf(h.row(1), h.row(2))); p.mark("the row is listed")
            section(); p.mark("A2 with the row")
        },
    )

    @Test
    fun anUnstampedListThenStamped() = assertEquals(
        EXPECTED.getValue("unstamped"),
        schedule("unstamped") { p ->
            loadedAt1(listOf(h.row(1), h.row(2)))
            h.setRows(h.profiles.profiles, active = 1, token = null)
            settleAt(2)
            section(); p.mark("A2 unstamped")
            h.setRows(h.profiles.profiles, active = 2, token = AccountToken(h.account, 1))
            section(); p.mark("A2 stamped")
        },
    )

    private companion object {
        /** Recorded on 79dd5b36d3, 2026-12-20 (see the class comment). */
        val EXPECTED = mapOf(
            "blank-then-id" to
                "blank-then-id | A2 on the blank row [2:] | A2 again [2:] | the id arrives [2:] | A2 after the id [2:, 2:srv-b]",
            "different-slots" to
                "different-slots | A2 [2:srv-h-2] | A2 again [2:srv-h-2] | PIN flip [2:srv-h-2] | A2 after the flip [2:srv-h-2]",
            "moves-twice" to
                "moves-twice | at 2 [2:srv-h-2] | at 3 [2:srv-h-2, 3:srv-h-3] | back at 2 [2:srv-h-2, 3:srv-h-3, 2:srv-h-2]",
            "guest-row" to
                "guest-row | A2 on the guest row [2:] | A2 again [2:]",
            "absent-row" to
                "absent-row | A2 with no row [] | the row is listed [] | A2 with the row [2:srv-h-2]",
            "unstamped" to
                "unstamped | A2 unstamped [] | A2 stamped [2:srv-h-2]",
        )
    }
}
