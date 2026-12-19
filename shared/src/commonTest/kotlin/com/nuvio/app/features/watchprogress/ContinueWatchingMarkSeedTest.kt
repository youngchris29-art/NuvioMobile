package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.NextUpBinding
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * O1b review round 4, 4b-1 (P21): a Continue Watching press seeds Up Next only after its mark's section ran, and only
 * with the (ref, seq) of the load that section ran in, read in that section's own commit hold; a refused section
 * seeds nothing. Under the Trakt source a seed admitted by the engine is a recent mark, so "seeded" is the mark
 * present in `recentMarksForTest()` and "refused" is it absent.
 */
class ContinueWatchingMarkSeedTest {
    private val entry = sweepEntry("show:1:2", parentMetaId = "show", type = "series", season = 1, episode = 2)
    private lateinit var refA: ProfileRef
    private lateinit var savedLaunch: (suspend () -> Unit) -> Unit
    private lateinit var sourceBefore: WatchProgressSource

    @BeforeTest
    fun setUp() {
        savedLaunch = WatchingActions.launchAction
        WatchingActions.launchAction = {} // the series reconcile's meta fetch is not this test's
        refA = OwnerFixture.enter(slot = 1, rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2)))
        sourceBefore = WatchProgressRepository.activeSourceState.value
        trakt()
        cleanEngine()
    }

    @AfterTest
    fun tearDown() {
        try {
            cleanEngine() // its generation moves, so no seed's 5 s refetch runs after this test
            WatchStateOwner.loadedSeq()?.let { WatchProgressRepository.activateSourceFor(it, sourceBefore) }
            OwnerFixture.exit(slot = 1)
        } finally {
            WatchingActions.launchAction = savedLaunch
        }
    }

    /** The loaded load's progress source is Trakt (the only source the engine seeds under). */
    private fun trakt() {
        WatchProgressRepository.activateSourceFor(checkNotNull(WatchStateOwner.loadedSeq()), WatchProgressSource.TRAKT)
        assertEquals(WatchProgressSource.TRAKT, WatchProgressRepository.activeSourceState.value)
    }

    /** No state, no binding and no floor (a reset sets the floor to the bound seq; the second finds none). */
    private fun cleanEngine() {
        ContinueWatchingNextUp.engine.reset()
        ContinueWatchingNextUp.engine.reset()
    }

    private fun seeded() = ContinueWatchingNextUp.engine.recentMarksForTest().any { it.item.id == "show" && it.item.episode == 2 }

    private fun press(ref: ProfileRef?) = WatchingActions.markProgressEntryWatched(entry, nowEpochMs = 1_700_000_000_000L, ref = ref)

    /** A same-profile reload as the fan-out runs it: Up Next reset at the load being left (floor), then the new load. */
    private fun sameProfileReload() {
        ContinueWatchingNextUp.onProfileChanged()
        OwnerFixture.loadInApply(1)
        trakt()
    }

    @Test
    fun aPressRetainedAcrossASameProfileReloadSeedsWithTheMarksLoad() {
        val q = checkNotNull(WatchStateOwner.loadedSeq())
        sameProfileReload()
        val q2 = checkNotNull(WatchStateOwner.loadedSeq())
        assertNotEquals(q, q2, "the slot reloaded")
        assertTrue(press(refA), "the press's mark was refused")
        assertTrue(seeded(), "the press did not seed Up Next with its mark's load")
    }

    @Test
    fun aRefusedMarkSeedsNothing() {
        OwnerFixture.applying()
        try {
            assertEquals(false, press(refA), "a mark in a closed phase ran")
        } finally {
            OwnerFixture.reopen()
        }
        assertTrue(ContinueWatchingNextUp.engine.recentMarksForTest().isEmpty(), "a refused mark (closed phase) seeded Up Next")
        val refB = checkNotNull(ProfileRef.of(OwnerFixture.account, OwnerFixture.row(2)))
        assertEquals(false, press(refB), "a mark for a profile that is not loaded ran")
        assertTrue(ContinueWatchingNextUp.engine.recentMarksForTest().isEmpty(), "a refused mark (another profile) seeded Up Next")
        // The control: in this same state an admitted press seeds, so both refusals above are the sections'.
        assertTrue(press(refA), "the open-phase press was refused")
        assertTrue(seeded(), "an admitted press did not seed: the refusals above are not the sections'")
    }

    /**
     * No production seam: an outer hold, taken in production order (apply, then commit), keeps the mark's queued seed
     * back; inside it the fan-out's reset (floor q') and a Trakt reload of the same profile (q'') land; at the release
     * the seed runs, bound to q', and is refused, while a seed bound to q'' lands.
     */
    @Test
    fun theSeedIsBoundToTheSectionsLoadEvenIfALoadIsInstalledRightAfter() {
        val q1 = checkNotNull(WatchStateOwner.loadedSeq())
        IdentityLocks.withApply {
            IdentityLocks.withCommit {
                assertTrue(press(refA), "the press's mark was refused")
                ContinueWatchingNextUp.onProfileChanged()
                OwnerFixture.applying()
                try {
                    WatchStateOwner.load()
                } finally {
                    OwnerFixture.reopen()
                }
                assertNotEquals(q1, WatchStateOwner.loadedSeq(), "the slot did not reload inside the hold")
                trakt() // the new load is Trakt too, so only the binding can refuse the seed
            }
        }
        assertTrue(!seeded(), "the seed was bound to a load installed after its section")
        // The control: a seed bound to the new load lands here, so "not seeded" above read only the binding.
        ContinueWatchingNextUp.noteMarkedWatched(entry, NextUpBinding(refA, checkNotNull(WatchStateOwner.loadedSeq())))
        assertTrue(seeded(), "a seed bound to the new load did not land: the refusal above is not the binding's")
    }

    @Test
    fun aSeedRunsOnlyAfterTheOutermostRelease() {
        IdentityLocks.withCommit {
            assertTrue(press(refA), "the press's mark was refused")
            assertTrue(!seeded(), "the seed ran inside the commit hold")
        }
        assertTrue(seeded(), "the seed did not run at the outermost release")
    }

    @Test
    fun aBaseModePressSeedsWithNoBinding() {
        IdentityGate.barrierMode = false
        try {
            assertTrue(press(ref = null), "a base-mode mark did not run")
        } finally {
            IdentityGate.barrierMode = true
        }
        assertTrue(seeded(), "a base-mode press did not seed Up Next")
    }
}
