package com.nuvio.app.features.watchprogress

actual object WatchProgressClock {
    /** Test seam (O2 r3): a pinned reading for every caller, as Apple's whole-second clock gives two saves one reading. */
    @Volatile var pinnedForTest: Long? = null
    actual fun nowEpochMs(): Long = pinnedForTest ?: System.currentTimeMillis()
}
