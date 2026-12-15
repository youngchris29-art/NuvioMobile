package com.nuvio.app.features.watchstate

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time

internal actual class WatchStateLatch actual constructor() {
    private val lock = SynchronizedObject()
    private var opened = false
    private val semaphore = dispatch_semaphore_create(0)

    actual fun open() {
        val first = synchronized(lock) { (!opened).also { opened = true } }
        if (first) dispatch_semaphore_signal(semaphore)
    }

    private fun isOpen(): Boolean = synchronized(lock) { opened }

    actual fun await(timeoutMs: Long): Boolean {
        if (isOpen()) return true
        val signalled = dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, timeoutMs * 1_000_000L)) == 0L
        // Pass the single signal on, so a second waiter is released too.
        if (signalled) dispatch_semaphore_signal(semaphore)
        return signalled || isOpen()
    }
}
