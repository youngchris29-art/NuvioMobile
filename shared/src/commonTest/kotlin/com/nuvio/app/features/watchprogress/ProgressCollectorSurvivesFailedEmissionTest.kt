package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.testing.PersistedSignInKeys
import com.nuvio.app.testing.withLockDiagnosis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression test for "a failed emission is logged and survived" (ownership spec O1a).
 *
 * The long-lived collectors in WatchProgressRepository's init run through `collectSurviving`. Here Trakt is
 * the inactive provider (the load is moved to MDBList), so its `changes` emission runs
 * `publishFollowedShowsFromCollector`, whose `TrackingProviderRegistry.isAuthenticated` calls the fake auth's
 * `ensureLoaded()`. The fake throws once, on demand, inside the collector body. The next emission must still
 * publish `followedShows`; without the catch in `collectSurviving` the collector ends at the first failure and
 * the wait below times out. The log assertion needs the kermit LogWriter to receive the line; it is checked
 * on every target here, and where a target's writer chain drops it the survival assertion is the proof.
 */
class ProgressCollectorSurvivesFailedEmissionTest {
    private class ThrowOnceTraktAuth : TrackingAuthProvider {
        private val armed = MutableStateFlow(false)
        private var thrown = CompletableDeferred<Unit>()
        /** Who took the last armed throw: the nuvio frames of its call stack (diagnostic only). */
        @kotlin.concurrent.Volatile var takenBy: String = ""
        fun arm(): CompletableDeferred<Unit> { thrown = CompletableDeferred(); armed.value = true; return thrown }
        override val descriptor = TrackingProviderDescriptor(
            id = TrackingProviderId.TRAKT,
            displayName = "Trakt",
            capabilities = setOf(TrackingCapability.PROGRESS_READ),
        )
        override val isAuthenticated: StateFlow<Boolean> = MutableStateFlow(true)
        override fun ensureLoaded() {
            if (armed.compareAndSet(expect = true, update = false)) {
                takenBy = Throwable().stackTraceToString().lineSequence()
                    .filter { "nuvio" in it && "ThrowOnceTraktAuth" !in it }.take(6).joinToString(" <- ") { it.trim() }
                thrown.complete(Unit)
                throw IllegalStateException("test: one failed emission")
            }
        }
        override fun onProfileChanged() = Unit
        override fun clearLocalState() = Unit
        override fun removeStoredProfile(profileId: Int) = Unit
    }

    private val nonce = "pcs${nextNonce++}"
    private var originalAuth: TrackingAuthProvider? = null
    private var barrierFixture = false

    private val logLock = SynchronizedObject()
    private val failedLines = mutableListOf<String>()
    private val logWriter = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.contains("collector emission failed")) synchronized(logLock) { failedLines += message }
        }
    }

    private fun series(show: String) = WatchProgressEntry(
        contentType = "series",
        parentMetaId = show,
        parentMetaType = "series",
        videoId = "$show:1:1",
        title = show,
        seasonNumber = 1,
        episodeNumber = 1,
        lastPositionMs = 10_000L,
        durationMs = 100_000L,
        lastUpdatedEpochMs = 1_000L,
    )

    private suspend fun awaitShows(predicate: (Set<String>) -> Boolean): Set<String> = withContext(Dispatchers.Default) {
        withLockDiagnosis {
            withTimeout(10_000) {
                WatchProgressRepository.followedShows.first { list -> predicate(list.mapTo(mutableSetOf()) { it.parentMetaId }) }
                    .mapTo(mutableSetOf()) { it.parentMetaId }
            }
        }
    }

    @BeforeTest
    fun setUp() {
        synchronized(logLock) { failedLines.clear() }
        Logger.addLogWriter(logWriter)
        PersistedSignInKeys.blank("ProgressCollectorSurvivesFailedEmissionTest")
    }

    @AfterTest
    fun tearDown() {
        try {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== logWriter })
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
            originalAuth?.let { TrackingProviderRegistry.register(it) }
            originalAuth = null
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            if (barrierFixture) OwnerFixture.exit(1)
            barrierFixture = false
            IdentityGate.barrierMode = false
        }
    }

    @Test
    fun aFailedProviderEmissionIsLoggedAndTheCollectorSurvivesToPublishTheNext() = runTest {
        val fake = ThrowOnceTraktAuth()
        ensureTrackingProvidersRegistered()
        originalAuth = TrackingProviderRegistry.authProvider(TrackingProviderId.TRAKT)
        TrackingProviderRegistry.register(fake)
        OwnerFixture.enter(entries = listOf(series("tt-local")))
        barrierFixture = true
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        assertTrue(WatchProgressRepository.activateSourceFor(seq, WatchProgressSource.MDBLIST))

        // The armed throw goes to the first caller of the fake's ensureLoaded(), and the registry's
        // no-arg ensureLoaded()/isAuthenticated reach it from other places too: in the full suite a
        // caller outside the collector can take it (no line, nothing to survive). So each attempt arms,
        // sends a distinct emission, then a second; the attempt whose throw the collector took logs
        // exactly one line. At most five attempts, no sleeps.
        var lines = emptyList<String>()
        for (attempt in 1..5) {
            synchronized(logLock) { failedLines.clear() }
            // 1. The next Trakt emission throws inside the collector body, once.
            val thrown = fake.arm()
            TraktProgressRepository.seedRemoteForTest(listOf(series("tt-x$attempt-$nonce")))
            withContext(Dispatchers.Default) { withTimeout(10_000) { thrown.await() } }

            // 2. A distinct emission publishes: the collector survived.
            TraktProgressRepository.seedRemoteForTest(listOf(series("tt-x$attempt-$nonce"), series("tt-y$attempt-$nonce")))
            val seen = awaitShows { "tt-y$attempt-$nonce" in it }
            assertTrue("tt-y$attempt-$nonce" in seen, "followedShows carries the second emission: $seen")

            lines = synchronized(logLock) { failedLines.toList() }
            if (lines.isNotEmpty()) break
            // Not the collector: name the caller that took it, in the test's output.
            println("[ProgressCollectorSurvives] attempt $attempt: the armed throw was taken outside the collector by ${fake.takenBy}")
        }

        // 3. The failure was logged exactly once, with the class and site.
        assertEquals(1, lines.size, "exactly one failed-emission line: $lines")
        assertTrue(
            lines.single().contains("collector emission failed provider=trakt site=providerChanged") &&
                lines.single().contains("IllegalStateException: test: one failed emission"),
            "line names provider, site and class: ${lines.single()}",
        )
    }

    private companion object {
        var nextNonce = 0
    }
}
