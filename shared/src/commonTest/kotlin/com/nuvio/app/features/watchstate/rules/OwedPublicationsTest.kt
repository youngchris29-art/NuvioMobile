package com.nuvio.app.features.watchstate.rules

import com.nuvio.app.core.identity.RejectReason
import com.nuvio.app.features.watchstate.SectionResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** O1s K-T1: K1's debt set and its trigger table, exhaustively. */
class OwedPublicationsTest {

    private val allSets: List<Set<Publication>> = listOf(
        emptySet(),
        setOf(Publication.Progress),
        setOf(Publication.FollowedShows),
        Publication.entries.toSet(),
    )

    private val allEvents: List<OwedEvent> =
        Publication.entries.map { OwedEvent.Refused(it) } +
            Publication.entries.map { OwedEvent.Done(it) } +
            DrainTrigger.entries.map { OwedEvent.Trigger(it) }

    @Test
    fun everyOwedSetTimesEveryEventMatchesTheOracle() {
        assertEquals(2 + 2 + DrainTrigger.entries.size, allEvents.size, "two publications x (Refused, Done) plus one event per trigger (three since spec 4.2)")
        assertEquals(3, DrainTrigger.entries.size, "SectionAdmitted, OpenReturned, ActiveRowChanged (Installed removed in spec 4.2)")
        for (owed in allSets) for (event in allEvents) {
            val expected = when (event) {
                is OwedEvent.Refused -> Owed(owed + event.publication, emptySet())
                is OwedEvent.Done -> Owed(owed.filterNot { it == event.publication }.toSet(), emptySet())
                is OwedEvent.Trigger -> Owed(owed, owed)
            }
            assertEquals(expected, OwedPublications.next(owed, event), "owed=$owed event=$event")
        }
    }

    @Test
    fun aDoneOfOnePublicationNeverClearsTheOther() {
        val both = Publication.entries.toSet()
        assertEquals(setOf(Publication.Progress), OwedPublications.next(both, OwedEvent.Done(Publication.FollowedShows)).next)
        assertEquals(setOf(Publication.FollowedShows), OwedPublications.next(both, OwedEvent.Done(Publication.Progress)).next)
    }

    @Test
    fun aDrainedPublicationStaysOwedUntilItsOwnDone() {
        var owed = OwedPublications.next(emptySet(), OwedEvent.Refused(Publication.Progress)).next
        for (trigger in DrainTrigger.entries) {
            val step = OwedPublications.next(owed, OwedEvent.Trigger(trigger))
            assertEquals(setOf(Publication.Progress), step.drain, "$trigger drains what is owed")
            owed = step.next
        }
        assertEquals(setOf(Publication.Progress), owed, "draining alone clears nothing (refused again it stays)")
        assertTrue(OwedPublications.next(owed, OwedEvent.Done(Publication.Progress)).next.isEmpty())
    }

    @Test
    fun aRefusalIsIdempotentAndATriggerWithNothingOwedDrainsNothing() {
        val once = OwedPublications.next(emptySet(), OwedEvent.Refused(Publication.FollowedShows)).next
        assertEquals(once, OwedPublications.next(once, OwedEvent.Refused(Publication.FollowedShows)).next)
        for (trigger in DrainTrigger.entries) {
            assertEquals(Owed(emptySet(), emptySet()), OwedPublications.next(emptySet(), OwedEvent.Trigger(trigger)))
        }
    }

    /** The K1 table, row by row. A reason added later has no row here and fails the test. */
    private fun expectedTrigger(outcome: SectionResult<*>): Set<DrainTrigger> = when (outcome) {
        is SectionResult.Done -> emptySet()
        is SectionResult.Deferred -> setOf(DrainTrigger.OpenReturned)
        is SectionResult.PhaseRejected -> when (outcome.reason.name) {
            "WritesClosed" -> setOf(DrainTrigger.OpenReturned)
            "BarrierInProgress", "AccountChanged", "StaleEpoch", "Impossible" -> setOf(DrainTrigger.OpenReturned)
            else -> error("RejectReason.${outcome.reason} has no row in the K1 table")
        }
        is SectionResult.Refused -> when (outcome.reason.name) {
            "NoActiveProfile" -> setOf(DrainTrigger.ActiveRowChanged, DrainTrigger.OpenReturned)
            "NotLoaded", "ProfileReplaced", "OtherProfile", "StaleLoad" -> setOf(DrainTrigger.OpenReturned)
            else -> error("AdmissionReason.${outcome.reason} has no row in the K1 table")
        }
    }

    @Test
    fun triggerCoversEveryOutcomeAndEveryReason() {
        val outcomes: List<SectionResult<*>> = listOf(SectionResult.Done(Unit)) +
            RejectReason.entries.map { SectionResult.PhaseRejected(it) } +
            AdmissionReason.entries.map { SectionResult.Refused(it) } +
            AdmissionReason.entries.map { SectionResult.Deferred(it) }
        for (outcome in outcomes) {
            assertEquals(expectedTrigger(outcome), OwedPublications.trigger(outcome), "outcome=$outcome")
        }
    }

    @Test
    fun everyRefusalHasAtLeastOneGuaranteedTrigger() {
        val refusals: List<SectionResult<*>> = RejectReason.entries.map { SectionResult.PhaseRejected(it) } +
            AdmissionReason.entries.map { SectionResult.Refused(it) } +
            AdmissionReason.entries.map { SectionResult.Deferred(it) }
        for (outcome in refusals) {
            assertTrue(OwedPublications.trigger(outcome).isNotEmpty(), "a debt with no trigger never drains: $outcome")
        }
    }
}
