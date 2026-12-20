package com.nuvio.app.features.watchstate

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityProfileOps
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.RecoveryReason
import com.nuvio.app.core.identity.SelectOrigin
import com.nuvio.app.core.identity.SelectRequest
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.TransitionResult
import com.nuvio.app.core.identity.resetProfilesForTest
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfilePushPayload
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.profiles.ProfileState
import com.nuvio.app.features.watchstate.rules.FileStamp
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * BUG-304 (docs/batch-open-reports-spec-bug304.md, section 9): the wiring of [HeldReloadRealBarrierTest]. The owner's
 * reload requests run through the real `IdentityBarrier.selectProfile` over the real `ProfileRepository` list; the
 * barrier's profile ops are a fake whose fan-out is the owner's load step. Each request is queued when the owner asks
 * for it ([WatchStateOwner.launchReload], with its ticket) and run when the test says ([runNext]); the runner then
 * reports the end the way the production default will (`reportReloadEnded(ticket, refused)`, refused = Preempted,
 * Failed or Requested). Backoffs are recorded by a fake [WatchStateOwner.scheduleBackoff] and fired by the test.
 * Ids are made up.
 */
internal class HeldReloadRealBarrierRig {
    val h = OwnerHarness()
    val account: AccountKey get() = h.account
    val userId: String get() = (h.account as AccountKey.Account).userId
    val token1 get() = AccountToken(h.account, 1)

    val guest = AccountKey.Guest("guest-harness")
    val guestToken = AccountToken(guest, 1)

    class Queued(val request: SelectRequest, val ticket: Long)

    /** A recorded backoff: its delay, its body (fired by [fire]) and the job the fake returned. */
    class Backoff(val delayMs: Long, val body: suspend () -> Unit, val job: Job)

    val results = CopyOnWriteArrayList<TransitionResult>()
    private val queued = ConcurrentLinkedQueue<Queued>()
    val launched = CopyOnWriteArrayList<Queued>()
    private val requestCount = AtomicInteger()
    val requests get() = requestCount.get()
    val backoffs = CopyOnWriteArrayList<Backoff>()
    val delays get() = backoffs.map { it.delayMs }

    /** Every [WatchState] line at Warn or above (the spent-retries warning, T4). */
    val warnings = CopyOnWriteArrayList<String>()
    private val writer = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (severity >= Severity.Warn && message.contains("[WatchState]")) warnings += message
        }
    }

    /** Each token the settle callback received, in order (R8). */
    val settledTokens = CopyOnWriteArrayList<AccountToken>()

    private var savedOps: IdentityProfileOps? = null
    private val savedDeadline = IdentityBarrier.drainDeadlineMs

    fun tearDown() {
        try {
            Logger.setLogWriters(Logger.config.logWriterList.filter { it !== writer })
            IdentityBarrier.drainDeadlineMs = savedDeadline
            savedOps?.let { IdentityBarrier.profileOps = it }
            IdentityImmediate.onAccountTokenSettled = {}
            ProfileRepository.isGuestForTest = null
            ProfileRepository.localUserIdForTest = null
            resetProfilesForTest()
        } finally {
            h.stop()
        }
    }

    fun rows(vararg rows: NuvioProfile?, active: Int = 1, token: AccountToken = token1) = ProfileState(
        profiles = rows.filterNotNull(),
        activeProfile = rows.filterNotNull().firstOrNull { it.profileIndex == active },
        isLoaded = true,
        hasEverSelectedProfile = true,
        listToken = token,
    )

    /**
     * Signed in: the harness started, [loaded] installed through the harness's own apply, then the real
     * ProfileRepository list ([listed], active slot 1) wired under the real barrier.
     */
    fun startSignedIn(listed: List<NuvioProfile> = listOf(h.row(1)), load: Boolean = true): ProfileRef? {
        h.start(rows = listed)
        val ref = if (load) h.load() else null
        resetProfilesForTest()
        ProfileRepository.setStateForTest(rows(*listed.toTypedArray()), userId)
        wire()
        return ref
    }

    /**
     * A guest account: the runtime Open under the guest, the list published by the guest path
     * (`pushProfiles` → `applyPayloadsLocally`, blank ids), nothing loaded yet.
     */
    fun startGuest() {
        h.start()
        IdentityRuntime.setForTest(h.open(1).copy(scope = IdentityScope(guest, 1), latestAccount = guest))
        resetProfilesForTest()
        ProfileRepository.isGuestForTest = true
        ProfileRepository.localUserIdForTest = guest.guestId
        ProfileRepository.setStateForTest(ProfileState(isLoaded = true, hasEverSelectedProfile = true, listToken = guestToken), guest.guestId)
        wire()
        pushGuest(payload(1))
        val row = assertNotNull(ProfileRepository.state.value.profiles.singleOrNull(), "fixture: the guest list has one row")
        assertEquals("", row.id, "fixture: a locally published guest row has a blank id (PR:743)")
        assertEquals(guestToken, ProfileRepository.state.value.listToken, "fixture: the guest list is stamped")
    }

    fun payload(slot: Int, name: String = "G$slot") = ProfilePushPayload(profileIndex = slot, name = name, avatarColorHex = "#1E88E5")

    /** The guest path's local publication (PR:262-270): applyPayloadsLocally and onListPublishedLocked in one commit. */
    fun pushGuest(vararg payloads: ProfilePushPayload) = runBlocking { ProfileRepository.pushProfiles(payloads.toList(), guestToken) }

    /** The real barrier over the real ProfileRepository list: each request is a select on the lane. */
    private fun wire() {
        WatchStateOwner.profileState = { ProfileRepository.state.value }
        savedOps = IdentityBarrier.profileOps
        IdentityBarrier.profileOps = object : IdentityProfileOps {
            override fun listedRows() = ProfileRepository.state.value.profiles
            override fun writeSelection(slot: Int) {}
            override fun fanOut(slot: Int) = WatchStateOwner.load()
            override fun applyActiveRemoved() {}
            override fun isListed(slot: Int) = ProfileRepository.state.value.profiles.any { it.profileIndex == slot }
        }
        WatchStateOwner.launchReload = ::queue
        WatchStateOwner.scheduleBackoff = { delayMs, body -> Job().also { backoffs += Backoff(delayMs, body, it) } }
        IdentityImmediate.onAccountTokenSettled = { token ->
            settledTokens += token
            ProfileRepository.stampListIfCurrent(token)
        }
        Logger.addLogWriter(writer)
    }

    /** The queueing seam: counts the request and keeps it, with its ticket, for [runNext]. */
    fun queue(request: SelectRequest, ticket: Long) {
        requestCount.incrementAndGet()
        val q = Queued(request, ticket)
        launched += q
        queued += q
    }

    val pending: Int get() = queued.size

    fun refused(result: TransitionResult) =
        result is TransitionResult.Preempted || result is TransitionResult.Failed || result is TransitionResult.Requested

    /**
     * Runs the oldest queued request on the real barrier, then (after [beforeReport]) reports its end as the production
     * default will after step 2 (spec section 4, WSO:151 row).
     */
    fun runNext(beforeReport: () -> Unit = {}): TransitionResult {
        val q = assertNotNull(queued.poll(), "a queued reload request to run (requests $requests)")
        val result = runBlocking { withTimeout(10_000) { IdentityBarrier.selectProfile(q.request) } }
        results += result
        beforeReport()
        WatchStateOwner.reportReloadEnded(q.ticket, refused(result))
        return result
    }

    /** Runs the queued requests in order, the ones they lead to included, at most [cap] in all. */
    fun runQueued(cap: Int = 6) {
        while (results.size < cap && queued.isNotEmpty()) runNext()
    }

    /** A user's select of [slot] from the picker (PickerTap); the fake writeSelection is the active slot write. */
    fun userSelect(slot: Int): TransitionResult {
        val request = assertNotNull(ProfileRepository.state.value.displayedRow(slot)?.selectRequest(SelectOrigin.PickerTap), "a stamped row at slot $slot")
        h.activeSlot = slot
        return runBlocking { withTimeout(10_000) { IdentityBarrier.selectProfile(request) } }
    }

    /** A signed-in list publication (the pull path's commit: the list, then onListPublishedLocked). */
    fun publish(vararg listed: NuvioProfile?, token: AccountToken = token1) = IdentityLocks.withCommit {
        ProfileRepository.setStateForTest(rows(*listed, token = token), userId)
        WatchStateOwner.onListPublishedLocked()
    }

    /** The production settle callback for the current token (what a settle to Open runs). */
    fun settle(token: AccountToken = AccountToken(IdentityRuntime.snapshot().latestAccount, IdentityRuntime.authSerial())) =
        ProfileRepository.stampListIfCurrent(token)

    /** An auth window opens and stays open (the barrier's counters kept); with [deadlineMs] a profile select gives up at it. */
    fun holdWindow(deadlineMs: Long = 50) {
        IdentityBarrier.drainDeadlineMs = deadlineMs
        IdentityRuntime.snapshot().let { IdentityRuntime.setForTest(it.copy(window = TransitionKind.AccountPublished, windowsOpened = it.windowsOpened + 1)) }
    }

    fun releaseWindow() = IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(window = null))

    /** Recovery after a failed publish (B20: a profile Begin is refused, "recovery required"). */
    fun enterRecovery() = IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(recovery = RecoveryReason.FailedPublish))

    fun leaveRecovery() = IdentityRuntime.setForTest(IdentityRuntime.snapshot().copy(recovery = null))

    /** Fires a recorded backoff (its delay asserted first): what the timer does when it wakes. */
    fun fire(backoff: Backoff, expectedDelayMs: Long, tag: String) {
        assertEquals(expectedDelayMs, backoff.delayMs, "$tag: the backoff's delay")
        runBlocking { withTimeout(10_000) { backoff.body() } }
    }

    fun foreignFile(slot: Int = 1) =
        h.store.setFile(slot, FakeFile(FileStamp(AccountKey.Account("user-other"), Incarnation.Server("srv-x")), listOf("t-1"), "foreign"))

    fun ref(slot: Int, id: String) = ProfileRef(h.account, slot, Incarnation.Server(id))

    val guestRef get() = ProfileRef(guest, 1, Incarnation.Guest)

    fun assertInstalled(expected: ProfileRef, tag: String) {
        val loaded = assertIs<LoadState.Loaded>(h.loaded(), "$tag: a load installed (results $results)")
        assertEquals(expected, loaded.ref, "$tag: the installed ref")
    }

    fun assertNoBackoff(tag: String) {
        assertTrue(backoffs.isEmpty(), "$tag: no backoff scheduled, got delays $delays")
        assertEquals(null, WatchStateOwner.backoffJobForTest, "$tag: no backoff job")
        assertEquals(3, WatchStateOwner.heldRequestForTest.retriesLeft, "$tag: no refusal retry spent")
    }

    fun assertSpentWarning(tag: String) =
        assertTrue(warnings.any { it.contains("retries spent") && it.contains("slot 1") }, "$tag: the spent-retries warning (T4), got $warnings")

    /** Polls [what] for at most [timeoutMs] (the default launch runs on the owner's own scope). */
    fun waitFor(timeoutMs: Long, what: () -> Boolean): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            if (what()) return true
            Thread.sleep(5)
        }
        return what()
    }
}
