@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.core.identity

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.watchstate.CredentialLoadGate
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.drainTraktAuthLaunches
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T65 (spec r8, section 2, invariant N-ONE): the CredentialContext the barrier mints for the
 * account-published fan-out carries the PUBLISHED account, and the gate admits the Trakt and MDBList
 * loads made with it. [CredentialContext.during] and [CredentialLoadGate.load] both read the work
 * account (`WorkAccountRule`: the hook's account inside the hook), so the context and the gate agree.
 * On the tip before the work-account fix both read `latestAccount`, which `IdentityImmediate.publishAuth`
 * sets only after the hook ran, so at a cold launch the context named the outgoing account.
 *
 * The fan-out here makes the same calls as `TvOsProviderInstaller`'s `traktAuth` and `mdbListAccount`
 * steps (appleMain, not compiled in jvmTest): `TraktAuthRepository.onProfileChanged(slot, ctx)` and
 * `MdbListTracker.onProfileChanged(slot, ctx)`, with the context from [CredentialContext.during]. The
 * loads are observed through what each store holds afterwards (Trakt's user slug, MDBList's slot and
 * token), never through a stub. All three tests are EXPECTED TO PASS on the current code (the
 * work-account fix is in); none is weakened.
 *
 * The active slot is 2: the MDBList store starts on slot 1 and `selectProfile` ignores the profile it
 * already holds, so a load for slot 2 is the only one a test can see happen. Credentials are fixed
 * test strings, compared for equality and never printed.
 */
class PublishHookCredentialContextTest {
    private val slot = 2
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** What one run of the account-published fan-out saw. */
    private class Seen(val published: AccountKey) {
        var contextAccount: AccountKey? = null

        // Before the context-bearing load, inside the same hook run (window phase Closed).
        var contextlessGateAdmitted: Boolean? = null
        var contextlessGateLoaderRan: Boolean = false
        var traktUserAfterContextless: String? = null
        var mdbSlotAfterContextless: Int? = null
        var mdbTokenAfterContextless: String? = null

        // After the context-bearing load.
        var traktUserAfterContext: String? = null
        var mdbSlotAfterContext: Int? = null
        var mdbTokenAfterContext: String? = null
    }

    private val seen = mutableListOf<Seen>()
    private val originalCleaner: AccountDataCleaner = AccountDataCleanerProvider.cleaner

    private fun traktPayload(user: String): String = json.encodeToString(
        TraktAuthState(
            accessToken = "access-$user",
            refreshToken = "refresh-$user",
            tokenType = "bearer",
            // Far-future expiry: nothing may try to refresh over the network.
            createdAt = 4_000_000_000L,
            expiresIn = 1_000_000_000,
            username = "name-$user",
            userSlug = "slug-$user",
        ),
    )

    private fun mdbPayload(user: String): String =
        json.encodeToString(MdbListStoredAuth(tokens = MdbListTokens("mdb-access-$user", "mdb-refresh-$user", Long.MAX_VALUE)))

    /** The two providers' sign-ins for [user], in the slot's storage (what the account's data holds). */
    private fun seedCredentials(user: String) {
        TraktAuthStorage.savePayload(slot, traktPayload(user))
        PlatformMdbListAuthPersistence.write(slot, mdbPayload(user))
    }

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("PublishHookCredentialContextTest")
        drainTraktAuthLaunches()
        PlatformMdbListAuthPersistence.clear()
        // The store starts on slot 1 (not the active slot), holding nothing.
        MdbListTracker.clearLocalState()
        MdbListTracker.store.selectProfile(1)
        seen.clear()
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        IdentityGate.barrierMode = true
    }

    @AfterTest
    fun tearDown() {
        try {
            AccountDataCleanerProvider.cleaner = originalCleaner
            IdentityAccountHooks.resetForTest()
        } finally {
            IdentityGate.barrierMode = false
            resetIdentityForTest()
            try {
                drainTraktAuthLaunches()
                PlatformMdbListAuthPersistence.clear()
                PlatformMdbListSyncStorage.clearAll()
                MdbListTracker.clearLocalState()
                MdbListTracker.store.selectProfile(1)
            } finally {
                PersistedSignInKeys.blank("PublishHookCredentialContextTest")
            }
        }
    }

    /**
     * The hook as production orders it, with the fan-out reduced to the credential steps. Each run
     * appends a [Seen]: first a context-less load for the slot (the real entry points, inside the
     * window), then the fan-out's own, with the context from [CredentialContext.during].
     */
    private fun installHooks() {
        IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
        IdentityAccountHooks.ensureLoaded = {}
        IdentityAccountHooks.stampList = {}
        IdentityAccountHooks.resetAddons = {}
        IdentityAccountHooks.activeSlot = { slot }
        IdentityAccountHooks.fanOut = { s ->
            val published = IdentityRuntime.snapshot().workAccount
            val run = Seen(published)
            // T65 (b): a context-less Trakt load inside the window is refused (phase Closed). The gate
            // itself, then the real Trakt and MDBList entry points the rest of the app calls without one.
            run.contextlessGateAdmitted =
                CredentialLoadGate.load("trakt", s, null, loaded = { false }) { run.contextlessGateLoaderRan = true }
            TraktAuthRepository.ensureLoaded(s)
            MdbListTracker.ensureLoaded(s)
            run.traktUserAfterContextless = TraktAuthRepository.currentAccountSlug()
            run.mdbSlotAfterContextless = MdbListTracker.store.scope().profileId
            run.mdbTokenAfterContextless = MdbListTracker.store.authorization()?.tokens?.accessToken
            // T65 (a), (c): the fan-out's `traktAuth` and `mdbListAccount` steps.
            CredentialContext.during(s) { ctx ->
                run.contextAccount = ctx.account
                TraktAuthRepository.onProfileChanged(s, ctx)
                MdbListTracker.onProfileChanged(s, ctx)
            }
            run.traktUserAfterContext = TraktAuthRepository.currentAccountSlug()
            run.mdbSlotAfterContext = MdbListTracker.store.scope().profileId
            run.mdbTokenAfterContext = MdbListTracker.store.authorization()?.tokens?.accessToken
            seen += run
            emptyList()
        }
    }

    private fun publish(state: AuthState) {
        IdentityImmediate.publishAuth(state) {}
        IdentityImmediate.chainEnded()
    }

    private fun kind(a: AccountKey?): String = when (a) {
        is AccountKey.Account -> "account"
        is AccountKey.Guest -> "guest"
        AccountKey.None -> "none"
        null -> "unset"
    }

    /** The N-ONE assertions for one fan-out run: context names [expected], both loads admitted, the context-less load refused. */
    private fun assertRun(case: String, run: Seen, expected: AccountKey, user: String) {
        assertEquals(
            expected,
            run.contextAccount,
            "T65 $case: fan-out context account kind=${kind(run.contextAccount)}, published kind=${kind(expected)}",
        )
        assertEquals(expected, run.published, "T65 $case: the work account inside the hook was kind=${kind(run.published)}, published kind=${kind(expected)}")
        // The Trakt load made with the context was admitted: the store holds this account's sign-in.
        assertTrue("slug-$user" == run.traktUserAfterContext, "T65 $case: the Trakt load with the context was not admitted (store does not hold the published account's sign-in)")
        // The MDBList load made with the context was admitted: the store moved to the slot and holds its token.
        assertEquals(slot, run.mdbSlotAfterContext, "T65 $case: the MDBList load with the context was not admitted (store did not move to slot $slot)")
        assertTrue("mdb-access-$user" == run.mdbTokenAfterContext, "T65 $case: the MDBList store does not hold the published account's token after the context load")
        // The context-less loads inside the window were refused (Closed): nothing loaded before the context's own load.
        assertEquals(false, run.contextlessGateAdmitted, "T65 $case (b): a context-less credential load inside the window was admitted")
        assertTrue(!run.contextlessGateLoaderRan, "T65 $case (b): the context-less gate ran its loader")
        assertTrue(run.traktUserAfterContextless == null, "T65 $case (b): a context-less TraktAuthRepository.ensureLoaded loaded inside the window")
        assertEquals(1, run.mdbSlotAfterContextless, "T65 $case (b): a context-less MdbListTracker.ensureLoaded moved the store inside the window")
        assertTrue(run.mdbTokenAfterContextless == null, "T65 $case (b): a context-less MdbListTracker.ensureLoaded loaded a token inside the window")
    }

    @Test
    fun guestAtBootFanOutContextCarriesTheGuestAndAdmitsTheLoads() {
        installHooks()
        seedCredentials("guest")
        publish(AuthState.Authenticated("guest-ctx-1", null, true))
        assertEquals(1, seen.size, "T65 guest at boot: the fan-out ran ${seen.size} times, expected once")
        assertRun("guest at boot", seen.single(), AccountKey.Guest("guest-ctx-1"), "guest")
    }

    @Test
    fun accountAtBootFanOutContextCarriesTheAccountAndAdmitsTheLoads() {
        installHooks()
        seedCredentials("a")
        publish(AuthState.Authenticated("user-ctx-1", null, false))
        assertEquals(1, seen.size, "T65 account at boot: the fan-out ran ${seen.size} times, expected once")
        assertRun("account at boot", seen.single(), AccountKey.Account("user-ctx-1"), "a")
    }

    /**
     * T65 (a): B's publish after A's wipe, in the production order (spec r8 section 0b): A is published,
     * the auth model then publishes `Unauthenticated`, and B's accept runs the wipe (through the real
     * `IdentityImmediate.accountWipe` and the account data cleaner, here clearing both providers'
     * memory and storage as the registry does) before B is published in the same new chain. During B's
     * hook the outgoing account is `None`, so on the tip the context named `None` and the gate (reading
     * the same stale account) refused everything but the context's own.
     */
    @Test
    fun bPublishAfterAsWipeFanOutContextNamesBAndAdmitsTheLoads() {
        installHooks()
        seedCredentials("a")
        publish(AuthState.Authenticated("user-ctx-a", null, false))
        assertEquals(1, seen.size, "T65 A then B: A's fan-out ran ${seen.size} times, expected once")
        assertRun("A then B, A's publish", seen.single(), AccountKey.Account("user-ctx-a"), "a")

        publish(AuthState.Unauthenticated)

        AccountDataCleanerProvider.cleaner = AccountDataCleaner {
            TraktAuthRepository.clearLocalState()
            MdbListTracker.clearLocalState()
            TraktAuthStorage.savePayload(slot, "")
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            // The store is back on a slot that is not the active one, as a fresh process would have it.
            MdbListTracker.store.selectProfile(1)
        }
        IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }
        assertNull(TraktAuthRepository.currentAccountSlug(), "T65 A then B: the wipe left A's Trakt sign-in in memory")
        assertTrue(MdbListTracker.store.authorization() == null, "T65 A then B: the wipe left A's MDBList token in memory")

        // B's own data, then B's accept publishes B (the serial changed with the new session).
        seedCredentials("b")
        IdentityRuntime.authSerial = { 2 }
        publish(AuthState.Authenticated("user-ctx-b", null, false))

        assertEquals(2, seen.size, "T65 A then B: the fan-out ran ${seen.size} times in total, expected twice (A, B)")
        assertRun("A then B, B's publish after A's wipe", seen[1], AccountKey.Account("user-ctx-b"), "b")
    }

    /**
     * T65 (b), on its own: a context-less Trakt load inside the hook's window is refused, and the
     * context's own load, made right after it in the same hook, is admitted.
     */
    @Test
    fun aContextlessTraktLoadInsideTheHookIsRefusedAndTheContextsOwnIsAdmitted() {
        installHooks()
        seedCredentials("c")
        publish(AuthState.Authenticated("user-ctx-c", null, false))
        val run = seen.single()
        assertEquals(false, run.contextlessGateAdmitted, "T65 context-less Trakt load: the gate admitted it inside the window")
        assertTrue(run.traktUserAfterContextless == null, "T65 context-less Trakt load: TraktAuthRepository.ensureLoaded loaded inside the window")
        assertTrue("slug-c" == run.traktUserAfterContext, "T65 context-less Trakt load: the context's own load, right after, was not admitted")
    }
}
