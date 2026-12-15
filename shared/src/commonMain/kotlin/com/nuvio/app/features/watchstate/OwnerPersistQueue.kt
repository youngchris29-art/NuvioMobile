package com.nuvio.app.features.watchstate

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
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
 * Ownership spec rev 7, section 2.6.1: the runner over the pure PersistQueue reducer. State lives
 * under a plain lock that is never held across IO or a suspension; the reducer decides every step.
 * One writer per queue: a write starts only from a reducer `Write` output, and the reducer emits
 * none while another write is in flight (Q3).
 */

/** What the owner needs of a store's queue: the field writes of install and the clear step's close. */
internal interface PersistQueueControl<K> {
    /** Q10: from the install section; a field write, never waits. */
    fun open(key: K, seq: Long)

    /** Q12: the install of an account window that signs [account] in again. */
    fun reopen(account: AccountKey)

    /**
     * Q11: drop [account]'s pending requests and wait for its write in flight. The clear step
     * only; fails closed (returns false, runs nothing) under the commit lock (2.11).
     */
    fun close(account: AccountKey, timeoutMs: Long = CLOSE_TIMEOUT_MS): Boolean

    /** Accounts with a request pending or in flight (the clear step closes each). */
    fun accountsWithWork(): Set<AccountKey>

    companion object {
        const val CLOSE_TIMEOUT_MS = 5_000L
    }
}

internal class OwnerPersistQueue<K, P>(
    private val name: String,
    private val scope: CoroutineScope,
    /** Encode and write the whole file (temporary file, then rename); false on an IO error. Runs on [scope]. */
    private val write: suspend (PersistRequest<K, P>) -> Boolean,
) : PersistQueueControl<K> {
    private val log = Logger.withTag("WatchState")
    private val lock = SynchronizedObject()
    private var state: PersistQueueState<K, P> = PersistQueue.initial()
    private val waiters = mutableMapOf<Long, WatchStateLatch>()

    /** Tests: a fresh queue (the owner's resetForTest restarts the load seq at 0). */
    internal fun resetForTest() = synchronized(lock) {
        state = PersistQueue.initial()
        waiters.clear()
    }

    /** Tests: every output, in order (T24 compares the runner with the model). */
    internal var onOutput: (PersistOutput<K, P>) -> Unit = {}

    /** Q1, Q2 then Pick. A field write under the plain lock; the write itself starts on [scope]. */
    fun enqueue(request: PersistRequest<K, P>) {
        val writes = synchronized(lock) { stepLocked(PersistEvent.Enqueue(request)) + stepLocked(PersistEvent.Pick) }
        writes.forEach(::launchWrite)
    }

    override fun open(key: K, seq: Long) {
        synchronized(lock) { stepLocked(PersistEvent.Open(key, seq)) }
    }

    override fun reopen(account: AccountKey) {
        synchronized(lock) { stepLocked(PersistEvent.Reopen(account)) }
    }

    override fun accountsWithWork(): Set<AccountKey> = synchronized(lock) {
        state.pending.values.mapTo(mutableSetOf()) { it.account }.also { set -> state.inFlight?.let { set += it.request.account } }
    }

    override fun close(account: AccountKey, timeoutMs: Long): Boolean {
        if (IdentityLocks.refuseBlockingUnderCommit("$name.close")) return false
        var waitFor: WatchStateLatch? = null
        synchronized(lock) {
            val step = PersistQueue.reduce(state, PersistEvent.Close(account))
            state = step.state
            step.outputs.forEach { output ->
                report(output)
                if (output is PersistOutput.WaitFor) waitFor = waiters.getOrPut(output.writeId) { WatchStateLatch() }
            }
        }
        val latch = waitFor ?: return true
        val released = latch.await(timeoutMs)
        if (!released) log.e { "[WatchState] $name close: a write of the closed account did not end in $timeoutMs ms" }
        return released
    }

    /** Applies [event] under [lock]; returns the writes to start after the lock. */
    private fun stepLocked(event: PersistEvent<K, P>): List<InFlightWrite<K, P>> {
        val step = PersistQueue.reduce(state, event)
        state = step.state
        val writes = mutableListOf<InFlightWrite<K, P>>()
        step.outputs.forEach { output ->
            report(output)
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
            try {
                ok = write(write.request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.e(t) { "[WatchState] $name write ${write.writeId} threw" }
            } finally {
                val next = synchronized(lock) { stepLocked(PersistEvent.WriteEnd(write.writeId, ok)) }
                next.forEach(::launchWrite)
            }
        }
    }
}
