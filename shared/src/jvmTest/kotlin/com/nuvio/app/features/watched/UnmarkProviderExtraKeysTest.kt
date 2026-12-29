package com.nuvio.app.features.watched

import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitOwnerJobsQuiet
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * One unmark of an episode held under two ids, one as a stored record and one only as a provider's extra
 * key, reaches the provider for both: the next pull brings neither back. The provider holds two separate
 * records and its `delete` removes only what it was sent.
 */
class UnmarkProviderExtraKeysTest {
    private class FakeSimkl : TrackingWatchedProvider {
        override val providerId = TrackingProviderId.SIMKL
        @Volatile var items: List<WatchedItem> = emptyList()
        @Volatile var extraKeys: Set<String> = emptySet()
        val deletes = CopyOnWriteArrayList<List<String>>()

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = items

        override suspend fun pullExtraWatchedKeys(profileId: Int): Set<String> = extraKeys

        override suspend fun pullFullyWatchedSeriesKeys(profileId: Int): Set<String>? = null

        override fun observeExtraWatchedKeys(profileId: Int): Flow<Set<String>> = emptyFlow()

        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit

        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) {
            val sent = items.map { it.key() }
            deletes += sent
            this.items = this.items.filter { it.key() !in sent }
            extraKeys = extraKeys - sent.toSet()
        }
    }

    /**
     * A signed-in Simkl. The remote delete goes to the registry's connected providers, and every
     * `ensureTrackingProvidersRegistered` puts the real adapter back there, so the fake is registered again
     * each time the registry loads its sign-ins.
     */
    private class FakeSimklAuth(private val provider: FakeSimkl) : TrackingAuthProvider {
        val signedIn = MutableStateFlow(true)
        override val descriptor = TrackingProviderDescriptor(TrackingProviderId.SIMKL, "Simkl", setOf(TrackingCapability.WATCHED_READ))
        override val isAuthenticated: StateFlow<Boolean> = signedIn
        override fun ensureLoaded() { if (signedIn.value) TrackingProviderRegistry.registerWatchedProvider(provider) }
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    private val simkl = FakeSimkl()
    private val auth = FakeSimklAuth(simkl)
    private lateinit var originalAuth: TrackingAuthProvider
    private lateinit var savedProviderFor: (TrackingProviderId) -> TrackingWatchedProvider?
    private lateinit var savedAdapters: () -> List<TrackingWatchedProvider>
    private lateinit var ref: ProfileRef
    private val runnerCalls = AtomicInteger()
    private val indexKey = "watched_quarantine_index"

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("UnmarkProviderExtraKeysTest")
        IdentityGate.barrierMode = false
        WatchProgressSourceCoordinator.clearLocalState()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        savedProviderFor = WatchedRepository.watchedProviderFor
        savedAdapters = WatchedRepository.watchedAdapters
        WatchedRepository.watchedProviderFor = { if (it == TrackingProviderId.SIMKL) simkl else null }
        WatchedRepository.watchedAdapters = { emptyList() }
        ensureTrackingProvidersRegistered()
        originalAuth = checkNotNull(TrackingProviderRegistry.authProvider(TrackingProviderId.SIMKL))
        ref = OwnerFixture.enter(slot = 1, watchedPull = { _, _, _ -> runnerCalls.incrementAndGet(); null })
        TrackingProviderRegistry.register(auth)
    }

    @AfterTest
    fun tearDown() {
        try {
            auth.signedIn.value = false
            TrackingProviderRegistry.register(originalAuth)
            ensureTrackingProvidersRegistered() // Simkl's real watched adapter back
            OwnerFixture.exit(slot = 1)
            IdentityGate.barrierMode = false
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            WatchedRepository.watchedProviderFor = savedProviderFor
            WatchedRepository.watchedAdapters = savedAdapters
            PersistedSignInKeys.blank("UnmarkProviderExtraKeysTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(watchedPayloadKey(1))
        WatchedStorage.removeKey(watchedPayloadKey(ProfileRepository.activeProfileId))
    }

    private fun episode(id: String) =
        WatchedItem(id = id, type = "series", name = "Episode", season = 1, episode = 1, markedAtEpochMs = 1_700_000_000_000L)

    private val stored = episode("tt456")
    private val extraOnly = episode("tmdb:123")

    private fun viewKeys() = WatchStateOwner.view.value.watched.watchedKeys

    private fun pull() {
        val seq = assertNotNull(WatchStateOwner.loadedSeq())
        val end = runBlocking { WatchedRepository.refreshWatchedFor(seq, forceSnapshot = true) }
        assertEquals(OwedPullJobOutcome.Succeeded, end?.outcome, "the pull applied")
    }

    private fun enterOnSimkl() {
        val until = System.currentTimeMillis() + 10_000
        while (runnerCalls.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(10)
        awaitOwnerJobsQuiet("the fixture driver's first owed pull")
        assertTrue(WatchedRepository.activateSourceFor(assertNotNull(WatchStateOwner.loadedSeq()), WatchProgressSource.SIMKL))
        simkl.items = listOf(stored)
        simkl.extraKeys = setOf(extraOnly.key())
        pull()
        assertTrue(stored.key() in viewKeys() && extraOnly.key() in viewKeys(), "both ids read watched after the seeding pull: ${viewKeys()}")
    }

    @Test
    fun anUnmarkOfAStoredIdAndAnExtraOnlyIdDeletesBothAndThePullBringsNeitherBack() {
        enterOnSimkl()

        joinWatchedLaunches("the unmark's delete") { WatchedRepository.unmarkWatched(listOf(stored, extraOnly), ref) }

        assertTrue(viewKeys().none { it == stored.key() || it == extraOnly.key() }, "both left the view: ${viewKeys()}")
        assertEquals(1, simkl.deletes.size, "one request: ${simkl.deletes}")
        pull()
        assertTrue(viewKeys().none { it == stored.key() || it == extraOnly.key() }, "the pull brought a mark back: ${viewKeys()}, sent ${simkl.deletes}")
        assertEquals(listOf(stored.key(), extraOnly.key()), simkl.deletes.single(), "each id was sent once")
    }
}

private fun WatchedItem.key() = watchedItemKey(type, id, season, episode)
