package com.nuvio.app.features.watchstate

import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.simkl.SimklMutationRepository
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleCoordinator
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.tracking.TrackingScrobbler
import com.nuvio.app.features.trakt.TraktScrobbleRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * O2 B1b (brief section 5, mutation table: "the coordinator dispatches to `connectedScrobblers()`"):
 * the coordinator's own owner check, with instrumented recipients that record each call and have no
 * issuer of their own (the real ones would refuse too, which would hide a missing check). The real
 * auth providers stay registered and connected for both slots.
 */
class TrackingScrobbleCoordinatorOwnerTest {
    private val rig = B1bTrackerRig("TrackingScrobbleCoordinatorOwnerTest")
    private val calls = CopyOnWriteArrayList<String>()

    private inner class Recipient(override val providerId: TrackingProviderId) : TrackingScrobbler {
        override suspend fun scrobble(owner: PlaybackOwner, action: TrackingScrobbleAction, event: TrackingScrobbleEvent) {
            calls += "${providerId.storageId} slot=${owner.ref.slot}"
        }
    }

    @BeforeTest
    fun enter() {
        rig.enter()
        for (id in listOf(TrackingProviderId.TRAKT, TrackingProviderId.SIMKL, TrackingProviderId.MDBLIST)) {
            TrackingProviderRegistry.registerScrobbler(Recipient(id))
        }
    }

    @AfterTest
    fun leave() {
        try {
            TrackingProviderRegistry.registerScrobbler(TraktScrobbleRepository)
            TrackingProviderRegistry.registerScrobbler(SimklMutationRepository)
            MdbListTracker.register()
        } finally {
            rig.leave()
        }
    }

    private fun scrobbleA() = runBlocking {
        withTimeout(30_000) { TrackingScrobbleCoordinator.scrobble(rig.ownerA, TrackingScrobbleAction.STOP, rig.movieStop()) }
    }

    @Test
    fun controlAHoldsAndEveryConnectedRecipientIsCalled() {
        scrobbleA()
        assertEquals(setOf("trakt slot=1", "simkl slot=1", "mdblist slot=1"), calls.toSet())
    }

    @Test
    fun aStaleOwnerAfterASwitchInvokesNoRecipient() {
        rig.switchToSlotTwo()
        scrobbleA()
        assertEquals(emptyList(), calls.toList())
    }

    @Test
    fun aStaleOwnerAfterASameSlotReplacementInvokesNoRecipient() {
        rig.replaceSlotOne(otherAccount = false)
        scrobbleA()
        assertEquals(emptyList(), calls.toList())
    }

    @Test
    fun aStaleOwnerInTheHeldWindowInvokesNoRecipient() {
        rig.holdSlotOneReplaced()
        scrobbleA()
        assertEquals(emptyList(), calls.toList())
    }
}
