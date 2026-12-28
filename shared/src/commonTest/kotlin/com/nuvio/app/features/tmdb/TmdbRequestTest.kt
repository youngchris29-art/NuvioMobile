package com.nuvio.app.features.tmdb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TmdbRequestTest {
    private val failures = mutableListOf<Throwable>()

    @Test
    fun aCallerCancelledMidRequestIsCancelled() = runTest {
        var carriedOn = false
        val caller = launch {
            tmdbRequestOrNull<String>({ failures += it }) { awaitCancellation() }
            carriedOn = true
        }
        runCurrent()
        caller.cancel()
        caller.join()
        assertFalse(carriedOn)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun anExpiredTimeoutEndsTheBlock() = runTest {
        var carriedOn = false
        val result = withTimeoutOrNull(5_000) {
            val body = tmdbRequestOrNull({ failures += it }) {
                delay(60_000)
                "body"
            }
            carriedOn = true
            body ?: "nothing found"
        }
        assertNull(result)
        assertFalse(carriedOn)
        assertTrue(failures.isEmpty())
        assertTrue(currentCoroutineContext().job.isActive)
    }

    @Test
    fun aFailedRequestIsNullAndReportedOnce() = runTest {
        assertNull(tmdbRequestOrNull<String>({ failures += it }) { error("HTTP 503") })
        assertEquals(listOf<String?>("HTTP 503"), failures.map { it.message })
    }

    @Test
    fun aCancellationExceptionWithAnActiveCallerIsAFailure() = runTest {
        assertNull(tmdbRequestOrNull<String>({ failures += it }) { throw CancellationException("the client's own") })
        assertEquals(1, failures.size)
    }

    @Test
    fun anOrdinaryErrorInACancelledCallerIsACancellation() = runTest {
        var carriedOn = false
        val caller = launch {
            tmdbRequestOrNull<String>({ failures += it }) {
                currentCoroutineContext().job.cancel()
                error("socket closed")
            }
            carriedOn = true
        }
        caller.join()
        assertFalse(carriedOn)
        assertTrue(failures.isEmpty())
    }
}
