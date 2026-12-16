package com.nuvio.app.core.identity

import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.watchstate.CredentialLoadGate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The CredentialContext the barrier mints for the account-published fan-out must carry the PUBLISHED
 * account. [CredentialContext.during] reads `latestAccount`, which `IdentityImmediate.publishAuth` sets
 * only after the hook ran (BarrierModel.kt:341), so at boot the context carries the outgoing account
 * (EXPECTED RED for the account assertions). The gate assertion is expected to PASS today: the gate
 * compares the context with the same stale `latestAccount`, so the two agree and the load is admitted.
 */
class PublishHookCredentialContextTest {
    private val slot = 1

    private class Seen(var account: AccountKey? = null, var admitted: Boolean? = null, var loaded: Boolean = false)

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        IdentityGate.barrierMode = true
    }

    @AfterTest
    fun tearDown() {
        try {
            IdentityAccountHooks.resetForTest()
        } finally {
            IdentityGate.barrierMode = false
            resetIdentityForTest()
        }
    }

    private fun bootPublish(state: AuthState.Authenticated): Seen {
        val seen = Seen()
        IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
        IdentityAccountHooks.ensureLoaded = {}
        IdentityAccountHooks.stampList = {}
        IdentityAccountHooks.resetAddons = {}
        IdentityAccountHooks.activeSlot = { slot }
        IdentityAccountHooks.fanOut = { s ->
            CredentialContext.during(s) { ctx ->
                seen.account = ctx.account
                seen.admitted = CredentialLoadGate.load("trakt", s, ctx, loaded = { false }) { seen.loaded = true }
            }
            emptyList()
        }
        IdentityImmediate.publishAuth(state) {}
        IdentityImmediate.chainEnded()
        return seen
    }

    private fun kind(a: AccountKey?): String = when (a) {
        is AccountKey.Account -> "account"
        is AccountKey.Guest -> "guest"
        AccountKey.None -> "none"
        null -> "unset"
    }

    @Test
    fun guestAtBootFanOutContextCarriesTheGuest() {
        val seen = bootPublish(AuthState.Authenticated("guest-ctx-1", null, true))
        // Expected to PASS today: gate and context agree (both read the same latestAccount).
        assertTrue(seen.admitted == true && seen.loaded, "gate verdict admitted=${seen.admitted} loaded=${seen.loaded} for the published guest")
        assertEquals(AccountKey.Guest("guest-ctx-1"), seen.account, "fan-out context account kind=${kind(seen.account)}, published kind=guest")
    }

    @Test
    fun accountAtBootFanOutContextCarriesTheAccount() {
        val seen = bootPublish(AuthState.Authenticated("user-ctx-1", null, false))
        // Expected to PASS today: gate and context agree (both read the same latestAccount).
        assertTrue(seen.admitted == true && seen.loaded, "gate verdict admitted=${seen.admitted} loaded=${seen.loaded} for the published account")
        assertEquals(AccountKey.Account("user-ctx-1"), seen.account, "fan-out context account kind=${kind(seen.account)}, published kind=account")
    }
}
