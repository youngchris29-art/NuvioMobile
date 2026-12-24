package com.nuvio.app.features.tracking

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.Incarnation
import com.nuvio.app.features.watchstate.PlaybackOwner
import com.nuvio.app.features.watchstate.ProfileRef
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Ported verbatim from upstream. The second fake scrobbler only carries a provider *id*; no
 * Simkl code is referenced.
 */
class TrackingScrobbleCoordinatorTest {
    // O2 B1b: the fan-out takes the viewing's owner; its seek form went with `scrobbleSeek` (2.6.12 item 5).
    private val owner = PlaybackOwner(ProfileRef(AccountKey.Account("user-fake"), 2, Incarnation.Server("srv-fake-2")))

    /** O3b-m: an empty recipient list (MDBList the only recipient, left out by the start band) completes with no failures. */
    @Test
    fun anEmptyRecipientListCompletesWithNoFailures() = runBlocking {
        val failures = dispatchTrackingScrobble(
            scrobblers = emptyList(),
            owner = owner,
            action = TrackingScrobbleAction.START,
            event = TrackingScrobbleEvent(
                media = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, ids = TrackingExternalIds(imdb = "tt0111161")),
                progressPercent = 90.0,
            ),
        )
        assertEquals(emptyList(), failures)
    }

    @Test
    fun `fanout isolates one provider failure`() = runBlocking {
        val successful = FakeScrobbler(TrackingProviderId.TRAKT)
        val failing = FakeScrobbler(TrackingProviderId.SIMKL, failure = IllegalStateException("offline"))
        val event = TrackingScrobbleEvent(
            media = TrackingMediaReference(
                kind = TrackingMediaKind.MOVIE,
                ids = TrackingExternalIds(imdb = "tt0111161"),
            ),
            progressPercent = 42.5,
        )

        val failures = dispatchTrackingScrobble(
            scrobblers = listOf(successful, failing),
            owner = owner,
            action = TrackingScrobbleAction.PAUSE,
            event = event,
        )

        assertEquals(1, successful.callCount)
        assertEquals(1, failing.callCount)
        assertEquals(listOf(TrackingProviderId.SIMKL), failures.map(TrackingScrobbleFailure::providerId))
    }

    private class FakeScrobbler(
        override val providerId: TrackingProviderId,
        override val seekScrobblePolicy: TrackingSeekScrobblePolicy = TrackingSeekScrobblePolicy.NONE,
        private val failure: Throwable? = null,
    ) : TrackingScrobbler {
        var callCount: Int = 0

        override suspend fun scrobble(
            owner: PlaybackOwner,
            action: TrackingScrobbleAction,
            event: TrackingScrobbleEvent,
        ) {
            callCount += 1
            failure?.let { throw it }
        }
    }
}
