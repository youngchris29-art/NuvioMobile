package com.nuvio.app.core.identity

import kotlin.test.Test
import kotlin.test.assertEquals

/** Spec r8 table WA1 to WA7 (test T60): the work account is the hook's account when a hook runs, else `latest`. */
class WorkAccountRuleTest {

    private val guest = AccountKey.Guest("g")
    private val a = AccountKey.Account("a")
    private val b = AccountKey.Account("b")

    @Test
    fun exhaustiveHookOrLatest() {
        val windows: List<TransitionKind?> = listOf(null, TransitionKind.AccountPublished, TransitionKind.AccountWipe)
        val hooks: List<AccountKey?> = listOf(null, AccountKey.None, guest, a, b)
        val latests = listOf(AccountKey.None, guest, a)
        var n = 0
        for (window in windows) for (hook in hooks) for (latest in latests) {
            assertEquals(hook ?: latest, WorkAccountRule.decide(latest, window, hook), "latest=$latest window=$window hook=$hook")
            n++
        }
        assertEquals(windows.size * hooks.size * latests.size, n)
    }

    /** WA1: no window, no hook; live in Open, Draining, Applying and Recovery with no window. */
    @Test
    fun wa1NoWindowNoHookIsLatest() {
        for (latest in listOf(AccountKey.None, guest, a)) assertEquals(latest, WorkAccountRule.decide(latest, null, null))
    }

    /** WA2: AccountPublished + publish hook for T; live from HookStarted(T) to HookEnded. The hook's account wins. */
    @Test
    fun wa2PublishHookIsTheHooksAccount() {
        assertEquals(b, WorkAccountRule.decide(a, TransitionKind.AccountPublished, b))
        assertEquals(a, WorkAccountRule.decide(AccountKey.None, TransitionKind.AccountPublished, a))
        assertEquals(AccountKey.None, WorkAccountRule.decide(a, TransitionKind.AccountPublished, AccountKey.None))
    }

    /** WA3: AccountPublished + recovery hook for shown S (= latest); live from HookStarted(S) to HookEnded. */
    @Test
    fun wa3RecoveryHookIsTheShownAccount() {
        assertEquals(guest, WorkAccountRule.decide(guest, TransitionKind.AccountPublished, guest))
    }

    /** WA4: AccountPublished, no hook (before any publish, after HookEnded, after a hook threw); latest. */
    @Test
    fun wa4PublishWindowWithoutHookIsLatest() {
        for (latest in listOf(AccountKey.None, guest, a)) assertEquals(latest, WorkAccountRule.decide(latest, TransitionKind.AccountPublished, null))
    }

    /** WA5: AccountWipe, no hook (the wipe body, or a publish window retargeted to a wipe); latest. */
    @Test
    fun wa5WipeWindowWithoutHookIsLatest() {
        for (latest in listOf(AccountKey.None, guest, a)) assertEquals(latest, WorkAccountRule.decide(latest, TransitionKind.AccountWipe, null))
    }

    /** WA6: AccountWipe + publish or recovery hook for X (a later publish in a chain whose window became a wipe); X. */
    @Test
    fun wa6WipeWindowWithHookIsTheHooksAccount() {
        assertEquals(b, WorkAccountRule.decide(a, TransitionKind.AccountWipe, b))
        assertEquals(guest, WorkAccountRule.decide(AccountKey.None, TransitionKind.AccountWipe, guest))
    }

    /** WA7: no window, a hook; impossible in the reducer (B24 refuses it, B12 clears it); the pure rule still returns the hook's. */
    @Test
    fun wa7NoWindowWithHookStillReturnsTheHooksAccount() {
        assertEquals(b, WorkAccountRule.decide(a, null, b))
        assertEquals(AccountKey.None, WorkAccountRule.decide(a, null, AccountKey.None))
    }
}
