package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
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
 * seeds nothing. Under the Trakt source a seed admitted by the engine is a recent mark, so "seeded once" is exactly one
 * such mark in `recentMarksForTest()` (round 5, 5c-3: the engine appends without dedup, so a seed that runs twice shows
 * as two) and "refused" is none.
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

    private fun marks() = ContinueWatchingNextUp.engine.recentMarksForTest().count { it.item.id == "show" && it.item.episode == 2 }

    private fun seeded() = marks() > 0

    private fun assertSeededOnce(what: String) = assertEquals(1, marks(), what)

    /**
     * Round 5 (5c-1): the engine's own refusal lines (tag CWNextUp), counted for one seq. The lines carry a profile ref,
     * so they are counted and never printed.
     */
    private fun <T> capturingRefusals(block: (refusedAt: (Long) -> Int) -> T): T {
        val saved = Logger.config.logWriterList
        val lines = mutableListOf<String>()
        val lock = SynchronizedObject()
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (tag == "CWNextUp" && message.startsWith("upnext refused:")) synchronized(lock) { lines += message }
            }
        })
        try {
            return block { seq -> synchronized(lock) { lines.count { " seq=$seq is older than" in it } } }
        } finally {
            Logger.setLogWriters(saved)
        }
    }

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
        assertSeededOnce("the press did not seed Up Next once with its mark's load")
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
        assertSeededOnce("an admitted press did not seed once: the refusals above are not the sections'")
    }

    /**
     * No production seam: an outer hold, taken in production order (apply, then commit), keeps the mark's queued seed
     * back; inside it the fan-out's reset (floor q') and a Trakt reload of the same profile (q'') land; at the release
     * the seed runs, bound to q', and the engine refuses it (its own refusal line for q'), while a seed bound to q''
     * lands.
     */
    @Test
    fun theSeedIsBoundToTheSectionsLoadEvenIfALoadIsInstalledRightAfter() = capturingRefusals { refusedAt ->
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
        // 5c-1: the queued seed ran at the release and the engine refused it for its load, q1 (not "never sent").
        assertEquals(1, refusedAt(q1), "the queued seed was not sent and refused once for the mark's load")
        // The control: a seed bound to the new load lands here, so no seed bound to q2 was refused or lost above.
        val q2 = checkNotNull(WatchStateOwner.loadedSeq())
        ContinueWatchingNextUp.noteMarkedWatched(entry, NextUpBinding(refA, q2))
        assertSeededOnce("a seed bound to the new load did not land once")
        assertEquals(0, refusedAt(q2), "a seed bound to the new load was refused")
    }

    @Test
    fun aSeedRunsOnlyAfterTheOutermostRelease() {
        IdentityLocks.withCommit {
            assertTrue(press(refA), "the press's mark was refused")
            assertTrue(!seeded(), "the seed ran inside the commit hold")
        }
        assertSeededOnce("the seed did not run once at the outermost release")
    }

    @Test
    fun aBaseModePressSeedsWithNoBinding() {
        IdentityGate.barrierMode = false
        try {
            assertTrue(press(ref = null), "a base-mode mark did not run")
        } finally {
            IdentityGate.barrierMode = true
        }
        assertSeededOnce("a base-mode press did not seed Up Next once")
    }
}
