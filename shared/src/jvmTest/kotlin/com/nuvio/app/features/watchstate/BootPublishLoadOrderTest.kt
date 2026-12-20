package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierEvent
import com.nuvio.app.core.identity.IdentityEffects
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.FanOutFailed
import com.nuvio.app.core.identity.IdentityAccountHooks
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityPhase
import com.nuvio.app.core.identity.IdentityProfileOps
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.watchprogress.PersistWatcher
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
import com.nuvio.app.features.watchprogress.WatchProgressQuarantine
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import com.nuvio.app.features.watchprogress.readStoredFile
import com.nuvio.app.features.watchprogress.sweepEntry
import com.nuvio.app.features.watchprogress.sweepSession
import com.nuvio.app.features.watchprogress.sweepSnapshot
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watchprogress.watchProgressPayloadKey
import com.nuvio.app.features.watching.sync.ProgressSyncAdapter
import com.nuvio.app.testing.PersistedSignInKeys
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import com.nuvio.app.core.identity.TransitionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Failing-first evidence for the boot-publish load-order data loss (ownership batch O1a, no
 * production change here; these tests are EXPECTED TO FAIL on the current code).
 *
 * The bug: [IdentityImmediate.publishAuth] runs the account hook ([IdentityAccountHooks.accountPublished]
 * -> `loadAndFanOut` -> `fanOut(activeSlot())`, ProfileIdentityRouter.kt:~255) BEFORE it reduces
 * `BarrierEvent.WindowAccount`, which is what sets `latestAccount` (IdentityImmediate.kt:~81 then
 * BarrierModel.kt:~341). The production fan-out's `watchProgress` step is
 * `WatchProgressRepository.onProfileChanged` (TvOsProviderInstaller.kt:556), which in barrier mode
 * calls `WatchStateOwner.load()` (WatchProgressRepository.kt:~742). `WatchStateOwner.reserveLocked`
 * builds the load's ProfileRef from `IdentityRuntime.snapshot().latestAccount` (WatchStateOwner.kt:~397),
 * so at a cold launch the load runs under [AccountKey.None] (BarrierState.initial). [LoadDecision]
 * then adopts an unstamped file but quarantines a file stamped with any other account (rule L1).
 *
 * This fixture models a cold launch faithfully: the barrier starts at its boot state
 * (`latestAccount = None`, NOT seeded to the account as OwnerFixture does), the REAL publishAuth /
 * chainEnded run, and the account hook's fan-out is the real watch-progress load step
 * (`WatchStateOwner.load()`; the other fan-out steps are not under test). Storage persists across
 * launches; only the in-memory identity and owner state are reset.
 */
class BootPublishLoadOrderTest {
    private val adapter = RecordingSyncAdapter()
    private val watcher = PersistWatcher()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private val originalCleaner: AccountDataCleaner = AccountDataCleanerProvider.cleaner

    private val traceLock = SynchronizedObject()
    private val trace = mutableListOf<String>()

    /** The [WatchState] lines logged at ERROR severity (T68 asserts the severity, not only the text). */
    private val errorTrace = mutableListOf<String>()
    private val traceWriter = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[WatchState]")) {
                synchronized(traceLock) {
                    trace += message
                    if (severity == Severity.Error) errorTrace += message
                }
            }
        }
    }

    @Volatile
    private var profiles: ProfileState = ProfileState()

    @Volatile
    private var reloadPending = false

    private val slot = 1
    private val json = Json { ignoreUnknownKeys = true }
    private val quarantineIndexKey = "watch_progress_quarantine_index" // WatchProgressQuarantine.INDEX_KEY (private)

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("BootPublishLoadOrderTest")
        clearStore()
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        synchronized(traceLock) { trace.clear(); errorTrace.clear() }
        Logger.addLogWriter(traceWriter)
        watcher.attach()
    }

    @AfterTest
    fun tearDown() {
        try {
            WatchProgressQuarantine.faultForTest = { false }
            AccountDataCleanerProvider.cleaner = originalCleaner
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== traceWriter })
            watcher.detach()
            IdentityAccountHooks.resetForTest()
            WatchProgressSourceCoordinator.clearLocalState()
            TraktProgressRepository.resetStateForTest()
            TraktProgressRepository.resetSeamsForTest()
        } finally {
            try {
                WatchProgressRepository.syncAdapter = originalAdapter
                // OwnerFixture.exit, minus its slot-1 file removal (done by clearStore below).
                try {
                    if (IdentityGate.barrierMode) WatchStateOwner.clear()
                } finally {
                    IdentityGate.barrierMode = false
                    resetOwnerJobsForTest()
                    WatchProgressRepository.ownedPersistQueue.resetForTest()
                    WatchProgressRepository.nuvioSignedInForTest = null
                    WatchProgressRepository.providerAuthenticatedForTest = null
                    WatchProgressRepository.resetMetaFetcherForTest()
                    resetIdentityForTest()
                }
            } finally {
                clearStore()
                PersistedSignInKeys.blank("BootPublishLoadOrderTest")
            }
        }
    }

    // ------------------------------------------------------------------------------ store helpers

    /**
     * The keys the quarantine index lists. Tolerant of the index format: the tip's `Map<String, Long>` and the
     * O1a record format (a JSON object keyed by copy key, or an array of strings / objects with a "key" field).
     */
    private fun quarantinedKeys(): Set<String> {
        val raw = WatchProgressStorage.loadKey(quarantineIndexKey) ?: return emptySet()
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptySet()
        return when (root) {
            is JsonObject -> root.keys
            is JsonArray -> root.mapNotNullTo(mutableSetOf()) { element ->
                (element as? JsonPrimitive)?.content ?: ((element as? JsonObject)?.get("key") as? JsonPrimitive)?.content
            }
            else -> emptySet()
        }
    }

    private fun clearStore() {
        quarantinedKeys().forEach(WatchProgressStorage::removeKey)
        WatchProgressStorage.removeKey(quarantineIndexKey)
        WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
    }

    private fun stampKind(stamp: StoredOwnerStamp?): String = stamp?.account?.substringBefore(":") ?: "no-stamp"

    // ----------------------------------------------------------------------------- launch fixture

    private data class Who(val userId: String, val isAnonymous: Boolean, val rowId: String) {
        val published: AccountKey get() = if (isAnonymous) AccountKey.Guest(userId) else AccountKey.Account(userId)
    }

    private val guest = Who("guest-boot-1", isAnonymous = true, rowId = "")
    private val signedIn = Who("user-boot-1", isAnonymous = false, rowId = "srv-boot-1")

    private fun profileStateFor(who: Who): ProfileState {
        val row = NuvioProfile(id = who.rowId, profileIndex = slot, name = "P$slot")
        return ProfileState(
            profiles = listOf(row),
            activeProfile = row,
            isLoaded = true,
            hasEverSelectedProfile = true,
            listToken = AccountToken(who.published, 1),
        )
    }

    /**
     * A cold launch of [who]: the barrier at its boot state (latestAccount None), the owner installed
     * over the real store, the production hook order, then the real publishAuth and chainEnded. Storage
     * is NOT touched. [ensureLoaded] runs as the hook's first step (the list load).
     */
    private fun launch(who: Who, ensureLoaded: () -> Unit = {}) {
        prepareLaunch(who, ensureLoaded)
        IdentityImmediate.publishAuth(AuthState.Authenticated(who.userId, null, who.isAnonymous)) {}
        IdentityImmediate.chainEnded()
    }

    /** [launch] up to, not including, the publish: boot barrier, owner, hooks. [profilesOf] is the list in memory. */
    private fun prepareLaunch(profilesOf: Who, ensureLoaded: () -> Unit = {}) {
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        resetOwnerJobsForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        // The queue reset drops its onOutput hook (G5, 2026-12-18): the watcher attaches again.
        watcher.attach()
        profiles = profileStateFor(profilesOf)
        WatchStateOwner.profileState = { profiles }
        // Production reloads a section-refused slot through IdentityBarrier.selectProfile on a scope
        // (WatchStateOwner.kt:104, requestReloadLocked :540). The test records the request and runs the
        // same apply (restoreSelect) once the refused call has returned, so the reload is deterministic.
        WatchStateOwner.launchReload = { _, _ -> reloadPending = true }
        WatchStateOwner.install(OwnerFixture.realStores) {}
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true

        // The account hook as production orders it. fanOut = the watchProgress step of the real fan-out
        // (TvOsProviderInstaller.kt:556 -> WatchProgressRepository.onProfileChanged, WatchProgressRepository.kt:742
        // -> WatchStateOwner.load()). Only that step is kept; the other steps are unrelated to this loss.
        IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
        IdentityAccountHooks.ensureLoaded = { ensureLoaded() }
        IdentityAccountHooks.stampList = {}
        IdentityAccountHooks.resetAddons = {}
        IdentityAccountHooks.activeSlot = { slot }
        IdentityAccountHooks.fanOut = { _ -> WatchStateOwner.load(); emptyList() }
    }

    /** The app's restore-select after boot: a profile apply of the active slot, run under the settled account. */
    private fun restoreSelect() {
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 7)),
        )
        try {
            IdentityLocks.withCommit { IdentityRuntime.applyStartHooks.forEach { it() } }
            IdentityLocks.withApply { WatchStateOwner.load() }
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    private fun seedUnstamped() {
        OwnerFixture.writeFile(slot, listOf(sweepEntry("tt-a"), sweepEntry("tt-b")), stamp = null)
    }

    // ------------------------------------------------------------------------------------ observing

    private class Observed(
        val launchLabel: String,
        val loadedRef: ProfileRef?,
        val loadState: String,
        val fileStamp: StoredOwnerStamp?,
        val fileExists: Boolean,
        val viewIds: Set<String>,
        val quarantined: Set<String>,
        val latestAccountAfter: AccountKey,
    ) {
        fun describe(): String =
            "$launchLabel: loadState=$loadState loadedRefAccount=${loadedRefKind()} fileExists=$fileExists " +
                "fileStamp=${stampKindOf()} view=${viewIds.sorted()} quarantineEntries=${quarantined.size} " +
                "latestAccountAfterBoot=${accountKind(latestAccountAfter)}"

        fun loadedRefKind(): String = loadedRef?.let { accountKind(it.account) } ?: "n/a"
        fun stampKindOf(): String = fileStamp?.account?.substringBefore(":") ?: "no-stamp"
    }

    private fun observe(label: String): Observed {
        val state = WatchStateOwner.loadStateForTest()
        val file = readStoredFile(slot)
        return Observed(
            launchLabel = label,
            loadedRef = (state as? LoadState.Loaded)?.ref,
            loadState = state::class.simpleName.orEmpty(),
            fileStamp = file?.owner,
            fileExists = file != null,
            viewIds = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.videoId },
            quarantined = quarantinedKeys(),
            latestAccountAfter = IdentityRuntime.snapshot().latestAccount,
        )
    }

    private fun traceSnapshot(): List<String> = synchronized(traceLock) { trace.toList() }

    /**
     * One save through the real owned path; returns a problem description or null once the file holds it.
     * A save refused as "settled elsewhere" requests the owner's reload (production: a Restore select on a
     * scope); the reload then runs and the player's next periodic save is the retry.
     */
    private fun writeThroughRepository(label: String, videoId: String, firstSaveAdmitted: Boolean): String? {
        fun attempt(): Boolean {
            WatchProgressRepository.upsertPlaybackProgress(sweepSession(videoId, profileId = slot), sweepSnapshot(60_000L), syncRemote = false)
            return WatchStateOwner.view.value.progress.entries.any { it.videoId == videoId }
        }
        reloadPending = false
        var inView: Boolean
        if (firstSaveAdmitted) {
            // T61: the first attempt after a clean publication is admitted at once. Owner log lines of this
            // call only: WatchStateOwner.kt:551 "reload requested", and the section refusal line
            // WatchStateOwner.kt:155/:175 "section <site>: Refused(reason=NotLoaded)" / "PhaseRejected(...)".
            val traceBefore = traceSnapshot().size
            inView = attempt()
            val added = traceSnapshot().drop(traceBefore)
            val refusalLines = added.filter { line ->
                line.contains("reload requested") ||
                    line.contains("refused", ignoreCase = true) ||
                    line.contains("NotLoaded") ||
                    line.contains("PhaseRejected")
            }
            val admittedProblems = mutableListOf<String>()
            if (!inView) admittedProblems += "the first attempt did not put the write in the owner's view"
            if (reloadPending) admittedProblems += "an owner reload was requested"
            if (refusalLines.isNotEmpty()) {
                admittedProblems += "the owner logged a refusal or reload request during the first attempt: ${refusalLines.joinToString(" | ")}"
            }
            if (admittedProblems.isNotEmpty()) {
                if (inView) {
                    runBlocking {
                        withTimeoutOrNull(PersistWatcher.AWAIT_MS) {
                            watcher.awaitFile(slot) { payload -> payload.entries.any { it.videoId == videoId } }
                        }
                    }
                }
                return "REFUSED $label: first save of $videoId not admitted at once (T61): ${admittedProblems.joinToString("; ")}"
            }
        } else {
            inView = attempt()
            if (!inView && reloadPending) {
                println("BOOT-ORDER $label: first save refused, owner reload requested; running it and retrying the save")
                restoreSelect()
                reloadPending = false
                inView = attempt()
            }
        }
        if (!inView) return "$label: the write of $videoId did not reach the owner's view (dropped or refused)"
        val landed = runBlocking {
            withTimeoutOrNull(PersistWatcher.AWAIT_MS) {
                watcher.awaitFile(slot) { payload -> payload.entries.any { it.videoId == videoId } }
            }
        }
        return if (landed == null) "$label: the write of $videoId never reached the stored file" else null
    }

    /** The correct behaviour after a launch: live file kept, its entries loaded, nothing quarantined. */
    private fun check(
        problems: MutableList<String>,
        observed: Observed,
        expectedIds: Set<String>,
        expectedAccount: AccountKey,
        rule: String = "",
    ) {
        val line = observed.describe()
        val tag = if (rule.isEmpty()) "" else "[$rule] "
        if (!observed.fileExists) problems += "${tag}LOSS $line: the live file is gone"
        if (observed.quarantined.isNotEmpty()) problems += "${tag}LOSS $line: the file was quarantined (index has ${observed.quarantined.size} entry)"
        if (observed.viewIds != expectedIds) problems += "${tag}LOSS $line: expected entries ${expectedIds.sorted()}"
        if (observed.loadedRef?.account != expectedAccount) {
            problems += "${tag}ORDER $line: the boot load ran under ${observed.loadedRefKind()} not the published ${accountKind(expectedAccount)}"
        }
    }

    private fun report(problems: List<String>): String =
        problems.joinToString("\n", prefix = "\n") + "\nowner log:\n" + traceSnapshot().joinToString("\n") { "  $it" }

    // ---------------------------------------------------------------------------------------- tests

    private fun threeLaunches(who: Who, withRestoreSelect: Boolean) {
        val problems = mutableListOf<String>()
        seedUnstamped()
        val expected = mutableSetOf("tt-a", "tt-b")
        val kind = if (who.isAnonymous) "guest" else "account"
        val suffix = if (withRestoreSelect) "+restoreSelect" else ""

        for (n in 1..3) {
            launch(who)
            if (withRestoreSelect) restoreSelect()
            val label = "launch$n($kind$suffix)"
            val observed = observe(label)
            println("BOOT-ORDER ${observed.describe()}")
            check(problems, observed, expected.toSet(), who.published, rule = "T61")

            // T61: a save follows every launch and is admitted at once, with no owner reload.
            val id = "tt-new-$n"
            val problem = writeThroughRepository("T61 save after $label", id, firstSaveAdmitted = true)
            if (problem != null) problems += problem else expected += id
            println("BOOT-ORDER after save $n: fileStamp=${stampKind(readStoredFile(slot)?.owner)}")
            // T61: the save is stamped for the published account, so no later launch adopts an unstamped write again.
            val storedOwner = readStoredFile(slot)?.owner
            if (problem == null && storedOwner?.account != who.published.storageKey()) {
                problems += "[T61] STAMP after save $n ($kind$suffix): the live file's owner is ${stampKind(storedOwner)}, " +
                    "expected the published ${accountKind(who.published)}; an unstamped write would be adopted again at the next launch"
            }
        }

        assertTrue(problems.isEmpty(), report(problems))
    }

    @Test
    fun guestKeepsItsProgressAcrossThreeColdLaunches() = threeLaunches(guest, withRestoreSelect = false)

    @Test
    fun signedInAccountKeepsItsProgressAcrossThreeColdLaunches() = threeLaunches(signedIn, withRestoreSelect = false)

    /**
     * T67 (N2), the direct A then B order: A boots, then B is published with no Unauthenticated snap and
     * no wipe in between, B's profile list is stamped for B, and B's stamped file sits at the shared slot.
     * NOT A PRODUCTION PATH (spec r8 section 0b: a different session is published as Unauthenticated
     * first and the accept runs its wipe before B is published); kept as N2's test. The work account is
     * forced to A by a test hook that restarts the window's hook as A (`HookStarted(A)`), so the load
     * runs under A over B's list. N2 refuses that at reserve, before any read: `Unloaded`, a
     * `ListOfOtherAccount` line, B's file live and byte-identical, nothing quarantined. A normal cold
     * launch as B then loads B's file (L2).
     */
    @Test
    fun accountSwitchAToBDoesNotQuarantineBsStampedFile() {
        val a = Who("user-switch-a", isAnonymous = false, rowId = "srv-switch-a")
        val b = Who("user-switch-b", isAnonymous = false, rowId = "srv-switch-b")
        seedUnstamped()
        launch(a)
        println("BOOT-ORDER switch: A published, ${observe("A").describe()}")

        // B's file, stamped for B, sits at the shared slot; the hook's list load shows B's row, stamped for B.
        seedStampedFor(b, "tt-b1", "tt-b2")
        val before = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
        assertNotNull(before, "T67 fixture: B's stamped file was not seeded")

        IdentityAccountHooks.ensureLoaded = { profiles = profileStateFor(b) }
        // Force the work account to A: HookStarted inside the open window overrides the hook's account.
        IdentityImmediate.onAccountPublished = { account ->
            IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.HookStarted(a.published)))
            IdentityAccountHooks.accountPublished(account)
        }
        IdentityImmediate.publishAuth(AuthState.Authenticated(b.userId, null, false)) {}
        IdentityImmediate.chainEnded()

        val observed = observe("switch A->B, work account forced to A")
        println("BOOT-ORDER ${observed.describe()}")
        val problems = mutableListOf<String>()
        if (WatchStateOwner.loadStateForTest() is LoadState.Loaded) {
            problems += "[T67 N2] ${observed.describe()}: the owner is Loaded; a load under A over B's stamped list must be refused at reserve"
        }
        if (traceSnapshot().none { it.contains("ListOfOtherAccount") }) {
            problems += "[T67 N2] no trace line contains ListOfOtherAccount"
        }
        if (WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)) != before) {
            problems += "[T67 N2] B's stamped file is gone or changed (not byte-identical)"
        }
        if (quarantinedKeys().isNotEmpty()) problems += "[T67 N2] B's file was quarantined (index has ${quarantinedKeys().size} entry)"
        assertTrue(problems.isEmpty(), report(problems))

        // L2: a normal cold launch as B (no forcing) loads B's file.
        launch(b)
        val relaunched = observe("normal cold launch as B")
        println("BOOT-ORDER ${relaunched.describe()}")
        val after = mutableListOf<String>()
        check(after, relaunched, setOf("tt-b1", "tt-b2"), b.published, rule = "T67 L2")
        assertTrue(after.isEmpty(), report(after))
    }

    /**
     * T67 (N2), the Held symptom: an account's work context over a profile list stamped for a guest
     * (the hook's `ensureLoaded` did not swap the list). The guest's stamped file must stay live and
     * untouched; the load is refused at reserve as `ListOfOtherAccount` (`Unloaded`, not `Held`), with
     * no quarantine.
     */
    @Test
    fun anAccountWorkContextOnAListStampedForAGuestIsRefusedAtReserve() {
        seedStampedFor(guest, "tt-g1", "tt-g2")
        launch(guest)
        val bootObserved = observe("guest booted")
        println("BOOT-ORDER guest list: ${bootObserved.describe()}")
        val before = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
        assertNotNull(before, "T67 fixture: the guest's stamped file is missing")

        // The account publishes; ensureLoaded does not swap the list, so it stays the guest's, stamped for the guest.
        IdentityAccountHooks.ensureLoaded = {}
        IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
        IdentityImmediate.chainEnded()

        val observed = observe("account work context on the guest's list")
        println("BOOT-ORDER ${observed.describe()}")
        val state = WatchStateOwner.loadStateForTest()
        val problems = mutableListOf<String>()
        if (state !is LoadState.Unloaded) {
            problems += "[T67 N2] ${observed.describe()}: the owner is ${state::class.simpleName}, expected Unloaded (not Held, not Loaded)"
        }
        if (traceSnapshot().none { it.contains("ListOfOtherAccount") }) {
            problems += "[T67 N2] no trace line contains ListOfOtherAccount"
        }
        if (WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)) != before) {
            problems += "[T67 N2] the guest's stamped file is gone or changed (not byte-identical)"
        }
        if (quarantinedKeys().isNotEmpty()) problems += "[T67 N2] the guest's file was quarantined"
        assertTrue(problems.isEmpty(), report(problems))
    }

    /**
     * T67, an UNSTAMPED profile list (`listToken` null) with a file stamped for the published account:
     * N2 does not apply and the load goes through as on the tip (L2).
     */
    @Test
    fun anUnstampedListWithAStampedFileOfThePublishedAccountLoads() {
        val problems = mutableListOf<String>()
        seedStampedFor(signedIn, "tt-a", "tt-b")
        launch(signedIn, ensureLoaded = { profiles = profileStateFor(signedIn).copy(listToken = null) })
        val observed = observe("unstamped list, stamped file of the account")
        println("BOOT-ORDER ${observed.describe()}")
        check(problems, observed, setOf("tt-a", "tt-b"), signedIn.published, rule = "T67 L2")
        assertTrue(problems.isEmpty(), report(problems))
    }

    /**
     * T67, an UNSTAMPED profile list with an UNSTAMPED file: the file is adopted under the ref the load
     * built (L4). This is the AF adoption residual (spec 2.10 "Legacy adoption residual"; r8 section 1b):
     * N2 cannot see a list that carries no stamp, so a wrong ref here would adopt a file that belongs to
     * someone else. Documented and best-effort, NOT prevented; this test pins today's behaviour so a later
     * change to it is a decision, not an accident.
     */
    @Test
    fun anUnstampedListWithAnUnstampedFileAdoptsTheFileUnderThatRef() {
        val problems = mutableListOf<String>()
        seedUnstamped()
        launch(signedIn, ensureLoaded = { profiles = profileStateFor(signedIn).copy(listToken = null) })
        val observed = observe("unstamped list, unstamped file (AF residual)")
        println("BOOT-ORDER ${observed.describe()}")
        check(problems, observed, setOf("tt-a", "tt-b"), signedIn.published, rule = "T67 L4 (AF residual)")
        assertTrue(problems.isEmpty(), report(problems))
    }

    // ------------------------------------------------------------------ T68: N1, a load under None

    /** Boots the owner like [launch] but publishes nothing: the barrier stays at its boot state (latestAccount None). */
    private fun prepareOwnerUnderNone() {
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        resetOwnerJobsForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        // The queue reset drops its onOutput hook (G5, 2026-12-18): the watcher attaches again.
        watcher.attach()
        profiles = profileStateFor(signedIn)
        WatchStateOwner.profileState = { profiles }
        WatchStateOwner.launchReload = { _, _ -> reloadPending = true }
        WatchStateOwner.install(OwnerFixture.realStores) {}
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
    }

    /** One N1 run: a window with no hook account and latestAccount None, then a load inside it. */
    private fun runLoadUnderNone(strict: Boolean) {
        val savedStrict = IdentityLocks.strictLockOrder
        val problems = mutableListOf<String>()
        try {
            seedStampedFor(signedIn, "tt-a", "tt-b")
            val before = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
            assertNotNull(before, "T68 fixture: the stamped file is missing")
            prepareOwnerUnderNone()
            IdentityLocks.strictLockOrder = strict
            IdentityEffects.run(IdentityRuntime.reduceStep(BarrierEvent.WindowOpened(TransitionKind.AccountPublished)))
            check(IdentityRuntime.snapshot().workAccount == AccountKey.None) { "T68 fixture: the work account is not None" }

            if (strict) {
                assertFailsWith<IllegalStateException>("T68 N1: strict lock order must throw on a load under None") {
                    IdentityLocks.withApply { WatchStateOwner.load() }
                }
            } else {
                IdentityLocks.withApply { WatchStateOwner.load() } // no throw
            }

            val label = "load under None, strict=$strict"
            val observed = observe(label)
            println("BOOT-ORDER ${observed.describe()}")
            if (WatchStateOwner.loadStateForTest() !is LoadState.Unloaded) {
                problems += "[T68 N1] ${observed.describe()}: the owner is not Unloaded"
            }
            if (WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)) != before) {
                problems += "[T68 N1] the stored file changed (adopted, rewritten or removed) by a load under None"
            }
            if (quarantinedKeys().isNotEmpty()) problems += "[T68 N1] a file was quarantined by a load under None"
            val errors = synchronized(traceLock) { errorTrace.toList() }
            if (errors.none { it.startsWith("[WatchState] load under no account refused (N1)") }) {
                problems += "[T68 N1] no ERROR-severity line starting \"[WatchState] load under no account refused (N1)\"; errors seen: $errors"
            }
            assertTrue(problems.isEmpty(), report(problems))
        } finally {
            IdentityLocks.strictLockOrder = savedStrict
            // The window the test opened stays open after a throw; put the identity singletons back before tearDown.
            resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        }
    }

    /** T68 (N1), strict lock order: the refusal throws (IllegalStateException) after installing `Unloaded` and logging. */
    @Test
    fun aLoadUnderNoAccountIsRefusedAndThrowsInStrictMode() = runLoadUnderNone(strict = true)

    /** T68 (N1), lenient (release) mode: the same refusal and outcomes, without the throw. */
    @Test
    fun aLoadUnderNoAccountIsRefusedWithoutThrowingOutsideStrictMode() = runLoadUnderNone(strict = false)

    /**
     * The sequence a signed-in cold launch really has: the boot load, then the app's restore-select
     * reloads the slot under the settled account and the next write is stamped for the account. The
     * next cold launch then meets an account-stamped file under None. Prints which launch adopts,
     * stamps and quarantines, under which ref account kind.
     */
    @Test
    fun diagnosticBootThenRestoreSelectThenWriteThenColdLaunchSequence() {
        threeLaunches(signedIn, withRestoreSelect = true)
    }

    @Test
    fun diagnosticFirstBootLoadsUnderThePublishedAccountForBothKinds() {
        val problems = mutableListOf<String>()
        for (who in listOf(guest, signedIn)) {
            clearStore()
            synchronized(traceLock) { trace.clear() }
            seedUnstamped()
            launch(who)
            val label = if (who.isAnonymous) "guest first boot" else "account first boot"
            val observed = observe(label)
            println("BOOT-ORDER ${observed.describe()}")
            if (observed.loadedRef?.account != who.published) {
                problems += "[T61] ORDER ${observed.describe()}: owner is Loaded under ${observed.loadedRefKind()} but the settled account is ${accountKind(who.published)}"
            }
            writeThroughRepository("T61 save after $label", "tt-new-1", firstSaveAdmitted = true)?.let { problems += it }
        }
        assertTrue(problems.isEmpty(), report(problems))
    }

    // ------------------------------------------------------------ stamped-file and transition tests

    private fun stampFor(who: Who): StoredOwnerStamp {
        val row = NuvioProfile(id = who.rowId, profileIndex = slot, name = "P$slot")
        return checkNotNull(ProfileRef.of(who.published, row)).toStoredStamp()
    }

    private fun seedStampedFor(who: Who, vararg ids: String) {
        OwnerFixture.writeFile(slot, ids.map { sweepEntry(it) }, stampFor(who))
    }

    private fun installWipeCleaner() {
        AccountDataCleanerProvider.cleaner = AccountDataCleaner {
            WatchStateOwner.clear()
            WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
        }
    }

    private fun productionWipe() = IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }

    private fun stampedFileLaunch(who: Who) {
        val problems = mutableListOf<String>()
        seedStampedFor(who, "tt-a", "tt-b")
        val expected = mutableSetOf("tt-a", "tt-b")
        val kind = accountKind(who.published)

        // T61: three cold launches, a save after each; every launch loads every id saved before it.
        for (n in 1..3) {
            launch(who)
            val label = "stamped-file launch$n ($kind at boot)"
            val observed = observe(label)
            println("BOOT-ORDER ${observed.describe()}")
            check(problems, observed, expected.toSet(), who.published, rule = "T61")

            val id = "tt-new-$n"
            val saveProblem = writeThroughRepository("T61 save after $label", id, firstSaveAdmitted = true)
            if (saveProblem != null) problems += saveProblem else expected += id
            val storedOwner = readStoredFile(slot)?.owner
            if (saveProblem == null && storedOwner?.account != who.published.storageKey()) {
                problems += "[T61] STAMP after save $n ($label): the live file's owner is ${stampKind(storedOwner)} (${storedOwner?.account}), expected the published $kind"
            }
        }
        assertTrue(problems.isEmpty(), report(problems))
    }

    @Test
    fun guestAtBootKeepsItsAlreadyStampedFile() = stampedFileLaunch(guest)

    @Test
    fun accountAtBootKeepsItsAlreadyStampedFile() = stampedFileLaunch(signedIn)

    /**
     * A -> B in the production order: Unauthenticated snap (AuthSessionModel.kt:841), the accept's wipe,
     * then the publish of B. B's load must run under account B; after one save by B and a cold relaunch
     * as B the file survives (T62). B's first save is admitted at once; a second save by B and a third
     * cold launch load both of B's entries.
     */
    @Test
    fun accountSwitchInProductionOrderLoadsUnderB() {
        val problems = mutableListOf<String>()
        val a = Who("user-prod-a", isAnonymous = false, rowId = "srv-prod-a")
        val b = Who("user-prod-b", isAnonymous = false, rowId = "srv-prod-b")
        seedStampedFor(a, "tt-a1", "tt-a2")
        launch(a)
        println("BOOT-ORDER prod switch: ${observe("A booted").describe()}")

        IdentityImmediate.publishAuth(AuthState.Unauthenticated) {}
        installWipeCleaner()
        productionWipe()
        IdentityRuntime.authSerial = { 2 }
        IdentityAccountHooks.ensureLoaded = { profiles = profileStateFor(b) }
        IdentityImmediate.publishAuth(AuthState.Authenticated(b.userId, null, false)) {}
        IdentityImmediate.chainEnded()

        val afterPublish = observe("B published after the wipe")
        println("BOOT-ORDER ${afterPublish.describe()}")
        if (afterPublish.loadedRef?.account != b.published) {
            problems += "[T62] ORDER ${afterPublish.describe()}: B's load ran under ${afterPublish.loadedRefKind()} not account"
        }
        writeThroughRepository("T62 first save by B", "tt-b-new", firstSaveAdmitted = true)?.let { problems += it }

        launch(b)
        val relaunched = observe("cold relaunch as B")
        println("BOOT-ORDER ${relaunched.describe()}")
        check(problems, relaunched, setOf("tt-b-new"), b.published, rule = "T62")

        writeThroughRepository("T62 second save by B", "tt-b-new-2", firstSaveAdmitted = true)?.let { problems += it }

        launch(b)
        val third = observe("third cold launch as B")
        println("BOOT-ORDER ${third.describe()}")
        check(problems, third, setOf("tt-b-new", "tt-b-new-2"), b.published, rule = "T62")
        assertTrue(problems.isEmpty(), report(problems))
    }

    /**
     * Sign-out to guest, driven by hand: the account is loaded, then the wipe, then the guest is
     * published with the account still current during the guest's hook. That order is reachable only as
     * the Welcome race (spec r8 section 0b, `GuestChosen` queued behind the lane while an account is
     * accepted); the UI sign-out publishes `Unauthenticated` first. The guest's load must be Loaded (not
     * Held) under the guest's ref (T63, T72), its first save admitted, and the relaunch must load the file.
     */
    @Test
    fun signOutToGuestLoadsUnderTheGuestAndSurvivesRelaunch() {
        val problems = mutableListOf<String>()
        seedStampedFor(signedIn, "tt-a", "tt-b")
        launch(signedIn)
        println("BOOT-ORDER sign-out: ${observe("account booted").describe()}")

        installWipeCleaner()
        productionWipe()
        IdentityRuntime.authSerial = { 2 }
        IdentityAccountHooks.ensureLoaded = { profiles = profileStateFor(guest) }
        IdentityImmediate.publishAuth(AuthState.Authenticated(guest.userId, null, true)) {}
        IdentityImmediate.chainEnded()

        val afterPublish = observe("guest published after the wipe")
        println("BOOT-ORDER ${afterPublish.describe()}")
        val guestLoad = WatchStateOwner.loadStateForTest()
        if (guestLoad !is LoadState.Loaded) {
            problems += "[T63] ORDER ${afterPublish.describe()}: after the guest publish the owner is ${guestLoad::class.simpleName}, not Loaded"
        } else if (guestLoad.ref.account != guest.published) {
            problems += "[T63] ORDER ${afterPublish.describe()}: the guest's load ran under ${accountKind(guestLoad.ref.account)} not guest"
        }
        if (afterPublish.loadedRef?.account != guest.published) {
            problems += "[T63] ORDER ${afterPublish.describe()}: the guest's load ran under ${afterPublish.loadedRefKind()} not guest"
        }
        writeThroughRepository("T63 save by guest", "tt-g-new", firstSaveAdmitted = true)?.let { problems += it }

        launch(guest)
        val relaunched = observe("cold relaunch as the guest")
        println("BOOT-ORDER ${relaunched.describe()}")
        check(problems, relaunched, setOf("tt-g-new"), guest.published, rule = "T63")
        assertTrue(problems.isEmpty(), report(problems))
    }

    // ------------------------------------------------------- Codex r8 P2: a write landing before the re-read

    /**
     * Codex r8 P2 retry. The boot load must quarantine a guest-stamped file (L1, published account). The "beforeRemove"
     * seam writes NEWER bytes to the live key the first time only, so the quarantine's re-read sees a change, leaves the
     * live file and the owner installs `Held(QuarantineLeftLive, retries = 0)` and requests ONE reload. The retry load
     * then quarantines the newer bytes, installs Loaded, and no second request is made.
     */
    @Test
    fun codexR8P2_aWriteLandingBeforeTheReReadHoldsThenOneRetryQuarantinesTheNewerBytes() {
        val tag = "[Codex r8 P2 retry]"
        val problems = mutableListOf<String>()
        seedStampedFor(guest, "tt-g1", "tt-g2")
        prepareLaunch(signedIn)
        val requests = mutableListOf<Any>()
        WatchStateOwner.launchReload = { request, _ -> synchronized(traceLock) { requests += request } }
        var landed = false
        WatchProgressQuarantine.faultForTest = { step ->
            if (step == "beforeRemove" && !landed) {
                landed = true
                OwnerFixture.writeFile(slot, listOf(sweepEntry("tt-g1"), sweepEntry("tt-g2"), sweepEntry("tt-g3-late")), stampFor(guest))
            }
            false
        }

        IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
        IdentityImmediate.chainEnded()

        assertTrue(landed, "$tag fixture: the beforeRemove seam never ran, so the load did not quarantine")
        val held = WatchStateOwner.loadStateForTest()
        if (held !is LoadState.Held) {
            problems += "$tag after the first load the owner is ${held::class.simpleName}, expected Held"
        } else {
            if (held.cause != HoldCause.QuarantineLeftLive) problems += "$tag Held cause is ${held.cause}, expected QuarantineLeftLive"
            if (held.retries != 0) problems += "$tag Held retries is ${held.retries}, expected 0"
        }
        val requestsAfterFirst = synchronized(traceLock) { requests.size }
        if (requestsAfterFirst != 1) problems += "$tag expected exactly one reload request after the first load, got $requestsAfterFirst"
        if (readStoredFile(slot)?.entries?.any { it.videoId == "tt-g3-late" } != true) {
            problems += "$tag the live file must still hold the newer bytes after the first load"
        }
        assertTrue(problems.isEmpty(), report(problems))

        // The retry: the same apply the reload runs. The fault no longer lands anything.
        restoreSelect()

        val state = WatchStateOwner.loadStateForTest()
        if (state !is LoadState.Loaded || state.ref.account != signedIn.published) {
            problems += "$tag after the retry the owner is $state, expected Loaded under the published account"
        }
        val copies = quarantinedKeys().mapNotNull { key -> WatchProgressStorage.loadKey(key) }
        if (quarantinedKeys().size != 2 || copies.size != 2) {
            problems += "$tag expected two indexed copies on disk, got ${quarantinedKeys().size} keys, ${copies.size} readable"
        } else {
            if (copies.count { it.contains("tt-g1") && it.contains("tt-g2") && !it.contains("tt-g3-late") } != 1) {
                problems += "$tag the older bytes' copy is missing or duplicated"
            }
            if (copies.count { it.contains("tt-g3-late") } != 1) problems += "$tag the newer bytes' copy is missing or duplicated"
        }
        if (WatchStateOwner.view.value.progress.entries.isNotEmpty()) {
            problems += "$tag the view should be empty after the retry (L5), got ${WatchStateOwner.view.value.progress.entries.map { it.videoId }.sorted()}"
        }
        assertTrue(problems.isEmpty(), report(problems))

        // The first save writes the live file stamped for the loading ref.
        writeThroughRepository("$tag first save after the retry", "tt-after-retry", firstSaveAdmitted = true)?.let { problems += it }
        val owner = readStoredFile(slot)?.owner
        if (owner?.account != signedIn.published.storageKey()) {
            problems += "$tag the live file's owner is ${stampKind(owner)}, expected the published account"
        }
        val requestsAtEnd = synchronized(traceLock) { requests.size }
        if (requestsAtEnd != 1) problems += "$tag expected no second reload request, got $requestsAtEnd in total"
        assertTrue(problems.isEmpty(), report(problems))
    }

    /**
     * Codex r8 P2, real seam (a): the default launchReload (a new coroutine calling IdentityBarrier.selectProfile,
     * NOT replaced) with the real barrier, a real select and a real window. The left-live hold is installed inside
     * the publish window; the retry select waits for the window to close (begin() waits on `state.first { free }`,
     * IdentityBarrier.kt begin) and then runs. Event-driven: no sleep, no time advance; the 2 s drain deadline is
     * never reached because the window closes at once (virtual time is not available, see the report).
     */
    @Test
    fun codexR8P2RealSeam_a_aLeftLiveHoldInsideAWindowRetriesAfterTheCloseWithinTheDeadline() {
        val tag = "[Codex r8 P2 real seam a]"
        val problems = mutableListOf<String>()
        resetOwnerJobsForTest()
        val realLaunchReload = WatchStateOwner.launchReload // the production default, captured before prepareLaunch replaces it
        seedStampedFor(guest, "tt-g1", "tt-g2")
        prepareLaunch(signedIn)
        WatchStateOwner.launchReload = realLaunchReload

        val order = mutableListOf<String>()
        val retryLoadFinished = CompletableDeferred<Unit>()
        var closeBegun = false
        var retryLoads = 0
        // The hook's own load (inside the window) is recorded; the retry's load goes through the real select's fan-out.
        IdentityAccountHooks.fanOut = { _ ->
            // The snapshot takes the commit lock: read it before traceLock (a [WatchState] log under commit takes traceLock).
            val window = IdentityRuntime.snapshot().window != null
            synchronized(traceLock) { order += "hook-load window=$window" }
            WatchStateOwner.load()
            emptyList()
        }
        IdentityBarrier.profileOps = object : IdentityProfileOps {
            override fun listedRows() = profiles.profiles
            override fun writeSelection(slot: Int) {}
            override fun fanOut(slot: Int) {
                val window = IdentityRuntime.snapshot().window != null // before traceLock, as above
                synchronized(traceLock) {
                    retryLoads++
                    order += "retry-load-start closeBegun=$closeBegun window=$window"
                }
                try {
                    WatchStateOwner.load()
                } finally {
                    retryLoadFinished.complete(Unit)
                }
            }
            override fun applyActiveRemoved() {}
            override fun isListed(slot: Int) = true
        }
        var landed = false
        WatchProgressQuarantine.faultForTest = { step ->
            if (step == "beforeRemove" && !landed) {
                landed = true
                OwnerFixture.writeFile(slot, listOf(sweepEntry("tt-g1"), sweepEntry("tt-g2"), sweepEntry("tt-g3-late")), stampFor(guest))
            }
            false
        }

        // The window opens and the hook's load holds inside it.
        IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
        assertTrue(landed, "$tag fixture: the beforeRemove seam never ran, so the load did not quarantine")
        val held = WatchStateOwner.loadStateForTest()
        if (held !is LoadState.Held || held.cause != HoldCause.QuarantineLeftLive || held.retries != 0) {
            problems += "$tag inside the window the owner is $held, expected Held(QuarantineLeftLive, retries=0)"
        }
        if (IdentityRuntime.snapshot().window == null) problems += "$tag fixture: the window is not open after the publish"
        val requestLines = synchronized(traceLock) { trace.count { it.contains("reload requested") } }
        if (requestLines != 1) problems += "$tag expected exactly one reload request, got $requestLines"
        if (synchronized(traceLock) { retryLoads } != 0) problems += "$tag the retry load ran while the window was open"
        assertTrue(problems.isEmpty(), report(problems))

        // Close the window; only now may the retry select begin.
        synchronized(traceLock) { closeBegun = true; order += "window-close-begin" }
        IdentityImmediate.chainEnded()
        synchronized(traceLock) { order += "window-close-returned" }

        val finished = runBlocking {
            withTimeoutOrNull(PersistWatcher.AWAIT_MS) {
                retryLoadFinished.await()
                IdentityRuntime.state.first { it.phase == IdentityPhase.Open }
                true
            }
        }
        if (finished == null) problems += "$tag the retry select never ran its load after the window closed"
        val orderSnapshot = synchronized(traceLock) { order.toList() }
        val closeAt = orderSnapshot.indexOf("window-close-begin")
        val retryAt = orderSnapshot.indexOfFirst { it.startsWith("retry-load-start") }
        if (retryAt < 0 || closeAt < 0 || retryAt < closeAt) problems += "$tag the retry load did not start after the window close began: $orderSnapshot"
        if (orderSnapshot.any { it.startsWith("retry-load-start") && !it.endsWith("window=false") }) {
            problems += "$tag the retry load started with a window open: $orderSnapshot"
        }
        if (synchronized(traceLock) { retryLoads } != 1) problems += "$tag expected exactly one retry load, got $retryLoads: $orderSnapshot"
        val state = WatchStateOwner.loadStateForTest()
        if (state !is LoadState.Loaded || state.ref.account != signedIn.published) {
            problems += "$tag after the retry the owner is $state, expected Loaded under the published account"
        }
        assertTrue(problems.isEmpty(), report(problems))

        writeThroughRepository("$tag first save after the retry", "tt-after-retry", firstSaveAdmitted = true)?.let { problems += it }
        val owner = readStoredFile(slot)?.owner
        if (owner?.account != signedIn.published.storageKey()) {
            problems += "$tag the live file's owner is ${stampKind(owner)}, expected the published account"
        }
        assertTrue(problems.isEmpty(), report(problems))
    }

    /**
     * Delta-2 P3 1, barrier level: the owner's queued retry (origin IncarnationChanged, slot 1) must not undo
     * the user's later choice of slot 2. Order, all event-driven:
     *  1. a clean boot publish loads slot 1.
     *  2. select 1 (PickerTap) runs; INSIDE its fan-out, before its load, select 2 is enqueued with an
     *     UNDISPATCHED launch (the enqueue is synchronous in IdentityBarrier.run), so it is in the lane
     *     before anything the load can request.
     *  3. slot 1's load quarantines, the late write lands, Held(QuarantineLeftLive, 0) is installed, and the
     *     retry is launched after that commit section releases: it is enqueued behind select 2 by construction.
     *  4. select 2 applies (active slot 2); the retry is then rejected SlotGone (awaited through the barrier's own
     *     "[Identity] IncarnationChanged of slot 1: SlotGone, nothing applied" log line).
     *  5. an ordinary PickerTap select of slot 1 is admitted and loads.
     */
    @Test
    fun codexR8P2RealSeam_c_aQueuedRetryDoesNotUndoALaterProfileChoice() {
        val tag = "[delta-2 P3 1 barrier]"
        val problems = mutableListOf<String>()
        resetOwnerJobsForTest()
        val realLaunchReload = WatchStateOwner.launchReload
        prepareLaunch(signedIn)
        WatchStateOwner.launchReload = realLaunchReload

        val rowOne = NuvioProfile(id = signedIn.rowId, profileIndex = 1, name = "P1")
        val rowTwo = NuvioProfile(id = "srv-boot-2", profileIndex = 2, name = "P2")
        profiles = ProfileState(
            profiles = listOf(rowOne, rowTwo),
            activeProfile = rowOne,
            isLoaded = true,
            hasEverSelectedProfile = true,
            listToken = AccountToken(signedIn.published, 1),
        )
        val activeSlotRef = java.util.concurrent.atomic.AtomicInteger(1)
        IdentityRuntime.activeSlot = { activeSlotRef.get() }
        IdentityAccountHooks.activeSlot = { activeSlotRef.get() }

        val calls = mutableListOf<String>()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val select2Result = CompletableDeferred<TransitionResult>()
        val retryRejected = CompletableDeferred<Unit>()
        var heldInsideFanOut1: LoadState? = null
        var armed = false
        var landed = false
        val rejectionWriter = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (message.startsWith("[Identity] IncarnationChanged of slot 1: SlotGone")) retryRejected.complete(Unit)
            }
        }
        Logger.addLogWriter(rejectionWriter)
        try {
            IdentityBarrier.profileOps = object : IdentityProfileOps {
                override fun listedRows() = profiles.profiles
                override fun writeSelection(slot: Int) {
                    synchronized(traceLock) { calls += "write $slot" }
                    activeSlotRef.set(slot)
                }
                override fun fanOut(slot: Int) {
                    synchronized(traceLock) { calls += "fanOut $slot" }
                    if (slot == 1 && armed) {
                        // Enqueue select 2 now, before the load can request the retry. UNDISPATCHED: the lane enqueue
                        // (IdentityBarrier.run -> enqueue) happens synchronously on this thread, then the coroutine
                        // suspends on its result.
                        testScope.launch(start = CoroutineStart.UNDISPATCHED) { select2Result.complete(IdentityBarrier.selectProfile(2)) }
                    }
                    WatchStateOwner.load()
                    if (slot == 1 && armed) heldInsideFanOut1 = WatchStateOwner.loadStateForTest()
                }
                override fun applyActiveRemoved() {}
                override fun isListed(slot: Int) = true
            }
            WatchProgressQuarantine.faultForTest = { step ->
                if (step == "beforeRemove" && armed && !landed) {
                    landed = true
                    OwnerFixture.writeFile(1, listOf(sweepEntry("tt-g1"), sweepEntry("tt-g3-late")), stampFor(guest))
                }
                false
            }

            // 1. Clean boot.
            IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
            IdentityImmediate.chainEnded()
            val boot = WatchStateOwner.loadStateForTest()
            if (boot !is LoadState.Loaded || boot.ref.slot != 1) problems += "$tag fixture: after the boot publish the owner is $boot, expected Loaded slot 1"
            assertTrue(problems.isEmpty(), report(problems))

            // 2 to 4. A foreign-stamped file appears; select 1 quarantines and holds; select 2 is queued before the retry.
            OwnerFixture.writeFile(1, listOf(sweepEntry("tt-g1")), stampFor(guest))
            armed = true
            val select1 = testScope.async { IdentityBarrier.selectProfile(1) }
            val settled = runBlocking {
                withTimeoutOrNull(PersistWatcher.AWAIT_MS) {
                    val r1 = select1.await()
                    val r2 = select2Result.await()
                    retryRejected.await()
                    IdentityRuntime.state.first { it.phase == IdentityPhase.Open }
                    r1 to r2
                }
            }
            if (settled == null) {
                problems += "$tag the barrier never settled: select 2 result ${select2Result.isCompleted}, retry rejected ${retryRejected.isCompleted}"
            } else {
                if (settled.first !is TransitionResult.Done) problems += "$tag select of slot 1 ended ${settled.first}, expected Done"
                if (settled.second !is TransitionResult.Done) problems += "$tag select of slot 2 ended ${settled.second}, expected Done"
            }
            if (!landed) problems += "$tag fixture: the beforeRemove seam never ran during select 1's load"
            val held = heldInsideFanOut1
            if (held !is LoadState.Held || held.cause != HoldCause.QuarantineLeftLive || held.retries != 0) {
                problems += "$tag after select 1's load the owner was $held, expected Held(QuarantineLeftLive, 0)"
            }
            val requestLines = synchronized(traceLock) { trace.count { it.contains("reload requested") } }
            if (requestLines != 1) problems += "$tag expected exactly one reload request, got $requestLines"
            val callsAfter = synchronized(traceLock) { calls.toList() }
            if (callsAfter != listOf("write 1", "fanOut 1", "write 2", "fanOut 2")) {
                problems += "$tag the retry must cause no write and no load; calls were $callsAfter, expected [write 1, fanOut 1, write 2, fanOut 2]"
            }
            if (activeSlotRef.get() != 2) problems += "$tag the active slot is ${activeSlotRef.get()}, expected 2"
            val after2 = WatchStateOwner.loadStateForTest()
            if (after2 !is LoadState.Loaded || after2.ref.slot != 2) problems += "$tag after select 2 the owner is $after2, expected Loaded slot 2"
            assertTrue(problems.isEmpty(), report(problems))

            // 5. An ordinary select of slot 1 afterwards is admitted and loads.
            armed = false // the fan-out hook must not queue select 2 again during this select
            val ordinary = runBlocking { withTimeoutOrNull(PersistWatcher.AWAIT_MS) { IdentityBarrier.selectProfile(1) } }
            if (ordinary !is TransitionResult.Done) problems += "$tag the ordinary PickerTap select of slot 1 ended $ordinary, expected Done"
            val finalState = WatchStateOwner.loadStateForTest()
            if (finalState !is LoadState.Loaded || finalState.ref.slot != 1 || finalState.ref.account != signedIn.published) {
                problems += "$tag after the ordinary select the owner is $finalState, expected Loaded slot 1 under the published account"
            }
            if (activeSlotRef.get() != 1) problems += "$tag the active slot is ${activeSlotRef.get()} after the ordinary select, expected 1"
            assertTrue(problems.isEmpty(), report(problems))
            writeThroughRepository("$tag first save after the ordinary select", "tt-after-ordinary", firstSaveAdmitted = true)?.let { problems += it }
            assertTrue(problems.isEmpty(), report(problems))
        } finally {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== rejectionWriter })
            testScope.cancel()
            WatchProgressStorage.removeKey(watchProgressPayloadKey(2))
        }
    }

    // ---------------------------------------------------------------- T64: a failed publish, R-REC

    private val failedT = Who("user-fail-t", isAnonymous = false, rowId = "srv-fail-t")
    private val shownAccount = Who("user-fail-s", isAnonymous = false, rowId = "srv-fail-s")

    private fun whoOf(userId: String): Who = listOf(failedT, shownAccount, guest, signedIn).first { it.userId == userId }

    private enum class Failure(val label: String) {
        /** F1: T's fan-out throws after its load step installed T's file. */
        FanOutAfterLoad("F1"),

        /** F2: T's hook succeeded, the auth write throws. */
        AuthWrite("F2"),

        /** F3a: T's fan-out throws, and the recovery hook throws before its load. */
        RecoveryBeforeLoad("F3a"),

        /** F3b: T's fan-out throws, and the recovery hook throws after its load. */
        RecoveryAfterLoad("F3b"),
    }

    /** What the shown account S is: a cold launch with nothing published (null), an account or a guest. */
    private fun shownLabel(shown: Who?): String = when {
        shown == null -> "S=None (cold launch)"
        shown.isAnonymous -> "S=guest"
        else -> "S=account"
    }

    /**
     * T64 / R-REC. The shown S is current; the slot's live file is stamped for T (an account with its own
     * server row); T's publish fails per [failure]; chainEnded runs the recovery to S. The file must never
     * be quarantined (by T's load, which is L2, or by S's recovery, which is L1 and must be `Held`), the
     * owner must hold no load for T and show no T rows, the barrier must be in Recovery(FailedPublish), and
     * a retry publish of T must load the file (L2) and clear the recovery.
     */
    private fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(shown: Who?, failure: Failure) {
        val tag = "[T64 ${failure.label} ${shownLabel(shown)}]"
        val problems = mutableListOf<String>()

        // The shown S is current. S None: a fresh barrier, nothing published. Otherwise S booted on an empty store.
        if (shown == null) prepareLaunch(guest) else launch(shown)
        // The slot's live file is stamped for T, seeded after S's boot so it is the file the publish meets.
        seedStampedFor(failedT, "tt-t1", "tt-t2")
        val before = WatchProgressStorage.loadKey(watchProgressPayloadKey(slot))
        assertNotNull(before, "$tag R-REC fixture: T's stamped file was not seeded")

        var failT = failure != Failure.AuthWrite
        IdentityAccountHooks.ensureLoaded = { id -> profiles = profileStateFor(whoOf(id)) }
        IdentityAccountHooks.fanOut = { _ ->
            WatchStateOwner.load()
            // Fails only inside T's hook (the work account is T's), never in the recovery hook for S.
            if (failT && IdentityRuntime.snapshot().workAccount == failedT.published) listOf("watchProgress") else emptyList()
        }
        when (failure) {
            Failure.RecoveryBeforeLoad -> IdentityImmediate.recoverAfterFailedPublish = { _, _ ->
                throw IllegalStateException("test: the recovery hook throws before its load")
            }
            Failure.RecoveryAfterLoad -> IdentityImmediate.recoverAfterFailedPublish = { _, shownKey ->
                IdentityAccountHooks.accountPublished(shownKey)
                throw IllegalStateException("test: the recovery hook throws after its load")
            }
            else -> Unit
        }

        if (failure == Failure.AuthWrite) {
            assertFailsWith<IllegalStateException>("$tag F2 the auth write must throw out of publishAuth") {
                IdentityImmediate.publishAuth(AuthState.Authenticated(failedT.userId, null, false)) {
                    throw IllegalStateException("test: the auth write throws")
                }
            }
        } else {
            assertFailsWith<FanOutFailed>("$tag T's fan-out must throw out of publishAuth") {
                IdentityImmediate.publishAuth(AuthState.Authenticated(failedT.userId, null, false)) {}
            }
        }
        IdentityImmediate.chainEnded()

        val observed = observe("$tag after the failed publish and its recovery")
        println("BOOT-ORDER ${observed.describe()}")
        // I1: T's file is live, byte-identical, never quarantined.
        if (WatchProgressStorage.loadKey(watchProgressPayloadKey(slot)) != before) {
            problems += "$tag I1 (R-REC): T's stamped file is gone or changed (not byte-identical)"
        }
        if (observed.quarantined.isNotEmpty()) {
            problems += "$tag I1 (R-REC): T's file was quarantined (index has ${observed.quarantined.size} entry)"
        }
        // I2: the owner holds no load for T, and its view shows no T rows.
        val state = WatchStateOwner.loadStateForTest()
        val holdsT = (state is LoadState.Loaded && state.ref.account == failedT.published) ||
            (state is LoadState.Held && state.account == failedT.published)
        if (holdsT) problems += "$tag I2 (R-REC): the owner still holds a load for T: $state"
        val expectsHeld = shown != null && failure != Failure.RecoveryBeforeLoad
        if (expectsHeld) {
            if (state !is LoadState.Held || state.account != shown!!.published) {
                problems += "$tag R-REC (ii): expected Held(S) after S's recovery load met T's file, got $state"
            }
            if (traceSnapshot().none { it.contains("held under recovery (R-REC)") }) {
                problems += "$tag R-REC (ii): no trace line contains \"held under recovery (R-REC)\""
            }
        } else if (state !is LoadState.Unloaded) {
            problems += "$tag R-REC (i): expected Unloaded (S None, or a recovery that threw before its load), got $state"
        }
        val tRows = observed.viewIds.intersect(setOf("tt-t1", "tt-t2"))
        if (tRows.isNotEmpty()) problems += "$tag I2 (R-REC): the view shows T's rows ${tRows.sorted()}"
        if (IdentityRuntime.snapshot().recovery != RecoveryReason.FailedPublish) {
            problems += "$tag R-REC: expected Recovery(FailedPublish), got ${IdentityRuntime.snapshot().recovery}"
        }
        assertTrue(problems.isEmpty(), report(problems))

        // The retry publish of T (the fan-out no longer throws) loads the live file (L2) and clears the recovery.
        failT = false
        IdentityImmediate.recoverAfterFailedPublish = { _, shownKey -> IdentityImmediate.onAccountPublished(shownKey) }
        IdentityImmediate.publishAuth(AuthState.Authenticated(failedT.userId, null, false)) {}
        IdentityImmediate.chainEnded()
        val retried = observe("$tag retry publish of T")
        println("BOOT-ORDER ${retried.describe()}")
        check(problems, retried, setOf("tt-t1", "tt-t2"), failedT.published, rule = "T64 retry L2 ${failure.label} ${shownLabel(shown)}")
        if (retried.fileStamp?.account?.startsWith("account:") != true) {
            problems += "$tag T64 retry: the live file is no longer stamped for an account (${retried.stampKindOf()})"
        }
        if (IdentityRuntime.snapshot().recovery != null) {
            problems += "$tag T64 retry: the successful publish did not clear Recovery (B18): ${IdentityRuntime.snapshot().recovery}"
        }
        assertTrue(problems.isEmpty(), report(problems))
    }

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F1_coldLaunch() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(null, Failure.FanOutAfterLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F1_shownAccount() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(shownAccount, Failure.FanOutAfterLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F1_shownGuest() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(guest, Failure.FanOutAfterLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F2_coldLaunch() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(null, Failure.AuthWrite)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F2_shownAccount() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(shownAccount, Failure.AuthWrite)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F2_shownGuest() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(guest, Failure.AuthWrite)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3a_coldLaunch() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(null, Failure.RecoveryBeforeLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3a_shownAccount() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(shownAccount, Failure.RecoveryBeforeLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3a_shownGuest() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(guest, Failure.RecoveryBeforeLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3b_coldLaunch() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(null, Failure.RecoveryAfterLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3b_shownAccount() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(shownAccount, Failure.RecoveryAfterLoad)

    @Test
    fun failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile_F3b_shownGuest() =
        failedPublishRecoveryNeverQuarantinesTheFailedAccountsFile(guest, Failure.RecoveryAfterLoad)

    /**
     * Characterisation of an order production does not reach (note section 0b; spec 2.14 residual): a
     * guest S shown on its own stamped file (two saves), an account T published over it with no wipe, and
     * T's fan-out throwing after its load. T's load meets S's file under T's ref, so L1 quarantines it, and
     * the copy is kept (R-REC protects T's file from S's recovery, not S's file from T's load). Recovery to
     * S then installs `Loaded(ref(S))` empty (L5) in Recovery(FailedPublish): S's saves are refused there,
     * not lost by the owner's choice. S is not stuck: its next cold launch loads L5 empty, admits the first
     * save at once, and the launch after loads it. Restore of the copy is O1b's.
     */
    @Test
    fun characterisationGuestFileQuarantinedByAnAccountPublishedOverItWithNoWipe() {
        val problems = mutableListOf<String>()
        // Setup does not depend on the boot-order bug: boot the guest on an empty store, let the app's
        // restore-select reload the slot under the settled guest, then save twice so the file is stamped
        // for the guest.
        launch(guest)
        restoreSelect()
        writeThroughRepository("save 1 by guest", "tt-g-1", firstSaveAdmitted = false)?.let { problems += it }
        writeThroughRepository("save 2 by guest", "tt-g-2", firstSaveAdmitted = false)?.let { problems += it }
        assertTrue(problems.isEmpty(), "T64c fixture: " + report(problems))
        println("BOOT-ORDER T64c: ${observe("guest saved").describe()}")

        var fanOutCalls = 0
        IdentityAccountHooks.ensureLoaded = { id -> profiles = profileStateFor(whoOf(id)) }
        IdentityAccountHooks.fanOut = { _ ->
            WatchStateOwner.load()
            fanOutCalls++
            if (fanOutCalls == 1) listOf("watchProgress") else emptyList()
        }
        assertFailsWith<FanOutFailed> {
            IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
        }
        IdentityImmediate.chainEnded()

        val observed = observe("T64c after the failed publish and its recovery")
        println("BOOT-ORDER ${observed.describe()} fanOutCalls=$fanOutCalls")

        // T's load quarantined S's file (L1), and the copy is kept on disk under an indexed key.
        if (observed.quarantined.isEmpty()) {
            problems += "[T64c L1] no quarantine key: T's load did not set S's stamped file aside"
        }
        val copies = observed.quarantined.mapNotNull { key -> WatchProgressStorage.loadKey(key) }
        if (observed.quarantined.isNotEmpty() && (copies.size != observed.quarantined.size || copies.none { it.contains("tt-g-1") && it.contains("tt-g-2") })) {
            problems += "[T64c] the quarantined copy is not on disk with both of S's saves (keys=${observed.quarantined.size}, readable=${copies.size})"
        }
        // Recovery to S: Loaded(ref(S)), no entries, Recovery(FailedPublish).
        val state = WatchStateOwner.loadStateForTest()
        if (state !is LoadState.Loaded || state.ref.account != guest.published) {
            problems += "[T64c R-REC] expected Loaded(ref(S)) after the recovery, got $state"
        }
        if (observed.viewIds.isNotEmpty()) problems += "[T64c] S's view should be empty after the quarantine, got ${observed.viewIds.sorted()}"
        if (IdentityRuntime.snapshot().recovery != RecoveryReason.FailedPublish) {
            problems += "[T64c] expected Recovery(FailedPublish), got ${IdentityRuntime.snapshot().recovery}"
        }
        assertTrue(problems.isEmpty(), report(problems))

        // S's save in Recovery is refused (B18): the section never reaches the view.
        WatchProgressRepository.upsertPlaybackProgress(sweepSession("tt-g-recovery", profileId = slot), sweepSnapshot(60_000L), syncRemote = false)
        if (WatchStateOwner.view.value.progress.entries.any { it.videoId == "tt-g-recovery" }) {
            problems += "[T64c B18] S's save in Recovery(FailedPublish) was admitted; every section must be refused there"
        }
        assertTrue(problems.isEmpty(), report(problems))

        // S's next cold launch loads L5 empty and admits the first save at once; the launch after loads it.
        launch(guest)
        val coldLaunch = observe("T64c next cold launch of S")
        println("BOOT-ORDER ${coldLaunch.describe()}")
        if (coldLaunch.loadedRef?.account != guest.published) {
            problems += "[T64c] S's next cold launch did not load under S: ${coldLaunch.describe()}"
        }
        if (coldLaunch.viewIds.isNotEmpty()) problems += "[T64c L5] S's next cold launch should be empty, got ${coldLaunch.viewIds.sorted()}"
        writeThroughRepository("T64c first save at S's next cold launch", "tt-g-3", firstSaveAdmitted = true)?.let { problems += it }
        launch(guest)
        val after = observe("T64c the launch after")
        println("BOOT-ORDER ${after.describe()}")
        if (after.loadedRef?.account != guest.published || after.viewIds != setOf("tt-g-3")) {
            problems += "[T64c] the launch after did not load S's first save: ${after.describe()}"
        }
        assertEquals(emptyList<String>(), problems, report(problems))
    }
}

private fun accountKind(account: AccountKey): String = when (account) {
    is AccountKey.Account -> "account"
    is AccountKey.Guest -> "guest"
    AccountKey.None -> "none"
}
