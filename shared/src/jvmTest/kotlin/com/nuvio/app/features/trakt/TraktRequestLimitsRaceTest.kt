package com.nuvio.app.features.trakt

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

class TraktRequestLimitsRaceTest {
    /** The first record reads its time, then stalls while a second one lands a moment later. */
    @Test
    fun aRecordWithAnOlderTimeKeepsTheWindowRecordedMeanwhile() {
        val first = TraktCredentialFixture.credential(accountSlug = "slug-a")
        val second = TraktCredentialFixture.credential(accountSlug = "slug-b")
        val start = 1_700_000_000_000L
        val firstReads = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        lateinit var slow: Thread
        val limits = TraktRequestLimits {
            if (Thread.currentThread() === slow) {
                firstReads.countDown()
                // Bounded: with the time read inside the lock the second record cannot land yet.
                secondDone.await(300, TimeUnit.MILLISECONDS)
                start
            } else {
                start + 1
            }
        }
        slow = thread(start = false) { limits.record(first, 429, mapOf("Retry-After" to "120")) }
        slow.start()
        assertTrue(firstReads.await(5, TimeUnit.SECONDS), "the first record never read the clock")
        val other = thread {
            limits.record(second, 429, mapOf("Retry-After" to "120"))
            secondDone.countDown()
        }
        slow.join(5_000)
        other.join(5_000)
        assertTrue(limits.isLimited(first), "the first user is limited")
        assertTrue(limits.isLimited(second), "the second user's window was lost")
    }
}
