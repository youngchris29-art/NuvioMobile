package com.nuvio.app.features.watchprogress

/*
 * O2 Stage A, Codex code r3 P2 2 and P2 3, r4 (docs/batch-open-reports-spec-o2-endfinal.md revision 2.1). Fork-only.
 */

/**
 * What a built-in player's save writes. Pure; called by `WatchProgressRepository.upsert` for `savePlayback` only (no
 * other caller passes a kind), inside the save's owner section, with [decide]'s `stored` the row the write would
 * replace (the same identity resolution as the write) and `candidate` the normalized row (a completed save is stored
 * at its duration, so a paused tick at 2999.9 s after a final stored completed at 3000 s is unchanged).
 *
 * - [Skip] (P2 3): a [PlayerSaveKind.Periodic] save whose position, duration and completion all equal the stored
 *   row's. Only the stamp would change, so nothing is written, cascaded or marked dirty, and nothing is logged: a
 *   paused tick after an acknowledged final no longer re-dirties its progress or its watched mark. Every other kind
 *   (`Cover`, `Handoff`, `Replaced`, `Final`) always writes: each is one event, and two identical finals both push.
 * - [Write] (P2 2, r4): the reading, or one past the stored stamp if that is later. A save is stamped after the row it
 *   replaces, so one key's saves are strictly increasing (Apple's clock has whole seconds), an earlier push's
 *   acknowledgement cannot clear a later row's dirty mark, and the server's `last_watched` order holds. Deliberately,
 *   on this path only, a stored stamp ahead of this clock (another device's, however far) is passed by one too: the
 *   base used the reading, which the server refuses as older and a pull overwrites; now what was watched here is kept.
 */
sealed interface PlayerSaveWrite {
    data object Skip : PlayerSaveWrite
    data class Write(val stampMs: Long) : PlayerSaveWrite

    companion object {
        fun decide(kind: PlayerSaveKind, stored: WatchProgressEntry?, candidate: WatchProgressEntry, nowMs: Long): PlayerSaveWrite {
            val row = stored ?: return Write(nowMs)
            val unchanged = row.lastPositionMs == candidate.lastPositionMs && row.durationMs == candidate.durationMs &&
                row.isCompleted == candidate.isCompleted
            if (kind == PlayerSaveKind.Periodic && unchanged) return Skip
            return Write(maxOf(nowMs, row.lastUpdatedEpochMs + 1))
        }
    }
}
