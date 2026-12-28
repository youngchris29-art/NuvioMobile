@file:OptIn(CurrentProfileCredentials::class)

package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.CurrentProfileCredentials

import com.nuvio.app.features.tracking.ProviderLabel
import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.DrainEnd
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressSourceTraktPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ownership spec 2.6.2 (T22, T28, T35, T37): the Trakt provider cache publishes only under the
 * request id the operation captured, and starts only in a phase that admits owner sections.
 */
class TraktProgressOwnershipTest {
    private val repo = TraktProgressRepository
    private val getUrls = mutableListOf<String>()
    private val rawCalls = mutableListOf<String>()
    private var headerCalls = 0

    private class Hold {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private fun movie(id: String, logo: String? = null) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = id,
        parentMetaType = "movie",
        videoId = id,
        title = id,
        logo = logo,
        lastPositionMs = 10L,
        durationMs = 100L,
        lastUpdatedEpochMs = 1_000L,
        source = WatchProgressSourceTraktPlayback,
    )

    private fun installFakes(
        headers: suspend () -> Map<String, String>? = { mapOf("Authorization" to "Bearer test") },
        raw: suspend (String, String) -> RawHttpResponse = { method, url -> response(url, 404, "") },
        get: suspend (String) -> String = { "[]" },
    ) {
        repo.headersProvider = {
            headerCalls++
            TraktCredentialFixture.answer(headers())
        }
        repo.authenticatedProvider = { true }
        // The watched-shows snapshot has its own engine: without this it sends a real request.
        TraktWatchedShowSnapshotRepository.engineForTest = TraktWatchedHttpEngine { url, _, _ -> response(url, 200, "[]") }
        repo.getHook = { url, _ ->
            getUrls += url
            get(url)
        }
        repo.rawHook = { method, url, _, _ ->
            rawCalls += "$method $url"
            raw(method, url)
        }
    }

    private fun response(url: String, status: Int, body: String) =
        RawHttpResponse(status = status, statusText = "", url = url, body = body, headers = emptyMap())

    private fun bump() = IdentityLocks.withCommit { repo.onApplyStartLocked() }

    /** Barrier mode (tvOS) unless a test turns it off: the gating under test is the barrier's. */
    private fun fresh() {
        resetIdentityForTest()
        IdentityGate.barrierMode = true
        repo.resetSeamsForTest()
        repo.resetStateForTest()
        getUrls.clear()
        rawCalls.clear()
        headerCalls = 0
    }

    @BeforeTest
    fun setUp() = fresh()

    @AfterTest
    fun tearDown() {
        fresh()
        IdentityGate.barrierMode = false
    }

    private fun blocking(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(20_000L) { block() } }
    }

    private fun CoroutineScope.launchOnDefault(block: suspend () -> Unit): Job = launch(Dispatchers.Default) {
        try {
            block()
        } catch (_: CancellationException) {
            // A superseded operation ends by cancellation: that is the expected outcome.
        }
    }

    // T28 ---------------------------------------------------------------------------------------

    @Test
    fun publishDroppedWhenTheIdMovedOn() {
        val captured = repo.currentRequestId()
        var ran = 0
        assertEquals(Unit, repo.publishIf(captured, "test") { ran++; Unit })
        bump()
        assertEquals(captured + 1, repo.currentRequestId())
        assertNull(repo.publishIf(captured, "test") { ran++; Unit })
        assertEquals(1, ran, "the dropped publish must not run its block")
    }

    @Test
    fun applyStartResetsThePublishedCache() {
        installFakes()
        repo.seedRemoteForTest(listOf(movie("tt1")))
        assertEquals(1, repo.uiState.value.entries.size)
        bump()
        // O1s K2: the reset advances the never-reset version; everything else is the default state.
        assertEquals(TraktProgressUiState(), repo.uiState.value.withVersion(0))
    }

    @Test
    fun unguardedCacheWriteThrowsInStrictMode() {
        IdentityLocks.strictLockOrder = true
        val error = assertFailsWith<IllegalStateException> { repo.unguardedMutationForTest() }
        assertTrue(error.message.orEmpty().contains("unguarded cache write"))
        // The guarded entries are fine.
        repo.publishNow("test") { repo.unguardedMutationForTest() }
        IdentityLocks.strictLockOrder = false
        repo.unguardedMutationForTest()
    }

    // T22 ---------------------------------------------------------------------------------------

    @Test
    fun refreshHeldAcrossAnApplyPublishesNothing() = blocking {
        val hold = Hold()
        installFakes(get = { url ->
            if (url.endsWith("/sync/playback/movies")) {
                hold.entered.complete(Unit)
                hold.release.await()
            }
            "[]"
        })
        val job = launchOnDefault { repo.refreshNow() }
        hold.entered.await()
        assertTrue(repo.uiState.value.isLoading, "the refresh started publishing under the old id")
        bump()
        val reset = repo.uiState.value
        assertEquals(TraktProgressUiState(), reset.withVersion(0))
        hold.release.complete(Unit)
        job.join()
        // O1s K2: every write advances the version, so an unchanged value (version included) means no write at all.
        assertEquals(reset, repo.uiState.value, "the stale refresh must publish nothing")
    }

    private val progressBody = """{"seasons":[{"number":1,"episodes":[{"number":1,"completed":true,"last_watched_at":"2026-01-01T00:00:00.000Z"}]}]}"""

    @Test
    fun episodeProgressHeldAcrossAnApplyPublishesNothing() = blocking {
        // Positive control: the same fetch without an apply publishes.
        installFakes(raw = { _, url -> response(url, 200, progressBody) })
        repo.refreshEpisodeProgress("tt-control")
        assertEquals(1, repo.uiState.value.entries.size)

        fresh()
        val hold = Hold()
        installFakes(raw = { _, url ->
            hold.entered.complete(Unit)
            hold.release.await()
            response(url, 200, progressBody)
        })
        val job = launchOnDefault { repo.refreshEpisodeProgress("tt-held") }
        hold.entered.await()
        bump()
        repo.seedRemoteForTest(listOf(movie("tt-new-profile")))
        hold.release.complete(Unit)
        job.join()
        assertEquals(listOf("tt-new-profile"), repo.uiState.value.entries.map { it.parentMetaId })
    }

    /** OW16: composeApp had no request-id check on the episode-progress merge, and still has none. */
    @Test
    fun baseModeEpisodeProgressMergesAcrossARefreshAsBefore() = blocking {
        IdentityGate.barrierMode = false
        val hold = Hold()
        installFakes(raw = { _, url ->
            hold.entered.complete(Unit)
            hold.release.await()
            response(url, 200, progressBody)
        })
        val job = launchOnDefault { repo.refreshEpisodeProgress("tt-held") }
        hold.entered.await()
        assertNotNull(repo.admit("refresh", allocate = true), "a refresh starts meanwhile")
        hold.release.complete(Unit)
        job.join()
        assertEquals(1, repo.uiState.value.entries.size, "the merge publishes as at 2801c8e6a8")
    }

    @Test
    fun hydrationHeldAcrossAnApplyPublishesNothing() = blocking {
        val meta = MetaDetails(id = "tt1", type = "movie", name = "One", logo = "logo-url")

        // Positive control: the hydration publishes the logo while the id is unchanged.
        installFakes()
        repo.addonMetaFetcher = { _, _ -> meta }
        repo.seedRemoteForTest(listOf(movie("tt1")))
        repo.hydrateEntriesFromAddonMeta(repo.currentRequestId(), listOf(movie("tt1")), credential = null)
        assertEquals("logo-url", repo.uiState.value.entries.single().logo)

        fresh()
        val hold = Hold()
        installFakes()
        repo.addonMetaFetcher = { _, _ ->
            hold.entered.complete(Unit)
            hold.release.await()
            meta
        }
        repo.seedRemoteForTest(listOf(movie("tt1")))
        val captured = repo.currentRequestId()
        val job = launchOnDefault { repo.hydrateEntriesFromAddonMeta(captured, listOf(movie("tt1")), credential = null) }
        hold.entered.await()
        bump()
        repo.seedRemoteForTest(listOf(movie("tt1")))
        hold.release.complete(Unit)
        job.join()
        assertNull(repo.uiState.value.entries.single().logo, "the stale hydration must not touch the new cache")
    }

    // T35 ---------------------------------------------------------------------------------------

    @Test
    fun removalWithTheCurrentIdMutatesAndSends() = blocking {
        installFakes()
        repo.seedRemoteForTest(listOf(movie("tt1")))
        val sent = repo.removeProgress(contentId = "tt1", captured = repo.currentRequestId())
        assertTrue(sent)
        assertTrue(repo.uiState.value.entries.isEmpty())
        assertEquals(2, getUrls.size, "the two playback lookups")
    }

    @Test
    fun removalQueuedBeforeAnApplySendsNothing() = blocking {
        installFakes()
        val captured = repo.currentRequestId()
        bump()
        repo.seedRemoteForTest(listOf(movie("tt1")))
        val sent = repo.removeProgress(contentId = "tt1", captured = captured)
        assertFalse(sent)
        assertEquals(listOf("tt1"), repo.uiState.value.entries.map { it.parentMetaId })
        assertTrue(getUrls.isEmpty() && rawCalls.isEmpty(), "no GET and no DELETE")
    }

    @Test
    fun removalWhoseHeaderFetchStraddlesAnApplySendsNothing() = blocking {
        val hold = Hold()
        installFakes(headers = {
            hold.entered.complete(Unit)
            hold.release.await()
            mapOf("Authorization" to "Bearer test")
        })
        repo.seedRemoteForTest(listOf(movie("tt1")))
        val captured = repo.currentRequestId()
        val job = launchOnDefault { repo.removeProgress(contentId = "tt1", captured = captured) }
        hold.entered.await()
        bump()
        repo.seedRemoteForTest(listOf(movie("tt1")))
        hold.release.complete(Unit)
        job.join()
        assertEquals(listOf("tt1"), repo.uiState.value.entries.map { it.parentMetaId })
        assertTrue(getUrls.isEmpty() && rawCalls.isEmpty(), "no GET and no DELETE")
    }

    @Test
    fun providerCapturesTheLabelAndForwardsIt() = blocking {
        installFakes()
        val provider = TraktTrackingProgressProvider
        assertEquals(ProviderLabel.TraktRequest(repo.currentRequestId()), provider.captureLabel(1))
        val stale = provider.captureLabel(1)
        bump()
        provider.removeProgress(listOf(movie("tt1")), stale)
        assertTrue(getUrls.isEmpty() && rawCalls.isEmpty())
    }

    // T37 ---------------------------------------------------------------------------------------

    private fun enterPhase(phase: String) {
        fresh()
        IdentityGate.barrierMode = true
        when (phase) {
            "applying" -> {
                IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
                IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
                IdentityRuntime.reduce(BarrierEvent.ApplyGate())
            }
            "closed" -> IdentityRuntime.reduce(BarrierEvent.WindowOpened(TransitionKind.AccountPublished))
            "recovery" -> {
                IdentityRuntime.reduce(BarrierEvent.WindowOpened(TransitionKind.AccountPublished))
                IdentityRuntime.reduce(BarrierEvent.RecoveryRequired(RecoveryReason.FailedApply))
                IdentityRuntime.reduce(BarrierEvent.WindowClosed(1))
            }
            "draining" -> IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
            "open" -> Unit
            else -> error(phase)
        }
        installFakes()
    }

    @Test
    fun noOperationStartsInApplyingClosedOrRecovery() = blocking {
        for (phase in listOf("applying", "closed", "recovery")) {
            enterPhase(phase)
            val before = repo.currentRequestId()
            assertNull(repo.admit("worker"), "worker admitted in $phase")
            assertNull(repo.admit("refresh", allocate = true), "refresh admitted in $phase")
            repo.refreshNow()
            repo.refreshEpisodeProgress("tt-$phase")
            assertEquals(0, headerCalls, "no credentials read in $phase")
            assertTrue(getUrls.isEmpty() && rawCalls.isEmpty(), "nothing fetched in $phase")
            assertEquals(before, repo.currentRequestId(), "a refused refresh must not move the id in $phase")
            assertEquals(TraktProgressUiState(), repo.uiState.value.withVersion(0))
        }
    }

    @Test
    fun operationsStartInOpenAndDraining() = blocking {
        for (phase in listOf("open", "draining")) {
            enterPhase(phase)
            val id = assertNotNull(repo.admit("worker"), "worker refused in $phase")
            assertEquals(repo.currentRequestId(), id)
            assertEquals(id + 1, repo.admit("refresh", allocate = true))
            repo.refreshEpisodeProgress("tt-$phase")
            assertTrue(headerCalls > 0, "episode progress started in $phase")
            assertTrue(rawCalls.isNotEmpty(), "episode progress fetched in $phase")
        }
    }

    @Test
    fun baseModeAlwaysAdmits() {
        IdentityGate.barrierMode = false
        val before = repo.currentRequestId()
        assertEquals(before, repo.admit("worker"))
        assertEquals(before + 1, repo.admit("refresh", allocate = true))
        assertEquals(before + 1, repo.currentRequestId())
    }

    @Test
    fun admittedBeforeTheApplySectionIsDroppedAfterIt() = blocking {
        enterPhase("open")
        val captured = assertNotNull(repo.admit("worker"))
        // The owner's apply-start hook runs in the section that moves the phase to Applying.
        IdentityRuntime.applyStartHooks = listOf(repo::onApplyStartLocked)
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        assertNull(repo.publishIf(captured, "worker") { Unit })
        IdentityRuntime.reduce(BarrierEvent.ApplyFinished(1))
        assertNull(repo.publishIf(captured, "worker") { Unit }, "still dropped after the settle")
        assertNotNull(repo.admit("worker"))
    }
}
