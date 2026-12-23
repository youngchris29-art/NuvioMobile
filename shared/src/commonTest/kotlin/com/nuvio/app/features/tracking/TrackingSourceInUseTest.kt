package com.nuvio.app.features.tracking

import com.nuvio.app.features.library.LibrarySourceMode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BUG-302: what Settings › Sources shows as in use. Exhaustive over every stored value and every
 * subset of connected trackers.
 */
class TrackingSourceInUseTest {
    private val subsets: List<Set<TrackingProviderId>> =
        TrackingProviderId.entries.fold(listOf(emptySet())) { acc, id -> acc + acc.map { it + id } }

    @Test
    fun `library source in use is the stored tracker only while it is connected`() {
        for (stored in LibrarySourceMode.entries) for (connected in subsets) {
            val expected = if (stored.providerId?.let { it in connected } == true) stored else LibrarySourceMode.LOCAL
            assertEquals(expected, librarySourceModeInUse(stored, connected), "stored=$stored connected=$connected")
        }
    }

    @Test
    fun `watch progress source in use is the stored tracker only while it is connected`() {
        for (stored in WatchProgressSource.entries) for (connected in subsets) {
            val expected = if (stored.providerId?.let { it in connected } == true) stored else WatchProgressSource.NUVIO_SYNC
            assertEquals(expected, watchProgressSourceInUse(stored, connected), "stored=$stored connected=$connected")
        }
    }

    @Test
    fun `a new profile with nothing connected shows the Nuvio sources`() {
        assertEquals(LibrarySourceMode.LOCAL, librarySourceModeInUse(DEFAULT_LIBRARY_SOURCE_MODE, emptySet()))
        assertEquals(WatchProgressSource.NUVIO_SYNC, watchProgressSourceInUse(DEFAULT_WATCH_PROGRESS_SOURCE, emptySet()))
    }

    @Test
    fun `another tracker being connected does not make the stored one in use`() {
        assertEquals(LibrarySourceMode.LOCAL, librarySourceModeInUse(LibrarySourceMode.TRAKT, setOf(TrackingProviderId.SIMKL)))
        assertEquals(WatchProgressSource.TRAKT, watchProgressSourceInUse(WatchProgressSource.TRAKT, setOf(TrackingProviderId.TRAKT)))
    }
}
