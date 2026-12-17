package com.nuvio.app.features.watchstate.rules

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** O1s K-T4: every assignment yields an unequal value; the version never resets or repeats. */
class VersionedRowsTest {

    private data class Rows(val rows: List<String> = emptyList(), override val version: Long = 0L) : VersionedRows<Rows> {
        override fun withVersion(version: Long) = copy(version = version)
    }

    @Test
    fun equalRowsWrittenTwiceAreUnequalValues() {
        val flow = versionedRows(Rows(listOf("x")))
        val before = flow.value
        flow.value = Rows(listOf("x"))
        assertNotEquals(before, flow.value)
        assertEquals(before.rows, flow.value.rows)
        val afterAssign = flow.value
        flow.update { it }
        assertNotEquals(afterAssign, flow.value, "an identity update still advances")
    }

    @Test
    fun theVersionStrictlyIncreasesAcrossAReset() {
        val flow = versionedRows(Rows())
        val seen = mutableListOf(flow.value.version)
        flow.value = Rows(listOf("a"))
        seen += flow.value.version
        flow.value = Rows() // a reset: the fresh default carries version 0
        seen += flow.value.version
        flow.update { Rows(listOf("b"), version = 0L) }
        seen += flow.value.version
        assertEquals(listOf(0L, 1L, 2L, 3L), seen)
    }

    @Test
    fun theVersionIsComputedFromTheValueBeingReplaced() {
        val flow = versionedRows(Rows(version = 41L))
        flow.update { it.copy(rows = listOf("y"), version = 1_000L) }
        assertEquals(42L, flow.value.version, "a caller cannot set the version")
    }

    @Test
    fun theReadOnlyViewDeliversTheLatestValue() {
        val flow = versionedRows(Rows())
        val view = flow.asStateFlow()
        flow.value = Rows(listOf("z"))
        assertEquals(flow.value, view.value)
    }

    @Test
    fun concurrentAdvancesNeverRepeatAVersion() {
        val threads = 8
        val perThread = 2_000
        val flow = versionedRows(Rows())
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                start.await()
                repeat(perThread) { i -> if (i % 2 == 0) flow.update { it.copy(rows = listOf("t$t")) } else flow.value = Rows() }
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdown()
        // Each write advances by exactly one from the value it replaced (compare-and-set), so no
        // write is lost and no two share a version: the chain is 0, 1, ..., threads * perThread.
        assertEquals((threads * perThread).toLong(), flow.value.version)
    }
}
