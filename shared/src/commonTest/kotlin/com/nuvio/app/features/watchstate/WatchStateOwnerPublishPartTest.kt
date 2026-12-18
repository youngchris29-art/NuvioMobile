package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.resetIdentityForTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * O1b D1 (rev 4.3, "publishPart"): how a store's publication meets the other store's part of the
 * view. Barrier mode, under the commit lock: the other part is kept only when the current view has
 * the same ref and seq as the section; otherwise the part goes into an empty view of the section's
 * ref and seq. Base mode: a compare-and-set mirror, so a progress publish followed by a watched
 * publish (and the reverse) keeps both parts.
 */
class WatchStateOwnerPublishPartTest {
    private val h = OwnerHarness()

    @AfterTest
    fun tearDown() = h.stop()

    /** A publication under [txn] in an owner-marked commit hold (what a section gives the store). */
    private fun underCommit(block: () -> Unit) = IdentityLocks.withCommit { IdentityLocks.inOwnerSection { block() } }

    private fun loadWithBothParts(): ProfileRef {
        h.start()
        h.store.seedFile(1, null, listOf("p-seed"))
        h.watched.seedFile(1, null, listOf("w-seed"))
        return h.load()
    }

    @Test
    fun barrierModeKeepsTheOtherPartOnTheSameRefAndSeq() {
        val ref = loadWithBothParts()
        val seq = WatchStateOwner.view.value.seq
        val installedWatched = WatchStateOwner.view.value.watched
        assertEquals(listOf("w-seed"), installedWatched.items.map { it.id })

        val progress = fakeUi(listOf("p-new"))
        underCommit { WatchStateOwner.publishProgress(OwnerTxn(ref, seq), progress) }
        val afterProgress = WatchStateOwner.view.value
        assertEquals(ref, afterProgress.ref)
        assertEquals(seq, afterProgress.seq)
        assertSame(progress, afterProgress.progress)
        assertSame(installedWatched, afterProgress.watched, "same ref and seq: the watched part is kept")

        val watched = fakeWatched(listOf("w-new"))
        underCommit { WatchStateOwner.publishWatched(OwnerTxn(ref, seq), watched) }
        val afterWatched = WatchStateOwner.view.value
        assertSame(watched, afterWatched.watched)
        assertSame(progress, afterWatched.progress, "same ref and seq: the progress part is kept")
    }

    @Test
    fun barrierModeStartsFromAnEmptyViewOnAnotherSeq() {
        val ref = loadWithBothParts()
        val seq = WatchStateOwner.view.value.seq
        val watched = fakeWatched(listOf("w-other-seq"))
        underCommit { WatchStateOwner.publishWatched(OwnerTxn(ref, seq + 1), watched) }
        val view = WatchStateOwner.view.value
        assertEquals(ref, view.ref)
        assertEquals(seq + 1, view.seq, "the part goes into a view of the section's seq")
        assertSame(watched, view.watched)
        assertTrue(view.progress.entries.isEmpty(), "another seq: the progress part is not carried over")
    }

    @Test
    fun barrierModeStartsFromAnEmptyViewOnAnotherRef() {
        loadWithBothParts()
        val seq = WatchStateOwner.view.value.seq
        val other = checkNotNull(ProfileRef.of(h.account, h.row(2)))
        val progress = fakeUi(listOf("p-other-ref"))
        underCommit { WatchStateOwner.publishProgress(OwnerTxn(other, seq), progress) }
        val view = WatchStateOwner.view.value
        assertEquals(other, view.ref, "the part goes into a view of the section's ref")
        assertEquals(seq, view.seq)
        assertSame(progress, view.progress)
        assertTrue(view.watched.items.isEmpty(), "another ref: the watched part is not carried over")
        assertTrue(view.watched.fullyWatchedSeriesKeys.isEmpty())
    }

    @Test
    fun barrierModeWithNoTxnAndNothingLoadedPublishesNothing() {
        h.start()
        val before = WatchStateOwner.view.value
        underCommit { WatchStateOwner.publishWatched(null, fakeWatched(listOf("w-nobody"))) }
        assertSame(before, WatchStateOwner.view.value, "no section ref and no load: nothing is published")
        assertIs<LoadState.Unloaded>(h.loaded())
    }

    @Test
    fun baseModeKeepsBothPartsAcrossAProgressThenAWatchedPublish() {
        // Base mode as composeApp runs it: no harness, no barrier.
        h.stop()
        resetIdentityForTest()
        WatchStateOwner.resetForTest()
        IdentityGate.barrierMode = false
        val progress = fakeUi(listOf("p-base"))
        val watched = fakeWatched(listOf("w-base"))
        WatchStateOwner.publishProgress(null, progress)
        WatchStateOwner.publishWatched(null, watched)
        val view = WatchStateOwner.view.value
        assertTrue(view.baseMode)
        assertNull(view.ref)
        assertEquals(0L, view.seq)
        assertSame(progress, view.progress, "the watched mirror keeps the progress part")
        assertSame(watched, view.watched)

        val progress2 = fakeUi(listOf("p-base-2"))
        WatchStateOwner.publishProgress(null, progress2)
        assertSame(progress2, WatchStateOwner.view.value.progress)
        assertSame(watched, WatchStateOwner.view.value.watched, "the progress mirror keeps the watched part")
    }
}
