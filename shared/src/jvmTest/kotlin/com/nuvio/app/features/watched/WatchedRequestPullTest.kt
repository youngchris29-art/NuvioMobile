package com.nuvio.app.features.watched

import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.trakt.TraktTokenUnavailableCause
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.PullJobEnd
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.OwedPullsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.fail

/**
 * O1b 4.24 P17 (3a1-1, M43): `WatchedRepository.requestPull`'s defence. An owed run's caller whose seq is not
 * the request's (`owedSeq != seq`) returns false and requests nothing: no `RequestCaller` reaches the reducer.
 * Case 6 of the owner test never reaches `requestPull` (the transition cancels the run first), so this is the
 * only test that fails on its own when the defence is dropped. 4c-8: the load's first pull fails with no retry, so
 * the store is owed with no job; a request that reached the reducer (the defence dropped, or moved after the
 * admission) would start a job for another load's run, which changes the state and the runner's calls.
 */
class WatchedRequestPullTest {
    private val calls = AtomicInteger()

    /** Round 5 (5c-7): the first failure's retry, read in the pull job and asserted on the test thread. */
    private val firstRetry = AtomicReference<String>("not run")

    private val runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, _, _ ->
        calls.incrementAndGet()
        val ticket = (WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) } as? SectionResult.Done)?.value
        ticket?.let { t ->
            if (calls.get() == 1) {
                // A failure with a cause D7 does not retry: the store stays owed, with no job and no timer.
                firstRetry.set(WatchStateOwner.watchedPullFailed(t, TraktTokenUnavailableCause.NotOwned)?.toString() ?: "none")
                return@let PullJobEnd(t.stamp, OwedPullJobOutcome.Failed)
            }
            WatchStateOwner.section(Binding.Load(s), "test.pulled") { WatchStateOwner.markPulledLocked(t) }
            PullJobEnd(t.stamp, OwedPullJobOutcome.Succeeded)
        }
    }

    @AfterTest
    fun tearDown() {
        OwnerFixture.exit(slot = 1)
    }

    private fun pulls(): OwedPullsState = IdentityLocks.withCommit {
        WatchStateOwner::class.java.getDeclaredField("pulls").apply { isAccessible = true }.get(WatchStateOwner) as OwedPullsState
    }

    private fun watchedSource(): WatchProgressSource =
        WatchedRepository::class.java.getDeclaredField("activeSource").apply { isAccessible = true }.get(WatchedRepository) as WatchProgressSource

    @Test
    fun aMismatchedOwedSeqIsRefusedAndRequestsNothing() {
        OwnerFixture.enter(slot = 1, watchedPull = runner, owedPull = {})
        val deadline = System.currentTimeMillis() + 10_000
        while (calls.get() < 1 || !WatchStateOwner.isPullOwed(OwnedStoreId.Watched) || WatchStateOwner.pullJobsInFlightForTest() != 0) {
            if (System.currentTimeMillis() > deadline) fail("the load's first watched pull did not fail")
            runBlocking { delay(5) }
        }
        assertEquals("none", firstRetry.get(), "the load's first failure scheduled a retry, or never reported")
        val q = checkNotNull(WatchStateOwner.loadedSeq())
        val before = pulls()

        val result = runBlocking { WatchedRepository.requestPull(q, watchedSource(), snapshot = true, owedSeq = q - 1) }

        assertFalse(result, "an owed run of another load was answered")
        assertEquals(before, pulls(), "the request reached the reducer")
        assertEquals(0, WatchStateOwner.pullJobsInFlightForTest(), "the request started a job")
        runBlocking { delay(100) } // a job started anyway would have run its pull by now
        assertEquals(1, calls.get(), "the request launched a pull")
    }
}
