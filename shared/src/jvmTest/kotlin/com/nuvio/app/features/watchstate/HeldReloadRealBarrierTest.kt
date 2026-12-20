package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityProfileOps
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.core.identity.resetProfilesForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * O1b2 Codex code round 3, finding 1, as a pin for option D (decision DL): a quarantine that keeps failing gets its one
 * retry and then stays held, even with the production settle callback (`ProfileRepository.stampListIfCurrent`, as
 * TvOsProviderInstaller installs it) running at every Open: a stamp never decides a held load, so it never requests
 * another select. The held slot's requests run through the real `IdentityBarrier.selectProfile` on the real lane (admission,
 * the apply, its load, the settle to Open); each is queued when the owner asks for it and run when the test says
 * ([runQueued]). The barrier's profile ops are a fake whose fan-out is the owner's load step; the list is the real
 * ProfileRepository's. Finding 2's test (a row gone and back) is parked with the held-reload wave
 * (branch claude/ownership-o1b2-heldreload): a landed gap.
 */
class HeldReloadRealBarrierTest {
    private val h = OwnerHarness()
    private val results = java.util.concurrent.CopyOnWriteArrayList<TransitionResult>()
    private val queued = java.util.concurrent.ConcurrentLinkedQueue<SelectRequest>()
    private val requestCount = java.util.concurrent.atomic.AtomicInteger()
    private val requests get() = requestCount.get()
    private var savedOps: IdentityProfileOps? = null

    /** Each token the settle callback received, in order (round 5 finding 1: the callback must have run). */
    private val settledTokens = java.util.concurrent.CopyOnWriteArrayList<AccountToken>()

    /** More requests than this are not launched: a loop stops here instead of spinning the lane forever. */
    private val cap = 6

    @AfterTest
    fun tearDown() {
        try {
            savedOps?.let { IdentityBarrier.profileOps = it }
            IdentityImmediate.onAccountTokenSettled = {}
            resetProfilesForTest()
        } finally {
            h.stop()
        }
    }

    private fun listOf1(row: NuvioProfile?) = ProfileState(
        profiles = listOfNotNull(row),
        activeProfile = row,
        isLoaded = true,
        hasEverSelectedProfile = true,
        listToken = AccountToken(h.account, 1),
    )

    /** The real barrier over the real ProfileRepository list: each request is a select on the lane. */
    private fun wireRealBarrier() {
        WatchStateOwner.profileState = { ProfileRepository.state.value }
        savedOps = IdentityBarrier.profileOps
        IdentityBarrier.profileOps = object : IdentityProfileOps {
            override fun listedRows() = ProfileRepository.state.value.profiles
            override fun writeSelection(slot: Int) {}
            override fun fanOut(slot: Int) = WatchStateOwner.load()
            override fun applyActiveRemoved() {}
            override fun isListed(slot: Int) = ProfileRepository.state.value.profiles.any { it.profileIndex == slot }
        }
        WatchStateOwner.launchReload = { request ->
            requestCount.incrementAndGet()
            queued += request
        }
    }

    /** Runs the queued selects in order on the real barrier, the ones they lead to included, at most [cap] in all. */
    private fun runQueued() {
        while (results.size < cap) {
            val request = queued.poll() ?: return
            results += runBlocking { withTimeout(10_000) { IdentityBarrier.selectProfile(request) } }
        }
    }

    /**
     * Finding 1: a quarantine that always fails gets its one retry and then stays held. The retry's apply settles to
     * Open, whose production callback re-stamps the unchanged list; that no-op stamp must not request another select.
     * Codex round 5 finding 1: the pin first shows the retry ran to its end and its Open reached the callback, with the
     * current token, so "no further request" is not met by a retry that failed before the callback could run.
     */
    @Test
    fun aLastingQuarantineFailureGetsOneRetryEvenWithTheProductionSettleCallback() {
        h.start()
        val refA = h.load()
        h.store.seedFile(1, refA, listOf("a-1"))
        ProfileRepository.setStateForTest(listOf1(h.row(1, "srv-b")), (h.account as com.nuvio.app.core.identity.AccountKey.Account).userId)
        wireRealBarrier()
        IdentityImmediate.onAccountTokenSettled = { token ->
            settledTokens += token
            ProfileRepository.stampListIfCurrent(token)
        }
        h.store.quarantineFails = true

        h.loadInApply(1) // meets A's file under srv-b: the quarantine fails, the slot holds and asks its one retry
        assertEquals(1, requests, "the hold's one retry")
        val settledBefore = settledTokens.size
        runQueued()

        assertEquals(1, results.size, "the retry's select ran, once")
        assertIs<TransitionResult.Done>(results.single(), "the retry's select completed")
        assertIs<IdentityPhase.Open>(IdentityRuntime.snapshot().phase, "the retry settled to Open")
        val current = assertNotNull(IdentityGate.currentAccountToken(), "an Open barrier has a current account token")
        val settledByRetry = settledTokens.drop(settledBefore)
        assertEquals(listOf(current), settledByRetry, "the settle callback's calls for the retry's Open, with the current token")
        assertEquals(
            1, requests,
            "an exhausted hold asks for no further select (requests $requests, selects run ${results.size}, " +
                "quarantine attempts ${h.store.quarantineAttempts.size}, all Done: ${results.all { it is TransitionResult.Done }})",
        )
        assertEquals(2, h.store.quarantineAttempts.size, "the quarantine was tried twice, no more")
        val held = assertIs<LoadState.Held>(h.loaded())
        assertEquals(HoldCause.QuarantineLeftLive, held.cause)
    }
}
