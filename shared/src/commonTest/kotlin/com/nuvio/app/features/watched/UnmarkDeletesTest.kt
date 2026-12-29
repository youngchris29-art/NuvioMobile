package com.nuvio.app.features.watched

import com.nuvio.app.features.watched.UnmarkDeletes.Requested
import kotlin.test.Test
import kotlin.test.assertEquals

/** What one unmark sends, from the records it removed and the keys the provider listed beside them. */
class UnmarkDeletesTest {
    private fun item(id: String, name: String = "requested") =
        WatchedItem(id = id, type = "series", name = name, season = 1, episode = 1, markedAtEpochMs = 0L)

    private fun stored(id: String) = item(id, name = "stored")

    private fun held(id: String, extra: Boolean = false) = Requested(item(id), stored(id), inExtraKeys = extra)
    private fun extraOnly(id: String) = Requested(item(id), stored = null, inExtraKeys = true)
    private fun unknown(id: String) = Requested(item(id), stored = null, inExtraKeys = false)

    private fun provider(vararg requested: Requested) = UnmarkDeletes.decide(requested.toList(), isProviderSource = true)
    private fun nuvio(vararg requested: Requested) = UnmarkDeletes.decide(requested.toList(), isProviderSource = false)

    @Test
    fun aStoredRecordIsSentAsStored() {
        assertEquals(listOf(stored("a")), provider(held("a")))
        assertEquals(listOf(stored("a")), provider(held("a", extra = true)), "an extra key too: the record, once")
        assertEquals(listOf(stored("a")), nuvio(held("a")))
    }

    @Test
    fun anExtraOnlyItemIsSentBesideAStoredOne() {
        assertEquals(listOf(stored("a"), item("b")), provider(held("a"), extraOnly("b")))
        assertEquals(listOf(item("b"), stored("a")), provider(extraOnly("b"), held("a")))
        assertEquals(listOf(item("b")), provider(extraOnly("b")))
    }

    @Test
    fun anUnknownItemIsNotSentWhenAnotherWasHeld() {
        assertEquals(listOf(stored("a")), provider(held("a"), unknown("c")))
        assertEquals(listOf(item("b")), provider(extraOnly("b"), unknown("c")))
    }

    @Test
    fun withNothingHeldAProviderIsAskedForEveryItem() {
        assertEquals(listOf(item("c"), item("d")), provider(unknown("c"), unknown("d")))
        assertEquals(emptyList(), provider())
    }

    @Test
    fun nuvioSyncIsSentStoredRecordsOnly() {
        assertEquals(emptyList(), nuvio(unknown("c")))
        assertEquals(emptyList(), nuvio(extraOnly("b")))
        assertEquals(listOf(stored("a")), nuvio(held("a"), unknown("c")))
    }

    @Test
    fun eachKeyIsSentOnce() {
        assertEquals(listOf(stored("a")), provider(held("a"), held("a")))
        assertEquals(listOf(item("b")), provider(extraOnly("b"), extraOnly("b")))
        assertEquals(listOf(item("c")), provider(unknown("c"), unknown("c")))
    }
}
