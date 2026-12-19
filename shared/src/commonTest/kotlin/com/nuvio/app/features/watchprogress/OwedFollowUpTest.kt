package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.tracking.WatchProgressSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1b2 W4 (BUG-295, decision DD shape (ii)): the owed job's one follow-up, exhaustive over paused × the way the
 * current context relates to the attempted one. A follow-up runs only for a context that differs from the one the
 * job attempted (R-295b, R-295d), for the same profile and load, while transitions are not paused (R-295c).
 */
class OwedFollowUpTest {
    private val attempted = WatchProgressSourceContext(
        profileId = 1,
        requestedSource = WatchProgressSource.TRAKT,
        effectiveSource = WatchProgressSource.NUVIO_SYNC,
        isNuvioAuthenticated = true,
        loadSeq = 7L,
    )

    /** Each relation of the current context to [attempted], and whether a follow-up runs for it when not paused. */
    private val rows: List<Triple<String, WatchProgressSourceContext, Boolean>> = listOf(
        Triple("equal", attempted.copy(), false),
        Triple("requested source differs", attempted.copy(requestedSource = WatchProgressSource.NUVIO_SYNC), true),
        Triple("effective source differs", attempted.copy(effectiveSource = WatchProgressSource.TRAKT), true),
        Triple("Nuvio auth differs", attempted.copy(isNuvioAuthenticated = false), true),
        Triple("every source field differs", attempted.copy(requestedSource = WatchProgressSource.SIMKL, effectiveSource = WatchProgressSource.SIMKL, isNuvioAuthenticated = false), true),
        Triple("another profile", attempted.copy(profileId = 2, requestedSource = WatchProgressSource.NUVIO_SYNC), false),
        Triple("another load", attempted.copy(loadSeq = 8L, requestedSource = WatchProgressSource.NUVIO_SYNC), false),
        Triple("no load", attempted.copy(loadSeq = null, requestedSource = WatchProgressSource.NUVIO_SYNC), false),
        Triple("another profile, otherwise equal", attempted.copy(profileId = 2), false),
        Triple("another load, otherwise equal", attempted.copy(loadSeq = 8L), false),
    )

    @Test
    fun notPausedRunsAFollowUpOnlyForADifferentContextOfTheSameProfileAndLoad() {
        for ((what, current, runs) in rows) {
            val next = OwedFollowUp.next(attempted, current, paused = false)
            if (runs) assertEquals(current, next, "$what: the follow-up runs for the current context") else assertNull(next, "$what: no follow-up")
        }
    }

    @Test
    fun pausedNeverRunsAFollowUp() {
        for ((what, current, _) in rows) {
            assertNull(OwedFollowUp.next(attempted, current, paused = true), "$what, paused: no follow-up")
        }
    }

    /** The follow-up is the CURRENT context, never the attempted one: it can never retry what the job attempted (R-295d). */
    @Test
    fun theFollowUpIsNeverTheAttemptedContext() {
        for ((what, current, _) in rows) {
            val next = OwedFollowUp.next(attempted, current, paused = false) ?: continue
            assertEquals(current, next, what)
            assertTrue(next != attempted, "$what: a follow-up equal to the attempted context is a retry")
        }
    }
}
