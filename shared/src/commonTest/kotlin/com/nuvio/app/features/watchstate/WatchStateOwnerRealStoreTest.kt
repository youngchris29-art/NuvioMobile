package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ownership spec section 5, O1a over WatchProgressRepository's real store under [OwnerFixture]:
 * T3 (a stale pull ticket) and T13 (a stale source activation).
 */
class WatchStateOwnerRealStoreTest {
    @AfterTest
    fun tearDown() = OwnerFixture.exit()

    private fun entry(id: String) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = id,
        parentMetaType = "movie",
        videoId = id,
        title = "Title $id",
        poster = "https://example.com/$id/poster.jpg",
        background = "https://example.com/$id/background.jpg",
        lastPositionMs = 9_000L,
        durationMs = 120_000L,
        lastUpdatedEpochMs = 1_000L,
    )

    private fun shownVideoIds() = WatchProgressRepository.uiState.value.entries.map { it.videoId }

    @Test
    fun t3_aPullTicketOfAIsDroppedAfterAnApplyLoadsBInTheRealStore() {
        val refA = OwnerFixture.enter(slot = 1, entries = listOf(entry("a1")))
        assertEquals(listOf("a1"), shownVideoIds())
        val ticket = assertNotNull(WatchStateOwner.pullTicket("t3-real"))
        assertEquals(refA, ticket.ref)

        // An apply loads B: the same slot, a recreated profile, with its own stamped file.
        val rowB = OwnerFixture.row(1, "srv-fixture-B")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(rowB), activeProfile = rowB)
        val refB = checkNotNull(ProfileRef.of(OwnerFixture.account, rowB))
        OwnerFixture.writeFile(1, listOf(entry("b1")), refB.toStoredStamp())
        OwnerFixture.loadInApply(1, transitionId = 2)
        val state = WatchStateOwner.loadStateForTest()
        assertIs<LoadState.Loaded>(state)
        assertEquals(refB, state.ref)
        assertEquals(listOf("b1"), shownVideoIds())

        val view = WatchStateOwner.view.value
        val fileBefore = WatchProgressStorage.loadKey(watchProgressPayloadKey(1))
        var ran = 0
        // A's snapshot page, then a delta page with a cursor, return now.
        assertNull(WatchStateOwner.pullApply(ticket, null, { 0L }, "t3-real-snapshot") { ran++ })
        assertNull(WatchStateOwner.pullApply(ticket, 3L, { 3L }, "t3-real-delta") { ran++ })
        assertEquals(0, ran)
        assertEquals(listOf("b1"), shownVideoIds(), "B's memory is unchanged")
        assertEquals(view, WatchStateOwner.view.value, "B's view is unchanged")
        assertEquals(refB, WatchStateOwner.view.value.ref)
        assertEquals(fileBefore, WatchProgressStorage.loadKey(watchProgressPayloadKey(1)), "B's file is unchanged")
        // B's own pull, with a ticket of B's load, does apply.
        val ticketB = assertNotNull(WatchStateOwner.pullTicket("t3-real-b"))
        assertEquals(1, WatchStateOwner.pullApply(ticketB, null, { 0L }, "t3-real-b") { 1 })
    }

    @Test
    fun t13_aSourceActivationFromARunnerWithAStaleSeqActivatesNothing() {
        OwnerFixture.enter(slot = 1)
        val staleSeq = assertNotNull(WatchStateOwner.loadedSeq())
        // A reload of the same profile bumps the seq.
        OwnerFixture.loadInApply(1, transitionId = 2)
        val currentSeq = assertNotNull(WatchStateOwner.loadedSeq())
        assertTrue(currentSeq > staleSeq)

        val before = WatchProgressRepository.activeSourceState.value
        val other = if (before == WatchProgressSource.SIMKL) WatchProgressSource.TRAKT else WatchProgressSource.SIMKL
        val generationBefore = IdentityLocks.withCommit { WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Progress) }

        assertFalse(WatchProgressRepository.activateSourceFor(staleSeq, other))
        assertEquals(before, WatchProgressRepository.activeSourceState.value, "the active source is unchanged")
        assertEquals(generationBefore, IdentityLocks.withCommit { WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Progress) }, "no activation happened")

        // Control: the current seq activates (the same source, so no provider is started).
        assertTrue(WatchProgressRepository.activateSourceFor(currentSeq, before))
        assertEquals(before, WatchProgressRepository.activeSourceState.value)
    }
}
