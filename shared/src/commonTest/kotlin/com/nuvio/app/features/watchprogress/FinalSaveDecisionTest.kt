package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * O2 Stage A, section 4 (docs/batch-open-reports-spec-o2.md revision 5): `FinalSaveDecision.sends`,
 * exhaustive over every kind × `Account`, `Guest`, `None`. True only for `Final` with a signed-in
 * account (A5, 0.1 (a)): a guest or a signed-out final makes no Nuvio request. Ids are made up.
 */
class FinalSaveDecisionTest {
    private val accounts: List<AccountKey> = listOf(
        AccountKey.Account("user-fake-a"),
        AccountKey.Guest("guest-fake-g"),
        AccountKey.None,
    )

    @Test
    fun theDomainIsTheFiveKindsOfA2() {
        assertEquals(
            listOf("Periodic", "Cover", "Handoff", "Replaced", "Final"),
            PlayerSaveKind.entries.map { it.name },
            "a new kind needs its own row in this table",
        )
    }

    @Test
    fun onlyASignedInFinalSends() {
        for (kind in PlayerSaveKind.entries) {
            for (account in accounts) {
                val expected = kind == PlayerSaveKind.Final && account is AccountKey.Account
                assertEquals(expected, FinalSaveDecision.sends(kind, account), "sends($kind, $account)")
            }
        }
    }

    @Test
    fun aGuestOrSignedOutFinalNeverSends_TA12a() {
        assertFalse(FinalSaveDecision.sends(PlayerSaveKind.Final, AccountKey.Guest("guest-fake-g")))
        assertFalse(FinalSaveDecision.sends(PlayerSaveKind.Final, AccountKey.None))
    }

    @Test
    fun aSignedInFinalSends() {
        assertEquals(true, FinalSaveDecision.sends(PlayerSaveKind.Final, AccountKey.Account("user-fake-a")))
    }
}

/** A1: the owner's log form carries the slot only, and base mode captures nothing. */
class PlaybackOwnerTest {
    @Test
    fun theOwnerPrintsItsSlotOnly() {
        val owner = PlaybackOwner(ProfileRef(AccountKey.Account("user-fake-secret"), 3, Incarnation.Server("srv-fake-secret")))
        assertEquals("PlaybackOwner(slot=3)", owner.toString())
        assertFalse("secret" in "$owner", "the owner's toString leaks an id")
    }

    @Test
    fun baseModeCapturesNoOwner() {
        val before = IdentityGate.barrierMode
        IdentityGate.barrierMode = false
        try {
            assertNull(PlaybackOwner.capture(), "base mode (composeApp) has no owner")
        } finally {
            IdentityGate.barrierMode = before
        }
    }
}
