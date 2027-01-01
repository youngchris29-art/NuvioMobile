package com.nuvio.app.features.watchstate

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.storage.StagedPayload
import com.nuvio.app.features.watchstate.rules.CloseBound
import com.nuvio.app.features.watchstate.rules.CloseClock
import com.nuvio.app.features.watchstate.rules.DiscardReason
import com.nuvio.app.features.watchstate.rules.InFlightWrite
import com.nuvio.app.features.watchstate.rules.PersistEvent
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistQueue
import com.nuvio.app.features.watchstate.rules.PersistQueueState
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Ownership spec rev 9.3, section 2.6.1: the runner over the pure PersistQueue reducer. State lives
 * under a plain lock that is never held across IO or a suspension; the reducer decides every step.
 * One writer per queue: a write starts only from a reducer `Write` output, and the reducer emits
 * none while another write is in flight (Q3).
 */

/** What the owner needs of a store's queue: the field writes of install and the clear step's close. */
internal interface PersistQueueControl<K> {
    /** Q10: from the install section, with the installed load's [ref]; a field write, never waits. */
    fun open(key: K, seq: Long, ref: ProfileRef)

    /** Q12: the install of an account window that signs [account] in again. */
    fun reopen(account: AccountKey)

    /** Q16 (load step 2, first): the payload of [key]'s retained request when it is [ref]'s, else null; changes no state. */
    fun readThrough(key: K, ref: ProfileRef): Any?

    /**
     * Q11, Q13-Q14: drop [account]'s pending requests and settle its write in flight within a bound
     * ([CloseBound]: [timeoutMs] for the data write, then the rename's own bound). True when the
     * clear step may erase; the clear step only; fails closed (returns false, runs nothing) under
     * the commit lock (2.11).
     */
    fun close(account: AccountKey, timeoutMs: Long = CLOSE_TIMEOUT_MS): Boolean

    /** Accounts with a request pending or in flight (a write is still coming). */
    fun accountsWithWork(): Set<AccountKey>

    /**
     * B1 (code round 1): the accounts the clear step closes: [accountsWithWork] and every account
     * with a retained request, so a wipe drops a failed write's retained copy and no later same-ref
     * load reads it through. A retained request is never written, so it is not work.
     */
    fun accountsToClose(): Set<AccountKey>

    companion object {
        const val CLOSE_TIMEOUT_MS = CloseBound.BOUND_MS
    }
}

/** Q13: one whole-file write, split at its rename. */
internal fun interface PersistWriter<K, P> {
    /**
     * Encode and write to a temporary file named by [writeId] (an abandoned write may still be
     * writing when the next one of its key starts); null on an IO error. Runs on the queue's scope.
     */
    suspend fun stage(request: PersistRequest<K, P>, writeId: Long): StagedWrite?
}

/** A written temporary file: exactly one of [rename] or [discard] is called. */
internal interface StagedWrite {
    /** False on an IO error (the old file stays). */
    suspend fun rename(): Boolean
    fun discard()

    companion object {
        fun of(payload: StagedPayload): StagedWrite = object : StagedWrite {
            override suspend fun rename() = payload.rename()
            override fun discard() = payload.discard()
        }
    }
}

internal class OwnerPersistQueue<K, P>(
    private val name: String,
    private val scope: CoroutineScope,
    private val writer: PersistWriter<K, P>,
    /** The rename's own bound (Q13-Q14); the plugin queue's is shorter. */
    private val renameBoundMs: Long = CloseBound.RENAME_BOUND_MS,
    /** Every [enqueue] is in a commit section, and its writer starts once the commit lock is released. */
    private val startsAfterCommit: Boolean = false,
) : PersistQueueControl<K> {
    /**
     * A writer with no separate rename (test fakes): the whole [write] runs as the rename step, so
     * the clear step never abandons it and waits for it within the rename bound.
     */
    constructor(name: String, scope: CoroutineScope, write: suspend (PersistRequest<K, P>) -> Boolean) :
        this(name, scope, PersistWriter { request, _ ->
            object : StagedWrite {
                override suspend fun rename() = write(request)
                override fun discard() = Unit
            }
        })

    private val log = Logger.withTag("WatchState")
    private val lock = SynchronizedObject()
    private var state: PersistQueueState<K, P> = PersistQueue.initial()
    private val waiters = mutableMapOf<Long, WatchStateLatch>()

    /** Tests: a fresh queue (the owner's resetForTest restarts the load seq at 0). */
    internal fun resetForTest() = synchronized(lock) {
        state = PersistQueue.initial()
        waiters.clear()
        stagedForTest = null
        onOutput = {}
    }

    /** Tests (D13): wraps each staged write, to hold it before RenameStart or in its rename; null in production. */
    @kotlin.concurrent.Volatile
    internal var stagedForTest: (suspend (InFlightWrite<K, P>, StagedWrite) -> StagedWrite)? = null

    /** Tests: every output, in order (T24 compares the runner with the model). */
    internal var onOutput: (PersistOutput<K, P>) -> Unit = {}

    /** Q1, Q2 then Pick. A field write under the plain lock; the write itself starts on [scope]. */
    fun enqueue(request: PersistRequest<K, P>) {
        val writes = synchronized(lock) {
            IdentityLocks.lockTraceForTest?.invoke("queue")
            stepLocked(PersistEvent.Enqueue(request)) + stepLocked(PersistEvent.Pick)
        }
        if (startsAfterCommit) IdentityLocks.afterCommitUnlock { writes.forEach(::launchWrite) } else writes.forEach(::launchWrite)
    }

    override fun open(key: K, seq: Long, ref: ProfileRef) {
        synchronized(lock) { stepLocked(PersistEvent.Open(key, seq, ref)) }
    }

    override fun reopen(account: AccountKey) {
        synchronized(lock) { stepLocked(PersistEvent.Reopen(account)) }
    }

    override fun readThrough(key: K, ref: ProfileRef): Any? = synchronized(lock) { PersistQueue.readThrough(state, key, ref)?.payload }

    override fun accountsWithWork(): Set<AccountKey> = synchronized(lock) {
        state.pending.values.mapTo(mutableSetOf()) { it.account }.also { set -> state.inFlight?.let { set += it.request.account } }
    }

    override fun accountsToClose(): Set<AccountKey> = accountsWithWork() + synchronized(lock) { state.retained.values.map { it.account } }

    override fun close(account: AccountKey, timeoutMs: Long): Boolean {
        if (IdentityLocks.refuseBlockingUnderCommit("$name.close")) return false
        var waitFor: Pair<Long, WatchStateLatch>? = null
        synchronized(lock) {
            val step = PersistQueue.reduce(state, PersistEvent.Close(account))
            state = step.state
            step.outputs.forEach { output ->
                report(output)
                if (output is PersistOutput.WaitFor) waitFor = output.writeId to waiters.getOrPut(output.writeId) { WatchStateLatch() }
            }
        }
        val (writeId, latch) = waitFor ?: return true
        // Clear step 3: bounded. At the first bound a write before its rename is abandoned (Q14: it
        // deletes its temporary file, Q13); one in its rename gets the rename bound, then is left to
        // the stamp backstop (logged, best-effort).
        if (latch.await(timeoutMs)) return true
        if (!timeout(account, writeId, CloseClock.BoundReached)) return true
        if (latch.await(renameBoundMs)) return true
        timeout(account, writeId, CloseClock.RenameBoundReached)
        return true
    }

    /** Q14 under [lock]; true while close must keep waiting (`WaitFor`). */
    private fun timeout(account: AccountKey, writeId: Long, clock: CloseClock): Boolean {
        var waitAgain = false
        val writes = synchronized(lock) {
            stepLocked(PersistEvent.CloseTimeout(account, writeId, clock)) { if (it is PersistOutput.WaitFor) waitAgain = true }
        }
        writes.forEach(::launchWrite)
        return waitAgain
    }

    /** Applies [event] under [lock]; returns the writes to start after the lock. */
    private fun stepLocked(
        event: PersistEvent<K, P>,
        each: (PersistOutput<K, P>) -> Unit = {},
    ): List<InFlightWrite<K, P>> {
        val step = PersistQueue.reduce(state, event)
        state = step.state
        val writes = mutableListOf<InFlightWrite<K, P>>()
        step.outputs.forEach { output ->
            report(output)
            each(output)
            when (output) {
                is PersistOutput.Write -> writes += output.write
                is PersistOutput.Released -> waiters.remove(output.writeId)?.open()
                else -> Unit
            }
        }
        return writes
    }

    private fun report(output: PersistOutput<K, P>) {
        onOutput(output)
        when (output) {
            is PersistOutput.Dropped -> log.i {
                "[WatchState] ${if (output.reason.name == "Stale") "stale write" else "closed write"} queue=$name " +
                    "key=${output.request.key} seq=${output.request.seq}"
            }
            is PersistOutput.WriteFinished -> if (!output.ok) log.e { "[WatchState] $name write ${output.writeId} failed (not retried)" }
            is PersistOutput.Abandoned -> log.w { "[WatchState] wipe past write id=${output.writeId} abandoned queue=$name" }
            is PersistOutput.RenamePastBound -> log.e { "[WatchState] wipe past rename id=${output.writeId} queue=$name" }
            is PersistOutput.InvalidEvent -> {
                log.e { "[WatchState] $name invalid event: ${output.description}" }
                if (IdentityLocks.strictLockOrder) error("[WatchState] $name invalid event: ${output.description}")
            }
            else -> Unit
        }
    }

    private fun launchWrite(write: InFlightWrite<K, P>) {
        scope.launch {
            var ok = false
            var ends = true
            try {
                val staged = writer.stage(write.request, write.writeId)?.let { stagedForTest?.invoke(write, it) ?: it }
                if (staged != null) {
                    // Q13: under the lock, the write starts its rename or learns it was abandoned or fenced.
                    var renaming = false
                    var discard: DiscardReason? = null
                    val next = synchronized(lock) {
                        stepLocked(PersistEvent.RenameStart(write.writeId)) {
                            if (it is PersistOutput.Rename) renaming = true
                            if (it is PersistOutput.Discard) discard = it.reason
                        }
                    }
                    if (renaming) {
                        ok = staged.rename()
                    } else {
                        // Discard: no rename and no WriteEnd. A fenced discard picked the next request.
                        ends = false
                        try {
                            staged.discard()
                        } finally {
                            discard?.let { reason ->
                                log.i {
                                    "[WatchState] ${reason.name.lowercase()} write discarded id=${write.writeId} queue=$name " +
                                        "key=${write.request.key} seq=${write.request.seq}"
                                }
                            }
                            next.forEach(::launchWrite)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.e { "[WatchState] $name write ${write.writeId} threw ${t::class.simpleName ?: "unknown"}" }
            } finally {
                if (ends) {
                    val next = synchronized(lock) { stepLocked(PersistEvent.WriteEnd(write.writeId, ok)) }
                    next.forEach(::launchWrite)
                }
            }
        }
    }
}
