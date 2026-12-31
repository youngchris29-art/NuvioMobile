package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a switch, a change of sharing and an account wipe leave behind. */
class PluginResetRuleTest {

    private val k1 = PluginPullKey(AccountKey.Account("a"), 1, 1)
    private val k2 = k1.copy(authSerial = 2)

    @Test
    fun aSwitchIsSameOnlyOnTheSlotLastSeen() {
        for (slot in 1..2) for (loaded in listOf(null, 1, 2)) {
            val expected = if (loaded != null && loaded == slot) PluginReset.SameSlot else PluginReset.OtherSlot
            assertEquals(expected, PluginResetRule.forSwitch(slot, loaded), "slot=$slot loaded=$loaded")
            assertEquals(
                loaded != null && expected == PluginReset.OtherSlot,
                PluginResetRule.sharingChanged(slot, loaded),
                "slot=$slot loaded=$loaded",
            )
        }
    }

    @Test
    fun everyResetOverEveryPullState() {
        val pushes = listOf(PluginPush(1, k1.account, 1))
        for (reset in PluginReset.entries) for (current in listOf(null, k1, k2)) for (owed in listOf(null, k1, k2))
            for (pending in listOf(emptyList(), pushes)) {
                val pulls = PluginPullState(3, current?.let { PluginPull(1, it, 3, false) }, owed, pending)
                val expectedDebt = when {
                    reset != PluginReset.SameSlot -> null
                    owed != null -> owed
                    else -> current
                }
                assertEquals(
                    PluginPullState(3, null, expectedDebt, pending),
                    PluginResetRule.pullsAfter(reset, pulls),
                    "$reset current=$current owed=$owed",
                )
            }
    }

    @Test
    fun theFlagAndTheSlot() {
        val flag = PluginReset.entries.associateWith(PluginResetRule::keepsPulledFromServer)
        assertEquals(
            mapOf(PluginReset.OtherSlot to false, PluginReset.SameSlot to true, PluginReset.SharingChanged to false, PluginReset.Wipe to false),
            flag,
        )
        val slot = PluginReset.entries.associateWith { PluginResetRule.loadedSlotAfter(it, 2) }
        assertEquals(
            mapOf(PluginReset.OtherSlot to 2, PluginReset.SameSlot to 2, PluginReset.SharingChanged to 2, PluginReset.Wipe to null),
            slot,
        )
    }

    /** The profile is picked twice before anything is read, then another one. */
    @Test
    fun theSlotIsKnownWhileNothingIsLoaded() {
        var loaded: Int? = null
        val seen = listOf(1, 1, 2).map { slot ->
            val reset = PluginResetRule.forSwitch(slot, loaded)
            loaded = PluginResetRule.loadedSlotAfter(reset, slot)
            reset
        }
        assertEquals(listOf(PluginReset.OtherSlot, PluginReset.SameSlot, PluginReset.OtherSlot), seen)
    }

    /** The profile is picked again while a pull runs: the pull is owed, and the next read starts it. */
    @Test
    fun aPullCutByTheSameProfileRunsAgainOnce() {
        val running = PluginPullClaim.wanted(PluginPullState(), PluginPullNow(k1, true, 1)).pulls
        val twice = PluginResetRule.pullsAfter(PluginReset.SameSlot, PluginResetRule.pullsAfter(PluginReset.SameSlot, running))
        assertEquals(PluginPullState(pullOwed = k1), twice)
        val read = PluginPullClaim.payDebt(twice, PluginPullNow(k1, true, 2))
        assertEquals(2L, read.started?.id)
        assertEquals(null, PluginPullClaim.payDebt(read.pulls, PluginPullNow(k1, true, 3)).started)
        assertEquals(null, PluginPullClaim.payDebt(twice, PluginPullNow(k2, true, 2)).started, "not for a new sign-in")
    }
}
