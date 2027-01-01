package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.spinUntil
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Ownership spec T48 (2.6 clear step 3, Q11, Q13, Q14): sign-out while a write of the account is
 * held, each case with a write of another account queued behind it. (i) before its rename past the
 * bound: abandoned, deletes its temporary file, never renames; (ii) in its rename past the bound,
 * then completing within the rename bound: waited for; (iii) in its rename past both bounds: close
 * returns (the logged best-effort case); (iv) completing within the bound: as before. In every case
 * close returns within the two bounds and the other account's write is picked once the held write
 * is released.
 *
 * The scope is Unconfined: a write stages on the thread that enqueues it and resumes on the thread
 * that opens its gate, so every step is ordered by the test. The bounds are short real waits (they
 * are what is under test); the test never sleeps.
 */
class OwnerPersistQueueBoundTest {
    private val a = AccountKey.Account("bound-a")
    private val b = AccountKey.Account("bound-b")
    private val refA = ProfileRef(a, 1, Incarnation.Server("bound-a"))
    private val refB = ProfileRef(b, 2, Incarnation.Server("bound-b"))
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

    private class Held {
        val stage = CompletableDeferred<Unit>()
        val rename = CompletableDeferred<Unit>()
        val renamed = AtomicBoolean(false)
        val discarded = AtomicBoolean(false)
    }

    private val held = Collections.synchronizedMap(mutableMapOf<String, Held>())
    private val outputs = Collections.synchronizedList(mutableListOf<PersistOutput<Int, String>>())

    private fun holdOf(payload: String) = held.getOrPut(payload) { Held() }

    /** A copy taken under the list's lock: the closer thread appends while the test reads. */
    private fun outs(): List<PersistOutput<Int, String>> = synchronized(outputs) { outputs.toList() }

    private fun queue(renameBoundMs: Long) = OwnerPersistQueue<Int, String>(
        "t48",
        scope,
        PersistWriter { request, _ ->
            val h = holdOf(request.payload)
            h.stage.await()
            object : StagedWrite {
                override suspend fun rename(): Boolean {
                    h.rename.await()
                    h.renamed.set(true)
                    return true
                }

                override fun discard() = h.discarded.set(true)
            }
        },
        renameBoundMs = renameBoundMs,
    ).also { it.onOutput = { output -> outputs += output } }

    @BeforeTest
    fun setUp() {
        IdentityLocks.strictLockOrder = true
    }

    @AfterTest
    fun tearDown() {
        synchronized(held) { held.values.toList() }.forEach { it.stage.complete(Unit); it.rename.complete(Unit) }
        scope.cancel()
        assertTrue(outs().none { it is PersistOutput.InvalidEvent }, "no invalid event: ${outs()}")
    }

    private fun writeStarted(payload: String) = outs().any { it is PersistOutput.Write && it.write.request.payload == payload }

    @Test
    fun caseIAWriteBeforeItsRenameIsAbandonedAtTheBoundAndDiscardsWhenItCompletes() {
        val queue = queue(renameBoundMs = 60_000)
        queue.enqueue(PersistRequest(1, a, 1, "a1", refA))
        queue.enqueue(PersistRequest(2, b, 1, "b1", refB))
        assertFalse(writeStarted("b1"), "b1 waits behind the held write")

        assertTrue(queue.close(a, timeoutMs = 50))
        assertTrue(outs().any { it is PersistOutput.Abandoned }, "abandoned at the bound: ${outs()}")
        assertTrue(writeStarted("b1"), "the other account's write is picked once the held write is released")
        assertFalse(holdOf("a1").renamed.get())

        // The abandoned write completes after the erase: it deletes its temporary file, never renames.
        holdOf("a1").stage.complete(Unit)
        holdOf("a1").rename.complete(Unit)
        assertTrue(outs().any { it is PersistOutput.Discard })
        assertTrue(holdOf("a1").discarded.get(), "its temporary file was deleted")
        assertFalse(holdOf("a1").renamed.get(), "nothing of the signed-out account landed after the wipe")

        holdOf("b1").stage.complete(Unit)
        holdOf("b1").rename.complete(Unit)
        assertTrue(holdOf("b1").renamed.get())
        assertTrue(queue.accountsWithWork().isEmpty())
    }

    @Test
    fun caseIiAWriteInItsRenamePastTheBoundIsWaitedForAndLands() {
        val queue = queue(renameBoundMs = 60_000)
        holdOf("a1").stage.complete(Unit) // staged at once: the write is renaming, held on its rename
        queue.enqueue(PersistRequest(1, a, 1, "a1", refA))
        queue.enqueue(PersistRequest(2, b, 1, "b1", refB))
        assertTrue(outs().any { it is PersistOutput.Rename })

        val result = AtomicBoolean(false)
        val closer = thread { result.set(queue.close(a, timeoutMs = 50)) }
        // Past the 50 ms bound the close waits again (Q14: WaitFor, the rename bound).
        spinUntil(15_000) { outs().count { it is PersistOutput.WaitFor } == 2 && closer.state == Thread.State.TIMED_WAITING }
        assertFalse(writeStarted("b1"), "the queue still holds the renaming write")
        holdOf("a1").rename.complete(Unit)
        closer.join(15_000)
        assertFalse(closer.isAlive)
        assertTrue(result.get())
        assertTrue(holdOf("a1").renamed.get(), "the rename landed before close returned (the erase then removes the file)")
        assertTrue(outs().none { it is PersistOutput.Abandoned || it is PersistOutput.RenamePastBound })
        assertTrue(writeStarted("b1"), "the other account's write is picked once the held write ends")
    }

    @Test
    fun caseIiiARenamePastBothBoundsIsLeftToTheBackstop() {
        val queue = queue(renameBoundMs = 50)
        holdOf("a1").stage.complete(Unit)
        queue.enqueue(PersistRequest(1, a, 1, "a1", refA))
        queue.enqueue(PersistRequest(2, b, 1, "b1", refB))

        assertTrue(queue.close(a, timeoutMs = 50))
        assertTrue(outs().any { it is PersistOutput.RenamePastBound }, "logged as the best-effort case: ${outs()}")
        assertTrue(outs().none { it is PersistOutput.Abandoned }, "a renaming write is never abandoned")
        assertTrue(writeStarted("b1"), "the queue goes on")
        assertFalse(holdOf("a1").renamed.get())

        // The stated residual: the rename still lands (under the signed-out account's stamp; another
        // account's load quarantines it), and its WriteEnd is ignored.
        holdOf("a1").rename.complete(Unit)
        assertTrue(holdOf("a1").renamed.get())
        assertTrue(outs().any { it is PersistOutput.LateWriteEnd })
    }

    @Test
    fun caseIvAWriteCompletingWithinTheBoundIsNotAbandoned() {
        val queue = queue(renameBoundMs = 60_000)
        queue.enqueue(PersistRequest(1, a, 1, "a1", refA))
        queue.enqueue(PersistRequest(2, b, 1, "b1", refB))
        val result = AtomicBoolean(false)
        val closer = thread { result.set(queue.close(a, timeoutMs = 60_000)) }
        spinUntil(15_000) { outs().any { it is PersistOutput.WaitFor } && closer.state == Thread.State.TIMED_WAITING }
        holdOf("a1").stage.complete(Unit)
        holdOf("a1").rename.complete(Unit)
        closer.join(15_000)
        assertTrue(result.get())
        assertTrue(holdOf("a1").renamed.get())
        assertTrue(outs().none { it is PersistOutput.Abandoned || it is PersistOutput.Discard || it is PersistOutput.RenamePastBound })
        assertTrue(writeStarted("b1"))
    }

    /** The plugin queue: an enqueue inside a commit section starts its writer once the lock is free. */
    @Test
    fun aQueueThatStartsAfterTheCommitNeverStagesUnderItsLock() {
        val depths = Collections.synchronizedList(mutableListOf<Int>())
        fun queue(startsAfterCommit: Boolean) = OwnerPersistQueue<Int, String>(
            "t48",
            scope,
            PersistWriter { _, _ ->
                depths += IdentityLocks.commitDepth
                null
            },
            startsAfterCommit = startsAfterCommit,
        )
        listOf(true, false).forEach { after ->
            val queue = queue(after)
            IdentityLocks.withCommit {
                queue.enqueue(PersistRequest(1, a, 1, "a1", refA))
                assertEquals(!after, depths.isNotEmpty())
            }
            assertEquals(listOf(if (after) 0 else 1), depths.toList())
            depths.clear()
        }
    }
}
