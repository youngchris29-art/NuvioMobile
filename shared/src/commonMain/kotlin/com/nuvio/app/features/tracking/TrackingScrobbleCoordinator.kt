package com.nuvio.app.features.tracking

import co.touchlab.kermit.Logger
import com.nuvio.app.features.watchstate.PlaybackOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope

data class TrackingScrobbleFailure(
    val providerId: TrackingProviderId,
    val cause: Throwable,
)

object TrackingScrobbleCoordinator {
    private val log = Logger.withTag("TrackingScrobble")

    /** Test-only (O2 B1b, T-B29 (g)): runs after the recipients are chosen, before any is sent to. */
    internal var afterRecipientsForTest: suspend (List<TrackingScrobbler>) -> Unit = {}

    /**
     * O2 B1b (2.6.12 items 4, 5): the fan-out for [owner], the external return's saved one. The
     * recipients are the connected scrobblers while [owner] holds, decided in one commit section
     * ([TrackingProviderRegistry.connectedScrobblers]); a refusal sends nothing to any tracker. Each
     * recipient's own send then takes [owner]'s credential, scope or stamp.
     */
    suspend fun scrobble(
        owner: PlaybackOwner,
        action: TrackingScrobbleAction,
        event: TrackingScrobbleEvent,
    ): List<TrackingScrobbleFailure> {
        TrackingProviderRegistry.ensureLoaded()
        val recipients = TrackingProviderRegistry.connectedScrobblers(owner)
        afterRecipientsForTest(recipients)
        val failures = dispatchTrackingScrobble(
            scrobblers = recipients,
            owner = owner,
            action = action,
            event = event,
        )
        failures.forEach { failure ->
            log.w(failure.cause) {
                "${failure.providerId.storageId} scrobble ${action.wireValue} failed"
            }
        }
        return failures
    }
}

suspend fun dispatchTrackingScrobble(
    scrobblers: Collection<TrackingScrobbler>,
    owner: PlaybackOwner,
    action: TrackingScrobbleAction,
    event: TrackingScrobbleEvent,
): List<TrackingScrobbleFailure> = supervisorScope {
    scrobblers.map { scrobbler ->
        async {
            try {
                scrobbler.scrobble(owner = owner, action = action, event = event)
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                TrackingScrobbleFailure(providerId = scrobbler.providerId, cause = error)
            }
        }
    }.awaitAll().filterNotNull()
}
