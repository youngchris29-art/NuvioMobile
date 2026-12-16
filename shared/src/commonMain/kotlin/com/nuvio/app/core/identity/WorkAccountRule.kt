package com.nuvio.app.core.identity

/*
 * Spec revision 8 (design note, sections 1 and 2): the account that work inside an open auth window
 * runs under. Pure. The account hook runs before WindowAccount records the published account (r2-1),
 * so a load or credential context inside the hook must not read `latestAccount`: that is still the
 * outgoing account (None at a cold launch). Fork-only.
 */
internal object WorkAccountRule {
    /**
     * The hook's own account while a publish or recovery hook runs, under either window kind (WA2,
     * WA3, WA6); [latest] otherwise (WA1, WA4, WA5). A hook with no window (WA7) cannot happen, since
     * B24 refuses HookStarted outside a window and B12 clears it; the rule still answers the hook's.
     */
    @Suppress("UNUSED_PARAMETER") // [window] is part of the decision's table; no row depends on it.
    fun decide(latest: AccountKey, window: TransitionKind?, hook: AccountKey?): AccountKey = hook ?: latest
}
