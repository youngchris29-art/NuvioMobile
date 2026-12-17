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
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.watchprogress.PersistWatcher
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
import com.nuvio.app.features.watchprogress.StoredOwnerStamp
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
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
                    WatchStateOwner.resetForTest()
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

    private fun quarantinedKeys(): Set<String> =
        WatchProgressStorage.loadKey(quarantineIndexKey)
            ?.let { raw -> runCatching { json.decodeFromString(MapSerializer(String.serializer(), Long.serializer()), raw) }.getOrNull() }
            ?.keys
            .orEmpty()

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
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        WatchStateOwner.resetForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        profiles = profileStateFor(who)
        WatchStateOwner.profileState = { profiles }
        // Production reloads a section-refused slot through IdentityBarrier.selectProfile on a scope
        // (WatchStateOwner.kt:104, requestReloadLocked :540). The test records the request and runs the
        // same apply (restoreSelect) once the refused call has returned, so the reload is deterministic.
        WatchStateOwner.launchReload = { reloadPending = true }
        WatchStateOwner.install(WatchProgressRepository.ownedProgressStore) {}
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

        IdentityImmediate.publishAuth(AuthState.Authenticated(who.userId, null, who.isAnonymous)) {}
        IdentityImmediate.chainEnded()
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
        WatchStateOwner.resetForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        profiles = profileStateFor(signedIn)
        WatchStateOwner.profileState = { profiles }
        WatchStateOwner.launchReload = { reloadPending = true }
        WatchStateOwner.install(WatchProgressRepository.ownedProgressStore) {}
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
        launch(who)
        val observed = observe("stamped file, ${accountKind(who.published)} at boot")
        println("BOOT-ORDER ${observed.describe()}")
        check(problems, observed, setOf("tt-a", "tt-b"), who.published, rule = "T61")

        val saveProblem = writeThroughRepository("T61 save after the stamped-file launch", "tt-new-1", firstSaveAdmitted = true)
        if (saveProblem != null) problems += saveProblem

        launch(who)
        val second = observe("second cold launch after the save, stamped file, ${accountKind(who.published)}")
        println("BOOT-ORDER ${second.describe()}")
        check(problems, second, setOf("tt-a", "tt-b", "tt-new-1"), who.published, rule = "T61")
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

    /**
     * A publish whose fan-out throws after the load step: the shown account (a guest with a stamped
     * file) must keep its file and have its entries loaded once chainEnded's recovery has run.
     */
    @Test
    fun hookThatThrowsAfterTheLoadStepLeavesTheShownAccountsFileLive() {
        val problems = mutableListOf<String>()
        // Setup does not depend on the boot-order bug: boot the guest on an empty store, let the app's
        // restore-select reload the slot under the settled guest, then save twice so the file is stamped
        // for the guest. Only the failing publish below is under test.
        launch(guest)
        restoreSelect()
        writeThroughRepository("save 1 by guest", "tt-g-1", firstSaveAdmitted = false)?.let { problems += it }
        writeThroughRepository("save 2 by guest", "tt-g-2", firstSaveAdmitted = false)?.let { problems += it }
        println("BOOT-ORDER failing hook: ${observe("guest saved").describe()}")

        var fanOutCalls = 0
        IdentityAccountHooks.ensureLoaded = { id -> profiles = profileStateFor(if (id == signedIn.userId) signedIn else guest) }
        IdentityAccountHooks.fanOut = { _ ->
            WatchStateOwner.load()
            fanOutCalls++
            if (fanOutCalls == 1) listOf("watchProgress") else emptyList()
        }
        assertFailsWith<FanOutFailed> {
            IdentityImmediate.publishAuth(AuthState.Authenticated(signedIn.userId, null, false)) {}
        }
        IdentityImmediate.chainEnded()

        val observed = observe("after the failed publish and its recovery")
        println("BOOT-ORDER ${observed.describe()} fanOutCalls=$fanOutCalls")
        check(problems, observed, setOf("tt-g-1", "tt-g-2"), guest.published)
        assertTrue(problems.isEmpty(), report(problems))
    }
}

private fun accountKind(account: AccountKey): String = when (account) {
    is AccountKey.Account -> "account"
    is AccountKey.Guest -> "guest"
    AccountKey.None -> "none"
}
