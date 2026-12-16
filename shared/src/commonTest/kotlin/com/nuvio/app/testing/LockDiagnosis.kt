package com.nuvio.app.testing

/**
 * Test-only (O1a r5, 2026-12-16): who holds or waits on the identity commit lock right now, for a
 * test's timeout message. The lock records no holder, so this reads the JVM's thread dump; Native
 * has no equivalent.
 */
expect fun lockDiagnosis(): String

/** Appends [lockDiagnosis] to a timeout's message, so one recurrence names the holder. */
suspend fun <T> withLockDiagnosis(block: suspend () -> T): T =
    try {
        block()
    } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("${timeout.message}\n--- identity commit lock ---\n${lockDiagnosis()}", timeout)
    }
