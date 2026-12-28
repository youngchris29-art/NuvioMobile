package com.nuvio.app.features.player.skip

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SkipRequestTest {
    private var failures = 0

    @Test
    fun anAnswerIsReturnedAsIs() = runTest {
        assertEquals("answer", skipRequest("fallback", { failures++ }) { "answer" })
        assertEquals(0, failures)
    }

    @Test
    fun aFailedRequestIsReported() = runTest {
        assertEquals("fallback", skipRequest("fallback", { failures++ }) { error("busy") })
        assertEquals(1, failures)
    }

    @Test
    fun aTimeoutThatSurfacesAsACancellationIsAFailure() = runTest {
        assertEquals("fallback", skipRequest("fallback", { failures++ }) { withTimeout(1) { awaitCancellation() } })
        assertEquals("fallback", skipRequest("fallback", { failures++ }) { throw CancellationException("timed out") })
        assertEquals(2, failures)
    }

    @Test
    fun theCallersOwnCancellationIsNotAFailure() = runTest {
        var wentOn = false
        val job = launch {
            skipRequest(Unit, { failures++ }) { awaitCancellation() }
            wentOn = true
        }
        yield()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(wentOn)
        assertEquals(0, failures)
    }
}
