package com.nuvio.app.features.profiles

import com.nuvio.app.features.watchstate.rules.VersionedStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** O1s K-T7, pure half (R3-1): the revision step over every previous x next active row. */
class ActiveRowRevisionTest {

    private val a = NuvioProfile(id = "a", profileIndex = 1, name = "A")
    private val aRenamed = a.copy(name = "A renamed", avatarColorHex = "#123456")
    private val aOtherId = NuvioProfile(id = "a2", profileIndex = 1, name = "A")
    private val b = NuvioProfile(id = "b", profileIndex = 2, name = "B")

    /** none, A, A with another id (the slot replaced), B in another slot. */
    private val rows: List<NuvioProfile?> = listOf(null, a, aOtherId, b)

    private fun state(active: NuvioProfile?, revision: Long = 0L) =
        ProfileState(profiles = listOfNotNull(a, b), activeProfile = active, isLoaded = true, activeRowRevision = revision)

    @Test
    fun exhaustiveOverPreviousTimesNextActiveRow() {
        for (previous in rows) for (next in rows) for (incoming in listOf(0L, 7L, 99L)) {
            val result = ActiveRowRevision.next(state(previous, revision = 5), state(next, revision = incoming))
            val changed = previous?.let { it.profileIndex to it.id } != next?.let { it.profileIndex to it.id }
            assertEquals(if (changed) 6L else 5L, result.activeRowRevision, "previous=${previous?.id} next=${next?.id} incoming=$incoming")
            assertEquals(next, result.activeProfile, "the step changes only the revision")
            assertEquals(state(next, revision = result.activeRowRevision), result)
        }
    }

    @Test
    fun anEditOfTheSameRowKeepsTheRevision() {
        val result = ActiveRowRevision.next(state(a, revision = 3), state(aRenamed))
        assertEquals(3L, result.activeRowRevision)
    }

    @Test
    fun aRowRemovedAndRestoredThroughTheWriterIsTwoIncrementsAndAnUnequalValue() {
        val writer = VersionedStateFlow(state(a), ActiveRowRevision::next)
        val before = writer.value
        writer.value = state(null)
        writer.update { it.copy(activeProfile = a) }
        assertEquals(2L, writer.value.activeRowRevision)
        assertEquals(a, writer.value.activeProfile)
        assertNotEquals(before, writer.value, "a StateFlow must not conflate A, none, A into no change")
    }

    @Test
    fun aResetThroughTheWriterNeverResetsTheRevision() {
        val writer = VersionedStateFlow(state(a, revision = 4), ActiveRowRevision::next)
        writer.value = ProfileState()
        assertEquals(5L, writer.value.activeRowRevision)
        writer.value = ProfileState()
        assertEquals(5L, writer.value.activeRowRevision, "none to none is no change of the active row")
    }
}
