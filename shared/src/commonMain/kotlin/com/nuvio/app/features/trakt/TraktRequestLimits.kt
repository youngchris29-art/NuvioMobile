package com.nuvio.app.features.trakt

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.network.retryAfterDelayMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

private const val DEFAULT_WAIT_MS = 5L * 60L * 1000L
private const val MIN_WAIT_MS = 60L * 1000L
// A bad header must not switch progress off for a day.
private const val MAX_WAIT_MS = 60L * 60L * 1000L

/**
 * How long each Trakt sign-in must wait after a 420 or 429. Memory only, and nothing but times is
 * kept, so no profile's data can cross.
 */
internal class TraktRequestLimits(internal var nowEpochMs: () -> Long = TraktPlatformClock::nowEpochMs) {
    // The Trakt user is part of the key: a late answer for one user must not free another.
    internal data class Key(val slot: Int, val account: AccountKey, val slug: String?) {
        override fun toString() = "Key(slot=$slot)"
    }
    private class Window(val recordedAt: Long, val until: Long) {
        // A clock moved back before the record ends the window.
        fun covers(now: Long) = now >= recordedAt && now < until
    }

    private val lock = SynchronizedObject()
    private val windows = mutableMapOf<Key, Window>()

    /** Records a 420 or 429 against the credential that SENT the request. Other statuses do nothing. */
    fun record(credential: TraktCredential, status: Int, headers: Map<String, String>) {
        if (status != 420 && status != 429) return
        val retryAfter = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
        val key = Key(credential.slot, credential.account, credential.accountSlug)
        synchronized(lock) {
            // Read inside the lock: an older time would take another record's window for a clock moved back.
            val now = nowEpochMs()
            // The shared parser reads a number too long for a Long as malformed.
            val wait = if (isOversizedNumber(retryAfter)) MAX_WAIT_MS
            else retryAfterDelayMillis(retryAfter, now, fallbackDelayMs = DEFAULT_WAIT_MS)
            val until = now + wait.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
            windows.entries.removeAll { !it.value.covers(now) }
            val current = windows[key]
            if (current == null || current.until < until) windows[key] = Window(now, until)
        }
    }

    private fun isOversizedNumber(header: String?): Boolean {
        val digits = header?.trim().orEmpty()
        return digits.isNotEmpty() && digits.all { it in '0'..'9' } && digits.toLongOrNull() == null
    }

    /** An unknown Trakt user on either side may be the limited one. */
    fun isLimited(credential: TraktCredential): Boolean {
        val slug = credential.accountSlug
        return synchronized(lock) {
            val now = nowEpochMs()
            windows.any { (key, window) ->
                key.slot == credential.slot &&
                    key.account == credential.account &&
                    (key.slug == null || slug == null || key.slug == slug) &&
                    window.covers(now)
            }
        }
    }

    fun clearForTest() {
        synchronized(lock) { windows.clear() }
        nowEpochMs = TraktPlatformClock::nowEpochMs
    }
}

internal val traktRequestLimits = TraktRequestLimits()
