package com.nuvio.app.features.watchstate

import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.FileStamp
import com.nuvio.app.features.watchstate.rules.LoadOutcome

/*
 * Ownership spec rev 7, sections 2.6 and 2.10: what the owner needs of a store it owns. O1a:
 * WatchProgressRepository implements it; O1b adds the watched store as a second one (the load
 * step's seam).
 */

/** What the load step read at a slot (no lock): what was found, and the decoded payload (store-specific). */
class SlotRead(val found: FileFound, val decoded: Any?)

/** A staging copy built outside the commit lock; installed in one commit section (2.6 step 4). */
interface StagedLoad {
    /** Swap the staging copy in, under the commit lock and the owner marker. Returns what to publish. */
    fun installLocked(txn: OwnerTxn): WatchProgressUiState
}

internal interface OwnedProgressStore {
    /** Load step 2: read and decode the slot's file. Runs on the apply thread, outside every lock. */
    fun readSlot(slot: Int): SlotRead

    /** Load step 2: move a file of another account or incarnation aside (L1, L3); never loaded again. */
    /** Spec r8: false when the copy failed or the live file changed after it; the live file stays and the load holds the slot. */
    fun quarantine(ref: ProfileRef, stamp: FileStamp, read: SlotRead): Boolean

    /** Load step 2: delete quarantine files older than 30 days (decision X). */
    fun sweepQuarantine(nowEpochMs: Long)

    /**
     * Load step 3, outside the commit lock: the reloads that belong to the apply (settings, provider
     * caches) and the staging copy (memory, source; dedup and CW enrichment reset). [outcome] is
     * Load, Adopt or LoadEmpty; a quarantined file is staged as empty.
     */
    fun stage(ref: ProfileRef, read: SlotRead, outcome: LoadOutcome): StagedLoad

    /** Clear step 2, and a load that ends not Loaded: empty the memory (commit lock, owner marker). */
    fun clearLocked()

    /** The store file's queue (open, reopen, close). */
    val persistControl: PersistQueueControl<Int>
}

/**
 * The owner's apply-start targets for the progress store (2.6, 2.6.2): Trakt's request-id bump. One
 * list, read by TvOsProviderInstaller and by the test fixture, so the two cannot drift.
 */
internal val progressApplyStartTargets: List<() -> Unit>
    get() = listOf(com.nuvio.app.features.trakt.TraktProgressRepository::onApplyStartLocked)
