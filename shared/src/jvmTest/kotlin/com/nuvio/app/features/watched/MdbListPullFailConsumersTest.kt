package com.nuvio.app.features.watched

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.mdblist.MdbListApiException
import com.nuvio.app.features.mdblist.MdbListHistoryService
import com.nuvio.app.features.mdblist.MdbListSyncTestHarness
import com.nuvio.app.features.mdblist.MdbListWatchedSyncAdapter
import com.nuvio.app.features.mdblist.mdbListTestEpisodeMappings
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitOwnerJobsQuiet
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * O3a-mdb-min C-4 (BUG-282, spec revision 3, section 4): MDBList's new pull failure reaches the
 * watched store's existing failure routes and merges nothing. The MDBList side is the real adapter
 * over its test rig, holding the spec's case 3 fixture with one row (a persisted uninitialised
 * snapshot checked a minute ago, so no refresh runs), which the pull served before the wave. The
 * observer's route is in commonTest `MdbListWatchedPullFailTest`.
 */
class MdbListPullFailConsumersTest {
    /** The real adapter, counting its pulls and keeping what each failure threw. */
    private class Recording(private val real: TrackingWatchedProvider) : TrackingWatchedProvider by real {
        val pulls = AtomicInteger()
        val failures = CopyOnWriteArrayList<Throwable>()

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> {
            pulls.incrementAndGet()
            return try {
                real.pull(profileId, pageSize)
            } catch (error: Throwable) {
                failures += error
                throw error
            }
        }
    }

    private val mdbScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var mdb: MdbListSyncTestHarness
    private lateinit var adapter: Recording
    private lateinit var savedProviderFor: (TrackingProviderId) -> TrackingWatchedProvider?
    private lateinit var savedAdapters: () -> List<TrackingWatchedProvider>
    private var savedRegistered: TrackingWatchedProvider? = null
    private val runnerCalls = AtomicInteger()
    private val indexKey = "watched_quarantine_index"

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("MdbListPullFailConsumersTest")
        IdentityGate.barrierMode = false
        WatchProgressSourceCoordinator.clearLocalState()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        mdb = MdbListSyncTestHarness(mdbScope) {
            seed(snapshot().copy(isInitialized = false, checkedAtEpochMs = http.now - 60_000L))
        }
        runBlocking {
            mdb.awaitCollectorPublished("the case 3 fixture") { mdb.repository.currentSnapshot()?.watched?.size ?: 0 }
        }
        adapter = Recording(
            MdbListWatchedSyncAdapter(
                mdb.repository, MdbListHistoryService(mdb.http.api, mdb.repository), mdbListTestEpisodeMappings(), mdb.http.store, mdb.activeProfile,
            ),
        )
        savedProviderFor = WatchedRepository.watchedProviderFor
        savedAdapters = WatchedRepository.watchedAdapters
        WatchedRepository.watchedProviderFor = { if (it == TrackingProviderId.MDBLIST) adapter else null }
        WatchedRepository.watchedAdapters = { emptyList() }
    }

    @AfterTest
    fun tearDown() {
        try {
            OwnerFixture.exit(slot = 1)
            IdentityGate.barrierMode = false
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            WatchedRepository.watchedProviderFor = savedProviderFor
            WatchedRepository.watchedAdapters = savedAdapters
            savedRegistered?.let(TrackingProviderRegistry::registerWatchedProvider)
            mdbScope.cancel()
            PersistedSignInKeys.blank("MdbListPullFailConsumersTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(watchedPayloadKey(1))
        WatchedStorage.removeKey(watchedPayloadKey(ProfileRepository.activeProfileId))
    }

    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(condition(), what)
    }

    private fun assertTheMdbListFailure() {
        assertEquals(1, adapter.pulls.get(), "the MDBList pull ran ${adapter.pulls.get()} times")
        val error = adapter.failures.singleOrNull()
        assertTrue(error is MdbListApiException && error.code == "sync_unavailable", "the pull did not fail with sync_unavailable: $error")
    }

    /**
     * The owned pull (barrier mode): the job ends `Failed`, the view gains nothing from MDBList, and a
     * MDBList row the slot already held ("kept", on disk before the load) is still there.
     */
    @Test
    fun anOwnedPullOfAnUnservableProjectionEndsFailedAndMergesNothing() {
        val ref = checkNotNull(ProfileRef.of(OwnerFixture.account, OwnerFixture.row(1)))
        val kept = WatchedItem(id = "kept", type = "movie", name = "Movie kept", markedAtEpochMs = 1_700_000_000_000L)
        val payload = StoredWatchedPayload(
            providerPayloads = mapOf(TrackingProviderId.MDBLIST.storageId to StoredProviderWatchedPayload(items = listOf(kept))),
            owner = ref.toStoredStamp(),
        )
        WatchedStorage.saveKey(watchedPayloadKey(1), Json { encodeDefaults = true }.encodeToString(payload))
        OwnerFixture.enter(slot = 1, watchedPull = { _, _, _ -> runnerCalls.incrementAndGet(); null })
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        eventually("the fixture driver's first owed pull started") { runnerCalls.get() >= 1 }
        awaitOwnerJobsQuiet("the fixture driver's first owed pull")
        assertTrue(WatchedRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))
        val before = WatchStateOwner.view.value.watched.watchedKeys
        assertTrue(watchedItemKey("movie", "kept") in before, "the fixture's MDBList row was not loaded: $before")

        val end = runBlocking { WatchedRepository.refreshWatchedFor(seq, forceSnapshot = true) }

        assertEquals(OwedPullJobOutcome.Failed, end?.outcome)
        assertTheMdbListFailure()
        assertEquals(before, WatchStateOwner.view.value.watched.watchedKeys, "a failed pull changed the view")
        assertFalse(WatchStateOwner.view.value.watched.watchedKeys.any { "tt1" in it }, "the MDBList row was merged")
    }

    /** The base-mode pull: the failure reaches refreshForSource's catch, which reports false and merges nothing. */
    @Test
    fun aBaseModePullOfAnUnservableProjectionFailsAndMergesNothing() {
        ensureTrackingProvidersRegistered()
        savedRegistered = TrackingProviderRegistry.watchedProvider(TrackingProviderId.MDBLIST)
        TrackingProviderRegistry.registerWatchedProvider(adapter)
        ProfileRepository.selectProfile(1)
        assertEquals(1, ProfileRepository.activeProfileId)

        val applied = runBlocking { WatchedRepository.refreshForSource(1, WatchProgressSource.MDBLIST) }

        assertFalse(applied, "a failed MDBList pull was reported applied")
        assertTheMdbListFailure()
        assertFalse(WatchedRepository.uiState.value.watchedKeys.any { "tt1" in it }, "the MDBList row was merged")
    }
}
