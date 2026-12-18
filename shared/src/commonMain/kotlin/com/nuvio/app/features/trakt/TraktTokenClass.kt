package com.nuvio.app.features.trakt

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/*
 * O1b spec rev 4, D7 (H18, decision CD). Pure. Classifies every exit of `TraktAuthRepository.accessTokenFor`
 * (line numbers at e2b67b6fae) so that only a real sign-out empties the stored Trakt items; an
 * `Unavailable` pull fails and keeps them.
 */

enum class TraktTokenUnavailableCause { BlankToken, NoRefreshToken, NotOwned, Transient }

/**
 * The exits of `accessTokenFor` after it decided to refresh, in path order: no refresh owner (`:651`);
 * a transport failure (`:674-675`); HTTP 400 whose clear `establish` admitted (`invalidateCredentials`
 * reports the matching credentials cleared) or refused; any other non-2xx (`:689-690`); a parse failure
 * (`:698`); the owner write of the new token refused (`:700-707`); written with a blank new access
 * token (`:709`); written.
 */
enum class TraktRefreshExit {
    NoRefreshOwner, TransportFailure, RejectedCleared, RejectedClearRefused, HttpFailure, ParseFailure,
    WriteRefused, AcceptedBlankToken, Accepted,
}

sealed interface TraktTokenStep {
    data class Done(val tokenClass: TraktTokenClass) : TraktTokenStep

    /** Spend the refresh token (`:647` with a non-blank refresh token). */
    data object Refresh : TraktTokenStep
}

/**
 * D7's classes. D7's "unchanged" rows are not classes and stay out of these functions: a refused slot
 * lookup whose token is not fresh still throws `TraktHeadersRefused` before [beforeRefresh] is asked
 * (`:643`, `:646`), and base mode's switch during the refresh keeps its tip exit (`:677-678`).
 */
sealed interface TraktTokenClass {
    data object Token : TraktTokenClass
    data object SignedOut : TraktTokenClass
    data class Unavailable(val cause: TraktTokenUnavailableCause) : TraktTokenClass

    companion object {
        /** At most two retries per load seq, watched store only, `Transient` only. */
        val TRANSIENT_RETRY_DELAYS: List<Duration> = listOf(60.seconds, 5.minutes)

        /** The section's decision (`:631-650`), first match wins. */
        fun beforeRefresh(
            clientCredentials: Boolean,
            ownerAskRefused: Boolean,
            authenticated: Boolean,
            fresh: Boolean,
            accessTokenBlank: Boolean,
            refreshTokenBlank: Boolean,
        ): TraktTokenStep = when {
            !clientCredentials -> TraktTokenStep.Done(SignedOut)
            ownerAskRefused -> TraktTokenStep.Done(Unavailable(TraktTokenUnavailableCause.NotOwned))
            !authenticated -> TraktTokenStep.Done(SignedOut)
            fresh -> TraktTokenStep.Done(if (accessTokenBlank) Unavailable(TraktTokenUnavailableCause.BlankToken) else Token)
            refreshTokenBlank -> TraktTokenStep.Done(Unavailable(TraktTokenUnavailableCause.NoRefreshToken))
            else -> TraktTokenStep.Refresh
        }

        fun afterRefresh(exit: TraktRefreshExit): TraktTokenClass = when (exit) {
            TraktRefreshExit.RejectedCleared -> SignedOut
            TraktRefreshExit.NoRefreshOwner, TraktRefreshExit.RejectedClearRefused, TraktRefreshExit.WriteRefused ->
                Unavailable(TraktTokenUnavailableCause.NotOwned)
            TraktRefreshExit.TransportFailure, TraktRefreshExit.HttpFailure, TraktRefreshExit.ParseFailure ->
                Unavailable(TraktTokenUnavailableCause.Transient)
            TraktRefreshExit.AcceptedBlankToken -> Unavailable(TraktTokenUnavailableCause.BlankToken)
            TraktRefreshExit.Accepted -> Token
        }

        /** The delay before the next retry after [retriesUsed] retries in this load seq; null is none. */
        fun retryDelay(cause: TraktTokenUnavailableCause, retriesUsed: Int): Duration? =
            if (cause == TraktTokenUnavailableCause.Transient) TRANSIENT_RETRY_DELAYS.getOrNull(retriesUsed) else null
    }
}
