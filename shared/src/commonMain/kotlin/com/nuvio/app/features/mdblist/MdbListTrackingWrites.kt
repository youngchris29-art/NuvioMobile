package com.nuvio.app.features.mdblist

import com.nuvio.app.features.tracking.TrackingHistoryItem
import com.nuvio.app.features.tracking.TrackingHistoryWriter
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingMutationResult
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.tracking.TrackingScrobbler
import com.nuvio.app.features.tracking.TrackingSeekScrobblePolicy
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watchstate.OwnerGate
import com.nuvio.app.features.watchstate.PlaybackOwner
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException

/**
 * MDBList's history writer and scrobbler. Every episode goes out in TMDB's numbering (upstream
 * facf25ec3): the player and the watched list speak the add-on's, which can split an anime into
 * seasons differently, so [episodeMappings] translates each reference first.
 */
class MdbListTrackingWrites internal constructor(
    private val sync: MdbListSyncRepository,
    private val history: MdbListHistoryService,
    private val scrobble: MdbListScrobbleService,
    private val episodeMappings: MdbListEpisodeMappingService,
    /** O2 B1b (2.6.3): [MdbListTracker.scopeFor], the owner's scope while it holds. */
    private val scopeFor: (PlaybackOwner) -> MdbListAuthScope?,
) : TrackingHistoryWriter, TrackingScrobbler {
    private val log = Logger.withTag("MdbListWrites")
    override val providerId = TrackingProviderId.MDBLIST
    override val seekScrobblePolicy = TrackingSeekScrobblePolicy.STOP_AND_RESTART

    override suspend fun addToHistory(profileId: Int, items: Collection<TrackingHistoryItem>): TrackingMutationResult {
        val scope = scope(profileId)
        val mapped = items.mapNotNull { item -> item.media.inMdbListNumbering()?.let { item.copy(media = it) } }
        val result = history.add(scope, mapped)
        return result.copy(attemptedCount = items.size, notFoundCount = result.notFoundCount + items.size - mapped.size)
    }

    override suspend fun removeFromHistory(profileId: Int, items: Collection<TrackingMediaReference>): TrackingMutationResult {
        val scope = scope(profileId)
        val mapped = items.mapNotNull { it.inMdbListNumbering() }
        val result = history.remove(scope, mapped)
        return result.copy(attemptedCount = items.size, notFoundCount = result.notFoundCount + items.size - mapped.size)
    }

    /**
     * O2 B1b (2.6.3, 2.4.4 item 12): the owner's scope ([scopeFor]; refused: nothing is sent), carried
     * into every call, and the owner checked again with the scope around each attempt of the POST.
     */
    override suspend fun scrobble(owner: PlaybackOwner, action: TrackingScrobbleAction, event: TrackingScrobbleEvent) {
        val scope = scopeFor(owner) ?: return log.i { "[MdbList] scrobble refused profile=${owner.ref.slot} reason=ownerNotHeld" }
        scrobbleIn(scope, { if (!IdentityLocks.withCommit { OwnerGate.holds(owner) }) throw CancellationException("MDBList owner changed") }, action, event)
    }

    /** The scrobble for [scope]; [attemptCheck] runs with the scope check around each attempt of the POST. */
    internal suspend fun scrobbleIn(scope: MdbListAuthScope, attemptCheck: () -> Unit, action: TrackingScrobbleAction, event: TrackingScrobbleEvent) {
        val media = event.media.inMdbListNumbering(scope) ?: return
        scrobble.scrobble(scope, action, event.copy(media = media), attemptCheck)
    }

    /**
     * Null for an add-on episode MDBList has no counterpart for: not written (Codex r5 #2). A
     * [scope] (the scrobble's) reads that scope's projection, the empty one when it has none.
     */
    private suspend fun TrackingMediaReference.inMdbListNumbering(scope: MdbListAuthScope? = null): TrackingMediaReference? {
        if (episode == null) return this
        sync.ensureLoaded()
        val projection = if (scope == null) sync.currentProjection() else sync.projectionFor(scope) ?: MdbListProgressProjection.Empty
        return episodeMappings.toMdbListNumbering(this, projection.mediaIndex)
            ?: null.also { log.i { "Skipped an MDBList write for ${catalog?.videoId ?: stableKey}: the add-on's episode has no TMDB counterpart" } }
    }

    private fun scope(profileId: Int): MdbListAuthScope = sync.currentScope().also {
        if (it.profileId != profileId) throw CancellationException("MDBList profile changed")
    }
}
