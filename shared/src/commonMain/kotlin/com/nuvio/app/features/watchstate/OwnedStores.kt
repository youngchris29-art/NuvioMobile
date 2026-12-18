package com.nuvio.app.features.watchstate

import com.nuvio.app.features.watched.WatchedUiState
import com.nuvio.app.features.watchprogress.QuarantineCopy
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.FileStamp
import com.nuvio.app.features.watchstate.rules.LoadOutcome

/*
 * Ownership spec rev 7, sections 2.6 and 2.10, and O1b D1: what the owner needs of a store it owns.
 * The owner holds two, the progress store (WatchProgressRepository) and the watched store
 * (WatchedRepository), loaded, held, unloaded and cleared together under one load.
 */

/**
 * What the load step read at a slot (no lock): what was found, the decoded payload (store-specific),
 * and (D13) the queue's retained payload of the load's ref, captured before the file read.
 */
class SlotRead(val found: FileFound, val decoded: Any?, val retained: Any? = null)

/** A staging copy built outside the commit lock; installed in one commit section (2.6 step 4). */
fun interface StagedLoad<U> {
    /**
     * Swap the staging copy in, under the commit lock and the owner marker. Returns the store's part
     * of the view. A field swap that never throws: every IO and every decode ran in `stage` (D1).
     */
    fun installLocked(txn: OwnerTxn): U
}

/** [U] is the store's published state: its part of [WatchView]. */
internal interface OwnedStore<U> {
    /** For logs. */
    val name: String

    /** Load step 2: read and decode the slot's file. Runs on the apply thread, outside every lock. */
    fun readSlot(slot: Int): SlotRead

    /**
     * Quarantine phase A (L1, L3; D1 step 3): copy the live file aside and confirm the copy; nothing is
     * removed. Null when the copy failed (the load holds the slot).
     */
    fun copyAndConfirm(ref: ProfileRef, stamp: FileStamp, read: SlotRead): QuarantineCopy?

    /**
     * Quarantine phase B (D1 step 4), run only once every store's copy is confirmed: re-read the live
     * file and remove it. False when it changed after the copy (the live file stays, the load holds).
     */
    fun removeIfUnchanged(copy: QuarantineCopy): Boolean

    /** Load step 2: delete quarantine files older than 30 days (decision X). */
    fun sweepQuarantine(nowEpochMs: Long)

    /**
     * Load step 3, outside the commit lock: the reloads that belong to the apply (settings, provider
     * caches) and the staging copy (memory, source). [outcome] is Load, Adopt or LoadEmpty; a
     * quarantined file is staged as empty. D13: a [SlotRead.retained] payload is the staged memory
     * for every outcome.
     */
    fun stage(ref: ProfileRef, read: SlotRead, outcome: LoadOutcome): StagedLoad<U>

    /** Clear step 2, and a load that ends not Loaded: empty the memory (commit lock, owner marker). */
    fun clearLocked()

    /** The store file's queue (open, reopen, close). */
    val persistControl: PersistQueueControl<Int>
}

/** O1b D1: the owner's two stores, a fixed pair of named fields, so [WatchView] stays typed. */
internal class OwnedStores(
    val progress: OwnedStore<WatchProgressUiState>,
    val watched: OwnedStore<WatchedUiState>,
) {
    val all: List<OwnedStore<*>> get() = listOf(progress, watched)
}

/** The store a pull covers (SyncManager's check, `WatchStateOwner.pullCovered`). */
enum class OwnedStoreId { Progress, Watched }

/**
 * The owner's apply-start targets for the progress store (2.6, 2.6.2): Trakt's request-id bump. One
 * list, read by TvOsProviderInstaller and by the test fixture, so the two cannot drift. The watched
 * store has no request id of its own (O1b D1).
 */
internal val progressApplyStartTargets: List<() -> Unit>
    get() = listOf(com.nuvio.app.features.trakt.TraktProgressRepository::onApplyStartLocked)
