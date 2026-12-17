package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.RejectReason
import com.nuvio.app.features.watchstate.SectionResult

/**
 * O1s K1 (invariant): a publication a collector could not make is an owner-held debt. It carries no
 * payload: a drain re-derives it from the owner's state under the commit lock, so an extra or late
 * drain costs one publish and can only publish the loaded profile's rows.
 */
enum class Publication { Progress, FollowedShows }

/** The events that drain every owed publication, each in its own commit lock hold (spec 2, K1). */
enum class DrainTrigger { SectionAdmitted, OpenReturned, ActiveRowChanged }

sealed interface OwedEvent {
    /** The publication's section did not return `Done`: it is owed (recorded in the same lock hold). */
    data class Refused(val publication: Publication) : OwedEvent

    /** The publication's section returned `Done`: its debt, and only its, clears. */
    data class Done(val publication: Publication) : OwedEvent

    data class Trigger(val trigger: DrainTrigger) : OwedEvent
}

/** [next] is the owed set after the event; [drain] the publications to run through admission now. */
data class Owed(val next: Set<Publication>, val drain: Set<Publication>)

object OwedPublications {
    fun next(owed: Set<Publication>, event: OwedEvent): Owed = when (event) {
        is OwedEvent.Refused -> Owed(owed + event.publication, emptySet())
        is OwedEvent.Done -> Owed(owed - event.publication, emptySet())
        // A drained publication stays owed until its own section returns Done.
        is OwedEvent.Trigger -> Owed(owed, owed)
    }

    /** The K1 table: the triggers guaranteed to follow each outcome a `LocalWrite` section can return. */
    fun trigger(outcome: SectionResult<*>): Set<DrainTrigger> = when (outcome) {
        is SectionResult.Done -> emptySet()
        is SectionResult.Deferred -> setOf(DrainTrigger.OpenReturned) // unreachable: never deferrable
        is SectionResult.PhaseRejected -> when (outcome.reason) {
            // Applying, Closed or Recovery: the next Open (settle bumps the epoch on every return).
            RejectReason.WritesClosed -> setOf(DrainTrigger.OpenReturned)
            // Unreachable for LocalWrite with the current snapshot's token (R1, R2, R4 to R7).
            RejectReason.BarrierInProgress, RejectReason.AccountChanged, RejectReason.StaleEpoch,
            RejectReason.Impossible -> setOf(DrainTrigger.OpenReturned)
        }
        is SectionResult.Refused -> when (outcome.reason) {
            AdmissionReason.NoActiveProfile -> setOf(DrainTrigger.ActiveRowChanged, DrainTrigger.OpenReturned)
            // A1/A2 (Unloaded, loading, Held, reload requested), A4 (MarkReplaced), A5/A6 (unreachable):
            // a load installs only inside an apply, so they drain at that apply's return to Open.
            AdmissionReason.NotLoaded, AdmissionReason.ProfileReplaced, AdmissionReason.OtherProfile,
            AdmissionReason.StaleLoad -> setOf(DrainTrigger.OpenReturned)
        }
    }
}
