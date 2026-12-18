package com.nuvio.app.features.trakt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * O1b spec rev 4, D7 (H18, decision CD; B-T8, pure half): every input of the section's decision and
 * every refresh exit against D7's table, the bounded retry, and the named pure rows.
 */
class TraktTokenClassTest {

    private val notOwned = TraktTokenClass.Unavailable(TraktTokenUnavailableCause.NotOwned)
    private val transient = TraktTokenClass.Unavailable(TraktTokenUnavailableCause.Transient)
    private val blank = TraktTokenClass.Unavailable(TraktTokenUnavailableCause.BlankToken)
    private val noRefresh = TraktTokenClass.Unavailable(TraktTokenUnavailableCause.NoRefreshToken)

    private data class Inputs(
        val clientCredentials: Boolean,
        val ownerAskRefused: Boolean,
        val authenticated: Boolean,
        val fresh: Boolean,
        val accessTokenBlank: Boolean,
        val refreshTokenBlank: Boolean,
    )

    private val bools = listOf(false, true)
    private val allInputs: List<Inputs> = buildList {
        for (c in bools) for (o in bools) for (a in bools) for (f in bools) for (ab in bools) for (rb in bools) {
            add(Inputs(c, o, a, f, ab, rb))
        }
    }

    /** D7's rows for `:631-650`, in the tip's path order, as a list of (applies, result). */
    private fun oracle(i: Inputs): TraktTokenStep {
        val rows: List<Pair<Boolean, TraktTokenStep>> = listOf(
            !i.clientCredentials to TraktTokenStep.Done(TraktTokenClass.SignedOut), // :631 no client credentials
            i.ownerAskRefused to TraktTokenStep.Done(notOwned), // :642 an owner ask not admitted
            !i.authenticated to TraktTokenStep.Done(TraktTokenClass.SignedOut), // :644 not authenticated
            (i.fresh && i.accessTokenBlank) to TraktTokenStep.Done(blank), // :645 fresh, blank access token
            i.fresh to TraktTokenStep.Done(TraktTokenClass.Token), // :645 fresh token
            i.refreshTokenBlank to TraktTokenStep.Done(noRefresh), // :647/:650 expired, no refresh token
        )
        return rows.firstOrNull { it.first }?.second ?: TraktTokenStep.Refresh
    }

    /** D7's rows for the refresh exits. */
    private val exitTable: Map<TraktRefreshExit, TraktTokenClass> = mapOf(
        TraktRefreshExit.NoRefreshOwner to notOwned,
        TraktRefreshExit.TransportFailure to transient,
        TraktRefreshExit.RejectedCleared to TraktTokenClass.SignedOut,
        TraktRefreshExit.RejectedClearRefused to notOwned,
        TraktRefreshExit.HttpFailure to transient,
        TraktRefreshExit.ParseFailure to transient,
        TraktRefreshExit.WriteRefused to notOwned,
        TraktRefreshExit.AcceptedBlankToken to blank,
        TraktRefreshExit.Accepted to TraktTokenClass.Token,
    )

    private fun before(i: Inputs) = TraktTokenClass.beforeRefresh(
        i.clientCredentials, i.ownerAskRefused, i.authenticated, i.fresh, i.accessTokenBlank, i.refreshTokenBlank,
    )

    @Test
    fun everySectionInputDecidesAsTheTable() {
        for (i in allInputs) assertEquals(oracle(i), before(i), "[O1b D7] beforeRefresh($i)")
        assertEquals(64, allInputs.size)
    }

    @Test
    fun everyRefreshExitDecidesAsTheTable() {
        assertEquals(TraktRefreshExit.entries.toSet(), exitTable.keys, "[O1b D7] a new exit needs a table row")
        for (exit in TraktRefreshExit.entries) {
            assertEquals(exitTable.getValue(exit), TraktTokenClass.afterRefresh(exit), "[O1b D7] afterRefresh($exit)")
        }
    }

    @Test
    fun onlyARealSignOutReadsSignedOut() {
        for (i in allInputs) {
            if (before(i) == TraktTokenStep.Done(TraktTokenClass.SignedOut)) {
                assertEquals(true, !i.clientCredentials || (!i.ownerAskRefused && !i.authenticated), "[O1b D7] $i")
            }
        }
        val signedOutExits = TraktRefreshExit.entries.filter { TraktTokenClass.afterRefresh(it) == TraktTokenClass.SignedOut }
        assertEquals(listOf(TraktRefreshExit.RejectedCleared), signedOutExits, "[O1b D7] only an admitted clear after HTTP 400")
    }

    @Test
    fun aRefreshIsSpentOnlyForAnAdmittedAuthenticatedExpiredTokenWithARefreshToken() {
        for (i in allInputs) {
            val refresh = before(i) == TraktTokenStep.Refresh
            val expected = i.clientCredentials && !i.ownerAskRefused && i.authenticated && !i.fresh && !i.refreshTokenBlank
            assertEquals(expected, refresh, "[O1b D7] $i")
        }
    }

    // ---------------------------------------------------------------- named pure rows (B-T8)

    @Test
    fun http400WhoseClearIsRefusedIsNotOwned() {
        assertEquals(notOwned, TraktTokenClass.afterRefresh(TraktRefreshExit.RejectedClearRefused))
    }

    @Test
    fun http400WhoseClearIsAdmittedIsSignedOutInTheSameCall() {
        assertEquals(TraktTokenClass.SignedOut, TraktTokenClass.afterRefresh(TraktRefreshExit.RejectedCleared))
    }

    @Test
    fun aBlankTokenFromAnAcceptedRefreshIsBlankToken() {
        assertEquals(blank, TraktTokenClass.afterRefresh(TraktRefreshExit.AcceptedBlankToken))
    }

    @Test
    fun anExpiredTokenWithNoRefreshTokenIsNoRefreshTokenAndNeverRetries() {
        val i = Inputs(clientCredentials = true, ownerAskRefused = false, authenticated = true, fresh = false, accessTokenBlank = false, refreshTokenBlank = true)
        assertEquals(TraktTokenStep.Done(noRefresh), before(i))
        assertNull(TraktTokenClass.retryDelay(TraktTokenUnavailableCause.NoRefreshToken, 0))
    }

    @Test
    fun theOwnerRefusalWinsOverNotAuthenticated() {
        val i = Inputs(clientCredentials = true, ownerAskRefused = true, authenticated = false, fresh = false, accessTokenBlank = true, refreshTokenBlank = true)
        assertEquals(TraktTokenStep.Done(notOwned), before(i))
    }

    // ---------------------------------------------------------------- bounded retry (CD)

    @Test
    fun retryDelaysForEveryCauseAndCount() {
        for (cause in TraktTokenUnavailableCause.entries) for (used in -1..4) {
            val want = when {
                cause != TraktTokenUnavailableCause.Transient -> null
                used == 0 -> 60.seconds
                used == 1 -> 5.minutes
                else -> null
            }
            assertEquals(want, TraktTokenClass.retryDelay(cause, used), "[O1b D7] retryDelay($cause, $used)")
        }
    }

    @Test
    fun atMostTwoRetriesPerLoadSeq() {
        for (cause in TraktTokenUnavailableCause.entries) {
            var used = 0
            while (TraktTokenClass.retryDelay(cause, used) != null && used < 10) used++
            assertEquals(if (cause == TraktTokenUnavailableCause.Transient) 2 else 0, used, "[O1b D7] $cause")
        }
    }
}
