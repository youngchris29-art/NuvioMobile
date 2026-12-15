package com.nuvio.app.features.watchstate

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal actual class WatchStateLatch actual constructor() {
    private val latch = CountDownLatch(1)

    actual fun open() = latch.countDown()

    actual fun await(timeoutMs: Long): Boolean = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
}
