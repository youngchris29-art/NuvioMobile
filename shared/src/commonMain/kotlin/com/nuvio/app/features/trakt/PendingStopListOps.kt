package com.nuvio.app.features.trakt

/*
 * O2 Stage B, B1a (docs/batch-open-reports-spec-o2.md 2.4.5, 2.5.5, 2.6.5): the Trakt queue's list
 * operations as one pure, exhaustively tested decision (`PendingStopListOpsTest`). The queue's
 * mutation protocol (mutex, commit, gate, generation) stays in TraktPendingScrobbleStopQueue.
 * Fork-only.
 */

/**
 * An entry's key (2.6.5, r9): its id, item key and creation time. None of the three is rewritten
 * after the entry is made (only `attempts` changes in place), so every read gives the same key.
 */
data class PendingStopKey(val id: String, val itemKey: String, val createdAtMs: Long)

val TraktPendingScrobbleStop.key: PendingStopKey get() = PendingStopKey(id, itemKey, createdAtMs)

/** What a list operation asks the queue to persist. */
sealed interface PendingStopWrite {
    data class Write(val entries: List<TraktPendingScrobbleStop>) : PendingStopWrite
    data object NoWrite : PendingStopWrite
}

/** [PendingStopListOps.failedAttempt]'s answer: what to persist, and whether the entry is kept. */
data class PendingStopAttempt(val write: PendingStopWrite, val kept: Boolean)

object PendingStopListOps {
    /**
     * beta.30's enqueue (2.5.4 finding 3): an older entry for the same item is superseded whatever
     * its stamp, expired entries are pruned, and the newest [max] are kept. `NoWrite` when [entry]'s
     * id is already in [stored] (2.6.5: the caller draws a new id).
     */
    fun enqueue(
        stored: List<TraktPendingScrobbleStop>,
        entry: TraktPendingScrobbleStop,
        nowMs: Long,
        max: Int,
        maxAgeFor: (Float) -> Long,
    ): PendingStopWrite {
        if (stored.any { it.id == entry.id }) return PendingStopWrite.NoWrite
        val kept = prune(stored.filterNot { it.itemKey == entry.itemKey }, nowMs, maxAgeFor)
        return PendingStopWrite.Write((kept + entry).sortedBy { it.createdAtMs }.takeLast(max))
    }

    /** Removes the one entry with [key]; `NoWrite` when none has it. */
    fun remove(stored: List<TraktPendingScrobbleStop>, key: PendingStopKey): PendingStopWrite = removeFirst(stored) { it.key == key }

    /**
     * R4 / I10 (2.6.5): removes exactly one entry, the one with [key] and [stamp] (a legacy entry's
     * stamp is null); `NoWrite` when none matches. Every other entry, a shared id included, stays.
     */
    fun acknowledge(stored: List<TraktPendingScrobbleStop>, key: PendingStopKey, stamp: String?): PendingStopWrite =
        removeFirst(stored) { it.key == key && it.ownerStamp == stamp }

    /** One HTTP failure for the entry with [key]: counted, or the entry dropped at [maxAttempts]. */
    fun failedAttempt(stored: List<TraktPendingScrobbleStop>, key: PendingStopKey, maxAttempts: Int): PendingStopAttempt {
        val index = stored.indexOfFirst { it.key == key }
        if (index < 0) return PendingStopAttempt(PendingStopWrite.NoWrite, kept = false)
        val attempts = stored[index].attempts + 1
        if (attempts >= maxAttempts) return PendingStopAttempt(PendingStopWrite.Write(stored.filterIndexed { i, _ -> i != index }), kept = false)
        return PendingStopAttempt(PendingStopWrite.Write(stored.mapIndexed { i, it -> if (i == index) it.copy(attempts = attempts) else it }), kept = true)
    }

    /** The entries still within their age limit ([maxAgeFor] by progress), in stored order. */
    fun prune(stored: List<TraktPendingScrobbleStop>, nowMs: Long, maxAgeFor: (Float) -> Long): List<TraktPendingScrobbleStop> =
        stored.filter { nowMs - it.createdAtMs <= maxAgeFor(it.progress) }

    private fun removeFirst(stored: List<TraktPendingScrobbleStop>, match: (TraktPendingScrobbleStop) -> Boolean): PendingStopWrite {
        val index = stored.indexOfFirst(match)
        return if (index < 0) PendingStopWrite.NoWrite else PendingStopWrite.Write(stored.filterIndexed { i, _ -> i != index })
    }
}
