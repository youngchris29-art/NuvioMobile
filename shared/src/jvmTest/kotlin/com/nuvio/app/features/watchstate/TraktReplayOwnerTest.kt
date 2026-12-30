@file:OptIn(ExperimentalCoroutinesApi::class)

package com.nuvio.app.features.watchstate

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.AccountToken
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CredentialContext
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.trakt.PendingStopCodec
import com.nuvio.app.features.trakt.PendingStopRead
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktAuthState
import com.nuvio.app.features.trakt.TraktAuthStorage
import com.nuvio.app.features.trakt.TraktCallOwner
import com.nuvio.app.features.trakt.TraktExternalIds
import com.nuvio.app.features.trakt.TraktPendingScrobbleItem
import com.nuvio.app.features.trakt.TraktPendingScrobbleStop
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopQueue
import com.nuvio.app.features.trakt.TraktPendingScrobbleStopStorage
import com.nuvio.app.features.trakt.TraktPendingStopDrainResult
import com.nuvio.app.features.trakt.TraktPlatformClock
import com.nuvio.app.features.trakt.TraktProgressRepository
import com.nuvio.app.features.trakt.TraktScrobbleEngine
import com.nuvio.app.features.trakt.TraktScrobbleItem
import com.nuvio.app.features.trakt.TraktScrobbleRepository
import com.nuvio.app.features.trakt.TraktScrobbleStopOutbox
import com.nuvio.app.features.trakt.traktRequestLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * O2 Stage B, B2 (docs/batch-open-reports-brief-o2-b2.md section 5): the owned pending-stop replay in barrier
 * mode, on the real queue, the real identity gate and TraktScrobbleRepository's real engine, over
 * [FakeTraktHttps] through [B1bTrackerRig] (Trakt A at slot 1, bearer `access-1`, slug `slug-1`; B at slot 2,
 * `access-2`, `slug-2`). Queue entries are written to the slot's storage by hand; the replay is driven with
 * `replayPendingStops`, the worker's own body (T-B30's fourth case goes through the worker). Every token,
 * slug, id and stamp here is made up.
 *
 * Pauses: a held Trakt answer ([FakeTraktHttps.hold]), a test-held coroutine mutex of the outbox or the queue
 * (waited on by permit count), or, where the code has no suspension between the check before and the write
 * or admission under test, the commit-lock trace hook ([IdentityLocks.lockTraceForTest]) running the change
 * inside that section before its check. A full switch needs the apply lock, which a commit section cannot
 * take, so those cases use the same-slot replacement's Held window ([B1bTrackerRig.holdSlotOneReplaced]) or
 * a Trakt reconnect (a reload of the slot's sign-in, a new generation).
 */
class TraktReplayOwnerTest {
    private val rig = B1bTrackerRig("TraktReplayOwnerTest")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private lateinit var ownerA: PlaybackOwner
    private lateinit var stampA: String
    private val stampB: String = checkNotNull(ProfileRef.of(OwnerFixture.account, OwnerFixture.row(2))).queueStamp()
    private val otherStamp = "account:user-fake-other|1|srv-fake-other"
    private lateinit var originalOut: PrintStream
    private lateinit var tee: Tee

    @Volatile
    private var hookError: Throwable? = null

    @BeforeTest
    fun enter() {
        originalOut = System.out
        tee = Tee(originalOut)
        System.setOut(PrintStream(tee, true, "UTF-8"))
        rig.enter()
        ownerA = rig.ownerA
        stampA = ownerA.ref.queueStamp()
        traktHoldsNothing()
    }

    @AfterTest
    fun leave() {
        try {
            IdentityLocks.lockTraceForTest = null
            IdentityGate.barrierMode = true
            engine.outbox.onProfileChanged() // no open session carries into the next case
            rig.leave()
        } finally {
            System.setOut(originalOut)
        }
    }

    // ── Fixtures ────────────────────────────────────────────────────────────────────────────

    /** stdout, copied: TraktScrobbleRepository's trace lines are printed as `[TraktScrobble] …`. */
    private class Tee(private val through: PrintStream) : OutputStream() {
        private val copy = ByteArrayOutputStream()
        override fun write(b: Int) { through.write(b); synchronized(copy) { copy.write(b) } }
        override fun write(b: ByteArray, off: Int, len: Int) { through.write(b, off, len); synchronized(copy) { copy.write(b, off, len) } }
        override fun flush() = through.flush()
        fun lines(): List<String> = synchronized(copy) { copy.toString(Charsets.UTF_8) }.lines()
    }

    private fun traceLines(): List<String> = tee.lines().filter { "[TraktScrobble]" in it }

    private fun assertTraced(fragment: String, case: String) =
        assertTrue(traceLines().any { fragment in it }, "$case: logged `$fragment`; trace was ${traceLines()}")

    private fun traktHoldsNothing() {
        for (path in listOf("/sync/playback/movies", "/sync/playback/episodes", "/sync/history/movies", "/sync/history/episodes")) {
            rig.trakt.reply(path, 200, "[]")
        }
        rig.trakt.reply("/scrobble/stop", 201, "{}")
        rig.trakt.reply("/scrobble/start", 201, "{}")
    }

    private val engine: TraktScrobbleEngine
        get() = TraktScrobbleRepository::class.java.getDeclaredField("engine").apply { isAccessible = true }
            .get(TraktScrobbleRepository) as TraktScrobbleEngine

    private fun outboxMutex(name: String): Mutex =
        TraktScrobbleStopOutbox::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine.outbox) as Mutex

    private fun queueMutex(): Mutex =
        TraktPendingScrobbleStopQueue::class.java.getDeclaredField("mutex").apply { isAccessible = true }.get(engine.queue) as Mutex

    /** Collectors of `WatchStateOwner.installedSeq`: only the replay's owner wait collects it. */
    private fun ownerWaiters(): Int =
        (WatchStateOwner::class.java.getDeclaredField("_installedSeq").apply { isAccessible = true }.get(WatchStateOwner) as MutableStateFlow<*>)
            .subscriptionCount.value

    private suspend fun awaitOwnerWait(baseline: Int) {
        withTimeout(15_000) { while (ownerWaiters() <= baseline) delay(5) }
    }

    /** As TrackerSendWindowTest's: a coroutine is queued on [mutex] (held by the test); reads the raw permit count. */
    private suspend fun awaitAWaiter(mutex: Mutex, what: String) {
        val field = generateSequence<Class<*>>(mutex.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name.startsWith("_availablePermits") && it.type == Int::class.javaPrimitiveType }
            ?.apply { isAccessible = true }
            ?: error("no permit field on ${mutex.javaClass.name}: the wait cannot be observed")
        withTimeout(15_000) { while (field.getInt(mutex) >= 0) delay(5) }
        assertTrue(field.getInt(mutex) < 0, what)
    }

    /**
     * Runs [change] once, on the thread that takes the commit lock (outermost) with [className].[method] on its
     * stack, inside that section and before its own check. A failure in [change] is kept for [assertHookRan].
     */
    private fun atFirstCommitIn(className: String, method: String, change: () -> Unit): AtomicBoolean {
        val fired = AtomicBoolean(false)
        IdentityLocks.lockTraceForTest = { name ->
            if (name == "commit" && !fired.get() &&
                Thread.currentThread().stackTrace.any { it.className == className && it.methodName == method } &&
                fired.compareAndSet(false, true)
            ) {
                try { change() } catch (error: Throwable) { hookError = error }
            }
        }
        return fired
    }

    private fun assertHookRan(fired: AtomicBoolean, case: String) {
        IdentityLocks.lockTraceForTest = null
        hookError?.let { throw AssertionError("$case: the change in the commit section failed", it) }
        assertTrue(fired.get(), "$case: the section under test was reached")
    }

    private val queueClass = "com.nuvio.app.features.trakt.TraktPendingScrobbleStopQueue"
    private val authClass = "com.nuvio.app.features.trakt.TraktAuthRepository"

    private fun movie(n: Int) = TraktScrobbleItem.Movie(title = "Fake Film $n", year = null, ids = TraktExternalIds(imdb = "tt-fake-$n"))

    private fun entry(
        n: Int,
        stamp: String?,
        slug: String? = "slug-1",
        slot: Int = 1,
        progress: Float = 50f,
        ageMs: Long = 60_000L,
        item: TraktPendingScrobbleItem = TraktPendingScrobbleItem.from(movie(n)),
    ) = TraktPendingScrobbleStop(
        id = "fake-entry-$n",
        profileId = slot,
        itemKey = movie(n).itemKey,
        item = item,
        progress = progress,
        createdAtMs = TraktPlatformClock.nowEpochMs() - ageMs,
        accountSlug = slug,
        ownerStamp = stamp,
    )

    private fun queue(slot: Int, vararg entries: TraktPendingScrobbleStop) =
        TraktPendingScrobbleStopStorage.save(slot, PendingStopCodec.encode(entries.toList()))

    private fun stored(slot: Int): List<TraktPendingScrobbleStop> =
        (PendingStopCodec.decode(TraktPendingScrobbleStopStorage.load(slot), slot) as? PendingStopRead.Decoded)?.entries.orEmpty()

    private fun bytes(slot: Int = 1): String? = TraktPendingScrobbleStopStorage.load(slot)

    private fun stops() = rig.trakt.requestsTo("/scrobble/stop")

    private fun assertNoStop(case: String) = assertEquals(emptyList(), stops().map { it.bearer }, "$case: no /scrobble/stop")

    /** The replay's own Trakt paths: the remote checks, the settings refresh and the send. */
    private fun drainRequests(from: Int = 0) = rig.trakt.requests.drop(from).filter { r ->
        r.path.startsWith("/sync/playback/") || r.path.startsWith("/sync/history/") || r.path == "/users/settings" || r.path == "/scrobble/stop"
    }

    private fun CoroutineScope.replayAsync(slot: Int = 1): Deferred<TraktPendingStopDrainResult> =
        async(Dispatchers.Default) { TraktScrobbleRepository.replayPendingStops(slot) }

    private suspend fun replay(slot: Int = 1) = TraktScrobbleRepository.replayPendingStops(slot)

    private fun holds(owner: PlaybackOwner) = IdentityLocks.withCommit { OwnerGate.holds(owner) }

    /** A Trakt reconnect at slot 1: its sign-in reloaded from storage as the fan-out's step does it (a new generation). */
    private fun reconnectTraktAtSlotOne(token: String, slug: String?) {
        TraktAuthStorage.savePayload(1, json.encodeToString(TraktAuthState(
            accessToken = token, refreshToken = "refresh-$token", tokenType = "bearer",
            createdAt = 4_000_000_000L, expiresIn = 1_000_000_000, username = "user-$token", userSlug = slug,
        )))
        val open = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            open.copy(drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 9)),
        )
        try {
            CredentialContext.during(1) { TraktAuthRepository.onProfileChanged(1, it) }
        } finally {
            IdentityRuntime.setForTest(open)
        }
    }

    /** Slot 1's Trakt account slug not known yet (the connect-time settings fetch failed): the drain must refresh. */
    private fun slugNotKnownYet() {
        reconnectTraktAtSlotOne("access-1", slug = null)
        assertNotNull(TraktAuthRepository.connectionFor(ownerA), "A is connected")
        assertNull(TraktAuthRepository.connectionFor(ownerA)?.accountSlug, "no slug known")
    }

    private val settingsBody = """{"user":{"username":"user-1","ids":{"slug":"slug-1"}}}"""

    /** Slot 2 loads while the runtime is in [open]'s Applying window: Trakt's step first, then the owner, as the fan-out. */
    private fun loadSlotTwoFrom(open: BarrierState) {
        IdentityRuntime.activeSlot = { 2 }
        OwnerFixture.profiles = OwnerFixture.profiles.copy(activeProfile = OwnerFixture.row(2))
        CredentialContext.during(2) { TraktAuthRepository.onProfileChanged(2, it) }
        IdentityLocks.withCommit { ProfileRepository.selectProfile(2) }
        OwnerFixture.loadInApply(
            2, transitionId = 2,
            open = open.copy(scope = IdentityScope(OwnerFixture.account, 2), latestAccount = OwnerFixture.account, epoch = open.epoch.next()),
        )
    }

    // ── Control ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun control_aHoldingOwnersDrainSendsWithItsOwnCredential() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val result = replay(1)
            assertEquals(1, result.sent)
            assertEquals(listOf("access-1"), stops().map { it.bearer })
            assertEquals(emptyList(), stored(1))
            assertTrue(drainRequests().all { it.bearer == "access-1" }, "every replay request carries A's credential")
        }
    }

    // ── T-B5, T-B6 ──────────────────────────────────────────────────────────────────────────

    @Test
    fun tB5_aReplacementDuringTheRemoteCheckSendsNothingThenTheNextOwnersDrainDropsItAsOther() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val held = rig.trakt.hold("/sync/playback/movies", 200, "[]")
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "the drain's remote check is out")
            rig.replaceSlotOne(otherAccount = false)
            held.release()
            assertEquals(0, drain.await().sent)
            assertNoStop("T-B5, A's drain")
            assertEquals(before, bytes(), "T-B5: the entry is kept")
            assertTraced("tracker skipped provider=trakt reason=owner action=stop slot=1", "T-B5: the send's credential read refused")
            // The replacing owner's drain: A's entry is another owner's (Other), dropped while it holds.
            val next = replay(1)
            assertEquals(1, next.dropped)
            assertEquals(emptyList(), stored(1), "T-B5: dropped by the next owner")
            assertNoStop("T-B5, the next owner's drain")
            assertTraced("pending stop dropped reason=owner id=fake-entry-1", "T-B5")
        }
    }

    @Test
    fun tB6_aSwitchJustBeforeTheSendsCredentialReadSendsNothing() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val session = outboxMutex("sessionMutex")
            withTimeout(15_000) { session.lock() }
            val drain = try {
                replayAsync().also {
                    awaitAWaiter(session, "the drain checked Trakt and waits right before its send")
                    rig.switchToSlotTwo()
                }
            } finally {
                session.unlock()
            }
            assertEquals(0, drain.await().sent)
            assertNoStop("T-B6")
            assertTrue(rig.trakt.requests.none { it.bearer == "access-2" }, "T-B6: never B's credential")
            assertEquals(before, bytes(), "T-B6: kept")
        }
    }

    // ── T-B7 (B10): two guest rows of one guest account at one slot ─────────────────────────

    private val guest = AccountKey.Guest("guest-fake")

    private fun loadGuestRow(rowId: String, transitionId: Long): PlaybackOwner {
        val row = OwnerFixture.row(1, id = rowId)
        OwnerFixture.profiles = OwnerFixture.profiles.copy(
            profiles = listOf(row, OwnerFixture.row(2)), activeProfile = row, listToken = AccountToken(guest, 2),
        )
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        OwnerFixture.loadInApply(1, transitionId = transitionId, open = IdentityRuntime.snapshot().let {
            it.copy(scope = IdentityScope(guest, 1), latestAccount = guest, epoch = it.epoch.next())
        })
        return assertNotNull(PlaybackOwner.capture(), "guest row $rowId is loaded")
    }

    /** Guest A queues [entrySlug]'s stop; guest B replaces A at slot 1 and connects Trakt to another account. */
    private fun guestRowReplacedWithAnotherTraktAccount(entrySlug: String?) {
        val first = loadGuestRow("srv-fake-guest-a", transitionId = 3)
        assertEquals(Incarnation.Guest, first.ref.incarnation)
        queue(1, entry(1, first.ref.queueStamp(), slug = entrySlug))
        val second = loadGuestRow("srv-fake-guest-b", transitionId = 4)
        assertEquals(first.ref.queueStamp(), second.ref.queueStamp(), "B10: the two guest rows share a stamp (Same)")
        reconnectTraktAtSlotOne("access-other", "slug-other")
    }

    @Test
    fun tB7_aGuestRowEntryWithTheFirstGuestsSlugIsDroppedByTheSlugRule() = runBlocking {
        withTimeout(60_000) {
            guestRowReplacedWithAnotherTraktAccount(entrySlug = "slug-1")
            val result = replay(1)
            assertEquals(1, result.dropped)
            assertEquals(emptyList(), stored(1), "dropped: queued for another Trakt account")
            assertNoStop("T-B7 (a)")
            assertTraced("queued for another Trakt account", "T-B7 (a)")
        }
    }

    @Test
    fun guestRowEntryWithNoSlugReachesTheReplacingGuest_knownLimit_B10() = runBlocking {
        withTimeout(60_000) {
            guestRowReplacedWithAnotherTraktAccount(entrySlug = null)
            val result = replay(1)
            assertEquals(1, result.sent)
            assertEquals(listOf("access-other"), stops().map { it.bearer }, "B10: guest A's stop reaches guest B's Trakt account")
            assertEquals(emptyList(), stored(1))
        }
    }

    // ── T-B8 (HD = A) ───────────────────────────────────────────────────────────────────────

    @Test
    fun tB8_entriesWithNoStampAreDroppedOnceWhileTheOwnerHoldsAndNotSent() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stamp = null), entry(2, stamp = null))
            assertTrue(holds(ownerA), "A holds")
            val result = replay(1)
            assertEquals(2, result.dropped)
            assertEquals(emptyList(), stored(1))
            assertNoStop("T-B8")
            assertEquals(emptyList(), drainRequests().map { it.path }, "T-B8: no remote check for a dropped entry")
            assertEquals(2, traceLines().count { "pending stop dropped reason=legacy" in it })
            assertEquals(TraktPendingStopDrainResult(), replay(1), "T-B8: once")
            assertEquals(2, traceLines().count { "pending stop dropped reason=legacy" in it })
        }
    }

    // ── T-B10: the settings refresh ─────────────────────────────────────────────────────────

    private fun changeDuringTheSettingsRefresh(change: () -> Unit, case: String) = runBlocking {
        withTimeout(60_000) {
            slugNotKnownYet()
            queue(1, entry(1, stampA, slug = "slug-1"))
            val before = bytes()
            val held = rig.trakt.hold("/users/settings", 200, settingsBody)
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "$case: the refresh is out")
            assertEquals(listOf("access-1"), rig.trakt.requestsTo("/users/settings").map { it.bearer }, "$case: with A's credential")
            change()
            held.release()
            assertEquals(0, drain.await().sent)
            assertEquals(before, bytes(), "$case: nothing removed")
            assertNoStop(case)
            assertTrue(rig.trakt.requests.none { it.path.startsWith("/sync/") }, "$case: the drain stopped at the re-read (no remote check)")
            assertTraced("Trakt account not known yet (kept)", case)
        }
    }

    @Test
    fun tB10Control_anUnknownSlugRefreshedWhileTheOwnerHoldsIsSentWithTheOwnersCredential() = runBlocking {
        withTimeout(60_000) {
            slugNotKnownYet()
            queue(1, entry(1, stampA, slug = "slug-1"))
            rig.trakt.reply("/users/settings", 200, settingsBody)
            val result = replay()
            assertEquals(listOf("access-1"), rig.trakt.requestsTo("/users/settings").map { it.bearer }, "the refresh carries A's credential")
            assertEquals(1, result.sent, "the re-read after the refresh found A's slug: the stop is sent")
            assertEquals(listOf("access-1"), stops().map { it.bearer })
            assertEquals("slug-1", TraktAuthRepository.connectionFor(ownerA)?.accountSlug, "the refreshed slug is stored for A")
        }
    }

    @Test
    fun tB10_aSwitchDuringTheSettingsRefreshKeepsTheEntryAndStopsTheDrain() =
        changeDuringTheSettingsRefresh({ rig.switchToSlotTwo() }, "T-B10, switch")

    @Test
    fun tB10_aReplacedRowDuringTheSettingsRefreshKeepsTheEntryAndStopsTheDrain() =
        changeDuringTheSettingsRefresh({ rig.replaceSlotOne(otherAccount = false) }, "T-B10, replaced row")

    @Test
    fun tB10_aReplacementBeforeTheRefreshsAdmissionSendsNoSettingsGet() = runBlocking {
        withTimeout(60_000) {
            slugNotKnownYet()
            queue(1, entry(1, stampA, slug = "slug-1"))
            val before = bytes()
            val fired = atFirstCommitIn(authClass, "refreshUserSettings") { rig.holdSlotOneReplaced() }
            assertEquals(0, replay(1).sent)
            assertHookRan(fired, "T-B10, admission")
            assertEquals(emptyList(), rig.trakt.requestsTo("/users/settings").map { it.bearer }, "no settings GET")
            assertEquals(before, bytes())
            assertNoStop("T-B10, admission")
            assertTrue(rig.trakt.requests.none { it.path.startsWith("/sync/") }, "the drain stopped")
        }
    }

    // ── T-B11: pending()'s prune ────────────────────────────────────────────────────────────

    private fun expiredAndLive() {
        queue(1, entry(1, stampA, ageMs = 49L * 60 * 60 * 1000), entry(2, stampA))
    }

    @Test
    fun tB11_pendingWhileTheOwnerDoesNotHoldReturnsThePrunedListAndWritesNothing() = runBlocking {
        withTimeout(60_000) {
            expiredAndLive()
            val before = bytes()
            rig.switchToSlotTwo()
            val pending = engine.queue.pending(1, engine.outbox.writerGate(TraktCallOwner.Owned(ownerA)))
            assertEquals(listOf("fake-entry-2"), pending.map { it.id }, "the pruned list")
            assertEquals(before, bytes(), "the prune is not written")
        }
    }

    @Test
    fun tB11_pendingWhileTheOwnerHoldsWritesThePrune() = runBlocking {
        withTimeout(60_000) {
            expiredAndLive()
            val pending = engine.queue.pending(1, engine.outbox.writerGate(TraktCallOwner.Owned(ownerA)))
            assertEquals(listOf("fake-entry-2"), pending.map { it.id })
            assertEquals(listOf("fake-entry-2"), stored(1).map { it.id }, "the prune is written")
        }
    }

    // ── T-B12: each of the drain's removals, the owner changed just before it ───────────────

    /** The owner stops holding inside the removal's own commit section, before its gate (no suspension sits between). */
    private fun removalAfterTheOwnerChanged(entry: TraktPendingScrobbleStop, case: String) = runBlocking {
        withTimeout(60_000) {
            queue(1, entry)
            val before = bytes()
            val fired = atFirstCommitIn(queueClass, "remove") { rig.holdSlotOneReplaced() }
            replay(1)
            assertHookRan(fired, case)
            assertEquals(before, bytes(), "$case: the removal wrote nothing")
            assertNoStop(case)
        }
    }

    @Test
    fun tB12_theUndecodableEntrysRemovalWritesNothingOnceTheOwnerChanged() =
        removalAfterTheOwnerChanged(entry(1, stampA, item = TraktPendingScrobbleItem(kind = "movie")), "T-B12 undecodable")

    @Test
    fun tB12_anotherAccountsEntrysRemovalWritesNothingOnceTheOwnerChanged() =
        removalAfterTheOwnerChanged(entry(1, stampA, slug = "slug-fake-other"), "T-B12 another account")

    @Test
    fun tB12_theOwnerRulesOtherDropWritesNothingOnceTheOwnerChanged() =
        removalAfterTheOwnerChanged(entry(1, otherStamp), "T-B12 owner rule, Other")

    @Test
    fun tB12_theOwnerRulesLegacyDropWritesNothingOnceTheOwnerChanged() =
        removalAfterTheOwnerChanged(entry(1, stamp = null), "T-B12 owner rule, Legacy")

    @Test
    fun tB12_theSupersededRemovalWritesNothingAfterASwitch() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val pausedAt = Instant.fromEpochMilliseconds(TraktPlatformClock.nowEpochMs() - 30_000L)
            val held = rig.trakt.hold(
                "/sync/playback/movies", 200, """[{"paused_at":"$pausedAt","progress":50.0,"movie":{"ids":{"imdb":"tt-fake-1"}}}]""",
            )
            val drain = replayAsync()
            assertTrue(held.awaitArrived())
            rig.switchToSlotTwo()
            held.release()
            val result = drain.await()
            assertEquals(before, bytes(), "the superseded removal wrote nothing")
            assertNoStop("T-B12 superseded")
            // The verdict was reached (the playback read answered) and its refused removal counts nothing.
            assertEquals(0, result.superseded, "a refused removal is not counted")
            assertTrue(rig.trakt.requestsTo("/sync/playback/movies").isNotEmpty(), "the verdict's read went out")
        }
    }

    @Test
    fun tB12_aRetryableAnswerAcrossASwitchCountsNoAttempt() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val held = rig.trakt.hold("/scrobble/stop", 503, "{}")
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "the replay's send is out")
            rig.switchToSlotTwo()
            held.release()
            assertEquals(0, drain.await().sent)
            assertEquals(before, bytes(), "no attempt counted")
            assertEquals(0, stored(1).single().attempts)
            assertEquals(listOf("access-1"), stops().map { it.bearer }, "the one send, made before the switch")
        }
    }

    // ── T-B13 (B9) ──────────────────────────────────────────────────────────────────────────

    @Test
    fun asyncSlotClearErasesWhateverIsThere_knownLimit_B9() = runBlocking {
        withTimeout(60_000) {
            val mutex = queueMutex()
            withTimeout(15_000) { mutex.lock() }
            try {
                TraktAuthRepository.removeStoredProfile(2) // the asynchronous clear, waiting on the queue lock
                awaitAWaiter(mutex, "the slot's clear waits")
                queue(2, entry(7, stampB, slug = "slug-2", slot = 2)) // written before the clear runs
            } finally {
                mutex.unlock()
            }
            withTimeout(15_000) { while (bytes(2) != null) delay(10) }
            assertNull(bytes(2), "B9: erased")
            assertNoStop("T-B13")
        }
    }

    // ── T-B14's replay case ─────────────────────────────────────────────────────────────────

    @Test
    fun tB14_aDrainThatSentThenLostItsOwnerBeforeTheRefreshRefreshesNothing() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val held = rig.trakt.hold("/scrobble/stop", 201, "{}")
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "the replay's send is out")
            rig.switchToSlotTwo()
            val requestId = TraktProgressRepository.requestIdForTest()
            val requests = rig.trakt.requests.size
            held.release()
            assertEquals(1, drain.await().sent, "the drain sent")
            assertEquals(requestId, TraktProgressRepository.requestIdForTest(), "no invalidation")
            assertEquals(emptyList(), rig.trakt.requests.drop(requests).map { it.path }, "no request after the switch")
        }
    }

    // ── T-B24 (a) to (d): a switch during a drain ───────────────────────────────────────────

    private fun assertSwitchedDrainStopped(case: String, before: String?, atSwitch: Int, result: TraktPendingStopDrainResult) {
        val after = drainRequests(from = atSwitch)
        assertTrue(after.all { it.bearer == "access-1" }, "$case: every request after the switch carries A's credential: ${after.map { it.path to it.bearer }}")
        assertNoStop(case)
        assertEquals(before, bytes(), "$case: no gated removal, no count")
        assertEquals(0, result.sent, "$case: the drain stopped")
    }

    private fun switchWhileHeld(path: String, case: String, vararg entries: TraktPendingScrobbleStop) = runBlocking {
        withTimeout(60_000) {
            queue(1, *entries)
            val before = bytes()
            val held = rig.trakt.hold(path, 200, if (path == "/users/settings") settingsBody else "[]")
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "$case: $path is out")
            rig.switchToSlotTwo()
            val atSwitch = rig.trakt.requests.size
            held.release()
            assertSwitchedDrainStopped(case, before, atSwitch, drain.await())
        }
    }

    @Test
    fun tB24a_aSwitchDuringTheMoviesGetStopsTheDrain() =
        switchWhileHeld("/sync/playback/movies", "T-B24 (a)", entry(1, stampA), entry(2, stampA))

    @Test
    fun tB24b_aSwitchDuringTheHistoryGetStopsTheDrain() =
        switchWhileHeld("/sync/history/movies", "T-B24 (b)", entry(1, stampA, progress = 90f), entry(2, stampA, progress = 90f))

    @Test
    fun tB24c_aSwitchDuringTheSettingsRefreshStopsTheDrain() {
        slugNotKnownYet()
        switchWhileHeld("/users/settings", "T-B24 (c)", entry(1, stampA), entry(2, stampA))
    }

    @Test
    fun tB24d_aSwitchDuringAQueueReadStopsTheDrain() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA), entry(2, stampA))
            val before = bytes()
            val held = rig.trakt.hold("/sync/history/movies", 200, "[]")
            val drain = replayAsync()
            assertTrue(held.awaitArrived())
            val mutex = queueMutex()
            withTimeout(15_000) { mutex.lock() }
            val atSwitch = try {
                held.release()
                awaitAWaiter(mutex, "the drain's queue read before the send waits")
                rig.switchToSlotTwo()
                rig.trakt.requests.size
            } finally {
                mutex.unlock()
            }
            assertSwitchedDrainStopped("T-B24 (d)", before, atSwitch, drain.await())
        }
    }

    // ── T-B30 (IZ = A): the replay waits for its slot's owner ───────────────────────────────

    @Test
    fun tB30_anOwnerThatLoadsAtTheRequestedSlotDuringTheWaitIsDrained() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val baseline = ownerWaiters()
            OwnerFixture.applying()
            assertNull(PlaybackOwner.capture(), "not loaded yet: phase Applying")
            val drain = replayAsync()
            awaitOwnerWait(baseline)
            assertEquals(emptyList(), drainRequests().map { it.path }, "nothing runs during the wait")
            OwnerFixture.reopen()
            val result = drain.await()
            assertEquals(1, result.sent)
            assertEquals(listOf("access-1"), stops().map { it.bearer })
            assertEquals(emptyList(), stored(1))
            assertTrue(traceLines().none { "site=replay" in it }, "no skip line")
        }
    }

    @Test
    fun tB30_aLoadAtAnotherSlotEndsTheWaitAsSlotChanged() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val baseline = ownerWaiters()
            val open = OwnerFixture.applying()
            val drain = replayAsync()
            awaitOwnerWait(baseline)
            loadSlotTwoFrom(open)
            assertEquals(2, PlaybackOwner.capture()?.ref?.slot, "B is loaded")
            assertEquals(TraktPendingStopDrainResult(), drain.await(), "no drain")
            assertTraced("[WatchState] tracker skipped reason=slotChanged provider=trakt site=replay slot=1", "T-B30 slotChanged")
            assertEquals(emptyList(), drainRequests().map { it.path to it.bearer }, "no request")
            assertEquals(before, bytes())
        }
    }

    @Test
    fun tB30_noLoadWithinTheBoundEndsTheWaitAsUnowned() = runTest {
        // Virtual time: the wait's withTimeoutOrNull runs on this test's dispatcher, so 30 s pass without sleeping.
        queue(1, entry(1, stampA))
        val before = bytes()
        OwnerFixture.applying()
        val wallStart = System.nanoTime()
        val result = TraktScrobbleRepository.replayPendingStops(1)
        val wallMs = (System.nanoTime() - wallStart) / 1_000_000
        assertEquals(30_000L, testScheduler.currentTime, "the wait ran its full 30 s bound (virtual)")
        assertTrue(wallMs < 10_000, "no real 30 s wait: $wallMs ms")
        OwnerFixture.reopen()
        assertEquals(TraktPendingStopDrainResult(), result, "no drain")
        assertTraced("[WatchState] tracker skipped reason=unowned provider=trakt site=replay slot=1", "T-B30 unowned")
        assertEquals(emptyList(), drainRequests().map { it.path }, "no request")
        assertEquals(before, bytes())
    }

    @Test
    fun tB30_aSecondRequestForAnotherSlotDuringTheWaitDrainsThatSlotWithItsOwnOwner() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            queue(2, entry(2, stampB, slug = "slug-2", slot = 2))
            val slotOne = bytes(1)
            val baseline = ownerWaiters()
            val open = OwnerFixture.applying()
            TraktScrobbleRepository.requestPendingStopReplay(1) // the worker's replay of slot 1 waits
            awaitOwnerWait(baseline)
            TraktScrobbleRepository.requestPendingStopReplay(2) // queued behind it (conflated)
            loadSlotTwoFrom(open)
            withTimeout(20_000) { while (stops().isEmpty() || bytes(2) != null) delay(20) }
            assertTraced("[WatchState] tracker skipped reason=slotChanged provider=trakt site=replay slot=1", "the first wait")
            assertEquals(listOf("access-2"), stops().map { it.bearer }, "slot 2's entry, sent with B's credential")
            assertNull(bytes(2), "slot 2 drained")
            assertEquals(slotOne, bytes(1), "slot 1's entry kept")
            assertTrue(drainRequests().none { it.bearer == "access-1" }, "nothing for slot 1")
        }
    }

    @Test
    fun tB30_baseModeDrainsAsTheSlot() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stamp = null)) // composeApp's entries carry no stamp
            IdentityGate.barrierMode = false
            val result = try {
                replay(1)
            } finally {
                IdentityGate.barrierMode = true
            }
            assertEquals(1, result.sent, "the Slot drain runs as at beta.30")
            assertEquals(listOf("access-1"), stops().map { it.bearer })
            assertEquals(emptyList(), stored(1))
        }
    }

    // ── T-B31, T-B32, T-B34: the one sign-in ────────────────────────────────────────────────

    private fun reconnectBetweenTheChecksAndTheSend(token: String, slug: String, case: String) = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA))
            val before = bytes()
            val held = rig.trakt.hold("/sync/history/movies", 200, "[]")
            val drain = replayAsync()
            assertTrue(held.awaitArrived(), "$case: the last remote check is out")
            reconnectTraktAtSlotOne(token, slug)
            held.release()
            assertEquals(0, drain.await().sent)
            assertNoStop(case)
            assertEquals(before, bytes(), "$case: kept")
            assertTraced("tracker skipped provider=trakt reason=owner action=stop slot=1", "$case: the send refused the new sign-in")
            if (token != "access-1") assertTrue(rig.trakt.requests.none { it.bearer == token }, "$case: nothing with the new sign-in")
        }
    }

    @Test
    fun tB31_aReconnectToTheSameAccountBetweenTheChecksAndTheSendSendsNothing() =
        reconnectBetweenTheChecksAndTheSend("access-1", "slug-1", "T-B31 same account")

    @Test
    fun tB31_aReconnectToAnotherAccountBetweenTheChecksAndTheSendSendsNothing() =
        reconnectBetweenTheChecksAndTheSend("access-other", "slug-other", "T-B31 another account")

    @Test
    fun tB32_aReconnectToAnotherAccountBeforeTheSlugReadKeepsTheEntry() = runBlocking {
        withTimeout(60_000) {
            queue(1, entry(1, stampA, slug = "slug-1"))
            val before = bytes()
            val drainLock = outboxMutex("drainMutex")
            withTimeout(15_000) { drainLock.lock() }
            val drain = try {
                replayAsync().also {
                    awaitAWaiter(drainLock, "the drain's credential is issued; it waits before the slug read")
                    reconnectTraktAtSlotOne("access-other", "slug-other")
                }
            } finally {
                drainLock.unlock()
            }
            val result = drain.await()
            assertEquals(0, result.dropped, "Refused: kept, not dropped")
            assertEquals(before, bytes(), "T-B32: kept")
            assertNoStop("T-B32")
            assertTraced("Trakt account not known yet (kept)", "T-B32")
            assertEquals(emptyList(), drainRequests().map { it.path to it.bearer }, "T-B32: no request")
        }
    }

    @Test
    fun tB34_aReconnectBeforeTheRefreshsAdmissionSendsNoSettingsGet() = runBlocking {
        withTimeout(60_000) {
            slugNotKnownYet()
            queue(1, entry(1, stampA, slug = "slug-1"))
            val before = bytes()
            val fired = atFirstCommitIn(authClass, "refreshUserSettings") { reconnectTraktAtSlotOne("access-1", slug = null) }
            assertEquals(0, replay(1).sent)
            assertHookRan(fired, "T-B34")
            assertEquals(emptyList(), rig.trakt.requestsTo("/users/settings").map { it.bearer }, "T-B34: no settings GET")
            assertNull(TraktAuthRepository.connectionFor(ownerA)?.accountSlug, "T-B34: nothing stored")
            assertEquals(before, bytes(), "T-B34: kept")
            assertNoStop("T-B34")
            assertTrue(rig.trakt.requests.none { it.path.startsWith("/sync/") }, "T-B34: the drain ended")
        }
    }

    // ── T-B33 and openFor by owner ──────────────────────────────────────────────────────────

    @Test
    fun tB33_anOtherEntryUnderTheOwnersOpenSessionIsKeptThenDroppedOnceItCloses() = runBlocking {
        withTimeout(60_000) {
            TraktScrobbleRepository.scrobbleStart(ownerA, movie(1), 5f)
            queue(1, entry(1, otherStamp))
            val before = bytes()
            replay(1)
            assertEquals(before, bytes(), "T-B33: skipped and kept while A's session is open")
            assertTrue(traceLines().none { "pending stop dropped" in it })
            engine.outbox.onProfileChanged() // the session closes
            val result = replay(1)
            assertEquals(1, result.dropped)
            assertEquals(emptyList(), stored(1))
            assertTraced("pending stop dropped reason=owner id=fake-entry-1", "T-B33")
            assertNoStop("T-B33")
        }
    }

    @Test
    fun openFor_aReplacedRowsOpenSessionDoesNotStopTheOwnersDrain() = runBlocking {
        withTimeout(60_000) {
            TraktScrobbleRepository.scrobbleStart(ownerA, movie(1), 5f)
            rig.replaceSlotOne(otherAccount = false)
            val replacing = assertNotNull(PlaybackOwner.capture())
            queue(1, entry(1, replacing.ref.queueStamp()))
            val result = replay(1)
            assertEquals(1, result.sent, "A's open session is not the replacing owner's")
            assertEquals(listOf("access-1"), stops().map { it.bearer })
            assertEquals(emptyList(), stored(1))
        }
    }

    @Test
    fun openFor_theOwnersOwnOpenSessionSkipsItsEntry() = runBlocking {
        withTimeout(60_000) {
            TraktScrobbleRepository.scrobbleStart(ownerA, movie(1), 5f)
            queue(1, entry(1, stampA))
            val before = bytes()
            assertEquals(0, replay(1).sent)
            assertNoStop("own open session")
            assertEquals(before, bytes(), "kept for after the session")
        }
    }

    // ── The progress refresh after a stop, inside a Trakt rate limit ─────────────────────────

    /** [stop] sends one real stop: its own progress refresh sends nothing in the window, and reads again after it. */
    private suspend fun assertTheStopsRefreshWaits(stop: suspend (Int) -> Unit) {
        var now = 1_700_000_000_000L
        traktRequestLimits.nowEpochMs = { now }
        try {
            traktRequestLimits.record(checkNotNull(TraktAuthRepository.credentialFor(ownerA)), 429, emptyMap())
            stop(1)
            assertEquals(1, stops().size, "the stop itself still goes out")
            assertEquals(emptyList(), afterTheLastStop(), "inside the window")
            now += 300_000L
            stop(2)
            assertEquals(2, stops().size)
            assertTrue("/sync/playback/movies" in afterTheLastStop(), "control, after the window: ${afterTheLastStop()}")
        } finally {
            traktRequestLimits.clearForTest()
        }
    }

    private fun afterTheLastStop(): List<String> = rig.trakt.requests.map { it.path }.takeLastWhile { it != "/scrobble/stop" }

    @Test
    fun aLiveStopsProgressRefreshWaitsOutARateLimit() = runBlocking {
        withTimeout(60_000) { assertTheStopsRefreshWaits { n -> TraktScrobbleRepository.scrobbleStop(ownerA, movie(n), 50f) } }
    }

    @Test
    fun aReplayedStopsProgressRefreshWaitsOutARateLimit() = runBlocking {
        withTimeout(60_000) {
            assertTheStopsRefreshWaits { n ->
                queue(1, entry(n, stampA))
                assertEquals(1, replay().sent)
            }
        }
    }
}
