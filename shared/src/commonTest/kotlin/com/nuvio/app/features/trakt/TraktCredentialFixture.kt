@file:OptIn(TrackerCredentialIssuer::class, CurrentProfileCredentials::class)

package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.TrackerCredentialIssuer

/**
 * O2 B1a: made-up Trakt credentials for tests that stand in for the issuer (the seams of
 * [TraktProgressRepository] and the engine's tests). Production code never builds one outside
 * [TraktAuthRepository]: the opt-in here is the tests' alone. Header values are made-up markers.
 */
internal object TraktCredentialFixture {
    fun credential(
        headers: Map<String, String> = mapOf("Authorization" to "Bearer fixture-marker"),
        slot: Int = 1,
        account: AccountKey = AccountKey.None,
        accountSlug: String? = null,
        generation: Long = 0L,
    ): TraktCredential = TraktCredential(slot, generation = generation, account = account, headers = headers, accountSlug = accountSlug)

    /** A current-profile answer: `Token` with [headers], or `SignedOut` when null (beta.30's null headers). */
    fun answer(headers: Map<String, String>?): TraktCurrentCredential =
        if (headers == null) {
            TraktCurrentCredential(TraktTokenClass.SignedOut, credential = null, refused = false)
        } else {
            TraktCurrentCredential(TraktTokenClass.Token, credential(headers), refused = false)
        }

    /** A made-up bearer marker per owner row, so a test can tell whose credential a request carried. */
    fun headersOf(owner: com.nuvio.app.features.watchstate.PlaybackOwner): Map<String, String> =
        mapOf("Authorization" to "Bearer marker-${owner.ref.queueStamp()}")

    /** The gate refused the lookup (beta.30's `TraktHeadersRefused`). */
    fun refused(): TraktCurrentCredential =
        TraktCurrentCredential(TraktTokenClass.Unavailable(TraktTokenUnavailableCause.NotOwned), credential = null, refused = true)
}

/**
 * O2 B1a: a [TraktOwnerPort] for the engine and outbox tests. By default every owner holds, is
 * connected with [slug] and gets a made-up credential; tests flip [holds] to model a switch.
 */
internal class FakeTraktOwnerPort(
    var holds: (com.nuvio.app.features.watchstate.PlaybackOwner) -> Boolean = { true },
    var connected: Boolean = true,
    var slug: String? = null,
    /** The sign-in generation a connection and an issued credential carry (Codex r1 P1); a reconnect bumps it. */
    var signIn: Long = 0L,
    var credentialFor: ((com.nuvio.app.features.watchstate.PlaybackOwner) -> TraktCredential?)? = null,
) : TraktOwnerPort {
    val refreshed = mutableListOf<com.nuvio.app.features.watchstate.PlaybackOwner>()
    /** Runs right after a connection is handed out: a switch between building an entry and writing it. */
    var afterConnection: (() -> Unit)? = null
    /** Runs right before a credential is read: a switch just before the send's credential read. */
    var beforeCredential: (() -> Unit)? = null
    val credentialAsks = mutableListOf<com.nuvio.app.features.watchstate.PlaybackOwner>()

    override fun holds(owner: com.nuvio.app.features.watchstate.PlaybackOwner): Boolean = holds.invoke(owner)

    /** O2 B2 (T-B35): how many connection reads were made. */
    var connectionAsks = 0

    override fun connection(owner: com.nuvio.app.features.watchstate.PlaybackOwner): TraktOwnerConnection? =
        (if (connected && holds.invoke(owner)) TraktOwnerConnection(slug, signIn) else null).also { connectionAsks += 1; afterConnection?.invoke() }

    override suspend fun credential(owner: com.nuvio.app.features.watchstate.PlaybackOwner): TraktCredential? {
        credentialAsks += owner
        beforeCredential?.invoke()
        if (!holds.invoke(owner)) return null
        return credentialFor?.invoke(owner) ?: TraktCredentialFixture.credential(
            headers = TraktCredentialFixture.headersOf(owner), slot = owner.ref.slot, account = owner.ref.account, generation = signIn,
        )
    }

    override suspend fun refreshProgress(owner: com.nuvio.app.features.watchstate.PlaybackOwner) {
        refreshed += owner
    }

    /** O2 B2: each owned settings refresh asked, with its sign-in; [onRefreshAccount] models what it does. */
    val accountRefreshes = mutableListOf<Pair<com.nuvio.app.features.watchstate.PlaybackOwner, Long>>()
    var onRefreshAccount: (() -> Unit)? = null

    override suspend fun refreshAccount(owner: com.nuvio.app.features.watchstate.PlaybackOwner, signIn: Long) {
        accountRefreshes += owner to signIn
        onRefreshAccount?.invoke()
    }
}
