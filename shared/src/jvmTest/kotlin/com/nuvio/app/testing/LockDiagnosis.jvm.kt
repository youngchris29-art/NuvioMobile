package com.nuvio.app.testing

import com.nuvio.app.core.identity.IdentityLocks
import java.lang.management.ManagementFactory

actual fun lockDiagnosis(): String {
    val lock = System.identityHashCode(IdentityLocks.commit)
    val threads = ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)
    val lines = threads.mapNotNull { info ->
        val holds = info.lockedMonitors.any { it.identityHashCode == lock }
        val waits = info.lockInfo?.identityHashCode == lock
        if (!holds && !waits) return@mapNotNull null
        val role = if (holds) "HOLDS" else "WAITS (owner ${info.lockOwnerName})"
        val frames = info.stackTrace.take(30).joinToString("\n") { "      at $it" }
        "  ${info.threadName} [${info.threadState}] $role\n$frames"
    }
    return if (lines.isEmpty()) "  no thread holds or waits on it" else lines.joinToString("\n")
}
