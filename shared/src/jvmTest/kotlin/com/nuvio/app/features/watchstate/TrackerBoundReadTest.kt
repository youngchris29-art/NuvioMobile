package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.simkl.SimklMutationRepository
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O2 B1b (docs/batch-open-reports-brief-o2-b1b.md section 5; spec 2.6.3, 2.6.9): Simkl's and MDBList's
 * owner-bound reads on the real repositories in barrier mode ([B1bTrackerRig]). Each provider's
 * `scrobble(owner, …)` is called for A in five states: A current, switched to B before the read,
 * slot 1 now another account's, slot 1's row replaced, and an apply in progress. A scrobble request
 * goes out only in the first, and never with B's credential.
 */
class TrackerBoundReadTest {
    private val rig = B1bTrackerRig("TrackerBoundReadTest")

    @BeforeTest
    fun enter() = rig.enter()

    @AfterTest
    fun leave() = rig.leave()

    private fun scrobbleBoth() = runBlocking {
        withTimeout(30_000) {
            runCatching { SimklMutationRepository.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
            runCatching { MdbListTracker.writes.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
        }
    }

    private fun assertNothingSent(case: String) {
        assertEquals(emptyList(), rig.scrobbleSends().filter { !it.startsWith("trakt") }, "$case: no Simkl or MDBList scrobble")
    }

    @Test
    fun controlAOwnerCurrentSendsWithItsOwnCredentials() {
        rig.acceptStops()
        assertNotNull(OwnerGate.stampIfHolds(rig.ownerA), "A holds: Simkl's stamp is issued")
        assertEquals(1, MdbListTracker.scopeFor(rig.ownerA)?.profileId, "A holds: MDBList's scope is A's")
        scrobbleBoth()
        assertEquals(
            listOf("simkl /scrobble/stop simkl-1", "mdblist /scrobble/stop mdb-1"),
            rig.scrobbleSends().filter { !it.startsWith("trakt") },
        )
    }

    @Test
    fun switchedToBBeforeTheReadSendsNothing() {
        rig.acceptStops()
        rig.switchToSlotTwo()
        assertNull(OwnerGate.stampIfHolds(rig.ownerA), "Simkl's stamp is refused for A")
        assertNull(MdbListTracker.scopeFor(rig.ownerA), "MDBList's scope is refused for A (the scope refused after a switch)")
        scrobbleBoth()
        assertNothingSent("switched")
        assertTrue(rig.sends().none { it.endsWith("-2") && "/scrobble" in it }, "never B's credential")
    }

    @Test
    fun slotOneNowAnotherAccountsSendsNothing() {
        rig.acceptStops()
        rig.replaceSlotOne(otherAccount = true)
        assertNull(OwnerGate.stampIfHolds(rig.ownerA))
        assertNull(MdbListTracker.scopeFor(rig.ownerA))
        scrobbleBoth()
        assertNothingSent("another account")
    }

    @Test
    fun slotOnesRowReplacedSendsNothing() {
        rig.acceptStops()
        rig.replaceSlotOne(otherAccount = false)
        assertNull(OwnerGate.stampIfHolds(rig.ownerA))
        assertNull(MdbListTracker.scopeFor(rig.ownerA))
        scrobbleBoth()
        assertNothingSent("row replaced")
    }

    @Test
    fun mdbListsStoreOnAnotherSlotGivesNoScopeWhileTheOwnerHolds() {
        rig.acceptStops()
        rig.loadMdbListOnly(2)
        assertEquals(2, MdbListTracker.store.scope().profileId, "the store moved on its own")
        assertTrue(IdentityLocks.withCommit { OwnerGate.holds(rig.ownerA) }, "A still holds the watch state")
        assertNull(MdbListTracker.scopeFor(rig.ownerA), "MDBList's scope is only the owner's own slot")
        runBlocking { withTimeout(30_000) { runCatching { MdbListTracker.writes.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) } } }
        assertEquals(emptyList(), rig.scrobbleSends().filter { it.startsWith("mdblist") }, "no MDBList scrobble with slot 2's sign-in")
    }

    @Test
    fun mdbListSignedOutGivesNoScopeWhileTheOwnerHolds() {
        rig.acceptStops()
        PlatformMdbListAuthPersistence.write(1, null)
        MdbListTracker.store.reloadCurrentProfile()
        assertFalse(MdbListTracker.store.state.value.isAuthenticated, "MDBList is disconnected at slot 1")
        assertTrue(IdentityLocks.withCommit { OwnerGate.holds(rig.ownerA) }, "A still holds the watch state")
        assertNull(MdbListTracker.scopeFor(rig.ownerA), "no scope while signed out")
        runBlocking { withTimeout(30_000) { runCatching { MdbListTracker.writes.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) } } }
        assertEquals(emptyList(), rig.scrobbleSends().filter { it.startsWith("mdblist") }, "no MDBList scrobble while signed out")
    }

    @Test
    fun anApplyInProgressSendsNothing() {
        rig.acceptStops()
        OwnerFixture.applying()
        try {
            assertNull(OwnerGate.stampIfHolds(rig.ownerA))
            assertNull(MdbListTracker.scopeFor(rig.ownerA))
            scrobbleBoth()
        } finally {
            OwnerFixture.reopen()
        }
        assertNothingSent("Applying")
    }
}
