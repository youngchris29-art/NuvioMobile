package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.mdblist.MdbListStoredAuth
import com.nuvio.app.features.mdblist.MdbListTokens
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.mdblist.PlatformMdbListAuthPersistence
import com.nuvio.app.features.mdblist.PlatformMdbListSyncStorage
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * C3 (code round 1): an action's section never reaches a tracker's credential load, which may read
 * the Keychain, under the commit lock. The progress reads and clears inside the section skip their
 * load ([WatchProgressRepository.ensureLoaded] returns inside an owner section); the action loads
 * those inputs before its section ([WatchedRepository.inActionSection]). A skip for a slot whose
 * inputs were not loaded first logs and, under strict lock order, throws.
 *
 * MDBList is the tracker with a failed-read retry (MdbListTracker.admitScope runs
 * `retryFailedRead` in a commit section); its read hook counts the reads made inside an owner
 * section. Slot 1's credential store stays unreadable through the action, so every retry reads.
 */
class ActionSectionCredentialReadTest {
    private class NoSends : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val episode1 = MetaVideo("show:1:1", "Episode 1", released = "2020-01-01", season = 1, episode = 1)

    /** A series whose only episode is [episode1]: marking it makes the reconcile mark the series. */
    private val oneEpisodeMeta = MetaDetails(id = "show", type = "series", name = "Show", videos = listOf(episode1))
    private val progressRow = sweepEntry("show:1:1", parentMetaId = "show", type = "series", season = 1, episode = 1)

    @Volatile private var failSlot: Int? = null
    private val readsInSection = AtomicInteger()
    private val reads = AtomicInteger()

    private lateinit var refA: ProfileRef
    private lateinit var savedWatchedAdapter: WatchedSyncAdapter
    private lateinit var savedProgressAdapter: ProgressSyncAdapter

    private fun stored(access: String): String =
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
            .encodeToString(MdbListStoredAuth(tokens = MdbListTokens(access, "refresh-$access", Long.MAX_VALUE)))

    @BeforeTest
    fun setUp() {
        resetOwnerJobsForTest()
        PersistedSignInKeys.blank("ActionSectionCredentialReadTest")
        savedWatchedAdapter = WatchedRepository.syncAdapter
        savedProgressAdapter = WatchProgressRepository.syncAdapter
        WatchedRepository.syncAdapter = NoSends()
        WatchProgressRepository.syncAdapter = RecordingSyncAdapter()
        for (slot in 1..2) WatchedStorage.savePayload(slot, "")
        refA = OwnerFixture.enter(slot = 1, entries = listOf(progressRow))
        PlatformMdbListAuthPersistence.write(1, stored("access-1"))
        MdbListTracker.credentialReadHookForTest = { key ->
            reads.incrementAndGet()
            if (IdentityLocks.ownerSectionDepth > 0) readsInSection.incrementAndGet()
            if (failSlot == key) throw IllegalStateException("simulated unreadable credential store")
        }
        MdbListTracker.ensureLoaded(1)
        assertTrue(MdbListTracker.store.reloadCurrentProfile())
    }

    @AfterTest
    fun tearDown() {
        try {
            failSlot = null
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            PlatformMdbListAuthPersistence.clear()
            PlatformMdbListSyncStorage.clearAll()
            MdbListTracker.clearLocalState()
            MdbListTracker.ensureLoaded(1)
        } finally {
            MdbListTracker.credentialReadHookForTest = null
            for (slot in 1..2) WatchedStorage.savePayload(slot, "")
            WatchedRepository.syncAdapter = savedWatchedAdapter
            WatchProgressRepository.syncAdapter = savedProgressAdapter
            PersistedSignInKeys.blank("ActionSectionCredentialReadTest")
        }
    }

    /** Slot 1's credential read fails from here on: the failure is remembered and every retry reads again. */
    private fun slotOneUnreadable() {
        failSlot = 1
        assertTrue(MdbListTracker.store.reloadCurrentProfile())
        assertFalse(MdbListTracker.store.state.value.isAuthenticated)
    }

    @Test
    fun anEpisodeMarkWithAFailingMdbListReadReadsNothingInsideItsSection() {
        slotOneUnreadable()
        val before = reads.get()

        WatchingActions.toggleEpisodeWatched(oneEpisodeMeta, episode1, isCurrentlyWatched = false, ref = refA)

        assertEquals(0, readsInSection.get(), "a credential read ran inside the action's owner section")
        assertTrue(reads.get() > before, "the action's pre-section load retried the failed read")
        // The reconcile still read the right state: the series' only episode is marked, so the series is.
        val watched = WatchStateOwner.view.value.watched.items
        assertTrue(watched.any { it.id == "show" && it.season == 1 && it.episode == 1 }, "the episode was not marked")
        assertTrue(watched.any { it.id == "show" && it.season == null && it.episode == null }, "the reconcile did not mark the series")
        assertFalse(WatchStateOwner.view.value.progress.entries.any { it.videoId == "show:1:1" }, "the mark did not clear the episode's progress")
    }

    @Test
    fun aSectionThatSkipsTheProgressLoadForAnUnloadedSlotThrowsUnderStrictLockOrder() {
        assertTrue(IdentityLocks.strictLockOrder, "the fixture runs under strict lock order")
        WatchProgressRepository::class.java.getDeclaredField("inputsLoadedFor").apply { isAccessible = true }.set(WatchProgressRepository, null)
        assertFailsWith<IllegalStateException> {
            WatchStateOwner.section(Binding.Profile(refA), "test.skipUnloaded") { WatchProgressRepository.ensureLoaded() }
        }
        WatchProgressRepository.ensureLoaded()
        WatchStateOwner.section(Binding.Profile(refA), "test.skipLoaded") { WatchProgressRepository.ensureLoaded() }
        assertEquals(0, readsInSection.get(), "a skipped load read credentials")
    }
}
