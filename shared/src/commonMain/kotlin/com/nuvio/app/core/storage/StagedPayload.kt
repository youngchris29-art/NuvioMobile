package com.nuvio.app.core.storage

/**
 * Ownership spec 2.6.1 Q13: a whole-file write split at its rename. The data is written (not yet
 * visible) when this exists; [rename] makes it the file, [discard] deletes it. Exactly one is called.
 */
internal class StagedPayload(
    /** False on an IO error (the old file stays). */
    val rename: () -> Boolean,
    val discard: () -> Unit,
)
