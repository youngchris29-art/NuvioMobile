package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CurrentProfileCredentials
import com.nuvio.app.core.identity.TrackerCredentialIssuer
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/*
 * O2 Stage B, B1a (docs/batch-open-reports-spec-o2.md 2.5.2, R9; 2.6.2, I9): what a Trakt request
 * needs, read in one commit section by its issuer. A plain class, not a data class, so it has no
 * `copy`; its constructor is marked, and only TraktAuthRepository.kt opts in. Fork-only.
 */

/**
 * One owner's Trakt sign-in, as its issuer read it: the slot, the store's generation and account
 * (TraktAuthRepository's `FlowOwner`), the bearer headers and the account slug. Issued by
 * `TraktAuthRepository.credentialFor(owner)` (a viewing) or `credentialForCurrent()` (the current
 * profile's own calls). Its text shows the slot only (O3a-log's rule).
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
class TraktCredential @TrackerCredentialIssuer internal constructor(
    val slot: Int,
    internal val generation: Long,
    internal val account: AccountKey,
    internal val headers: Map<String, String>,
    /** The Trakt user the token belongs to, when known: a queued stop records it (R8). */
    internal val accountSlug: String?,
) {
    override fun toString(): String = "TraktCredential(slot=$slot)"
}

/**
 * [com.nuvio.app.features.trakt.TraktAuthRepository.credentialForCurrent]'s answer, in the three
 * shapes its callers had: [credential] (null when refused or signed out), [orThrow] (a refused lookup
 * throws, so the caller keeps what it has), and [tokenClass] (O1b D7's class of the lookup). Marked
 * (r9b): naming or receiving it needs the opt-in, so an unmarked function cannot carry it unlisted.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@CurrentProfileCredentials
class TraktCurrentCredential internal constructor(
    val tokenClass: TraktTokenClass,
    val credential: TraktCredential?,
    internal val refused: Boolean,
) {
    /** The credential, or [TraktHeadersRefused] when the identity gate refused the lookup. */
    internal fun orThrow(): TraktCredential? = if (refused) throw TraktHeadersRefused() else credential
}
