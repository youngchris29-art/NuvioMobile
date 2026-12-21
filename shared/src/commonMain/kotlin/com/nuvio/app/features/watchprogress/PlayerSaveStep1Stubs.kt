package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.watchstate.PlaybackOwner

/*
 * O2 Stage A, STEP 1 STUBS (tests first; docs/batch-open-reports-spec-o2.md revision 5, A5 and A7).
 *
 * The owner-bound player API that PlayerSaveBoundTest calls, as extensions so the tests compile
 * without touching WatchProgressRepository.kt (a hot file, owned by step 2). Each stub does exactly
 * what the tip does today for a built-in player (the session's own slot, `syncRemote = false`, the
 * unbound baseline read, the current-profile undo), so a test is red where Stage A changes behaviour
 * and green where it pins the tip.
 *
 * Step 2 deletes this file and adds the real members to WatchProgressRepository with the same
 * signatures (a member with the same signature would shadow these extensions anyway).
 */

/** A5 stub: the tip's player save (the session's slot, never sent; every kind but periodic flushes, A5's `flush = kind != periodic`). */
fun WatchProgressRepository.savePlayback(
    owner: PlaybackOwner,
    kind: PlayerSaveKind,
    session: WatchProgressPlaybackSession,
    snapshot: PlayerPlaybackSnapshot,
) {
    if (kind == PlayerSaveKind.Periodic) {
        upsertPlaybackProgress(session = session, snapshot = snapshot, syncRemote = false)
    } else {
        flushPlaybackProgress(session = session, snapshot = snapshot, syncRemote = false)
    }
}

/** A7 stub: the tip's unbound baseline read of the current store (never null). */
fun WatchProgressRepository.localEntriesForVideo(owner: PlaybackOwner, videoId: String): List<WatchProgressEntry>? =
    localEntriesForVideo(videoId)

/** A7 stub: the tip's undo into whichever profile is current; a null baseline does nothing. */
fun WatchProgressRepository.restoreLocalEntriesForVideo(
    owner: PlaybackOwner,
    videoId: String,
    entries: List<WatchProgressEntry>?,
) {
    if (entries != null) restoreLocalEntriesForVideo(videoId, entries)
}
