package com.nuvio.app.features.profiles

/**
 * O1s R3-1: the step of `ProfileRepository`'s one state writer. The revision moves on whenever the
 * active row (slot and id, or none) differs from the one it replaces, so a row removed and restored
 * (A, none, A) is two increments and a collector that resumes only at the restored A still sees a
 * revision it has not seen.
 */
object ActiveRowRevision {
    fun next(previous: ProfileState, next: ProfileState): ProfileState {
        val changed = previous.activeProfile.rowKey() != next.activeProfile.rowKey()
        val revision = previous.activeRowRevision + if (changed) 1 else 0
        return if (next.activeRowRevision == revision) next else next.copy(activeRowRevision = revision)
    }

    private fun NuvioProfile?.rowKey() = this?.let { it.profileIndex to it.id }
}
