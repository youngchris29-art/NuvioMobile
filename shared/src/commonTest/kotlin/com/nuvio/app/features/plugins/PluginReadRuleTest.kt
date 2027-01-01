package com.nuvio.app.features.plugins

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityPhase
import kotlin.test.Test
import kotlin.test.assertEquals

/** Who may see which list, and whose a file is. */
class PluginReadRuleTest {

    private val epoch = IdentityEpoch(1)
    private val phases = listOf(
        IdentityPhase.Open,
        IdentityPhase.Draining(epoch),
        IdentityPhase.Closed(epoch),
        IdentityPhase.Applying(epoch),
        IdentityPhase.Recovery(epoch),
    )

    @Test
    fun everyRead() {
        var cases = 0
        for (phase in phases) for (loading in listOf(true, false)) for (owner in listOf(null, "account:a", "guest"))
            for (loadedOwner in listOf(null, "account:a", "guest")) for (loadedSlot in listOf(null, 1, 2)) {
                cases += 1
                val mine = owner != null && loadedOwner == owner && loadedSlot == 1
                val expected = when (phase) {
                    IdentityPhase.Open -> when {
                        owner == null -> PluginRead.Empty
                        mine -> PluginRead.Copy
                        loading -> PluginRead.Load
                        else -> PluginRead.Empty
                    }
                    is IdentityPhase.Draining -> if (mine) PluginRead.Copy else PluginRead.Empty
                    else -> PluginRead.Empty
                }
                assertEquals(
                    expected,
                    PluginReadRule.read(phase, loading, owner, slot = 1, loadedOwner, loadedSlot),
                    "phase=$phase loading=$loading owner=$owner loaded=$loadedOwner/$loadedSlot",
                )
            }
        assertEquals(5 * 2 * 3 * 3 * 3, cases)
    }

    @Test
    fun onlyTheGatesOwnRowWithAnIdShares() {
        for (slot in 1..3) for (active in listOf(null, 1, 2, 3)) for (id in listOf(null, "", " ", "row")) for (primary in listOf(true, false)) {
            val shares = active == slot && id == "row" && primary
            assertEquals(
                if (shares) 1 else slot,
                PluginReadRule.effectiveSlot(slot, active, id, primary),
                "slot=$slot active=$active id=$id primary=$primary",
            )
        }
    }

    /** Only while the gate admits nothing, and only if the row is not the gate's, is the loaded list the live one. */
    @Test
    fun theLiveListWhileTheRowIsAheadOfTheGate() {
        val admitNothing = setOf(IdentityPhase.Closed(epoch), IdentityPhase.Applying(epoch), IdentityPhase.Recovery(epoch))
        var loadedOnes = 0
        for (phase in phases) for (slot in 1..3) for (active in listOf(null, 1, 2, 3)) for (primary in listOf(true, false)) for (loaded in listOf(null, 1, 2, 3)) {
            val byRow = PluginReadRule.effectiveSlot(slot, active, "row", primary)
            val ahead = phase in admitNothing && active != slot && loaded != null
            if (ahead) loadedOnes += 1
            assertEquals(
                if (ahead) loaded else byRow,
                PluginReadRule.liveSlot(phase, slot, active, byRow, loaded),
                "phase=$phase slot=$slot active=$active primary=$primary loaded=$loaded",
            )
        }
        assertEquals(3 * 3 * 3 * 2 * 3, loadedOnes)
    }

    @Test
    fun aFileBelongsToItsOwner() {
        val a = PluginReadRule.fileOwner(AccountKey.Account("a"))
        val guest = PluginReadRule.fileOwner(AccountKey.Guest("one"))
        assertEquals("account:a", a)
        assertEquals("guest", guest)
        assertEquals(guest, PluginReadRule.fileOwner(AccountKey.Guest("two")), "every guest start makes a new id")
        assertEquals(null, PluginReadRule.fileOwner(AccountKey.None))

        val owners = listOf("account:a", "account:b", "guest")
        for (named in owners + null) for (owner in owners) {
            val expected = when (named) {
                null -> PluginFileUse.UseAndName
                owner -> PluginFileUse.Use
                else -> PluginFileUse.Ignore
            }
            assertEquals(expected, PluginReadRule.fileUse(named, owner), "named=$named owner=$owner")
        }
    }
}
