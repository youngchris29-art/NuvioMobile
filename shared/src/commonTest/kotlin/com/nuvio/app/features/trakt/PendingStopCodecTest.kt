package com.nuvio.app.features.trakt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * O2 B1a (docs/batch-open-reports-spec-o2.md 2.5.5, 2.6.5, 2.6.6): [PendingStopCodec.decode] over null,
 * blank, valid, valid with another slot's rows, undecodable, beta.30's format (no stamps), and two
 * entries equal in key. Ids and items are made up.
 */
class PendingStopCodecTest {
    private fun stop(id: String, profileId: Int = 1, item: String = "movie:tt-c:0", createdAtMs: Long = 100, progress: Float = 40f, stamp: String? = "stamp-a") =
        TraktPendingScrobbleStop(
            id = id,
            profileId = profileId,
            itemKey = item,
            item = TraktPendingScrobbleItem(kind = TraktPendingScrobbleItem.KIND_MOVIE, imdb = "tt-c"),
            progress = progress,
            createdAtMs = createdAtMs,
            ownerStamp = stamp,
        )

    @Test
    fun nullAndBlankAreEmpty() {
        assertEquals(PendingStopRead.Empty, PendingStopCodec.decode(null, 1))
        assertEquals(PendingStopRead.Empty, PendingStopCodec.decode("", 1))
        assertEquals(PendingStopRead.Empty, PendingStopCodec.decode("   ", 1))
    }

    @Test
    fun validDecodesAndDropsAnotherSlotsRows() {
        val mine = stop("a")
        val theirs = stop("b", profileId = 2)
        assertEquals(PendingStopRead.Decoded(listOf(mine)), PendingStopCodec.decode(PendingStopCodec.encode(listOf(mine, theirs)), 1))
        assertEquals(PendingStopRead.Decoded(emptyList()), PendingStopCodec.decode(PendingStopCodec.encode(listOf(theirs)), 1))
    }

    @Test
    fun undecodableIsCorrupt() {
        assertEquals(PendingStopRead.Corrupt, PendingStopCodec.decode("{not json", 1))
        assertEquals(PendingStopRead.Corrupt, PendingStopCodec.decode("[{\"id\":1}]", 1))
    }

    @Test
    fun beta30FormatDecodesWithANullStamp() {
        val raw = """[{"id":"legacy-1","profileId":1,"itemKey":"movie:tt-c:0","item":{"kind":"movie","imdb":"tt-c"},"progress":40.0,"createdAtMs":100}]"""
        val decoded = assertIs<PendingStopRead.Decoded>(PendingStopCodec.decode(raw, 1)).entries
        assertEquals(listOf(stop("legacy-1", stamp = null)), decoded)
    }

    /** T-B21's last case: two entries equal in id, item key and creation time read as one, the first. */
    @Test
    fun equalKeysCollapseToTheFirst() {
        val first = stop("same", progress = 30f)
        val second = stop("same", progress = 31f)
        val sharedIdOtherItem = stop("same", item = "movie:tt-d:0")
        val decoded = assertIs<PendingStopRead.Decoded>(PendingStopCodec.decode(PendingStopCodec.encode(listOf(first, second, sharedIdOtherItem)), 1)).entries
        assertEquals(listOf(first, sharedIdOtherItem), decoded)
    }
}
