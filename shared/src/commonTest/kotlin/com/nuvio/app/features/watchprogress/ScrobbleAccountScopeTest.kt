package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watchstate.OwnerFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ownership spec O1a, Codex round 5 finding 2: a scrobble push admitted for the account is launched in
 * the scope captured at admission. An account wipe that runs after the owner section but before the
 * push's after-unlock callback must cancel it, not let it launch in the next account's scope.
 *
 * The order is made deterministic inside one outermost commit section: the wipe's after-unlock callback
 * is registered FIRST, then the save (whose own owner section registers the push's callback). Callbacks
 * drain in registration order, so the wipe runs before the push's launch.
 */
class ScrobbleAccountScopeTest {
    private val adapter = RecordingSyncAdapter()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter

    @BeforeTest
    fun setUp() {
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        OwnerFixture.enter(entries = listOf(sweepEntry("tt-a")))
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            WatchProgressRepository.syncAdapter = originalAdapter
            OwnerFixture.exit()
        }
    }

    @Test
    fun `a scrobble admitted before an account wipe is not pushed in the next account's scope`() = runTest {
        IdentityLocks.withCommit {
            IdentityLocks.afterCommitUnlock { WatchProgressRepository.clearLocalState() }
            WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = true)
        }

        // The push, if it launches at all, runs on Dispatchers.Default; a bounded wait stands in for "never".
        val pushed = withContext(Dispatchers.Default) {
            withTimeoutOrNull(500) { adapter.pushes.receive() }
        }
        assertNull(pushed, "the wiped account's scrobble was pushed: ${pushed?.map(WatchProgressEntry::videoId)}")
    }

    @Test
    fun `without a wipe the same scrobble is pushed`() = runTest {
        IdentityLocks.withCommit {
            WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-new"), sweepSnapshot(60_000L), syncRemote = true)
        }

        val pushed = withContext(Dispatchers.Default) {
            withTimeoutOrNull(10_000) { adapter.pushes.receive() }
        }
        assertTrue(pushed != null, "the control push never arrived")
        assertEquals(listOf("tt-new"), pushed.map(WatchProgressEntry::videoId))
    }
}
