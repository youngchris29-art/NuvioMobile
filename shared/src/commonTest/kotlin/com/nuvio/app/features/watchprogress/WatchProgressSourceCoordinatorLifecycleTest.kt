package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.watchstate.OwnerFixture
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BUG-75 smoke coverage: TvOsProviderInstaller now calls clearLocalState()/ensureStarted() on
 * this object directly (guest launch, and re-arming after an account wipe), so both must be safe
 * with no authenticated session and no live network.
 *
 * Ownership spec O1a T11: the suite runs twice. [WatchProgressSourceCoordinatorLifecycleTest] is the
 * base-mode pass exactly as before; [WatchProgressSourceCoordinatorLifecycleBarrierTest] runs the
 * same cases under [OwnerFixture] (barrier mode, strict lock order, the owner loaded for slot 1).
 */
open class WatchProgressSourceCoordinatorLifecycleTest {
    protected open val barrier: Boolean = false

    @BeforeTest
    fun setUp() {
        if (barrier) OwnerFixture.enter()
    }

    @AfterTest
    fun tearDown() {
        try {
            // Leave the coordinator unarmed for the next test in this suite.
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            if (barrier) OwnerFixture.exit()
        }
    }

    @Test
    fun clearLocalState_resetsObservableStateToDefaults() {
        WatchProgressSourceCoordinator.clearLocalState()

        assertEquals(WatchProgressSourceTransitionState(), WatchProgressSourceCoordinator.uiState.value)
    }

    @Test
    fun ensureStarted_afterClearDoesNotThrow() {
        WatchProgressSourceCoordinator.clearLocalState()

        // Must be safe pre-auth/pre-profile — exactly the state tvOS's provider installer calls
        // it in for a guest launch.
        WatchProgressSourceCoordinator.ensureStarted()
    }
}

/** T11: the same cases in barrier mode with a loaded owner, so OwnerGuard sees every write they reach. */
class WatchProgressSourceCoordinatorLifecycleBarrierTest : WatchProgressSourceCoordinatorLifecycleTest() {
    override val barrier: Boolean = true
}
