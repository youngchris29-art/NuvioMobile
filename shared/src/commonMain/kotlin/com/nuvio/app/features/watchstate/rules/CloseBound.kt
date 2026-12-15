package com.nuvio.app.features.watchstate.rules

/*
 * Ownership spec 2.6 clear step 3 and 2.6.1 Q13-Q14: what the clear step does with a closed
 * account's write still in flight. Pure and total over (phase x clock). The bound keeps a sign-out
 * from waiting on a slow data write; a write past its rename has only a metadata operation left.
 */

/** How long the clear step has waited for the write. */
enum class CloseClock {
    /** Before [CloseBound.BOUND_MS]. */
    WithinBound,

    /** [CloseBound.BOUND_MS] has passed. */
    BoundReached,

    /** [CloseBound.BOUND_MS] and then [CloseBound.RENAME_BOUND_MS] have passed. */
    RenameBoundReached,
}

sealed interface CloseStep {
    /** The write has ended: close returns. */
    data object Done : CloseStep

    /** Keep waiting for the write's end. */
    data object Wait : CloseStep

    /** Q14: mark the write abandoned (it deletes its temporary file instead of renaming); close returns. */
    data object Abandon : CloseStep

    /**
     * The rename itself has not ended within its bound: close returns. Backstop: the file carries the
     * signed-out account's stamp, so another account's load quarantines it and the next erase deletes
     * it; the residual (the same account signs back in first and reloads it) is best-effort, logged.
     */
    data object GiveUp : CloseStep
}

object CloseBound {
    const val BOUND_MS = 5_000L
    const val RENAME_BOUND_MS = 5_000L

    /** [phase]: the write's phase, null once it has ended. */
    fun decide(phase: WritePhase?, clock: CloseClock): CloseStep = when (phase) {
        null -> CloseStep.Done
        WritePhase.Writing -> when (clock) {
            CloseClock.WithinBound -> CloseStep.Wait
            CloseClock.BoundReached, CloseClock.RenameBoundReached -> CloseStep.Abandon
        }
        WritePhase.Renaming -> when (clock) {
            CloseClock.WithinBound, CloseClock.BoundReached -> CloseStep.Wait
            CloseClock.RenameBoundReached -> CloseStep.GiveUp
        }
    }
}
