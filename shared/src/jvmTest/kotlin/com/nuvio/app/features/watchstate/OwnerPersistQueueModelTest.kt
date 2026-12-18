package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.spinUntil
import com.nuvio.app.features.watchstate.rules.CloseClock
import com.nuvio.app.features.watchstate.rules.DiscardReason
import com.nuvio.app.features.watchstate.rules.PersistDropReason
import com.nuvio.app.features.watchstate.rules.PersistEvent
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistQueue
import com.nuvio.app.features.watchstate.rules.PersistQueueState
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.features.watchstate.rules.WritePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Ownership spec T24 (rev 9.3; O1b note D13): the real [OwnerPersistQueue] against the pure
 * [PersistQueue] reducer over seeded random interleavings, with an independent oracle of the spec's
 * own definitions on top.
 *
 * - Events: enqueue (of the key's owner and strays of other refs), `Open` across three refs per key
 *   (two accounts, and a second incarnation of one; A-B-A favoured) with a seq per load, `Close`
 *   (waited for, or timed out at the first and the rename bound), `Reopen`, and a staged writer whose
 *   every write is held twice by the schedule: in its encode (before `RenameStart`) and in its rename;
 *   either can fail with an injected IO error.
 * - Per step: the runner's outputs equal the reducer's; no `InvalidEvent`; every `ReadThrough` returns
 *   the oracle's retained request; no request accepted before an `Open` of another ref on its key (or
 *   while another ref owned it) is picked after it, nor renamed unless it was already renaming at it.
 * - After a drain (every held write released, the queue idle): every request has a disposition, and
 *   the file of each eligible key carries the current ref's newest accepted request.
 *
 * The runner's scope is Unconfined, so a write starts and resumes on the thread that makes it
 * runnable: the schedule is single-threaded and deterministic. A close that waits runs on a helper
 * thread: one waited for until its write ends, or one with a 1 ms bound (the queue's rename bound is
 * 1 ms too) that the schedule joins before its next event.
 */
class OwnerPersistQueueModelTest {
    private val accountA = AccountKey.Account("q-a")
    private val accountB = AccountKey.Account("q-b")
    private val accounts = listOf(accountA, accountB)
    private val keys = 1..2

    /** Three refs per key: two accounts, and another incarnation of the first (a replaced profile row). */
    private fun refsOf(key: Int) = listOf(
        ProfileRef(accountA, key, Incarnation.Server("a")),
        ProfileRef(accountB, key, Incarnation.Server("b")),
        ProfileRef(accountA, key, Incarnation.Server("a2")),
    )

    @BeforeTest
    fun setUp() {
        IdentityLocks.strictLockOrder = true // an InvalidEvent in the runner throws
    }

    @AfterTest
    fun tearDown() {
        IdentityLocks.strictLockOrder = true
    }

    @Test
    fun theRunnerMatchesTheModelOverSeededRandomSchedules() {
        val stats = Stats()
        val started = System.nanoTime()
        for (seed in 1..SEEDS) runSchedule(seed, stats)
        val ms = (System.nanoTime() - started) / 1_000_000
        println("T24: seeds=$SEEDS steps/seed=$STEPS in ${ms}ms; $stats")
        // The schedules reach every row this test is about, so a pass is not vacuous.
        assertTrue(stats.abaOpens > 0, "no A-B-A Open: $stats")
        assertTrue(stats.openDrops > 0, "no pending request dropped at an Open: $stats")
        assertTrue(stats.enqueueDrops > 0, "no stray dropped at Q2: $stats")
        assertTrue(stats.fencedDiscards > 0, "no fenced discard: $stats")
        assertTrue(stats.abaFencedDiscards > 0, "no fenced discard after the first ref came back: $stats")
        assertTrue(stats.residualLandings > 0, "no write renaming at another ref's Open landed: $stats")
        assertTrue(stats.abandoned > 0 && stats.lateRenames > 0, "a close bound was never reached: $stats")
        assertTrue(stats.failed > 0, "no injected IO error: $stats")
        assertTrue(stats.readThroughHits > 0, "Q16 never returned a request: $stats")
        assertTrue(stats.finalChecked > SEEDS / 4, "too few keys reached the final-file check: $stats")
    }

    @Test
    fun aCloseWaitsForItsAccountsWriteInFlightAndReleasesWhenItEnds() {
        // A pinned schedule of the blocking path: enqueue, close while in flight, more enqueues, end.
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val gate = CompletableDeferred<Boolean>()
        val queue = OwnerPersistQueue<Int, String>("t24-pinned", scope) { gate.await() }
        try {
            val a = accounts[0]
            val ref = refsOf(1)[0]
            queue.enqueue(PersistRequest(1, a, 1, "w1", ref))
            queue.enqueue(PersistRequest(1, a, 2, "w2", ref)) // pending behind w1
            var closed: Boolean? = null
            val closer = thread { closed = queue.close(a, timeoutMs = 15_000) }
            // Close reduced (the pending request is gone and the account is closed) before it waits.
            spinUntil(15_000) { queue.accountsWithWork() == setOf(a) && closerBlocked(closer) }
            queue.enqueue(PersistRequest(1, a, 3, "w3", ref)) // refused: closed
            assertEquals(setOf(a), queue.accountsWithWork(), "only w1 is still in flight")
            gate.complete(true)
            closer.join(15_000)
            assertEquals(true, closed)
            assertTrue(queue.accountsWithWork().isEmpty())
        } finally {
            gate.complete(true)
            scope.cancel()
        }
    }

    private fun closerBlocked(t: Thread) = t.state == Thread.State.WAITING || t.state == Thread.State.TIMED_WAITING || t.state == Thread.State.BLOCKED

    private data class Stats(
        var abaOpens: Int = 0,
        var openDrops: Int = 0,
        var enqueueDrops: Int = 0,
        var fencedDiscards: Int = 0,
        var abaFencedDiscards: Int = 0,
        var residualLandings: Int = 0,
        var abandoned: Int = 0,
        var lateRenames: Int = 0,
        var failed: Int = 0,
        var written: Int = 0,
        var readThroughHits: Int = 0,
        var finalChecked: Int = 0,
        var finalSkipped: Int = 0,
    )

    /** One write as the staged writer sees it: held in its encode, then in its rename. */
    private class Held(val writeId: Long, val request: PersistRequest<Int, String>) {
        val stage = CompletableDeferred<Boolean>()
        val rename = CompletableDeferred<Boolean>()
        @Volatile var discarded = false
    }

    private enum class Disposition { Written, Failed, DroppedStale, DroppedClosed, DiscardedFenced, Abandoned, LateRename, Replaced }

    /** The oracle's record of one enqueued request. */
    private class Rec(val request: PersistRequest<Int, String>, val order: Int, val accepted: Boolean) {
        var disposition: Disposition? = null
        var picked = false
        /** An Open of another ref on its key came after its acceptance (R2). */
        var openedOver = false
        /** It was already renaming at that Open: the residual, allowed to land once. */
        var renamingAtOpen = false
        var landings = 0
    }

    private fun runSchedule(seed: Int, stats: Stats) {
        val rnd = Random(seed)
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        val held = Collections.synchronizedMap(mutableMapOf<Long, Held>())
        /** Renames that landed, in order (the fake file system: the last of a key is its file). */
        val landed = Collections.synchronizedList(mutableListOf<Held>())
        val outputs = Collections.synchronizedList(mutableListOf<PersistOutput<Int, String>>())

        val queue = OwnerPersistQueue<Int, String>(
            "t24-$seed",
            scope,
            PersistWriter { request, writeId ->
                val h = Held(writeId, request).also { held[writeId] = it }
                if (!h.stage.await()) {
                    null // an injected IO error in the encode
                } else {
                    object : StagedWrite {
                        override suspend fun rename(): Boolean = h.rename.await().also { ok -> if (ok) landed += h }
                        override fun discard() {
                            h.discarded = true
                        }
                    }
                }
            },
            renameBoundMs = 1,
        )
        queue.onOutput = { outputs += it }

        fun bad(msg: String): Nothing = fail("seed $seed: $msg")

        // ---- the reducer, stepped in lock-step with the runner ----
        var model: PersistQueueState<Int, String> = PersistQueue.initial()
        val expected = mutableListOf<PersistOutput<Int, String>>()

        // ---- the oracle: the spec's definitions, kept independently of the reducer ----
        val recs = mutableMapOf<String, Rec>()
        val ownerO = mutableMapOf<Int, ProfileRef>()
        val ownerHistory = mutableMapOf<Int, MutableList<ProfileRef>>()
        val closedO = mutableSetOf<AccountKey>()
        val retainedO = mutableMapOf<Int, PersistRequest<Int, String>>()
        val pendingO = mutableMapOf<Int, PersistRequest<Int, String>>()
        val writes = mutableMapOf<Long, PersistRequest<Int, String>>()
        val renamed = mutableSetOf<Long>()
        val lateIds = mutableSetOf<Long>()
        val loadSeqOf = mutableMapOf<ProfileRef, Long>()
        var loadSeq = 0L
        var nextPayload = 0
        // Writes the schedule holds: in the encode, or in the rename.
        val stageHeld = linkedSetOf<Long>()
        val renameHeld = linkedSetOf<Long>()
        val closeThreads = mutableListOf<Pair<Thread, BooleanArray>>()
        var landedChecked = 0

        fun recOf(r: PersistRequest<Int, String>) = recs[r.payload] ?: bad("unknown request $r")

        fun observe(before: PersistQueueState<Int, String>, event: PersistEvent<Int, String>, out: List<PersistOutput<Int, String>>) {
            if (out.any { it is PersistOutput.InvalidEvent }) bad("InvalidEvent for $event: $out")
            when (event) {
                is PersistEvent.Enqueue -> {
                    val r = event.request
                    val accepted = r.account !in closedO && (ownerO[r.key] == null || ownerO[r.key] == r.owner)
                    val rec = Rec(r, recs.size, accepted).also { recs[r.payload] = it }
                    val drop = out.firstOrNull() as? PersistOutput.Dropped
                    if (accepted) {
                        if (drop?.request === r) bad("an accepted request was dropped: $r ($out)")
                        pendingO.put(r.key, r)?.let { recOf(it).disposition = Disposition.Replaced }
                        retainedO[r.key] = r
                    } else {
                        val want = if (r.account in closedO) PersistDropReason.Closed else PersistDropReason.Stale
                        if (drop?.request !== r || drop.reason != want) bad("Q1/Q2: $r should be Dropped($want), got $out")
                        rec.disposition = if (want == PersistDropReason.Closed) Disposition.DroppedClosed else Disposition.DroppedStale
                        if (want == PersistDropReason.Stale) stats.enqueueDrops++
                    }
                }
                is PersistEvent.Open -> {
                    val history = ownerHistory.getOrPut(event.key) { mutableListOf() }
                    if (history.size >= 2 && history[history.size - 2] == event.ref && history.last() != event.ref) stats.abaOpens++
                    for (rec in recs.values) {
                        val r = rec.request
                        if (r.key != event.key || !rec.accepted || r.owner == event.ref || rec.openedOver) continue
                        rec.openedOver = true
                        val inFlight = before.inFlight
                        val id = writes.entries.firstOrNull { it.value === r }?.key
                        rec.renamingAtOpen = (inFlight?.request === r && inFlight.phase == WritePhase.Renaming) || (id != null && id in lateIds)
                    }
                    retainedO[event.key]?.let { if (it.owner != event.ref) retainedO -= event.key }
                    if (ownerO[event.key] != event.ref) history += event.ref
                    ownerO[event.key] = event.ref
                }
                is PersistEvent.Close -> {
                    closedO += event.account
                    retainedO.entries.removeAll { it.value.account == event.account }
                }
                is PersistEvent.Reopen -> closedO -= event.account
                else -> Unit
            }
            for (o in out) when (o) {
                is PersistOutput.Dropped -> if (event !is PersistEvent.Enqueue) {
                    val rec = recOf(o.request)
                    if (pendingO[o.request.key] !== o.request) bad("dropped a request that was not pending: ${o.request}")
                    pendingO -= o.request.key
                    rec.disposition = if (o.reason == PersistDropReason.Closed) Disposition.DroppedClosed else Disposition.DroppedStale
                    if (o.reason == PersistDropReason.Stale) {
                        if (event !is PersistEvent.Open) bad("Q6 dropped at a pick (unreachable after Q2 and Q10): ${o.request}")
                        stats.openDrops++
                    }
                }
                is PersistOutput.Write -> {
                    val r = o.write.request
                    val rec = recOf(r)
                    if (!rec.accepted) bad("a request never accepted was picked: $r")
                    if (rec.openedOver) bad("R2: a request accepted before an Open of another ref was picked after it: $r")
                    if (r.account in closedO) bad("a closed account's request was picked: $r")
                    if (rec.picked) bad("picked twice: $r")
                    if (pendingO[r.key] !== r) bad("picked a request that was not the key's pending one: $r")
                    pendingO -= r.key
                    rec.picked = true
                    writes[o.write.writeId] = r
                    stageHeld += o.write.writeId
                }
                is PersistOutput.Rename -> {
                    val rec = recOf(writes.getValue(o.writeId))
                    if (rec.openedOver) bad("R2: a request accepted before an Open of another ref began its rename after it: ${rec.request}")
                    renamed += o.writeId
                }
                is PersistOutput.WriteFinished -> {
                    val r = writes.getValue(o.writeId)
                    recOf(r).disposition = if (o.ok) Disposition.Written else Disposition.Failed
                    if (o.ok) {
                        stats.written++
                        if (retainedO[r.key] === r) retainedO -= r.key
                    } else {
                        stats.failed++
                    }
                }
                is PersistOutput.Discard -> {
                    val rec = recOf(writes.getValue(o.writeId))
                    if (o.reason == DiscardReason.Fenced) {
                        if (!rec.openedOver) bad("a write fenced without an Open of another ref: ${rec.request}")
                        rec.disposition = Disposition.DiscardedFenced
                        stats.fencedDiscards++
                        if (ownerO[rec.request.key] == rec.request.owner) stats.abaFencedDiscards++
                    } else if (rec.disposition != Disposition.Abandoned) {
                        bad("an abandoned discard of a write never abandoned: ${rec.request}")
                    }
                }
                is PersistOutput.Abandoned -> {
                    recOf(writes.getValue(o.writeId)).disposition = Disposition.Abandoned
                    stats.abandoned++
                }
                is PersistOutput.RenamePastBound -> {
                    recOf(writes.getValue(o.writeId)).disposition = Disposition.LateRename
                    lateIds += o.writeId
                    stats.lateRenames++
                }
                else -> Unit
            }
        }

        fun step(event: PersistEvent<Int, String>): List<PersistOutput<Int, String>> {
            val before = model
            val result = PersistQueue.reduce(before, event)
            model = result.state
            expected += result.outputs
            observe(before, event, result.outputs)
            return result.outputs
        }

        /** The checks of every step, after the runner and the reducer both took it. */
        fun checkStep(what: String) {
            if (expected != synchronized(outputs) { outputs.toList() }) bad("the runner diverged from the model after $what")
            // Q16 against the oracle: the newest accepted request of the key since its own successful
            // write, an Open of another ref or a Close of its account; of that ref, its account open.
            for (key in keys) for (ref in refsOf(key)) {
                val read = PersistQueue.reduce(model, PersistEvent.ReadThrough(key, ref))
                if (read.state !== model) bad("ReadThrough changed state")
                val got = (read.outputs.single() as PersistOutput.ReadThroughResult<Int, String>).request
                val want = retainedO[key]?.takeIf { it.owner == ref && it.account !in closedO }
                if (got !== want) bad("ReadThrough($key, $ref) = $got, oracle $want (after $what)")
                if (got != null) stats.readThroughHits++
            }
            // The oracle's pending requests are the reducer's, by identity.
            if (pendingO.keys != model.pending.keys || pendingO.any { (k, r) -> model.pending[k] !== r }) bad("pending ${model.pending} != oracle $pendingO")
            // The runner staged exactly the writes the model picked; the schedule holds every live one.
            if (synchronized(held) { held.keys.toSet() } != writes.keys) bad("staged ${held.keys} != picked ${writes.keys}")
            val live = setOfNotNull(model.inFlight?.writeId) + model.abandoned + model.lateRename
            if (live != stageHeld + renameHeld) bad("live writes $live != held ${stageHeld + renameHeld}")
            // Every landed rename: once, of a write that began its rename, never opened over unless it was renaming at that Open.
            val newLandings = synchronized(landed) { landed.subList(landedChecked, landed.size).toList() }
            landedChecked += newLandings.size
            for (h in newLandings) {
                val rec = recOf(h.request)
                rec.landings++
                if (rec.landings > 1) bad("a rename landed twice: ${h.request}")
                if (h.writeId !in renamed) bad("a write landed without beginning its rename: ${h.request}")
                if (rec.openedOver && !rec.renamingAtOpen) bad("R2: a request opened over by another ref was renamed: ${h.request}")
                if (rec.openedOver) stats.residualLandings++
                if (rec.disposition == Disposition.Abandoned || rec.disposition == Disposition.DiscardedFenced) bad("a discarded write landed: ${h.request}")
            }
        }

        fun releaseStage(id: Long, ok: Boolean) {
            stageHeld -= id
            val out = if (ok) step(PersistEvent.RenameStart(id)) else step(PersistEvent.WriteEnd(id, false))
            if (PersistOutput.Rename(id) in out) renameHeld += id
            held.getValue(id).stage.complete(ok)
            if (out.any { it is PersistOutput.Discard } && !held.getValue(id).discarded) bad("a discard did not reach the writer: $id")
        }

        fun releaseRename(id: Long, ok: Boolean) {
            renameHeld -= id
            step(PersistEvent.WriteEnd(id, ok))
            held.getValue(id).rename.complete(ok)
        }

        repeat(STEPS) { n ->
            val roll = rnd.nextInt(100)
            val what: String
            when {
                roll < 28 -> {
                    val key = keys.random(rnd)
                    val current = ownerO[key]
                    val owner = if (current != null && rnd.nextInt(100) < 70) current else refsOf(key).random(rnd)
                    val request = PersistRequest(key, owner.account, loadSeqOf[owner] ?: 0L, "p${nextPayload++}", owner)
                    step(PersistEvent.Enqueue(request))
                    step(PersistEvent.Pick)
                    queue.enqueue(request)
                    what = "enqueue $request"
                }
                roll < 46 -> {
                    val id = stageHeld.randomOrNull(rnd) ?: return@repeat
                    val ok = rnd.nextInt(100) >= 12
                    releaseStage(id, ok)
                    what = "stage $id ok=$ok"
                }
                roll < 60 -> {
                    val id = renameHeld.randomOrNull(rnd) ?: return@repeat
                    val ok = rnd.nextInt(100) >= 12
                    releaseRename(id, ok)
                    what = "rename $id ok=$ok"
                }
                roll < 76 -> {
                    val key = keys.random(rnd)
                    val history = ownerHistory[key].orEmpty()
                    // A-B-A favoured: the ref before the current one comes back.
                    val ref = if (history.size >= 2 && rnd.nextInt(100) < 45) history[history.size - 2] else refsOf(key).random(rnd)
                    val seq = ++loadSeq // a seq per load, not per key
                    loadSeqOf[ref] = seq
                    step(PersistEvent.Open(key, seq, ref))
                    queue.open(key, seq, ref)
                    what = "open $key $ref seq=$seq"
                }
                roll < 84 -> {
                    val account = accounts.random(rnd)
                    step(PersistEvent.Reopen(account))
                    queue.reopen(account)
                    what = "reopen $account"
                }
                else -> {
                    val account = accounts.random(rnd)
                    val inFlight = model.inFlight
                    val waits = inFlight?.request?.account == account
                    val bounded = rnd.nextBoolean()
                    step(PersistEvent.Close(account))
                    if (!waits) {
                        if (!queue.close(account)) bad("a close with nothing of its account in flight returns at once")
                    } else if (!bounded) {
                        // Waited for: released by that write's end, a fenced discard or a later close's bound.
                        val result = BooleanArray(1)
                        val t = thread(name = "t24-close-$seed") { result[0] = queue.close(account, timeoutMs = 30_000) }
                        closeThreads += t to result
                        // The close reduced (and reported WaitFor) before it blocks: wait for that output.
                        spinUntil(15_000) { outputs.size >= expected.size }
                    } else {
                        // Both bounds, 1 ms each: the reducer takes the same CloseTimeout steps the runner does.
                        val id = inFlight!!.writeId
                        if (PersistOutput.WaitFor(id) in step(PersistEvent.CloseTimeout(account, id, CloseClock.BoundReached))) {
                            step(PersistEvent.CloseTimeout(account, id, CloseClock.RenameBoundReached))
                        }
                        val result = BooleanArray(1)
                        val t = thread(name = "t24-close-bounded-$seed") { result[0] = queue.close(account, timeoutMs = 1) }
                        t.join(15_000)
                        if (t.isAlive || !result[0]) bad("a bounded close did not return")
                    }
                    what = "close $account waits=$waits bounded=$bounded"
                }
            }
            checkStep("step $n: $what")
        }

        // ---- the drain: no new event until the queue is idle and every held write has ended ----
        while (stageHeld.isNotEmpty() || renameHeld.isNotEmpty()) {
            val id = stageHeld.firstOrNull()
            if (id != null) releaseStage(id, ok = true) else releaseRename(renameHeld.first(), ok = true)
            checkStep("drain")
        }
        closeThreads.forEach { (t, result) ->
            t.join(20_000)
            if (t.isAlive) bad("a close never returned")
            if (!result[0]) bad("a close timed out")
        }
        scope.cancel()
        checkStep("the end")
        if (model.inFlight != null || model.pending.isNotEmpty()) bad("the queue is not idle after the drain: $model")
        if (model.abandoned.isNotEmpty() || model.lateRename.isNotEmpty() || model.fenced.isNotEmpty()) bad("ids left after the drain: $model")

        // Every request has a disposition.
        recs.values.firstOrNull { it.disposition == null }?.let { bad("a request with no disposition: ${it.request} picked=${it.picked}") }

        // The final file. For a key whose current ref's account is open, whose newest accepted request
        // was written, whose writes all succeeded, and with no late rename landing after that ref's first
        // landing, the last rename carries the current ref's newest accepted request.
        val landings = synchronized(landed) { landed.toList() }
        for (key in keys) {
            val ref = ownerO[key] ?: continue
            if (ref.account in closedO) { stats.finalSkipped++; continue }
            val mine = recs.values.filter { it.request.key == key && it.accepted && it.request.owner == ref && !it.openedOver }
            val newest = mine.maxByOrNull { it.order }
            val mineWrites = writes.values.filter { r -> mine.any { it.request === r } }
            val firstMine = landings.indexOfFirst { h -> mine.any { it.request === h.request } }
            val lateAfter = firstMine >= 0 && landings.withIndex().any { (i, h) -> i > firstMine && h.request.key == key && h.writeId in lateIds }
            if (newest == null || newest.disposition != Disposition.Written || mineWrites.any { recOf(it).disposition != Disposition.Written } || lateAfter) {
                stats.finalSkipped++
                continue
            }
            val file = landings.lastOrNull { it.request.key == key }?.request
            assertSame(newest.request, file, "seed $seed: key $key's file is not ${ref}'s newest accepted request")
            stats.finalChecked++
        }
    }

    private companion object {
        const val SEEDS = 2_000
        const val STEPS = 90
    }
}
