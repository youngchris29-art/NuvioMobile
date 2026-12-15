package com.nuvio.app.features.watchprogress

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.features.watching.sync.ProgressSyncRecord
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/*
 * REAL-TIME TESTS. Ownership spec O1a, scrobble retry (launchScrobblePush's onFailure).
 *
 * Each test waits about (dedup window + margin) of wall time ON PURPOSE, roughly 5 s to 7 s:
 * production has no clock seam for the retry delay (coordinator decision), so the delay cannot be
 * virtualised. If either of these flakes, look HERE first: a loaded CI box can stretch the margin.
 *
 * (a) is the control: it proves this rig can observe the retry at all. (b) only means something
 * because (a) passes: in (b) nothing must happen, and "nothing happened" is only evidence if the
 * same setup, minus the switch, does produce the retry.
 */
class ScrobbleRetryOwnershipRealTimeTest {
    private class FailOnceAdapter : ProgressSyncAdapter {
        class Push(val profileId: Int, val entries: List<WatchProgressEntry>)

        private val lock = SynchronizedObject()
        private val recorded = mutableListOf<Push>()
        val firstPush = CompletableDeferred<Unit>()
        val secondPush = CompletableDeferred<Unit>()

        fun pushes(): List<Push> = synchronized(lock) { recorded.toList() }

        override suspend fun pull(profileId: Int, sinceLastWatched: Long?, limit: Int?): List<ProgressSyncRecord> = emptyList()

        override suspend fun push(profileId: Int, entries: Collection<WatchProgressEntry>) {
            val n = synchronized(lock) {
                recorded += Push(profileId, entries.toList())
                recorded.size
            }
            if (n == 1) {
                firstPush.complete(Unit)
                throw IllegalStateException("scrobble test: first push fails")
            }
            if (n == 2) secondPush.complete(Unit)
        }

        override suspend fun delete(profileId: Int, entries: Collection<WatchProgressEntry>) = Unit
    }

    private val adapter = FailOnceAdapter()
    private val rig = ProviderOwnerRig()

    // Window (5 s, WATCH_PROGRESS_REMOTE_WRITE_DEDUP_WINDOW_MS, private) plus margin.
    private val windowMs = 5_000L
    private val marginMs = 1_000L

    @BeforeTest
    fun setUp() {
        WatchProgressRepository.nuvioSignedInForTest = { true }
        rig.enter(adapter)
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchProgressSourceCoordinator.clearLocalState()
        } finally {
            try {
                rig.exit()
            } finally {
                WatchProgressRepository.nuvioSignedInForTest = null
            }
        }
    }

    private fun save() {
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-retry"), sweepSnapshot(60_000L), syncRemote = true)
    }

    private fun <T> capturingLogs(block: () -> T): Pair<T, List<String>> {
        val lines = mutableListOf<String>()
        val lock = SynchronizedObject()
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                synchronized(lock) { lines += message }
            }
        }
        val before = Logger.config.logWriterList
        Logger.addLogWriter(writer)
        try {
            val result = block()
            return result to synchronized(lock) { lines.toList() }
        } finally {
            Logger.setLogWriters(before)
        }
    }

    @Test
    fun realTime_controlFailedScrobbleIsRetriedOnceAfterTheWindow() {
        runBlocking {
            save()
            withTimeout(marginMs + 4_000L) { adapter.firstPush.await() }
            withTimeout(windowMs + marginMs) { adapter.secondPush.await() }
            // Let a stray third push show up, if there were one.
            kotlinx.coroutines.delay(300)
        }
        val pushes = adapter.pushes()
        assertEquals(2, pushes.size, "one failed push and exactly one retry")
        assertEquals(1, pushes[1].profileId, "the retry goes to the same slot")
        assertEquals(
            pushes[0].entries.map { it.resolvedProgressKey() },
            pushes[1].entries.map { it.resolvedProgressKey() },
            "the retry carries the same progress key",
        )
        assertEquals(listOf("tt-retry"), pushes[1].entries.map { it.videoId })
    }

    @Test
    fun realTime_switchBeforeTheWindowDropsTheRetry() {
        val (_, lines) = capturingLogs {
            runBlocking {
                save()
                withTimeout(marginMs + 4_000L) { adapter.firstPush.await() }
                // The profile switch A -> B lands inside the retry delay.
                rig.loadOwner(2)
                // Nothing must happen: wait the whole window plus margin.
                kotlinx.coroutines.delay(windowMs + marginMs)
            }
        }
        val pushes = adapter.pushes()
        assertEquals(1, pushes.size, "only the original failed push: no retry after the switch (got ${pushes.map { it.profileId }})")
        assertTrue(!adapter.secondPush.isCompleted, "no second push was ever attempted")
        assertTrue(
            lines.any { "section scrobbleRetry" in it },
            "the owner refused the retry section and logged it: ${lines.filter { "WatchState" in it }}",
        )
        // The deduplicator (WatchProgressRepository.remoteWriteDeduplicator) is private and has no
        // test accessor, so its state after the switch is not asserted here.
    }
}
