package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O3a-log I4 (brief 2.3, decision FB): a persist write that throws logs the throwable's class name
 * only, in every build, and passes no throwable to the logger (whose platform writer prints a stack
 * trace with the message). The made-up marker is in the throwable's message and cause, never in its
 * class name: the line prints the class name, so a marker there would fail by construction.
 */
class PersistThrewLogTest {
    private class Line(val severity: Severity, val message: String, val throwable: Throwable?)

    private val lines = mutableListOf<Line>()
    private val writer = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[WatchState] o3a-log write")) lines += Line(severity, message, throwable)
        }
    }

    @Test
    fun aThrowingWriteLogsTheClassNameOnly() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val failure = IllegalStateException("disk full for user7f3aSECRET", RuntimeException("cause user7f3aSECRET"))
        val queue = OwnerPersistQueue<Int, String>("o3a-log", scope, PersistWriter { _, _ -> throw failure })
        val account = AccountKey.Account("user7f3aSECRET")
        val ref = ProfileRef(account, 1, Incarnation.Server("srv5e2aSECRET"))
        Logger.addLogWriter(writer)
        try {
            queue.enqueue(PersistRequest(1, account, 1L, "payload", ref))
        } finally {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== writer })
            scope.cancel()
        }
        val threw = lines.filter { it.message.contains(" threw") }
        assertEquals(1, threw.size, "the throw line occurred once; ${lines.size} queue line(s)")
        val line = threw.single()
        assertEquals(Severity.Error, line.severity)
        assertTrue(line.message.endsWith(" threw IllegalStateException"), "the line ends with the class name")
        assertTrue("SECRET" !in line.message, "the line carries the throwable's text: ${line.message.replace("SECRET", "<marker>")}")
        assertNull(line.throwable, "no throwable is passed to the logger")
    }
}
