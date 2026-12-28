package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1a r6 finding 1: MDBList's failed-credential-read retry runs only where the gate admits the
 * load. Production lines: `MdbListTracker.admitScope` (the `loaded = { held && !failed }` argument
 * and the `if (held) retryFailedRead()` body), `ensureLoaded(profileId)` / `ensureLoaded()` barrier
 * branches (MdbListTracker.kt, `if (IdentityGate.barrierMode)`), `retryFailedRead`.
 *
 * The JVM persistence is an in-memory map that cannot fail, so the test installs the tracker's
 * read hook, which counts reads and throws on demand (see [FlakyReads]). (A first version swapped
 * the platform object's static final map with Unsafe; C2 folds static finals once the read path is
 * hot, so in the full suite the swap was ignored.) The tracker's wrapper then does what it
 * does for a real unreadable Keychain: logs, answers "not connected" and remembers the failure.
 * Slot 1 is the failing slot throughout because the no-arg `ensureLoaded()` asks
 * `ProfileRepository.activeProfileId`, which is 1 in every test (its setter is private).
 */
class MdbListFailedReadRetryTest {
    /** Counts reads per slot and throws for [failKey]; installed as the tracker's read hook. */
    private class FlakyReads {
        @Volatile var failKey: Int? = null
        val reads = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        fun onRead(key: Int) {
            reads.merge(key, 1, Int::plus)
            if (failKey == key) throw IllegalStateException("simulated unreadable credential store")
        }
    }

    private lateinit var flaky: FlakyReads

    private fun stored(access: String, refresh: String): String =
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, refresh, Long.MAX_VALUE)))

    private fun heldToken(): String? = MdbListTracker.store.authorization()?.tokens?.accessToken
    private fun slot1Reads(): Int = flaky.reads[1] ?: 0

    @BeforeTest
    fun enter() {
        // O1b isolation (addendum 3, C2), before the first profile select: no owner job of an earlier
        // class still runs, and the requested source is the default (TRAKT).
        resetOwnerJobsForTest()
        com.nuvio.app.testing.PersistedSignInKeys.blankTrackingSettings("MdbListFailedReadRetryTest")
        PersistedSignInKeys.blank("MdbListFailedReadRetryTest")
        OwnerFixture.enter(slot = 1)
        PlatformMdbListAuthPersistence.write(1, stored("access-1", "refresh-1"))
        PlatformMdbListAuthPersistence.write(2, stored("access-2", "refresh-2"))
        flaky = FlakyReads()
        MdbListTracker.credentialReadHookForTest = flaky::onRead
        MdbListTracker.ensureLoaded(1)
        MdbListTracker.store.reloadCurrentProfile()
        assertEquals("access-1", heldToken())
    }

    @AfterTest
    fun leave() {
        try {
            flaky.failKey = null
            OwnerFixture.exit(slot = 1)
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            MdbListTracker.credentialReadHookForTest = null
            PersistedSignInKeys.blank("MdbListFailedReadRetryTest")
        }
    }

    private fun applying() {
        IdentityRuntime.setForTest(
            IdentityRuntime.snapshot().copy(
                drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7),
            ),
        )
    }

    private fun closed() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = TransitionKind.AccountPublished))
    }

    private fun recovery() {
        IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(recovery = RecoveryReason.FailedApply))
    }

    /** The active slot's credential read fails once: the store is signed out and the failure remembered. */
    private fun failTheActiveSlotsRead() {
        flaky.failKey = 1
        assertTrue(MdbListTracker.store.reloadCurrentProfile())
        flaky.failKey = null
        assertNull(heldToken())
        assertFalse(MdbListTracker.store.state.value.isAuthenticated)
    }

    private fun assertNoRetry(readsBefore: Int, generationBefore: Long, why: String) {
        assertEquals(readsBefore, slot1Reads(), "a refused phase re-read persistence: $why")
        assertNull(heldToken(), "credentials restored while refused: $why")
        assertEquals(generationBefore, MdbListTracker.store.scope().generation, "store generation moved: $why")
    }

    @Test
    fun refusingPhasesDoNotRetryTheFailedReadFromEitherEnsureLoaded() {
        for ((name, phase) in listOf<Pair<String, () -> Unit>>(
            "Applying without context" to ::applying,
            "Closed" to ::closed,
            "Recovery" to ::recovery,
        )) {
            val open = IdentityRuntime.snapshot()
            try {
                // The phase first: the store's state change wakes background collectors that call
                // the registry's ensureLoaded, and in Open they would retry the read themselves.
                phase()
                failTheActiveSlotsRead()
                val reads = slot1Reads()
                val generation = MdbListTracker.store.scope().generation
                MdbListTracker.ensureLoaded(1)
                assertNoRetry(reads, generation, "$name ensureLoaded(1)")
                MdbListTracker.ensureLoaded()
                assertNoRetry(reads, generation, "$name ensureLoaded()")
            } finally {
                IdentityRuntime.setForTest(open)
                // Leave the next iteration a held, readable slot 1.
                MdbListTracker.store.reloadCurrentProfile()
            }
        }
    }

    /** The real tracker wrapper reports the failure, so the sync repository keeps the stored payload. */
    @Test
    fun aFailedReadKeepsTheStoredSyncPayload() = runBlocking {
        // Waits out any load still running from setup, so none can act on an earlier sign-in after the seed.
        MdbListTracker.sync.ensureLoaded()
        PlatformMdbListSyncStorage.save(1, "cached-payload") {}
        val open = IdentityRuntime.snapshot()
        try {
            applying()
            failTheActiveSlotsRead()
            // The collector's own load, run here as well: same function, same mutex, so it is done on return.
            MdbListTracker.sync.ensureLoaded()
            assertEquals("cached-payload", PlatformMdbListSyncStorage.load(1))
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    @Test
    fun openRetriesTheFailedReadOnceAndRestoresTheCredentials() {
        // Failed under a refusing phase so no background collector retries before the assertion;
        // the count is the total, whichever caller (this one or a collector) made the single retry.
        val open = IdentityRuntime.snapshot()
        applying()
        failTheActiveSlotsRead()
        val reads = slot1Reads()
        IdentityRuntime.setForTest(open)

        MdbListTracker.ensureLoaded(1)

        assertEquals(reads + 1, slot1Reads())
        assertEquals("access-1", heldToken())
        assertTrue(MdbListTracker.isAuthenticated.value)
        // The failure is cleared by the successful read: the next call keeps the held slot.
        MdbListTracker.ensureLoaded(1)
        MdbListTracker.ensureLoaded()
        assertEquals(reads + 1, slot1Reads())
    }

    @Test
    fun aSwitchWhoseReadFailsReadsSignedOutThenTheNextNoArgEnsureLoadedRecoversOnce() {
        val open = IdentityRuntime.snapshot()
        // Move the store to slot 2 through the fan-out step (the control test's own route).
        applying()
        CredentialContext.during(2) { MdbListTracker.onProfileChanged(2, it) }
        // The phase stays refusing until the recovery step: in Open, a background collector's no-arg
        // ensureLoaded() (tests' active profile is always 1) would select slot 1 itself and add a read.
        assertEquals(2, MdbListTracker.store.scope().profileId)
        assertEquals("access-2", heldToken())

        // The fan-out's MDBList step selects slot 1 and slot 1's read fails.
        flaky.failKey = 1
        flaky.reads.clear()
        applying()
        CredentialContext.during(1) { MdbListTracker.onProfileChanged(1, it) }
        assertEquals(1, MdbListTracker.store.scope().profileId)
        assertNull(heldToken())
        assertFalse(MdbListTracker.isAuthenticated.value)
        assertFalse(MdbListTracker.store.state.value.isAuthenticated)
        assertEquals(1, slot1Reads(), "the fan-out step itself must read once and not retry")

        // Still Applying, no context: the registry's no-arg call is refused and does not retry.
        flaky.failKey = null
        MdbListTracker.ensureLoaded()
        assertEquals(1, slot1Reads())
        assertNull(heldToken())

        // Phase back to Open: the next no-arg call retries once and restores slot 1's credentials.
        IdentityRuntime.setForTest(open)
        MdbListTracker.ensureLoaded()
        assertEquals(2, slot1Reads())
        assertEquals("access-1", heldToken())
        assertTrue(MdbListTracker.isAuthenticated.value)
        MdbListTracker.ensureLoaded()
        assertEquals(2, slot1Reads())
    }
}
