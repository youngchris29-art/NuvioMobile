package com.nuvio.app.features.watchstate

/*
 * O2 Stage A, A1 (docs/batch-open-reports-spec-o2.md revision 5): the owner of one viewing. Captured
 * once, on main, when a fresh pick or open builds its PlaybackContext; every continuation of the same
 * viewing (an engine fallback, Play Again, a source fallback, Up Next) copies it, never captures.
 * Every player save is bound to it (`WatchProgressRepository.savePlayback`). Fork-only.
 */

/** Whose viewing this is: the profile ref loaded and current at the pick. */
data class PlaybackOwner(val ref: ProfileRef) {
    /** O3a-log's rule: the slot only (the ref holds an account id). */
    override fun toString(): String = "PlaybackOwner(slot=${ref.slot})"

    companion object {
        /**
         * One read-only owner section (`WatchStateOwner.capture`, no `drainOwed`): the loaded ref, or
         * null when nothing is loaded, the load is Held, or the phase refuses. Null means unowned: no save.
         */
        fun capture(): PlaybackOwner? = WatchStateOwner.capture()?.let(::PlaybackOwner)
    }
}
