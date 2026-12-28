@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.nuvio.app.features.plugins.runtime

import com.nuvio.app.features.plugins.runtime.js.JsRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import platform.posix.pthread_get_stacksize_np
import platform.posix.pthread_self
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/** Upstream 603585e0ff: runaway plugin recursion must end in a JS error, not a native crash. */
class PluginStackLimitTest {

    // The production runtime setup on the production dispatcher, so the worker thread's stack applies.
    private fun evaluateAsPlugin(script: String): String = runBlocking {
        withContext(pluginDispatcher) {
            JsRuntime().use { evaluate<String>(script) }
        }
    }

    @Test
    fun unboundedRecursionIsCatchableInJavaScript() {
        val outcome = evaluateAsPlugin(
            """
            function down(n) { return down(n + 1) + 1; }
            var outcome = "returned";
            try { down(0); } catch (e) { outcome = "threw"; }
            outcome;
            """.trimIndent(),
        )
        assertEquals("threw", outcome)
    }

    @Test
    fun uncaughtUnboundedRecursionFailsTheEvaluation() {
        assertFails {
            evaluateAsPlugin("function down(n) { return down(n + 1) + 1; } String(down(0));")
        }
    }

    /** Upstream's 256 KB fails this one: it stops at 22 nested calls with the fork's library. */
    @Test
    fun ordinaryRecursionStillWorks() {
        val result = evaluateAsPlugin(
            "function depth(n) { return n === 0 ? 0 : depth(n - 1) + 1; } String(depth(30));",
        )
        assertEquals("30", result)
    }

    @Test
    fun theLimitLeavesRoomOnTheWorkerStack() {
        val stackBytes = runBlocking {
            withContext(pluginDispatcher) { pthread_get_stacksize_np(pthread_self()).toLong() }
        }
        assertTrue(stackBytes - PLUGIN_MAX_STACK_BYTES >= 96 * 1024, "worker stack: $stackBytes bytes")
    }
}
