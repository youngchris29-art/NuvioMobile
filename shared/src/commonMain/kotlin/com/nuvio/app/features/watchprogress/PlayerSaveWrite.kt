package com.nuvio.app.features.watchprogress

/*
 * O2 Stage A, Codex code round 3, P2 2 and P2 3 (docs/batch-open-reports-spec-o2-endfinal.md revision 2.1). Fork-only.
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
 * - [Write] (P2 2): the stamp is the clock reading, unless the stored stamp lies in the reading's clock second and is
 *   not before it; then it is the stored stamp plus one. Saves of one key inside one second (Apple's clock has whole
 *   seconds) are strictly increasing, so the acknowledgement of an earlier push cannot clear a later row's dirty mark
 *   and the server's `last_watched` order holds. Readings a second or more apart are unchanged. A stored stamp a
 *   second or more ahead of this clock (another device's) keeps the base's behaviour: the reading is used.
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
            val sameSecond = row.lastUpdatedEpochMs >= nowMs && row.lastUpdatedEpochMs / 1_000 == nowMs / 1_000
            return Write(if (sameSecond) row.lastUpdatedEpochMs + 1 else nowMs)
        }
    }
}
