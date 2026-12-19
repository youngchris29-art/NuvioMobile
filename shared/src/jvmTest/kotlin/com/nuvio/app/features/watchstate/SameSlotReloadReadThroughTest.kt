package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watched.StoredWatchedPayload
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watched.WatchedStorage
import com.nuvio.app.features.watched.watchedPayloadKey
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchprogress.PayloadQuarantine
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.StoredWatchProgressPayload
import com.nuvio.app.features.watchprogress.WatchProgressQuarantine
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.WatchedQuarantine
import com.nuvio.app.features.watchprogress.progressQuarantineStore
import com.nuvio.app.features.watchprogress.readStoredFile
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watchprogress.watchedQuarantineStore
import com.nuvio.app.features.watchstate.rules.OwedPullsState
import com.nuvio.app.features.watchstate.rules.PersistDropReason
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.PersistRequest
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * O1b D13 (W6f stage 2), IT1 to IT10: same-slot reloads read through the queue, over each REAL store
 * (WatchProgressRepository and WatchedRepository) under [OwnerFixture], the real load step and the
 * real queue runner. Each store's writer is held through the runner's test seam
 * ([OwnerPersistQueue.stagedForTest]) between its stage and RenameStart, or in its rename; the seam's
 * wrapper is the recording StagedWrite of IT3 (renames and discards counted). The JVM writers have no
 * temporary file, so IT3's file deletion is claimed only for the JVM (Not verified on tvOS).
 */
internal class WriteGate {
    enum class Mode { Pass, HoldBeforeRename, HoldInRename, FailRename }

    /** One write through the seam: its payload's rows, how it is held, and what the runner called on it. */
    class Held(val writeId: Long, val rows: Set<String>, val mode: Mode) {
        val go = CompletableDeferred<Unit>()
        val renames = AtomicInteger()
        val discards = AtomicInteger()
        fun release() {
            go.complete(Unit)
        }
    }

    /** Read when a write enters the seam (after its encode). */
    @Volatile
    var mode: Mode = Mode.Pass
    val writes = CopyOnWriteArrayList<Held>()

    /** Writes whose real rename succeeded, in order. */
    val renamed = CopyOnWriteArrayList<Held>()
    val ends = ConcurrentHashMap<Long, Boolean>()
    val dropped = CopyOnWriteArrayList<Pair<Set<String>, PersistDropReason>>()
    private val arrivals = LinkedBlockingQueue<Held>()

    fun <P> attach(queue: OwnerPersistQueue<Int, P>, rowsOf: (P) -> Set<String>) {
        queue.onOutput = { output ->
            when (output) {
                is PersistOutput.WriteFinished -> ends.put(output.writeId, output.ok)
                is PersistOutput.Dropped -> dropped.add(rowsOf(output.request.payload) to output.reason)
                else -> Unit
            }
        }
        queue.stagedForTest = { write, staged ->
            val held = Held(write.writeId, rowsOf(write.request.payload), mode)
            writes += held
            if (held.mode != Mode.Pass) arrivals.put(held)
            if (held.mode == Mode.HoldBeforeRename) held.go.await()
            object : StagedWrite {
                override suspend fun rename(): Boolean {
                    held.renames.incrementAndGet()
                    if (held.mode == Mode.HoldInRename) held.go.await()
                    if (held.mode == Mode.FailRename) return false
                    return staged.rename().also { ok -> if (ok) renamed += held }
                }

                override fun discard() {
                    held.discards.incrementAndGet()
                    staged.discard()
                }
            }
        }
    }

    fun <P> detach(queue: OwnerPersistQueue<Int, P>) {
        releaseAll()
        queue.onOutput = {}
        queue.stagedForTest = null
    }

    fun releaseAll() = writes.forEach { it.release() }

    /** The next write the gate holds (or fails). */
    fun arrival(): Held = arrivals.poll(AWAIT_MS, TimeUnit.MILLISECONDS) ?: fail("no write reached the gate in $AWAIT_MS ms")

    /** Its WriteEnd's `ok`. */
    fun awaitEnd(held: Held): Boolean {
        awaitTrue("write ${held.writeId} ${held.rows} ended") { ends.containsKey(held.writeId) }
        return ends.getValue(held.writeId)
    }

    companion object {
        const val AWAIT_MS = 10_000L
    }
}

internal fun awaitTrue(what: String, timeoutMs: Long = WriteGate.AWAIT_MS, condition: () -> Boolean) {
    val until = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > until) fail("timed out after $timeoutMs ms waiting until $what")
        Thread.sleep(5)
    }
}

/**
 * Test hygiene G8 (2026-12-18), jvmTest only: WatchedRepository's current account scope's job, whose
 * children are its sends, the acknowledging write after a push and D7's retries. The field is private
 * and there is no production accessor, so it is read reflectively (no production seam).
 */
internal fun watchedAccountScopeJob(): Job =
    WatchedRepository::class.java.getDeclaredField("accountScopeJob").apply { isAccessible = true }.get(WatchedRepository) as Job

/** The extra-keys observer (long-lived, on the same scope), which [joinWatchedLaunches] leaves out. */
internal fun watchedObserverJob(): Job? =
    WatchedRepository::class.java.getDeclaredField("extraKeysObserverJob").apply { isAccessible = true }.get(WatchedRepository) as Job?

/**
 * Test hygiene G8: the positive completion signal for "nothing was sent" checks. Runs [block], then
 * joins every job it started on WR's account scope (the scope before [block] and, when [block] rotated
 * it, the scope after), the observer excepted. A send is launched after its section's outermost
 * unlock, so it is a child by the time [block] returns; a child that already ended did its work, which
 * the caller's counters show. Fails, naming [what], when one is still running after [timeoutMs].
 * Returns how many it joined.
 */
internal fun <T> joinWatchedLaunches(what: String, timeoutMs: Long = 5_000, block: () -> T): Pair<T, Int> {
    val scopeBefore = watchedAccountScopeJob()
    val before = scopeBefore.children.toSet()
    val value = block()
    val scopeAfter = watchedAccountScopeJob()
    val observer = watchedObserverJob()
    val launched = (scopeBefore.children + if (scopeAfter === scopeBefore) emptySequence() else scopeAfter.children)
        .filter { it !in before && it !== observer }
        .toList()
    val stuck = runBlocking { launched.filter { job -> withTimeoutOrNull(timeoutMs) { job.join() } == null } }
    if (stuck.isNotEmpty()) fail("$what: ${stuck.size} job(s) it launched on WatchedRepository's account scope still running after $timeoutMs ms")
    return value to launched.size
}

/**
 * Test hygiene round 2 (2026-12-18), jvmTest only: WatchStateOwner's own scope's job (the driver, the
 * owed-pull jobs, the reload launches) and the driver's job, read reflectively like
 * [watchedAccountScopeJob] (both fields are private; no production seam).
 */
private fun ownerScopeJob(): Job =
    (WatchStateOwner::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(WatchStateOwner) as CoroutineScope).coroutineContext[Job]!!

private fun ownerDriverJob(): Job? =
    WatchStateOwner::class.java.getDeclaredField("driverJob").apply { isAccessible = true }.get(WatchStateOwner) as Job?

/**
 * 4.22 (O1b): suspends until WatchStateOwner's scope has no job left but the driver. A test's D7 retry
 * wait that returns at once calls it, so the failing job has ended before its retry fires, as the
 * real 60 s and 5 min waits guarantee (a retry that fires while a job of its key runs joins that job).
 */
internal suspend fun ownerJobsEnded(timeoutMs: Long = 5_000) = kotlinx.coroutines.withTimeout(timeoutMs) {
    while (ownerScopeJob().children.any { !it.isCompleted && it !== ownerDriverJob() }) kotlinx.coroutines.delay(2)
}

/**
 * Round 2: the positive completion signal for "a job end scheduled nothing more". Joins every child of
 * the jobs [scopes] return (read again on each pass, so a job launched by a job that was being joined,
 * such as a pull a job end issues or a retry a failed retry schedules, is joined too) until none is left
 * but the long-lived ones [except] returns. Fails, naming [what], when one is still running after
 * [timeoutMs] in all.
 */
private fun awaitScopesQuiet(what: String, timeoutMs: Long, scopes: () -> List<Job>, except: () -> Set<Job?>) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        val skip = except()
        val running = scopes().flatMap { it.children.toList() }.filter { !it.isCompleted && it !in skip }
        if (running.isEmpty()) return
        val left = deadline - System.currentTimeMillis()
        if (left <= 0) fail("$what: ${running.size} job(s) still running after $timeoutMs ms")
        runBlocking { running.forEach { job -> withTimeoutOrNull(left) { job.join() } } }
    }
}

/** Round 2: WatchStateOwner's scope has no job left but the driver (the owed pulls and what their ends issued have ended). */
internal fun awaitOwnerJobsQuiet(what: String, timeoutMs: Long = 5_000) =
    awaitScopesQuiet(what, timeoutMs, scopes = { listOf(ownerScopeJob()) }, except = { setOf(ownerDriverJob()) })

/** Round 2: WatchedRepository's account scope has no job left but the observer (the sends and D7's retries have ended). */
internal fun awaitWatchedScopeQuiet(what: String, timeoutMs: Long = 5_000) =
    awaitScopesQuiet(what, timeoutMs, scopes = { listOf(watchedAccountScopeJob()) }, except = { setOf(watchedObserverJob()) })

/**
 * Code review round 2 (2c-3): both scopes quiet in one pass. An owner job's failure launches its D7
 * retry on WatchedRepository's account scope before the job ends, and the retry's pull runs on the
 * owner's scope, so each scope is read again on every pass until one finds neither has a job left.
 */
internal fun awaitOwnerAndWatchedQuiet(what: String, timeoutMs: Long = 5_000) =
    awaitScopesQuiet(
        what, timeoutMs,
        scopes = { listOf(ownerScopeJob(), watchedAccountScopeJob()) },
        except = { setOf(ownerDriverJob(), watchedObserverJob()) },
    )

/**
 * Code review round 2 (2c-1): the token of the watched store's running job in the owner's pull state,
 * read reflectively under the commit lock (the field is private; no production seam). A launch in place
 * of a join puts a new token in the slot in the same hold that decides it, so a token unchanged across a
 * request means the request joined, whether or not either job has run yet. Watched only: the owner's
 * scope also runs the progress store's pulls (`runOwedPullIfNeeded` requests both), which a count of
 * its jobs cannot tell apart.
 */
internal fun watchedJobToken(): Long? = IdentityLocks.withCommit {
    (WatchStateOwner::class.java.getDeclaredField("pulls").apply { isAccessible = true }.get(WatchStateOwner) as OwedPullsState).watched.job?.token
}

abstract class SameSlotReloadReadThroughTest {
    private class QuietAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    // ---- the store under test

    internal abstract val name: String
    internal abstract val queue: OwnerPersistQueue<Int, *>
    internal abstract val quarantine: PayloadQuarantine
    internal abstract val quarantineIndexKey: String
    internal abstract fun attach(gate: WriteGate)
    internal abstract fun detach(gate: WriteGate)

    /** OwnerFixture.enter over [rows], slot 1 active, with this store's slot-1 file holding `seed` stamped by the row's ref. */
    internal abstract fun enter(rows: List<NuvioProfile>): ProfileRef
    internal abstract fun seedFile(slot: Int, ids: List<String>, stamp: StoredOwnerStamp?)
    internal abstract fun rawFile(slot: Int): String?
    internal abstract fun fileIds(slot: Int): Set<String>?
    internal abstract fun fileStamp(slot: Int): StoredOwnerStamp?
    internal abstract fun loadKey(key: String): String?
    internal abstract fun removeKey(key: String)

    /** One owner section of the loaded profile of [ref]'s slot that adds row [id] and queues the whole file (no send). */
    internal abstract fun commit(ref: ProfileRef, id: String)

    /** IT6: a change of slot 2's loaded profile [ref], queued on this store's queue. */
    internal open fun commitOnSlot2(ref: ProfileRef, id: String) = commit(ref, id)
    internal abstract fun viewIds(): Set<String>
    internal abstract fun retainedIds(ref: ProfileRef): Set<String>?

    // ---- fixture

    private val gate = WriteGate()
    private lateinit var originalAdapter: WatchedSyncAdapter
    private var transition = 1L

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("SameSlotReloadReadThroughTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietAdapter()
        WatchedRepository.clearLocalState()
        cleanStorage()
    }

    @AfterTest
    fun tearDown() {
        try {
            detach(gate)
            WatchStateOwner.beforeInstallForTest = {}
            WatchStateOwner.betweenReadThroughAndReadSlotForTest = null
            WatchProgressQuarantine.faultForTest = { false }
            WatchedQuarantine.faultForTest = { false }
            // G4: unconditional (exit skips the owner's clear when barrier mode is already off).
            OwnerFixture.exit(slot = 1)
        } finally {
            try {
                WatchedRepository.syncAdapter = originalAdapter
                WatchedRepository.clearLocalState()
                cleanStorage()
            } finally {
                PersistedSignInKeys.blank("SameSlotReloadReadThroughTest")
            }
        }
    }

    /** Both stores' live files of slots 1 and 2, their quarantine indexes and every copy they list. */
    private fun cleanStorage() {
        for (store in listOf(progressQuarantineStore, watchedQuarantineStore)) {
            store.load(store.indexKey)?.let { raw -> runCatching { Json.parseToJsonElement(raw).jsonObject.keys.forEach(store.remove) } }
            store.remove(store.indexKey)
            for (slot in 1..2) store.remove(store.liveKey(slot))
        }
    }

    private fun enterA(rows: List<NuvioProfile> = listOf(OwnerFixture.row(1))): ProfileRef {
        val ref = enter(rows)
        attach(gate)
        return ref
    }

    private fun reload(slot: Int = 1, open: BarrierState? = null) {
        transition += 1
        if (open == null) OwnerFixture.loadInApply(slot, transitionId = transition) else OwnerFixture.loadInApply(slot, transition, open)
    }

    private fun loadedRef(): ProfileRef = assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest()).ref

    private fun awaitIdle(what: String) = awaitTrue("the $name queue is idle ($what)") { queue.accountsWithWork().isEmpty() }

    private fun activate(slot: Int, rows: List<NuvioProfile> = OwnerFixture.profiles.profiles) {
        IdentityRuntime.activeSlot = { slot }
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows.first { it.profileIndex == slot })
    }

    private fun quarantineCopies(): List<String> {
        val raw = loadKey(quarantineIndexKey) ?: return emptyList()
        return Json.parseToJsonElement(raw).jsonObject.keys.mapNotNull(::loadKey)
    }

    // ================================================================================ IT1

    @Test
    fun it1_aSameRefReloadWithTheWriteInFlightHasTheChange() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(ref, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass

        reload()
        assertEquals(ref, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "the new memory and view have C")

        c.release()
        assertTrue(gate.awaitEnd(c))
        assertEquals(setOf("seed", "c"), fileIds(1), "release: the file has C")
        commit(ref, "d")
        awaitIdle("D")
        assertEquals(setOf("seed", "c", "d"), fileIds(1), "a new change D: the file has C and D")
    }

    // ================================================================================ IT2

    /** W held before its rename, C queued behind it, a same-ref reload: the new memory has C. */
    private fun pendingBehindHeldWrite(ref: ProfileRef): WriteGate.Held {
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(ref, "w")
        val w = gate.arrival()
        commit(ref, "c")
        reload()
        assertEquals(ref, loadedRef())
        assertEquals(setOf("seed", "w", "c"), viewIds(), "the new memory has the pending C")
        return w
    }

    @Test
    fun it2_aSameRefReloadWithTheChangePendingHasItAndTheFileGetsIt() {
        val ref = enterA()
        val w = pendingBehindHeldWrite(ref)
        gate.mode = WriteGate.Mode.Pass
        w.release()
        awaitIdle("W then C")
        assertEquals(setOf("seed", "w", "c"), fileIds(1), "release with no new change: the file has C")
        assertTrue(gate.dropped.isEmpty(), "a same-ref request was dropped: ${gate.dropped}")
    }

    @Test
    fun it2_part1_dCommittedWhileCIsPendingReplacesCAndCarriesIt() {
        val ref = enterA()
        val w = pendingBehindHeldWrite(ref)
        commit(ref, "d")
        gate.mode = WriteGate.Mode.Pass
        w.release()
        awaitIdle("W then D")
        assertEquals(listOf(setOf("seed", "w"), setOf("seed", "w", "c", "d")), gate.writes.map { it.rows }, "only D is written after W (Q2a replaced C)")
        assertEquals(setOf("seed", "w", "c", "d"), gate.renamed.last().rows, "the last rename is D's payload, with C in it")
        assertEquals(setOf("seed", "w", "c", "d"), fileIds(1))
    }

    @Test
    fun it2_part2_dCommittedWhileCIsInFlightIsWrittenAfterC() {
        val ref = enterA()
        val w = pendingBehindHeldWrite(ref)
        w.release()
        val c = gate.arrival()
        assertEquals(setOf("seed", "w", "c"), c.rows)
        commit(ref, "d")
        gate.mode = WriteGate.Mode.Pass
        c.release()
        awaitIdle("C then D")
        assertEquals(listOf(setOf("seed", "w"), setOf("seed", "w", "c"), setOf("seed", "w", "c", "d")), gate.renamed.map { it.rows }, "W, C, then D")
        assertEquals(setOf("seed", "w", "c", "d"), fileIds(1), "the last rename is D's payload, with C in it")
    }

    // ================================================================================ IT3

    @Test
    fun it3_anotherRefsLoadDropsThePendingChangeAndDiscardsTheHeldWrite() {
        val refA = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refA, "c1")
        val c1 = gate.arrival()
        gate.mode = WriteGate.Mode.Pass
        commit(refA, "c2")

        // The list publishes slot 1 with a new id B; B's load quarantines the A-stamped file and installs.
        val rowB = OwnerFixture.row(1, "srv-d13-B")
        activate(1, listOf(rowB))
        reload()
        val refB = loadedRef()
        assertNotEquals(refA, refB)
        assertEquals(listOf(setOf("seed", "c1", "c2") to PersistDropReason.Stale), gate.dropped, "C2 is dropped at B's Open")
        assertTrue(viewIds().none { it in setOf("seed", "c1", "c2") }, "B's memory has no A rows: ${viewIds()}")

        c1.release()
        awaitTrue("C1 is settled") { c1.discards.get() + c1.renames.get() > 0 }
        awaitIdle("C1 settled")
        assertNotEquals(refA.toStoredStamp(), fileStamp(1), "no live A-stamped file")
        assertEquals(1, c1.discards.get(), "discard() once")
        assertEquals(0, c1.renames.get(), "rename() never")
        assertNull(gate.ends[c1.writeId], "no WriteEnd for the fenced write")
        assertTrue(viewIds().none { it in setOf("seed", "c1", "c2") }, "B's memory has no A rows after the release")
    }

    // ================================================================================ IT3b

    @Test
    fun it3b_inFlight_aReservationThatRetriesKeepsTheOutgoingWrite() {
        val refA = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refA, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass
        val rowsA = OwnerFixture.profiles.profiles

        activate(1, listOf(OwnerFixture.row(1, "srv-d13-B")))
        WatchStateOwner.beforeInstallForTest = {
            // B is between its read and its Retry: C's write reaches RenameStart now.
            c.release()
            awaitTrue("C ends or is discarded") { gate.ends.containsKey(c.writeId) || c.discards.get() > 0 }
            // The row changes back before the install.
            activate(1, rowsA)
        }
        reload()
        WatchStateOwner.beforeInstallForTest = {}
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest(), "the reservation retried")

        reload()
        assertEquals(refA, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "A's memory has C")
        awaitIdle("C")
        assertEquals(0, c.discards.get(), "C was discarded while B's reservation read")
        assertEquals(setOf("seed", "c"), fileIds(1), "after release, the file has C")
    }

    @Test
    fun it3b_pending_aReservationThatRetriesKeepsTheOutgoingPendingChange() {
        val refA = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refA, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass
        commit(refA, "d")
        val rowsA = OwnerFixture.profiles.profiles

        activate(1, listOf(OwnerFixture.row(1, "srv-d13-B")))
        WatchStateOwner.beforeInstallForTest = {
            // B is between its read and its Retry: C ends and a Pick takes the pending D.
            c.release()
            awaitTrue("C and D are settled") { queue.accountsWithWork().isEmpty() }
            activate(1, rowsA)
        }
        reload()
        WatchStateOwner.beforeInstallForTest = {}
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest(), "the reservation retried")

        reload()
        assertEquals(refA, loadedRef())
        assertEquals(setOf("seed", "c", "d"), viewIds(), "A's memory has C and D")
        awaitIdle("C and D")
        assertTrue(gate.dropped.isEmpty(), "D was dropped while B's reservation read: ${gate.dropped}")
        assertEquals(setOf("seed", "c", "d"), fileIds(1), "after release, the file has C and D")
    }

    // ================================================================================ IT4

    @Test
    fun it4_switchAwayAndBackWithTheWriteHeldHasTheChange() {
        val rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
        val refS = enterA(rows)
        val refT = checkNotNull(ProfileRef.of(OwnerFixture.account, rows[1]))
        seedFile(2, listOf("t-seed"), refT.toStoredStamp())
        val fileT = rawFile(2)
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refS, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass

        activate(2)
        reload(2)
        assertEquals(refT, loadedRef())
        activate(1)
        reload(1)
        assertEquals(refS, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "S's memory has C")

        c.release()
        assertTrue(gate.awaitEnd(c))
        assertEquals(setOf("seed", "c"), fileIds(1), "S's file has C")
        assertEquals(fileT, rawFile(2), "T's file is untouched")
    }

    // ================================================================================ IT5

    @Test
    fun it5_aFailedWriteIsReadThroughOnASameRefReload() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.FailRename
        commit(ref, "c")
        val c = gate.arrival()
        assertEquals(false, gate.awaitEnd(c), "C's write fails")
        gate.mode = WriteGate.Mode.Pass
        assertEquals(setOf("seed"), fileIds(1))

        reload()
        assertEquals(setOf("seed", "c"), viewIds(), "the memory has C (retained)")
        commit(ref, "d")
        awaitIdle("D")
        assertEquals(setOf("seed", "c", "d"), fileIds(1), "a new change D: the file has C and D")
    }

    /**
     * B1 (code round 1): a failed write stays retained after it leaves the queue. With the owner
     * Unloaded (the active slot no longer listed), the wipe still closes its account, so the retained
     * copy is dropped and a later same-ref load reads the erased file, not the write the wipe erased.
     */
    @Test
    fun b1_aWipeWithTheOwnerUnloadedDropsARetainedFailedWrite() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.FailRename
        commit(ref, "c")
        assertEquals(false, gate.awaitEnd(gate.arrival()), "C's write fails")
        gate.mode = WriteGate.Mode.Pass
        assertEquals(setOf("seed", "c"), retainedIds(ref), "C is retained after its failed write")
        val listed = OwnerFixture.profiles
        OwnerFixture.profiles = listed.copy(profiles = listed.profiles.filter { it.profileIndex != 1 })
        reload()
        assertIs<LoadState.Unloaded>(WatchStateOwner.loadStateForTest(), "slot 1 is no longer listed")
        WatchStateOwner.clear()
        seedFile(1, emptyList(), null) // the wipe's file erase
        OwnerFixture.profiles = listed
        reload()
        assertEquals(ref, loadedRef(), "the same profile loaded again")
        assertNull(retainedIds(ref), "the wipe left C retained")
        assertFalse("c" in viewIds(), "a same-ref load after the wipe read the erased write through")
    }

    // ================================================================================ IT6

    @Test
    fun it6_aFencedDiscardLaunchesTheNextWriteAndCloseCompletesInItsBound() {
        val rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
        val refA = enterA(rows)
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refA, "c1")
        val c1 = gate.arrival()
        gate.mode = WriteGate.Mode.Pass

        // Slot 2's change queues behind C1 (another key).
        activate(2)
        reload(2)
        val refT = loadedRef()
        commitOnSlot2(refT, "t1")
        assertEquals(setOf(OwnerFixture.account), queue.accountsWithWork())

        // Another ref's load of slot 1 fences C1.
        activate(1, listOf(OwnerFixture.row(1, "srv-d13-B"), rows[1]))
        reload(1)
        assertNotEquals(refA, loadedRef())

        c1.release()
        awaitTrue("slot 2's write lands after the fenced discard") { fileIds(2) == setOf("t1") }
        assertEquals(1, c1.discards.get())
        assertEquals(0, c1.renames.get())
        awaitIdle("slot 2's write")
        val start = System.currentTimeMillis()
        assertTrue(queue.close(OwnerFixture.account), "close returns")
        val elapsed = System.currentTimeMillis() - start
        assertTrue(elapsed < PersistQueueControl.CLOSE_TIMEOUT_MS, "close took $elapsed ms")
    }

    // ================================================================================ IT7

    /** C's write failed (retained); then a live file of another ref of slot 1 is placed in the slot. */
    private fun retainedOverForeignFile(ref: ProfileRef): String {
        gate.mode = WriteGate.Mode.FailRename
        commit(ref, "c")
        assertEquals(false, gate.awaitEnd(gate.arrival()))
        gate.mode = WriteGate.Mode.Pass
        val foreign = ref.copy(incarnation = Incarnation.Server("srv-d13-foreign"))
        seedFile(1, listOf("foreign"), foreign.toStoredStamp())
        return checkNotNull(rawFile(1))
    }

    @Test
    fun it7_aForeignFileIsQuarantinedAndTheMemoryIsTheRetainedPayload() {
        val ref = enterA()
        val foreign = retainedOverForeignFile(ref)
        val copiesBefore = quarantineCopies()

        reload()
        assertEquals(ref, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "the memory is the payload")
        assertEquals(copiesBefore + foreign, quarantineCopies(), "the foreign file was copied and confirmed")
        assertNull(rawFile(1), "then removed")
    }

    @Test
    fun it7_variant_theCopyFailsTheSlotHoldsAndThePayloadStaysRetained() {
        val ref = enterA()
        val foreign = retainedOverForeignFile(ref)
        quarantine.faultForTest = { step -> step == "copy" }

        reload()
        val held = assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest(), "nothing is installed")
        assertEquals(HoldCause.QuarantineLeftLive, held.cause)
        assertEquals(foreign, rawFile(1), "the foreign file stays live")
        assertEquals(setOf("seed", "c"), retainedIds(ref), "the payload is still retained for the next load")

        quarantine.faultForTest = { false }
        reload()
        assertEquals(ref, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "the next load reads it through")
        assertNull(rawFile(1))
    }

    // ================================================================================ IT7b

    @Test
    fun it7b_noFileAndARetainedPayloadLoadsThePayload() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(ref, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass
        seedFile(1, emptyList(), null)
        assertNull(rawFile(1))

        reload()
        assertEquals(ref, loadedRef())
        assertEquals(setOf("seed", "c"), viewIds(), "LoadEmpty: the memory is the payload")
        c.release()
        assertTrue(gate.awaitEnd(c))
        assertEquals(setOf("seed", "c"), fileIds(1), "once C's write lands, the file has C")
    }

    // ================================================================================ IT8

    @Test
    fun it8_aWriteThatFinishesBetweenTheQueueReadAndTheFileReadIsInTheMemory() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.HoldInRename
        commit(ref, "c")
        val c = gate.arrival()
        awaitTrue("C is in its rename") { c.renames.get() == 1 }
        gate.mode = WriteGate.Mode.Pass
        var releasedAtHook = false
        WatchStateOwner.betweenReadThroughAndReadSlotForTest = { store ->
            if (store == name) {
                c.release()
                gate.awaitEnd(c)
                releasedAtHook = true
            }
        }

        reload()
        WatchStateOwner.betweenReadThroughAndReadSlotForTest = null
        assertTrue(releasedAtHook)
        assertNull(retainedIds(ref), "Q8 cleared retained")
        assertEquals(setOf("seed", "c"), viewIds(), "the memory has C")
        assertEquals(setOf("seed", "c"), fileIds(1), "the file has C")
    }

    // ================================================================================ IT9

    @Test
    fun it9_twoChangesUnderOneLoadTheSecondFailedIsReadThrough() {
        val ref = enterA()
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(ref, "c")
        val c = gate.arrival()
        commit(ref, "d")
        gate.mode = WriteGate.Mode.FailRename
        c.release()
        assertTrue(gate.awaitEnd(c), "C succeeds")
        val d = gate.arrival()
        assertEquals(setOf("seed", "c", "d"), d.rows)
        assertEquals(false, gate.awaitEnd(d), "D's write fails")
        gate.mode = WriteGate.Mode.Pass

        reload()
        assertEquals(setOf("seed", "c", "d"), viewIds(), "the memory has D (and C)")
    }

    // ================================================================================ IT10

    @Test
    fun it10_aBaOnOneSlotBringsNothingOfTheFirstLoadBack() {
        val refA = enterA()
        val profilesA = OwnerFixture.profiles
        gate.mode = WriteGate.Mode.HoldBeforeRename
        commit(refA, "c")
        val c = gate.arrival()
        gate.mode = WriteGate.Mode.Pass
        commit(refA, "d")

        // Another account's profile B loads slot 1 (a switch between signed-in accounts, no sign-out).
        val accountB = AccountKey.Account("user-fixture-d13-b")
        val rowB = NuvioProfile(id = "srv-d13-other-account", profileIndex = 1, name = "B1")
        OwnerFixture.profiles = ProfileState(profiles = listOf(rowB), activeProfile = rowB, isLoaded = true, hasEverSelectedProfile = true, listToken = AccountToken(accountB, 1))
        val openB = BarrierState.initial(1).copy(scope = IdentityScope(accountB, 1), latestAccount = accountB, epoch = IdentityEpoch(1))
        reload(1, openB)
        assertEquals(accountB, loadedRef().account)
        assertEquals(listOf(setOf("seed", "c", "d") to PersistDropReason.Stale), gate.dropped, "D was dropped at B's Open")
        assertTrue(viewIds().none { it in setOf("seed", "c", "d") }, "B's memory has no A rows: ${viewIds()}")

        // A loads slot 1 again, the gate still held.
        OwnerFixture.profiles = profilesA
        reload(1)
        assertEquals(refA, loadedRef())
        assertTrue(viewIds().none { it == "c" || it == "d" }, "A's memory is its file's, without C or D (the residual): ${viewIds()}")

        c.release()
        awaitTrue("C is discarded") { c.discards.get() == 1 }
        awaitIdle("C's discard")
        assertEquals(0, c.renames.get(), "C is never renamed under A's new load")
        assertNull(gate.ends[c.writeId])
        assertTrue(fileIds(1).orEmpty().none { it in setOf("seed", "c", "d") }, "no live file carries A's rows")
    }

    // ================================================================================ OW6 at the enqueue sites

    @Test
    fun theEnqueueSitesStampCheckThrowsUnderStrictLockOrderAndPassesItsOwnersStamp() {
        val ref = ProfileRef(OwnerFixture.account, 1, Incarnation.Server("srv-d13-stamp"))
        val strict = IdentityLocks.strictLockOrder
        try {
            IdentityLocks.strictLockOrder = true
            OwnerGuard.checkStamp("test", ref.toStoredStamp(), ref)
            assertFailsWith<IllegalStateException> { OwnerGuard.checkStamp("test", ref.toStoredStamp().copy(incarnation = "server:other"), ref) }
            assertFailsWith<IllegalStateException> { OwnerGuard.checkStamp("test", null, ref) }
            IdentityLocks.strictLockOrder = false
            OwnerGuard.checkStamp("test", null, ref) // Release: logged only
        } finally {
            IdentityLocks.strictLockOrder = strict
        }
    }
}

/** D13 over WatchProgressRepository's real store. */
class SameSlotReloadReadThroughProgressTest : SameSlotReloadReadThroughTest() {
    override val name = "progress"
    override val queue get() = WatchProgressRepository.ownedPersistQueue
    override val quarantine get() = WatchProgressQuarantine
    override val quarantineIndexKey get() = progressQuarantineStore.indexKey
    private fun rows(payload: StoredWatchProgressPayload) = payload.entries.mapTo(mutableSetOf()) { it.videoId }
    override fun attach(gate: WriteGate) = gate.attach(WatchProgressRepository.ownedPersistQueue, ::rows)
    override fun detach(gate: WriteGate) = gate.detach(WatchProgressRepository.ownedPersistQueue)

    override fun enter(rows: List<NuvioProfile>): ProfileRef = OwnerFixture.enter(slot = 1, entries = listOf(sweepEntry("seed")), rows = rows)

    override fun seedFile(slot: Int, ids: List<String>, stamp: StoredOwnerStamp?) = OwnerFixture.writeFile(slot, ids.map { sweepEntry(it) }, stamp)
    override fun rawFile(slot: Int): String? = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
    override fun fileIds(slot: Int): Set<String>? = readStoredFile(slot)?.let(::rows)
    override fun fileStamp(slot: Int): StoredOwnerStamp? = readStoredFile(slot)?.owner
    override fun loadKey(key: String): String? = WatchProgressStorage.loadKey(key)
    override fun removeKey(key: String) = WatchProgressStorage.removeKey(key)

    override fun commit(ref: ProfileRef, id: String) =
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(id, profileId = ref.slot), sweepSnapshot(60_000L), syncRemote = false)

    /**
     * WPR's save also checks `ProfileRepository.activeProfileId`, which the fixture does not move
     * ("cross-profile save dropped" for slot 2), so slot 2's request is the one its section would
     * queue, enqueued directly: the whole file of T's memory, stamped with T's ref.
     */
    override fun commitOnSlot2(ref: ProfileRef, id: String) {
        val seq = checkNotNull(WatchStateOwner.loadedSeq())
        val entries = WatchStateOwner.view.value.progress.entries + sweepEntry(id)
        queue.enqueue(PersistRequest(ref.slot, ref.account, seq, StoredWatchProgressPayload(entries = entries, owner = ref.toStoredStamp()), owner = ref))
    }

    override fun viewIds(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.videoId }
    override fun retainedIds(ref: ProfileRef): Set<String>? = (queue.readThrough(ref.slot, ref) as? StoredWatchProgressPayload)?.let(::rows)
}

/** D13 over WatchedRepository's real store. */
class SameSlotReloadReadThroughWatchedTest : SameSlotReloadReadThroughTest() {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    override val name = "watched"
    override val queue get() = WatchedRepository.ownedWatchedQueue
    override val quarantine get() = WatchedQuarantine
    override val quarantineIndexKey get() = watchedQuarantineStore.indexKey
    private fun rows(payload: StoredWatchedPayload) = payload.items.mapTo(mutableSetOf()) { it.id }
    override fun attach(gate: WriteGate) = gate.attach(WatchedRepository.ownedWatchedQueue, ::rows)
    override fun detach(gate: WriteGate) = gate.detach(WatchedRepository.ownedWatchedQueue)

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    override fun enter(rows: List<NuvioProfile>): ProfileRef {
        val ref = checkNotNull(ProfileRef.of(OwnerFixture.account, rows.first { it.profileIndex == 1 }))
        seedFile(1, listOf("seed"), ref.toStoredStamp())
        return OwnerFixture.enter(slot = 1, rows = rows)
    }

    override fun seedFile(slot: Int, ids: List<String>, stamp: StoredOwnerStamp?) {
        WatchedStorage.removeKey(watchedPayloadKey(slot))
        if (ids.isEmpty() && stamp == null) return
        WatchedStorage.saveKey(watchedPayloadKey(slot), json.encodeToString(StoredWatchedPayload(items = ids.map(::item), owner = stamp)))
    }

    private fun payload(slot: Int): StoredWatchedPayload? =
        WatchedStorage.loadKey(watchedPayloadKey(slot))?.takeIf { it.isNotBlank() }?.let { json.decodeFromString<StoredWatchedPayload>(it) }

    override fun rawFile(slot: Int): String? = WatchedStorage.loadKey(watchedPayloadKey(slot))
    override fun fileIds(slot: Int): Set<String>? = payload(slot)?.let(::rows)
    override fun fileStamp(slot: Int): StoredOwnerStamp? = payload(slot)?.owner
    override fun loadKey(key: String): String? = WatchedStorage.loadKey(key)
    override fun removeKey(key: String) = WatchedStorage.removeKey(key)

    /** The completion cascade's watched write, in its own section with no send (a mark's push would persist again on its ack). */
    override fun commit(ref: ProfileRef, id: String) {
        assertEquals(ref, loadedRefNow())
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.sectionCurrent("d13.commit") { txn -> WatchedRepository.markFromCompletionLocked(txn, item(id), syncRemote = false) })
    }

    private fun loadedRefNow(): ProfileRef? = (WatchStateOwner.loadStateForTest() as? LoadState.Loaded)?.ref

    override fun viewIds(): Set<String> = WatchStateOwner.view.value.watched.items.mapTo(mutableSetOf()) { it.id }
    override fun retainedIds(ref: ProfileRef): Set<String>? = (queue.readThrough(ref.slot, ref) as? StoredWatchedPayload)?.let(::rows)
}
