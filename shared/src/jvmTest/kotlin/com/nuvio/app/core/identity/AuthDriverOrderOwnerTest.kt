package com.nuvio.app.core.identity

import com.nuvio.app.features.watchstate.resetOwnerJobsForTest
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.account.AccountDataCleaner
import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.auth.AuthEffects
import com.nuvio.app.core.auth.AuthEvent
import com.nuvio.app.core.auth.AuthSessionDriver
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.watchprogress.PersistWatcher
import com.nuvio.app.features.watchprogress.RecordingSyncAdapter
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
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.progressApplyStartTargets
import com.nuvio.app.testing.PersistedSignInKeys
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionSource
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * T72 (spec r8, sections 0b and 5; review r8 finding 3): the auth model's own publish orders, driven
 * through [AuthEvent]s and the real [AuthSessionDriver] (not hand-made publishes), with the effects
 * wired to the identity core the way `AuthRepository.RealAuthEffects` wires them: `publish` is
 * `IdentityImmediate.publishAuth`, `wipeAccountData` is `IdentityImmediate.accountWipe` over the
 * account data cleaner, `serialChanging` and `chainEnded` go to `IdentityImmediate`. Under them are the
 * real `BarrierModel`, the real [IdentityAccountHooks.accountPublished] with a fan-out that runs
 * `WatchStateOwner.load()` the way the installer's `watchProgress` step does, and the progress file in
 * the real store (the launch and observe helpers are copied from `BootPublishLoadOrderTest`).
 *
 * Cases a, b and c are EXPECTED TO PASS on the current code (the work-account fix is in). Case d is a
 * synthetic safety test, NOT a production order: the auth model never publishes an account while a
 * guest is current (section 0b), so it is a hand-made `publishAuth`; it pins WA2 (the hook's account
 * is the work account whatever the outgoing account is). The persistence effects (owner, notice, wipe
 * marker, guest id) succeed and are not stored; Supabase is a [MutableStateFlow] of statuses. A
 * `checkUser` answer is the account the access token names, so a validation always returns `Valid`.
 *
 * Known gap: none of the four is skipped. The only seam the driver needed was `AuthEffects` (an
 * existing internal interface), so no production seam is added.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthDriverOrderOwnerTest {
    private val adapter = RecordingSyncAdapter()
    private val watcher = PersistWatcher()
    private var originalAdapter: ProgressSyncAdapter = WatchProgressRepository.syncAdapter
    private val originalCleaner: AccountDataCleaner = AccountDataCleanerProvider.cleaner

    private val traceLock = SynchronizedObject()
    private val trace = mutableListOf<String>()
    private val traceWriter = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[WatchState]")) synchronized(traceLock) { trace += message }
        }
    }

    @Volatile
    private var profiles: ProfileState = ProfileState()

    @Volatile
    private var reloadPending = false

    private val slot = 1
    private val json = Json { ignoreUnknownKeys = true }
    private val quarantineIndexKey = "watch_progress_quarantine_index" // WatchProgressQuarantine.INDEX_KEY (private)

    /** What the owner held right after each run of the account hook's load step, in hook order. */
    private val hookLoads = mutableListOf<LoadState>()

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("AuthDriverOrderOwnerTest")
        clearStore()
        originalAdapter = WatchProgressRepository.syncAdapter
        WatchProgressRepository.syncAdapter = adapter
        synchronized(traceLock) { trace.clear() }
        hookLoads.clear()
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
                PersistedSignInKeys.blank("AuthDriverOrderOwnerTest")
            }
        }
    }

    // ------------------------------------------------------------------------------ store helpers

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

    // ----------------------------------------------------------------------------------- fixtures

    private data class Who(val userId: String, val isAnonymous: Boolean, val rowId: String) {
        val published: AccountKey get() = if (isAnonymous) AccountKey.Guest(userId) else AccountKey.Account(userId)
    }

    private val guest = Who("guest-auth-1", isAnonymous = true, rowId = "")
    private val account = Who("user-auth-1", isAnonymous = false, rowId = "srv-auth-1")

    private fun whoOf(ownerId: String): Who = listOf(guest, account).first { it.userId == ownerId }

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

    private fun seedStampedFor(who: Who, vararg ids: String) {
        val row = NuvioProfile(id = who.rowId, profileIndex = slot, name = "P$slot")
        val stamp = checkNotNull(ProfileRef.of(who.published, row)).toStoredStamp()
        OwnerFixture.writeFile(slot, ids.map { sweepEntry(it) }, stamp)
    }

    /** The account data cleaner of a wipe: the owner's memory and the slot's file (the progress store's share of the registry). */
    private fun installWipeCleaner() {
        AccountDataCleanerProvider.cleaner = AccountDataCleaner {
            WatchStateOwner.clear()
            WatchProgressStorage.removeKey(watchProgressPayloadKey(slot))
        }
    }

    /**
     * The barrier at its boot state, the owner installed over the real store, the production hooks:
     * `ensureLoaded` swaps the profile list to the published owner's (as `ProfileRepository.ensureLoaded`
     * does) and the fan-out runs the progress load step. Storage is not touched. Nothing is published.
     */
    private fun prepareLaunch() {
        resetIdentityForTest(slot = slot, serial = 1, activeSlot = { slot })
        resetOwnerJobsForTest()
        WatchProgressRepository.ownedPersistQueue.resetForTest()
        // The queue reset drops its onOutput hook (G5, 2026-12-18): the watcher attaches again.
        watcher.attach()
        profiles = ProfileState()
        WatchStateOwner.profileState = { profiles }
        WatchStateOwner.launchReload = { _, _ -> reloadPending = true }
        WatchStateOwner.install(OwnerFixture.realStores) {}
        WatchStateOwner.applyStartTargets = progressApplyStartTargets
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true

        IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
        IdentityAccountHooks.ensureLoaded = { ownerId -> profiles = profileStateFor(whoOf(ownerId)) }
        IdentityAccountHooks.stampList = {}
        IdentityAccountHooks.resetAddons = {}
        IdentityAccountHooks.activeSlot = { slot }
        IdentityAccountHooks.fanOut = { _ ->
            WatchStateOwner.load()
            hookLoads += WatchStateOwner.loadStateForTest()
            emptyList()
        }
    }

    // ------------------------------------------------------------------------------- driver rig

    /**
     * `AuthRepository.RealAuthEffects`, with Supabase as a flow of statuses and the persistence calls
     * succeeding. [publishedLog] lists every publish that completed (the write ran after the hook), in order.
     */
    private class WiredEffects(val flow: MutableStateFlow<SessionStatus>) : AuthEffects {
        val publishedLog = mutableListOf<AuthState>()
        var checkUsers = 0

        override fun publish(state: AuthState) {
            IdentityImmediate.publishAuth(state) { publishedLog += state }
        }

        override fun serialChanging() = IdentityImmediate.serialChanging()
        override fun chainEnded() = IdentityImmediate.chainEnded()
        override fun wipeAccountData() = IdentityImmediate.accountWipe { AccountDataCleanerProvider.cleaner.wipe() }

        override fun persistOwner(userId: String?) {}
        override fun persistNotice(pending: Boolean) {}
        override fun persistWipePending(pending: Boolean) {}
        override fun showNotice() {}
        override fun hideNotice() {}
        override fun saveGuestId(guestId: String) {}
        override fun clearGuestId() {}
        override suspend fun clearSupabaseSession() { flow.value = SessionStatus.NotAuthenticated(true) }
        override suspend fun kickSessionRefresh() {}
        override suspend fun checkUser(accessToken: String): String? {
            checkUsers++
            return accessToken.removePrefix("at-")
        }
        override fun log(message: String) {}
        override fun trace(line: String) {}
        override suspend fun signInWithEmail(email: String, password: String) {}
        override suspend fun signUpWithEmail(email: String, password: String) {}
        override suspend fun signOutRemote() { flow.value = SessionStatus.NotAuthenticated(true) }
        override suspend fun deleteAccountRemote() {}
        override suspend fun importTvLoginTokens(accessToken: String, refreshToken: String) {}
        override suspend fun ensureTvLoginScaffold() {}
    }

    private class Rig(scope: TestScope, storedGuestId: String?) {
        val flow = MutableStateFlow<SessionStatus>(SessionStatus.Initializing)
        val effects = WiredEffects(flow)
        val driver = AuthSessionDriver(effects, scope.backgroundScope, restoreTimeout = 1.hours)
        val test = scope

        init {
            IdentityRuntime.authSerial = { driver.currentTicket().serial }
            driver.start(AuthEvent.Boot(guestId = storedGuestId, owner = null, notice = false), { flow })
            scope.runCurrent()
        }

        /** The library reports an account session (a sign-in), and the driver reduces it, validates it and accepts it. */
        fun signInAccount(user: String) {
            flow.value = SessionStatus.Authenticated(
                UserSession(
                    accessToken = "at-$user",
                    refreshToken = "rt-$user",
                    expiresIn = 3600,
                    tokenType = "bearer",
                    user = UserInfo(aud = "authenticated", id = user, email = "$user@example.test", isAnonymous = false),
                ),
                SessionSource.SignIn(Email),
            )
            test.runCurrent()
        }

        /** The published account keys that completed, `Loading` left out. */
        fun publishedAccounts(): List<AccountKey> =
            effects.publishedLog.filter { it !is AuthState.Loading }.map { AccountKey.of(it) }
    }

    // ------------------------------------------------------------------------------------ observing

    private fun traceSnapshot(): List<String> = synchronized(traceLock) { trace.toList() }

    private fun loadedAccountOf(state: LoadState): AccountKey? = (state as? LoadState.Loaded)?.ref?.account

    private fun describe(state: LoadState): String = when (state) {
        is LoadState.Loaded -> "Loaded(${accountKind(state.ref.account)})"
        is LoadState.Held -> "Held(${accountKind(state.account)})"
        else -> state::class.simpleName.orEmpty()
    }

    private fun viewIds(): Set<String> = WatchStateOwner.view.value.progress.entries.mapTo(mutableSetOf()) { it.videoId }

    private fun accountKind(a: AccountKey): String = when (a) {
        is AccountKey.Account -> "account"
        is AccountKey.Guest -> "guest"
        AccountKey.None -> "none"
    }

    private fun report(): String = "\nowner log:\n" + traceSnapshot().joinToString("\n") { "  $it" }

    /**
     * One save through the real owned path, which must be admitted at once: in the owner's view, no reload
     * requested, no refusal line, and on the stored file. Returns the problem or null.
     */
    private fun firstSaveAdmitted(label: String, videoId: String): String? {
        reloadPending = false
        val traceBefore = traceSnapshot().size
        WatchProgressRepository.upsertPlaybackProgress(sweepSession(videoId, profileId = slot), sweepSnapshot(60_000L), syncRemote = false)
        val inView = viewIds().contains(videoId)
        val refusals = traceSnapshot().drop(traceBefore).filter { line ->
            line.contains("reload requested") || line.contains("refused", ignoreCase = true) ||
                line.contains("NotLoaded") || line.contains("PhaseRejected")
        }
        val problems = mutableListOf<String>()
        if (!inView) problems += "the first save did not reach the owner's view"
        if (reloadPending) problems += "an owner reload was requested"
        if (refusals.isNotEmpty()) problems += "the owner logged a refusal or reload request: ${refusals.joinToString(" | ")}"
        if (problems.isNotEmpty()) return "$label: first save of $videoId not admitted at once: ${problems.joinToString("; ")}"
        val landed = runBlocking {
            withTimeoutOrNull(PersistWatcher.AWAIT_MS) {
                watcher.awaitFile(slot) { payload -> payload.entries.any { it.videoId == videoId } }
            }
        }
        return if (landed == null) "$label: the save of $videoId never reached the stored file" else null
    }

    // ------------------------------------------------------------------------------------- cases

    /**
     * T72 (a): a guest's sign-out followed by an account sign-in. The guest boots over its own stamped
     * file; the driver's sign-out (`ResetStarted`, the wipe, `ResetFinished`) publishes `Unauthenticated`
     * before anything else; the account's snapshot then validates and is accepted, and its hook loads
     * under `ref(account)` with none of the guest's entries or file left; its first save is admitted.
     */
    @Test
    fun a_guestSignOutThenAccountSignInPublishesUnauthenticatedFirstAndLoadsUnderTheAccount() = runTest {
        seedStampedFor(guest, "tt-g1", "tt-g2")
        prepareLaunch()
        val rig = Rig(this, storedGuestId = guest.userId)
        assertEquals(listOf<AccountKey>(guest.published), rig.publishedAccounts(), "T72 a: the boot publish")
        assertEquals(guest.published, loadedAccountOf(hookLoads.single()), "T72 a: the guest's boot load ran under ${describe(hookLoads.single())}")
        assertEquals(setOf("tt-g1", "tt-g2"), viewIds(), "T72 a: the guest's own entries were not loaded at boot")

        installWipeCleaner()
        val signedOut = rig.driver.signOut()
        runCurrent()
        assertTrue(signedOut.isSuccess, "T72 a: the guest's sign-out failed: ${signedOut.exceptionOrNull()}")
        assertEquals(
            listOf(guest.published, AccountKey.None),
            rig.publishedAccounts(),
            "T72 a: the reset must publish Unauthenticated after the guest and before any account",
        )
        assertTrue(readStoredFile(slot) == null, "T72 a: the guest's file survived its sign-out's wipe")

        rig.signInAccount(account.userId)
        assertEquals(
            listOf(guest.published, AccountKey.None, account.published),
            rig.publishedAccounts(),
            "T72 a: publish order guest, Unauthenticated, account",
        )
        val accountLoad = hookLoads.last()
        assertEquals(2, hookLoads.size, "T72 a: the hook's load ran ${hookLoads.size} times, expected twice (guest, account)")
        assertEquals(account.published, loadedAccountOf(accountLoad), "T72 a: the account's hook loaded as ${describe(accountLoad)}, not under ref(account)")
        assertEquals(account.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 a: the owner holds ${describe(WatchStateOwner.loadStateForTest())} after the account's publish")
        assertEquals(emptySet<String>(), viewIds(), "T72 a: entries of the guest are loaded for the account")
        assertTrue(readStoredFile(slot) == null, "T72 a: a file of the guest's exists for the account")
        assertTrue(quarantinedKeys().isEmpty(), "T72 a: something was quarantined (${quarantinedKeys().size} entries)")

        val saveProblem = firstSaveAdmitted("T72 a", "tt-a-new")
        assertEquals(null, saveProblem, "T72 a: " + saveProblem + report())
        assertEquals(account.published, readStoredFile(slot)?.owner?.account?.let { AccountKey.parse(it) }, "T72 a: the first save was not stamped for the account")
    }

    /**
     * T72 (b): an account sign-in snapshot while a guest is live is ignored (`snapAccount`, "limit 2"):
     * nothing is published, no validation starts, the guest stays loaded over its own live file.
     */
    @Test
    fun b_anAccountSnapshotWhileAGuestIsLivePublishesNothingAndTheGuestStaysLoaded() = runTest {
        seedStampedFor(guest, "tt-g1", "tt-g2")
        prepareLaunch()
        val rig = Rig(this, storedGuestId = guest.userId)
        val before = rig.effects.publishedLog.toList()
        assertEquals(1, hookLoads.size, "T72 b: the guest's boot load did not run once")
        assertEquals(guest.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 b: the guest is not loaded at boot")

        rig.signInAccount(account.userId)

        assertEquals(before, rig.effects.publishedLog.toList(), "T72 b: the account snapshot published something while a guest was live")
        assertEquals(0, rig.effects.checkUsers, "T72 b: a validation of the ignored account session started")
        assertEquals(1, hookLoads.size, "T72 b: the account hook ran (${hookLoads.size} loads) for an ignored snapshot")
        assertEquals(guest.published, IdentityRuntime.snapshot().latestAccount, "T72 b: the barrier's account changed")
        assertEquals(guest.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 b: the guest stopped being loaded: ${describe(WatchStateOwner.loadStateForTest())}")
        assertEquals(setOf("tt-g1", "tt-g2"), viewIds(), "T72 b: the guest's entries changed")
        assertNotNull(readStoredFile(slot), "T72 b: the guest's file is gone")
        assertTrue(quarantinedKeys().isEmpty(), "T72 b: something was quarantined")
    }

    /**
     * T72 (c): the Welcome race. An account is accepted, then a `GuestChosen` queued behind it is reduced
     * (`chooseGuest`). The guest's start wipes first (an account owns the data), then the model publishes
     * the guest while the account is still the barrier's latest account. The guest's hook runs under the
     * guest (WA2): `Loaded(ref(guest))`, not `Held`; its first save is admitted; the next cold launch,
     * again through the driver (`Boot` with the saved guest id), loads the file.
     */
    @Test
    fun c_theWelcomeRaceLoadsTheGuestUnderItsOwnRefAndTheFileSurvivesTheNextLaunch() = runTest {
        // The account's own file, so the wipe has something of the account's to remove.
        seedStampedFor(account, "tt-a1", "tt-a2")
        prepareLaunch()
        val rig = Rig(this, storedGuestId = null)
        installWipeCleaner()
        rig.signInAccount(account.userId)
        assertEquals(listOf<AccountKey>(account.published), rig.publishedAccounts(), "T72 c: the account was not published first")
        assertEquals(account.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 c: the account is not loaded: ${describe(WatchStateOwner.loadStateForTest())}")
        assertEquals(setOf("tt-a1", "tt-a2"), viewIds(), "T72 c: the account's entries were not loaded")

        // The press made on Welcome, reduced after the account was accepted.
        rig.driver.chooseGuest(guest.userId).join()
        runCurrent()

        assertEquals(listOf(account.published, guest.published), rig.publishedAccounts(), "T72 c: publish order account, guest")
        assertEquals(guest.published, IdentityRuntime.snapshot().latestAccount, "T72 c: the barrier's account after the guest's publish")
        val guestLoad = hookLoads.last()
        assertTrue(guestLoad is LoadState.Loaded, "T72 c: the guest's hook left ${describe(guestLoad)}, not Loaded")
        assertEquals(guest.published, loadedAccountOf(guestLoad), "T72 c: the guest's hook loaded under ${describe(guestLoad)}, not ref(guest)")
        assertEquals(guest.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 c: the owner holds ${describe(WatchStateOwner.loadStateForTest())}")
        assertEquals(emptySet<String>(), viewIds(), "T72 c: the account's entries are loaded for the guest")
        assertTrue(quarantinedKeys().isEmpty(), "T72 c: something was quarantined")

        val saveProblem = firstSaveAdmitted("T72 c", "tt-g-new")
        assertEquals(null, saveProblem, "T72 c: " + saveProblem + report())

        // The next cold launch: a fresh barrier, owner and driver over the same storage; the guest id is stored.
        prepareLaunch()
        hookLoads.clear()
        val relaunch = Rig(this, storedGuestId = guest.userId)
        assertEquals(listOf<AccountKey>(guest.published), relaunch.publishedAccounts(), "T72 c: the cold launch's publish")
        assertEquals(guest.published, loadedAccountOf(hookLoads.single()), "T72 c: the cold launch loaded as ${describe(hookLoads.single())}")
        assertEquals(setOf("tt-g-new"), viewIds(), "T72 c: the next cold launch did not load the guest's saved file")
        assertNotNull(readStoredFile(slot), "T72 c: the live file is gone after the next cold launch")
        assertTrue(quarantinedKeys().isEmpty(), "T72 c: the next cold launch quarantined the file")
    }

    /**
     * T72 (d), SYNTHETIC SAFETY TEST (not a production order, section 0b: an account is never published
     * while a guest is current; the model reaches an account only through the guest's sign-out): a guest
     * is current and an account publish is forced by hand (`publishAuth`, no driver). The hook's work
     * account is the published one (WA2), so the load runs only under the account, never under the
     * outgoing guest; its first save is admitted.
     */
    @Test
    fun d_syntheticAnAccountPublishForcedWhileAGuestIsCurrentLoadsOnlyUnderTheAccount() {
        prepareLaunch()
        IdentityImmediate.publishAuth(AuthState.Authenticated(guest.userId, null, true)) {}
        IdentityImmediate.chainEnded()
        assertEquals(guest.published, IdentityRuntime.snapshot().latestAccount, "T72 d: the guest is not current")
        assertEquals(guest.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 d: the guest is not loaded")
        hookLoads.clear()

        IdentityImmediate.publishAuth(AuthState.Authenticated(account.userId, null, false)) {}
        IdentityImmediate.chainEnded()

        assertEquals(1, hookLoads.size, "T72 d: the hook's load ran ${hookLoads.size} times for the forced publish")
        assertEquals(account.published, loadedAccountOf(hookLoads.single()), "T72 d: the forced account's hook loaded as ${describe(hookLoads.single())}, not under ref(account)")
        assertEquals(account.published, loadedAccountOf(WatchStateOwner.loadStateForTest()), "T72 d: the owner holds ${describe(WatchStateOwner.loadStateForTest())}")
        assertEquals(account.published, IdentityRuntime.snapshot().latestAccount, "T72 d: the barrier's account is not the published one")
        assertTrue(quarantinedKeys().isEmpty(), "T72 d: something was quarantined")
        val saveProblem = firstSaveAdmitted("T72 d", "tt-d-new")
        assertEquals(null, saveProblem, "T72 d: " + saveProblem + report())
    }
}
