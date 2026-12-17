package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import com.nuvio.app.features.watchstate.rules.FileFound
import com.nuvio.app.features.watchstate.rules.FileStamp
import com.nuvio.app.features.watchstate.rules.LoadOutcome
import com.nuvio.app.features.watchstate.rules.PersistRequest
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.concurrent.Volatile

/*
 * Ownership spec section 5 (O1a owner tests): a fake owned store and a harness that drives the REAL
 * WatchStateOwner (real load step, real sections, real OwnerPersistQueue) through the identity
 * runtime's phases, without WatchProgressRepository. The real-store tests use OwnerFixture instead.
 */

internal fun fakeEntry(id: String) = WatchProgressEntry(
    contentType = "movie",
    parentMetaId = id,
    parentMetaType = "movie",
    videoId = id,
    title = id,
    lastPositionMs = 10L,
    durationMs = 100L,
    lastUpdatedEpochMs = 1_000L,
)

internal fun fakeUi(rows: List<String>) = WatchProgressUiState(entries = rows.map(::fakeEntry))

internal fun ProfileRef.fileStamp() = FileStamp(account, incarnation)

/** A whole-file snapshot: the stamp it carries, the rows, and a tag naming the request that wrote it. */
internal class FakeFile(val stamp: FileStamp?, val rows: List<String>, val tag: String = "")

internal class FakeInstall(val ref: ProfileRef, val seq: Long, val rows: List<String>)

/**
 * An in-memory [OwnedProgressStore]. Memory ([memory]) is changed only inside owner sections (the
 * mutators call [OwnerGuard]); files live in [files] and are written by the REAL [OwnerPersistQueue]
 * through [writeHook] (hold a write mid-flight by suspending in it).
 */
internal class FakeProgressStore : OwnedProgressStore {
    private val lock = SynchronizedObject()
    private val fileMap = mutableMapOf<Int, FakeFile>()
    private val quarantineList = mutableListOf<Pair<Int, FileStamp>>()
    private val installList = mutableListOf<FakeInstall>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    var memory: List<String> = emptyList()

    @Volatile
    var memoryWrites: Int = 0

    @Volatile
    var failStage: Boolean = false

    /** Runs inside the queue's write, before the file changes; return false for an IO error. */
    @Volatile
    var writeHook: suspend (PersistRequest<Int, FakeFile>) -> Boolean = { true }

    val queue = OwnerPersistQueue<Int, FakeFile>("fake", scope) { request ->
        val ok = writeHook(request)
        if (ok) setFile(request.key, request.payload)
        ok
    }

    override val persistControl: PersistQueueControl<Int> get() = queue

    val files: Map<Int, FakeFile> get() = synchronized(lock) { fileMap.toMap() }
    val quarantined: List<Pair<Int, FileStamp>> get() = synchronized(lock) { quarantineList.toList() }
    val installs: List<FakeInstall> get() = synchronized(lock) { installList.toList() }

    fun setFile(slot: Int, file: FakeFile) = synchronized(lock) { fileMap[slot] = file }

    fun seedFile(slot: Int, ref: ProfileRef?, rows: List<String>) = setFile(slot, FakeFile(ref?.fileStamp(), rows, "seed"))

    fun copyFilesFrom(other: FakeProgressStore) = other.files.forEach { (slot, file) -> setFile(slot, file) }

    override fun readSlot(slot: Int): SlotRead {
        val file = synchronized(lock) { fileMap[slot] } ?: return SlotRead(FileFound.None, null)
        return SlotRead(file.stamp?.let(FileFound::Stamped) ?: FileFound.Unstamped, file)
    }

    /** Spec r8: true makes the quarantine copy fail (the real store returns false and leaves the live file). */
    @Volatile
    var quarantineFails: Boolean = false

    /** Every quarantine attempt, successful or not (slot to stamp). */
    private val quarantineAttemptList = mutableListOf<Pair<Int, FileStamp>>()
    val quarantineAttempts: List<Pair<Int, FileStamp>> get() = synchronized(lock) { quarantineAttemptList.toList() }

    override fun quarantine(ref: ProfileRef, stamp: FileStamp, read: SlotRead): Boolean {
        synchronized(lock) {
            quarantineAttemptList += ref.slot to stamp
            if (quarantineFails) return false
            quarantineList += ref.slot to stamp
            fileMap.remove(ref.slot)
            return true
        }
    }

    override fun sweepQuarantine(nowEpochMs: Long) = Unit

    override fun stage(ref: ProfileRef, read: SlotRead, outcome: LoadOutcome): StagedLoad {
        if (failStage) error("fake stage failure")
        val rows = when (outcome) {
            LoadOutcome.Load, LoadOutcome.Adopt -> (read.decoded as FakeFile).rows
            LoadOutcome.Quarantine, LoadOutcome.LoadEmpty, LoadOutcome.Hold -> emptyList()
        }
        return object : StagedLoad {
            override fun installLocked(txn: OwnerTxn): WatchProgressUiState {
                OwnerGuard.check("fake.install")
                memory = rows
                synchronized(lock) { installList += FakeInstall(txn.ref!!, txn.seq, rows) }
                return fakeUi(rows)
            }
        }
    }

    override fun clearLocked() {
        OwnerGuard.check("fake.clear")
        memory = emptyList()
    }

    /** A section's own write: memory and its publication. */
    fun put(txn: OwnerTxn, row: String) {
        OwnerGuard.check("fake.put")
        memory = memory + row
        memoryWrites += 1
        WatchStateOwner.publishProgress(txn, fakeUi(memory))
    }

    /** A section's persist request: the whole memory, stamped with the section's ref. */
    fun persist(txn: OwnerTxn, tag: String) {
        OwnerGuard.check("fake.persist")
        val ref = checkNotNull(txn.ref)
        queue.enqueue(PersistRequest(ref.slot, ref.account, txn.seq, FakeFile(ref.fileStamp(), memory, tag)))
    }

    fun close() = scope.cancel()
}

/** Drives the real owner over [store]: barrier mode, the runtime's phases, the real load step. */
internal class OwnerHarness(
    val store: FakeProgressStore = FakeProgressStore(),
    private val owedPull: suspend (Long) -> Unit = {},
) {
    val account: AccountKey = AccountKey.Account("user-harness")

    @Volatile
    var activeSlot: Int = 1

    @Volatile
    var profiles: ProfileState = ProfileState()

    private val reloadLock = SynchronizedObject()
    private val reloadList = mutableListOf<SelectRequest>()
    private var transition = 0L

    /** The select requests the owner asked for (launchReload), in order. */
    val reloads: List<SelectRequest> get() = synchronized(reloadLock) { reloadList.toList() }

    fun row(slot: Int, id: String = "srv-h-$slot", name: String = "P$slot") = NuvioProfile(id = id, profileIndex = slot, name = name)

    fun setRows(rows: List<NuvioProfile>, active: Int = activeSlot, token: AccountToken? = AccountToken(account, 1)) {
        activeSlot = active
        profiles = ProfileState(
            profiles = rows,
            activeProfile = rows.firstOrNull { it.profileIndex == active },
            isLoaded = true,
            hasEverSelectedProfile = true,
            listToken = token,
        )
    }

    fun open(slot: Int = activeSlot): BarrierState = BarrierState.initial(slot).copy(
        scope = IdentityScope(account, slot),
        latestAccount = account,
        epoch = IdentityEpoch(1),
    )

    fun applying(slot: Int = activeSlot, id: Long = 1): BarrierState =
        open(slot).copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = id))

    fun closed(slot: Int = activeSlot): BarrierState = open(slot).copy(window = TransitionKind.AccountPublished, windowsOpened = 1)

    fun setRuntime(state: BarrierState) = IdentityRuntime.setForTest(state)

    fun start(slot: Int = 1, rows: List<NuvioProfile> = listOf(row(slot))) {
        activeSlot = slot
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { activeSlot })
        WatchStateOwner.resetForTest()
        setRows(rows, slot)
        WatchStateOwner.profileState = { profiles }
        WatchStateOwner.launchReload = { request -> synchronized(reloadLock) { reloadList += request } }
        WatchStateOwner.install(store, owedPull)
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true
        setRuntime(open(slot))
    }

    /** A profile apply of [slot]: phase Applying under the apply lock, the real load step, then Open (or stay Applying). */
    fun loadInApply(slot: Int = activeSlot, restoreOpen: Boolean = true) {
        transition += 1
        val settled = open(slot)
        setRuntime(applying(slot, transition))
        try {
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            if (restoreOpen) setRuntime(settled)
        }
    }

    /** An account window's load: phase Closed. */
    fun loadInWindow(slot: Int = activeSlot) {
        val settled = open(slot)
        setRuntime(closed(slot))
        try {
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            setRuntime(settled)
        }
    }

    fun loaded(): LoadState = WatchStateOwner.loadStateForTest()

    /** Runs the load step for [slot] and returns the installed ref (fails if nothing was installed). */
    fun load(slot: Int = activeSlot): ProfileRef {
        loadInApply(slot)
        val state = loaded()
        check(state is LoadState.Loaded) { "load did not install: $state" }
        return state.ref
    }

    /** The apply to [slot]: the list shows [rows] with [slot] active, then the load step. */
    fun switchTo(slot: Int, rows: List<NuvioProfile> = profiles.profiles): ProfileRef {
        setRows(rows, slot)
        return load(slot)
    }

    /** Publishes a list whose row at [slot] has [newId] (no owner hook; tests call onListPublishedLocked). */
    fun relist(slot: Int, newId: String, name: String = "P$slot-$newId"): NuvioProfile {
        val replaced = row(slot, newId, name)
        setRows(profiles.profiles.map { if (it.profileIndex == slot) replaced else it }, activeSlot)
        return replaced
    }

    fun stop() {
        IdentityGate.barrierMode = false
        WatchStateOwner.resetForTest()
        store.close()
        resetIdentityForTest()
    }
}
