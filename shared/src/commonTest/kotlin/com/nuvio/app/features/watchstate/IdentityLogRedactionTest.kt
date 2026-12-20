package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.StoredWatchProgressPayload
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * O3a-log I3 (brief 1.1, 3.1): six named types print no id: `AccountKey.Account`, `AccountKey.Guest`,
 * `Incarnation.Server`, `ProfileRef`, `StoredOwnerStamp` and the string `logName()` returns. Each is
 * printed alone, inside the others (a `ProfileRef` inside a `PersistRequest` whose payload holds a
 * `StoredOwnerStamp`), in a template and through `logName()`. Not claimed: any other class holding a
 * plain `String` id (the list is closed on purpose). The markers are made up.
 */
class IdentityLogRedactionTest {
    private val account = AccountKey.Account("user7f3aSECRET")
    private val guest = AccountKey.Guest("guest91bcSECRET")
    private val server = Incarnation.Server("srv5e2aSECRET")

    private fun assertNoId(text: String) {
        assertFalse("SECRET" in text, "an identity value is printed: ${text.replace("SECRET", "<marker>")}")
    }

    @Test
    fun theAccountKindsPrintTheirKindOnly() {
        assertEquals("acct", account.toString())
        assertEquals("guest", guest.toString())
        assertNoId("$account $guest ${AccountKey.None}")
    }

    @Test
    fun aServerIncarnationPrintsItsKindOnly() {
        assertEquals("srv", server.toString())
        assertEquals("guest", Incarnation.Guest.toString())
    }

    @Test
    fun aProfileRefPrintsKindsAndTheSlot() {
        assertEquals("ProfileRef(acct, slot=2, srv)", ProfileRef(account, 2, server).toString())
        assertEquals("ProfileRef(guest, slot=1, guest)", ProfileRef(guest, 1, Incarnation.Guest).toString())
        assertNoId("[WatchState] installed ${ProfileRef(account, 2, server)} seq=4")
    }

    @Test
    fun logNamePrintsTheKind() {
        assertEquals("acct", account.logName())
        assertEquals("guest", guest.logName())
        assertEquals("none", AccountKey.None.logName())
    }

    @Test
    fun aStoredOwnerStampMapsItsStringsThroughAClosedList() {
        assertEquals(
            "StoredOwnerStamp(acct, srv)",
            StoredOwnerStamp(account = "account:user7f3aSECRET", incarnation = "server:srv5e2aSECRET").toString(),
        )
        assertEquals("StoredOwnerStamp(guest, guest)", StoredOwnerStamp(account = "guest:guest91bcSECRET", incarnation = "guest").toString())
        assertEquals("StoredOwnerStamp(other, other)", StoredOwnerStamp(account = "SECRET", incarnation = "SECRET").toString())
    }

    @Test
    fun theTypesInsideEachOtherPrintNoId() {
        val ref = ProfileRef(account, 3, server)
        val payload = StoredWatchProgressPayload(
            owner = StoredOwnerStamp(account = "account:user7f3aSECRET", incarnation = "server:srv5e2aSECRET"),
        )
        val request = PersistRequest(key = 3, account = account, seq = 7L, payload = payload, owner = ref)
        assertNoId(request.toString())
        assertNoId("${LoadState.Loaded(ref, 7L)} ${Binding.Profile(ref)} ${LoadState.Held(guest, 1, 8L)}")
    }
}
