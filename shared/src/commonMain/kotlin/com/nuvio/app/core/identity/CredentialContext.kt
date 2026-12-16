package com.nuvio.app.core.identity

/**
 * Spec 2.6.2 (O1a code round 5): the token the barrier mints for one fan-out (a profile apply, or
 * the account-published hook inside the auth window) and invalidates when that fan-out ends. Only
 * the fan-out's own credential steps (`traktAuth`, `mdbListAccount`) pass it to a sign-in load;
 * a load carrying the live token, for its [account] and [slot], is admitted in any phase.
 */
class CredentialContext private constructor(val account: AccountKey, val slot: Int) {
    internal companion object {
        private var live: CredentialContext? = null

        /** Mints the token for the fan-out of [slot] under the account the barrier is applying, runs it, then invalidates it. */
        fun <T> during(slot: Int, fanOut: (CredentialContext) -> T): T {
            val context = IdentityLocks.withCommit {
                CredentialContext(IdentityRuntime.snapshot().latestAccount, slot).also { live = it }
            }
            try {
                return fanOut(context)
            } finally {
                IdentityLocks.withCommit { if (live === context) live = null }
            }
        }

        /** Under the commit lock. */
        fun isLiveLocked(context: CredentialContext): Boolean = live === context
    }
}
