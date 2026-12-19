package com.nuvio.app.features.watched

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watchstate.LoadState
import kotlinx.coroutines.Job
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import com.nuvio.app.features.watchprogress.toStoredStamp
import com.nuvio.app.features.watching.sync.WatchedDeltaEvent
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchstate.Binding
import com.nuvio.app.features.watchstate.LoadTicket
import com.nuvio.app.features.watchstate.OwnedStoreId
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.PullJobEnd
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.WatchedAdmission
import com.nuvio.app.features.watchstate.awaitOwnerJobsQuiet
import com.nuvio.app.features.watchstate.awaitWatchedScopeQuiet
import com.nuvio.app.features.watchstate.ownerJobsEnded
import com.nuvio.app.features.watchstate.watchedJobToken
import com.nuvio.app.features.watchstate.joinWatchedLaunches
import com.nuvio.app.features.watchstate.watchedObserverJob
import com.nuvio.app.features.watchstate.rules.OwedPullJobOutcome
import com.nuvio.app.features.watchstate.rules.PersistOutput
import com.nuvio.app.features.watchstate.rules.OwedPulls
import com.nuvio.app.features.watchstate.rules.PullDropReason
import com.nuvio.app.testing.PersistedSignInKeys
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.time.Duration.Companion.seconds
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * O1b B-T5 (spec D4, rev 4.4): the watched store's pulls by ticket, its per-store owed jobs, the
 * observer debt and the observer bound to (load seq, source generation), in barrier mode under the
 * owner fixture. Provider adapters are fakes behind WR's two seams; nothing reaches a network.
 */
class WatchedPullObserverTest {
    private class FakeProvider(override val providerId: TrackingProviderId) : TrackingWatchedProvider {
        @Volatile var items: List<WatchedItem> = emptyList()
        @Volatile var extraKeys: Set<String> = emptySet()
        @Volatile var fullyKeys: Set<String>? = null
        @Volatile var fail = false
        @Volatile var pullGate: CompletableDeferred<Unit>? = null
        @Volatile var fullyGate: CompletableDeferred<Unit>? = null
        @Volatile var observed: Flow<Set<String>>? = null
        val keys = MutableStateFlow<Set<String>>(emptySet())
        val pulls = AtomicInteger()
        @Volatile var pullEntered = CompletableDeferred<Unit>()
        @Volatile var fullyEntered = CompletableDeferred<Unit>()

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> {
            pulls.incrementAndGet()
            pullEntered.complete(Unit)
            pullGate?.await()
            if (fail) error("fake pull failure")
            return items
        }

        override suspend fun pullExtraWatchedKeys(profileId: Int): Set<String> = extraKeys

        override suspend fun pullFullyWatchedSeriesKeys(profileId: Int): Set<String>? {
            fullyEntered.complete(Unit)
            fullyGate?.await()
            return fullyKeys
        }

        override fun observeExtraWatchedKeys(profileId: Int): Flow<Set<String>> = observed ?: keys

        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit

        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    /** Nuvio Sync's delta: each pullDelta call takes the next scripted page (empty when none is left). */
    private class FakeNuvio : WatchedSyncAdapter {
        @Volatile var cursor: Long? = 10L
        val pages = ConcurrentLinkedQueue<suspend (Long) -> List<WatchedDeltaEvent>>()
        val deltaCalls = AtomicInteger()

        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()

        override suspend fun getDeltaCursor(profileId: Int): Long? = cursor

        override suspend fun pullDelta(profileId: Int, sinceEventId: Long, limit: Int): List<WatchedDeltaEvent> {
            deltaCalls.incrementAndGet()
            return pages.poll()?.invoke(sinceEventId) ?: emptyList()
        }

        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit

        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val nuvio = FakeNuvio()
    private lateinit var savedSyncAdapter: WatchedSyncAdapter
    private var savedAuth: AuthState? = null

    @Suppress("UNCHECKED_CAST")
    private val authState: MutableStateFlow<AuthState> by lazy {
        AuthRepository::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(AuthRepository) as MutableStateFlow<AuthState>
    }

    private val trakt = FakeProvider(TrackingProviderId.TRAKT).apply { observed = emptyFlow() }
    private val simkl = FakeProvider(TrackingProviderId.SIMKL)
    private val mdbList = FakeProvider(TrackingProviderId.MDBLIST)
    private val fakes = listOf(trakt, simkl, mdbList).associateBy { it.providerId }

    private lateinit var savedProviderFor: (TrackingProviderId) -> TrackingWatchedProvider?
    private lateinit var savedAdapters: () -> List<TrackingWatchedProvider>
    private val savedRetryWait = WatchedRepository.retryWait
    private val writes = AtomicInteger()
    private val ends = CopyOnWriteArrayList<PullJobEnd?>()
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()

    /** The fixture's watched owed-pull runner; each test sets what it does. */
    @Volatile
    private var runner: suspend (Long, Long?, Boolean) -> PullJobEnd? = { _, _, _ -> null }
    private val runnerCalls = AtomicInteger()
    private val realCalls = AtomicInteger()

    private val indexKey = "watched_quarantine_index"

    @BeforeTest
    fun setUp() {
        PersistedSignInKeys.blank("WatchedPullObserverTest")
        IdentityGate.barrierMode = false
        WatchProgressSourceCoordinator.clearLocalState()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        savedProviderFor = WatchedRepository.watchedProviderFor
        savedAdapters = WatchedRepository.watchedAdapters
        savedSyncAdapter = WatchedRepository.syncAdapter
        WatchedRepository.watchedProviderFor = { fakes[it] }
        WatchedRepository.watchedAdapters = { emptyList() }
        countWrites()
    }

    /** Counts the watched queue's writes; attached again after each fixture enter, whose queue reset drops the hook (G5). */
    private fun countWrites() {
        WatchedRepository.ownedWatchedQueue.onOutput = { if (it is PersistOutput.Write) writes.incrementAndGet() }
    }

    @AfterTest
    fun tearDown() {
        try {
            (gates + listOfNotNull(simkl.pullGate, simkl.fullyGate, mdbList.pullGate)).forEach { it.complete(Unit) }
            WatchedRepository.ownedWatchedQueue.onOutput = {}
            // G4: unconditional; exit skips the owner's clear when barrier mode is already off.
            OwnerFixture.exit(slot = 1)
            IdentityGate.barrierMode = false
            savedAuth?.let { authState.value = it }
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            // G6 (round 2): the seams this class sets come back even when a step above throws.
            WatchedRepository.watchedProviderFor = savedProviderFor
            WatchedRepository.watchedAdapters = savedAdapters
            WatchedRepository.retryWait = savedRetryWait
            WatchedRepository.syncAdapter = savedSyncAdapter
            PersistedSignInKeys.blank("WatchedPullObserverTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(watchedPayloadKey(1))
        WatchedStorage.removeKey(watchedPayloadKey(ProfileRepository.activeProfileId))
    }

    // ================================================================================== helpers

    private fun enter(): Long {
        OwnerFixture.enter(slot = 1, watchedPull = { seq, generation, snapshot -> runnerCalls.incrementAndGet(); runner(seq, generation, snapshot) })
        countWrites()
        return assertNotNull(WatchStateOwner.loadedSeq())
    }

    private fun gate() = CompletableDeferred<Unit>().also { gates += it }

    private fun seq(): Long = assertNotNull(WatchStateOwner.loadedSeq())

    private fun watchedTicket(): LoadTicket = assertIs<SectionResult.Done<LoadTicket>>(
        WatchStateOwner.section(Binding.Load(seq()), "test.ticket", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) },
    ).value

    private fun markPulled(ticket: LoadTicket) {
        assertIs<SectionResult.Done<Unit>>(WatchStateOwner.section(Binding.Load(ticket.seq), "test.pulled") { WatchStateOwner.markPulledLocked(ticket) })
    }

    private fun bumpWatchedSource() {
        assertIs<SectionResult.Done<Long>>(
            WatchStateOwner.section(Binding.Load(seq()), "test.source") { WatchStateOwner.bumpSourceGenerationLocked("test.source", OwnedStoreId.Watched) },
        )
    }

    private fun owed() = WatchStateOwner.isPullOwed(OwnedStoreId.Watched)


    private fun eventually(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(condition(), what)
    }

    private fun queueIdle() = eventually("the watched queue went idle") { WatchedRepository.ownedWatchedQueue.accountsWithWork().isEmpty() }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    /** WR's memory: its own state for the active source and the per-source key sets (read under the commit lock). */
    private fun memory(): List<Any?> = IdentityLocks.withCommit {
        fun field(name: String): Any? = WatchedRepository::class.java.getDeclaredField(name).apply { isAccessible = true }.get(WatchedRepository)
        val state = WatchedRepository::class.java.getDeclaredMethod("watchedState").apply { isAccessible = true }.invoke(WatchedRepository)
        listOf(
            state,
            (field("providerFullyWatchedSeriesKeys") as Map<*, *>).toMap(),
            (field("providerExtraWatchedKeys") as Map<*, *>).toMap(),
            field("nuvioFullyWatchedSeriesKeys"),
        )
    }

    private fun file(): String? = WatchedStorage.loadPayload(1)

    private fun viewKeys() = WatchStateOwner.view.value.watched.watchedKeys

    /** A real ticketed pull of the current load, run as the owed job would (the production runner, TvOsProviderInstaller). */
    private fun realPull(): suspend (Long, Long?, Boolean) -> PullJobEnd? = { s, generation, snapshot ->
        realCalls.incrementAndGet()
        WatchedRepository.refreshWatchedFor(s, snapshot, generation = generation).also { ends += it }
    }

    /** 4.22 (C1): a recorded failure of the load: the store is owed and a missed refresh is not covered. */
    private fun failureRecorded() = owed() && !WatchStateOwner.pullCovered(OwnedStoreId.Watched)

    /**
     * The fixture driver's first owed-pull job (the no-op runner) has ended before a test sets its own.
     * Round 2 (2026-12-18): WatchStateOwner's scope has no job left but the driver, in place of a 200 ms sleep.
     */
    private fun settle() {
        // 4.22: the driver's first job at the load's Open must have started, or it can launch after this
        // returns, under the generation before a test's source change (it then takes no ticket, I16).
        eventually("the fixture driver's first owed pull started") { runnerCalls.get() >= 1 }
        awaitOwnerJobsQuiet("the fixture driver's first owed pull")
    }

    // =========================================================================== observer debt

    @Test
    fun staleLoadAndChangedSourceDropBeforeThePhaseAndOweNothing() {
        val first = enter()
        markPulled(watchedTicket())
        var ran = 0

        // A changed source: an emission bound to the old generation drops as SourceChanged, refused phase or not.
        // 4.22: the change itself owes the new source's pull (the generation); that pull applies first, so
        // what is asserted is that the old-source refusal raises no debt of its own.
        val oldSource = watchedTicket()
        bumpWatchedSource()
        markPulled(watchedTicket())
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(oldSource, "test.observer") { ran++ })
        OwnerFixture.reopen()
        assertFalse(owed(), "an old-source refusal owes nothing")
        assertNull(WatchStateOwner.observerApply(oldSource, "test.observer") { ran++ }, "an old-source emission outliving its cancel drops")

        // A stale load: an emission bound to the old seq after an install of a newer one.
        val oldLoad = watchedTicket()
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(seq() > first)
        markPulled(watchedTicket())
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(oldLoad, "test.observer") { ran++ })
        OwnerFixture.reopen()
        assertFalse(owed(), "a stale emission owes nothing")
        assertNull(WatchStateOwner.observerApply(oldLoad, "test.observer") { ran++ })
        assertEquals(0, ran, "no dropped emission applied")

        // Control: an emission of the current load and source applies in Open.
        assertEquals(1, WatchStateOwner.observerApply(watchedTicket(), "test.observer") { 1 })
    }

    @Test
    fun aPhaseRefusalOwesAPullThatOnlyAPullIssuedAfterItClears() {
        enter()
        markPulled(watchedTicket())
        assertFalse(owed())
        val before = watchedTicket()
        OwnerFixture.applying()
        var ran = 0
        assertNull(WatchStateOwner.observerApply(before, "test.observer") { ran++ })
        assertEquals(0, ran)
        assertTrue(owed(), "the refusal of a current emission owes a pull")
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Watched))
        OwnerFixture.reopen()
        assertTrue(owed(), "still owed at the return to Open")
        assertTrue(WatchStateOwner.pullCovered(OwnedStoreId.Watched), "a missed watched refresh is covered while owed")
        markPulled(before)
        assertTrue(owed(), "a pull whose ticket came before the refusal does not cover it")
        markPulled(watchedTicket())
        assertFalse(owed(), "a pull issued after the refusal covers it")
        assertFalse(WatchStateOwner.pullCovered(OwnedStoreId.Watched))
    }

    @Test
    fun aRefusalDuringTheInstallIsMadeMootByTheNewerSeq() {
        val first = enter()
        markPulled(watchedTicket())
        val emission = watchedTicket()
        // The apply of the next load is under way: the emission of the current load is refused by the phase.
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") })
        assertTrue(owed())
        OwnerFixture.reopen()
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(seq() > first)
        assertTrue(owed(), "the newer load owes its own pull")
        markPulled(watchedTicket())
        assertFalse(owed(), "the old load's debt is moot after the install")
        // After the install the old load's emission is stale: no debt, even in a refused phase.
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") })
        OwnerFixture.reopen()
        assertFalse(owed())
    }

    // ============================================================================ owed-pull jobs

    @Test
    fun anOlderPullStillRunningAtTheReturnToOpenThatEndsAfterTheRefusalSchedulesOneMorePull() {
        val first = gate()
        val tickets = CopyOnWriteArrayList<LoadTicket>()
        runner = { s, _, _ ->
            val ticket = assertIs<SectionResult.Done<LoadTicket>>(
                WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) },
            ).value
            tickets += ticket
            if (tickets.size == 1) first.await()
            markPulled(ticket)
            PullJobEnd(ticket.stamp, OwedPullJobOutcome.Succeeded)
        }
        enter()
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the first owed pull issued its ticket") { tickets.size == 1 }
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(tickets[0], "test.observer") { error("applied") })
        // The return to Open finds the same seq's job running: it joins it (4.22 `rewake`), no second
        // job. The final counts cannot show a second one (it would clear the debt, and the first job's
        // late end would then pull nothing), so the watched slot's job is read around the reopen and the request.
        // 4c-9: read before the reopen, whose driver requests asynchronously and could launch beside first.
        val running = assertNotNull(watchedJobToken(), "the first owed pull's job is in the slot")
        OwnerFixture.reopen()
        WatchStateOwner.runOwedPullIfNeeded()
        assertEquals(running, watchedJobToken(), "the return to Open launched a second job instead of joining the running one")
        assertEquals(1, tickets.size)
        first.complete(Unit)
        eventually("the job end issued one more pull") { tickets.size == 2 && !owed() }
        awaitOwnerJobsQuiet("the job end's pull") // round 2: in place of a 300 ms sleep
        assertEquals(2, tickets.size, "exactly one more")
        assertEquals(2, runnerCalls.get())
    }

    /**
     * Round 3 #2 with P16 (L2, 4.23): a failed pull re-requests at its end only for a demand its own attempt
     * could not have served (a debt newer than its ticket), once; a failure of an attempt issued after every
     * demand schedules nothing.
     */
    @Test
    fun repeatedFailedPullsScheduleNothingAtJobEnd() {
        val tickets = CopyOnWriteArrayList<LoadTicket>()
        val release = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        runner = { s, _, _ ->
            val ticket = assertIs<SectionResult.Done<LoadTicket>>(
                WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) },
            ).value
            // Round 3 (3c-4): the gate before the ticket, so a test that has seen ticket n finds release[n].
            val held = gate().also { release += it }
            tickets += ticket
            held.await()
            PullJobEnd(ticket.stamp, OwedPullJobOutcome.Failed)
        }
        enter()
        // (i) A refusal after the running job's ticket: that attempt could not serve it, so its failure re-requests once.
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("pull 1 issued") { tickets.size == 1 }
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(tickets[0], "test.observer") { error("applied") })
        // Round 3 (3c-3): the return to Open joins the running job; read from the job slot around the
        // reopen and the request, in place of a sleep then an absence check. 4c-9: read before the reopen,
        // whose driver requests asynchronously and could launch beside before a later read.
        val running = assertNotNull(watchedJobToken(), "pull 1's job is in the slot")
        OwnerFixture.reopen()
        WatchStateOwner.runOwedPullIfNeeded()
        assertEquals(running, watchedJobToken(), "the return to Open launched a second job instead of joining the running one")
        assertEquals(1, tickets.size, "the return to Open joined the running job")
        release[0].complete(Unit)
        eventually("the failure re-requested for the newer debt") { tickets.size == 2 }
        release[1].complete(Unit) // the re-request's ticket is after the refusal; its failure schedules nothing
        awaitOwnerJobsQuiet("the re-request's failure")
        assertEquals(2, tickets.size, "a failure of an attempt issued after the debt re-requested")
        assertTrue(owed(), "the load still owes its pull (D7's bounded retry is W6's)")
        // (ii) Repeated: each debt raised before its pull's ticket, so each failure schedules nothing at its end.
        repeat(2) { round ->
            val n = tickets.size
            OwnerFixture.applying()
            assertNull(WatchStateOwner.observerApply(tickets.last(), "test.observer") { error("applied") })
            OwnerFixture.reopen()
            WatchStateOwner.runOwedPullIfNeeded()
            eventually("round ${round + 1}: the return pulled") { tickets.size == n + 1 }
            release[n].complete(Unit)
            awaitOwnerJobsQuiet("round ${round + 1}: the failed pull")
            assertEquals(n + 1, tickets.size, "round ${round + 1}: a failure issued after its debt scheduled more")
            assertTrue(owed(), "round ${round + 1}: the load still owes its pull")
        }
    }

    /**
     * O1b 4.22 (F3, replacing 4.14's B-T8): a D7 retry is an owed request, so it pulls through the
     * store's one job, never on its own. The first owed pull fails `Transient` (its `Failed` schedules
     * the retry); the retry's job is held while an observer emission is refused, and the return to
     * `Open` joins it instead of starting a second. Its successful end pulls the debt it could not
     * cover once: three jobs in all, one retry.
     */
    @Test
    fun aRetryIsAnOwedRequestSoDebtRaisedWhileItsJobRanIsPulledOnce() {
        val retryGate = gate()
        val tickets = CopyOnWriteArrayList<LoadTicket>()
        val waits = CopyOnWriteArrayList<kotlin.time.Duration>()
        // The retry fires once the failing job has ended, as the real 60 s wait guarantees.
        WatchedRepository.retryWait = { waits += it; ownerJobsEnded() }
        runner = { s, _, _ ->
            val ticket = assertIs<SectionResult.Done<LoadTicket>>(
                WatchStateOwner.section(Binding.Load(s), "test.job", kind = CommitKind.Start) { WatchStateOwner.ticketLocked(it, OwnedStoreId.Watched) },
            ).value
            tickets += ticket
            when (tickets.size) {
                1 -> WatchedRepository.pullFailed(ticket, com.nuvio.app.features.trakt.TraktTokenUnavailableCause.Transient).let { PullJobEnd(ticket.stamp, OwedPullJobOutcome.Failed) }
                2 -> { retryGate.await(); markPulled(ticket); PullJobEnd(ticket.stamp, OwedPullJobOutcome.Succeeded) }
                else -> { markPulled(ticket); PullJobEnd(ticket.stamp, OwedPullJobOutcome.Succeeded) }
            }
        }
        enter()
        eventually("the owed pull failed and the retry's job issued a ticket") { tickets.size == 2 }
        // Debt raised after the retry job's ticket: a phase refusal of an observer emission.
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(tickets[1], "test.observer") { error("applied") })
        OwnerFixture.reopen()
        // The driver's request at the return to Open joins the running retry job (read at once, as above).
        val retryJob = assertNotNull(watchedJobToken(), "the retry's job is in the slot")
        WatchStateOwner.runOwedPullIfNeeded()
        assertEquals(retryJob, watchedJobToken(), "the return to Open launched a second job instead of joining the retry's")
        assertEquals(2, tickets.size)
        assertTrue(owed())
        retryGate.complete(Unit)
        eventually("the retry job's end pulled the debt once") { tickets.size == 3 && !owed() }
        awaitWatchedScopeQuiet("the retry")
        awaitOwnerJobsQuiet("the retry job's owed pull")
        assertEquals(3, tickets.size, "exactly one more")
        assertEquals(listOf(60.seconds), waits.toList(), "one retry")
    }

    @Test
    fun eachStoreRunsItsOwnOwedJobAndAHungWatchedPullNeverDelaysProgress() {
        val hung = gate()
        val progressRuns = AtomicInteger()
        runner = { _, _, _ -> hung.await(); null }
        OwnerFixture.enter(slot = 1, owedPull = { progressRuns.incrementAndGet() }, watchedPull = { s, g, snapshot -> runnerCalls.incrementAndGet(); runner(s, g, snapshot) })
        countWrites()
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the watched job is running") { runnerCalls.get() >= 1 }
        eventually("the progress job ran while the watched one hangs") { progressRuns.get() >= 1 }
        val runs = progressRuns.get()
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("progress runs again (its job ended)") { progressRuns.get() > runs }
        assertEquals(1, runnerCalls.get(), "the watched job is deduped by store and seq")
        hung.complete(Unit)
    }

    // ======================================================================== ticketed WR pulls

    private fun enterOnSimkl(): Long {
        val s = enter()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        simkl.items = listOf(item("a"))
        val end = runBlocking { WatchedRepository.refreshWatchedFor(s, forceSnapshot = true) }
        assertEquals(OwedPullJobOutcome.Succeeded, end?.outcome, "the seeding pull applied")
        queueIdle()
        assertTrue(item("a").let { watchedItemKey(it.type, it.id) } in viewKeys())
        return s
    }

    /** Coordinator requirement: between the snapshot's fetches, [change] runs; the whole apply drops. */
    private fun assertBetweenFetchesDropsEverything(expected: PullDropReason, change: () -> Unit) {
        enterOnSimkl()
        simkl.items = listOf(item("a"), item("b"))
        simkl.extraKeys = setOf("extra-b")
        simkl.fullyKeys = setOf("series-b")
        val fully = gate().also { simkl.fullyGate = it }
        simkl.fullyEntered = CompletableDeferred()
        // Its own scope: a child of runBlocking would hold runBlocking until the gated pull ends.
        val pull = CoroutineScope(Dispatchers.Default).async { WatchedRepository.refreshWatchedFor(seq(), forceSnapshot = true) }
        runBlocking { withTimeout(10_000) { simkl.fullyEntered.await() } }
        change()
        queueIdle()
        val memory = memory()
        val view = WatchStateOwner.view.value
        val fileBefore = file()
        val writesBefore = writes.get()
        fully.complete(Unit)
        val end = runBlocking { withTimeout(10_000) { pull.await() } }
        assertEquals(OwedPullJobOutcome.Obsolete(expected), end?.outcome)
        queueIdle()
        assertEquals(memory, memory(), "memory is as before the pull")
        assertEquals(view, WatchStateOwner.view.value, "the view is as before the pull")
        assertEquals(fileBefore, file(), "the file is as before the pull")
        assertEquals(writesBefore, writes.get(), "no persist request was made")
    }

    @Test
    fun aProfileSwitchBetweenTheTwoSnapshotFetchesLeavesMemoryViewAndFileAsBefore() {
        assertBetweenFetchesDropsEverything(PullDropReason.StaleLoad) {
            val rowB = OwnerFixture.row(1, "srv-fixture-B")
            OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(rowB), activeProfile = rowB)
            val refB = checkNotNull(ProfileRef.of(OwnerFixture.account, rowB))
            OwnerFixture.writeFile(1, emptyList(), refB.toStoredStamp())
            OwnerFixture.loadInApply(1, transitionId = 2)
            assertEquals(refB, WatchStateOwner.view.value.ref)
        }
    }

    @Test
    fun aSourceChangeBetweenTheTwoSnapshotFetchesLeavesMemoryViewAndFileAsBefore() {
        assertBetweenFetchesDropsEverything(PullDropReason.SourceChanged) {
            assertTrue(WatchedRepository.activateSourceFor(seq(), WatchProgressSource.MDBLIST))
        }
    }

    /**
     * Rev 4.2 (option B), 4.22: a source change while the old source's owed job runs. The transition's
     * request launches the job of the new source's key (the old one is left running unmatched); it
     * applies once. The old job ends `Obsolete(SourceChanged)` and schedules nothing: two pulls in all.
     */
    @Test
    fun aSourceChangeDuringAnOldSourceOwedJobAppliesItsOwnTicketOnceAndTheOldJobSchedulesNothing() {
        val s = enter()
        settle()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        simkl.items = listOf(item("old"))
        mdbList.items = listOf(item("new"))
        simkl.pullGate = gate()
        runner = realPull()
        WatchStateOwner.runOwedPullIfNeeded()
        runBlocking { withTimeout(10_000) { simkl.pullEntered.await() } }

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.MDBLIST))
        val applied = runBlocking { WatchProgressSourceCoordinator.refreshWatchedFor(s, WatchProgressSource.MDBLIST, force = true) }
        assertTrue(applied, "the source change's own pull applied")
        assertFalse(owed(), "and pulled the load")

        simkl.pullGate?.complete(Unit)
        eventually("the old job ended: $ends") { ends.size == 2 }
        assertEquals(listOf(OwedPullJobOutcome.Succeeded, OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged)), ends.map { it?.outcome }, "the change's job, then the old one")
        awaitOwnerJobsQuiet("the old job") // round 2: in place of a 300 ms sleep
        assertEquals(2, realCalls.get(), "the old job and the change's job, and the old job's end scheduled nothing")
        assertEquals(1, simkl.pulls.get())
        assertEquals(1, mdbList.pulls.get(), "two pulls in all")
        val keys = viewKeys()
        assertTrue(watchedItemKey("movie", "new") in keys && watchedItemKey("movie", "old") !in keys, "the new source's rows: $keys")
    }

    /**
     * 4.22: the change's job fails (no cause, so no retry): the failure is recorded and the store stays
     * owed. The old source's job, left running unmatched, then ends `Obsolete`, and an unmatched
     * `Obsolete` end is a `Request(Owed)`: the owed store is pulled once more, which fails the same way
     * and ends with nothing more (a `Failed` end issues nothing). Three pulls in all.
     */
    @Test
    fun aFailureOfTheSourceChangesPullIsPulledOnceMoreAtTheOldJobsEndAndThenNothing() {
        val s = enter()
        settle()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        simkl.pullGate = gate()
        runner = realPull()
        WatchStateOwner.runOwedPullIfNeeded()
        runBlocking { withTimeout(10_000) { simkl.pullEntered.await() } }

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.MDBLIST))
        mdbList.fail = true
        val applied = runBlocking { WatchProgressSourceCoordinator.refreshWatchedFor(s, WatchProgressSource.MDBLIST, force = true) }
        assertFalse(applied)
        assertTrue(failureRecorded(), "the failure is recorded: owed, and a missed refresh is not covered")

        simkl.pullGate?.complete(Unit)
        eventually("the old job ended and its end's pull ran: $ends") { ends.size == 3 }
        awaitOwnerJobsQuiet("the old job and its end's pull") // round 2: in place of a 300 ms sleep
        assertEquals(
            listOf(OwedPullJobOutcome.Failed, OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged), OwedPullJobOutcome.Failed),
            ends.map { it?.outcome },
            "the change's job, the old one, then the one its end issued",
        )
        assertEquals(3, realCalls.get(), "nothing more after the second failure")
        assertEquals(1, simkl.pulls.get())
        assertEquals(2, mdbList.pulls.get())
        assertTrue(failureRecorded(), "the load still owes its pull")
    }

    /**
     * 4.22, the mirror of the test above: the old source's job ends first. Its `Obsolete` end pulls what
     * the store owes (the new source), and the source change's request, arriving while that pull runs,
     * only joins it. MDBList is fetched once; its failure is recorded, the request is told "not
     * refreshed", and the job's `Failed` end issues nothing. Two pulls in all.
     */
    @Test
    fun theOldSourcesJobEndingFirstPullsTheNewSourceOnceAndTheChangesRequestJoinsIt() {
        val s = enter()
        settle()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        simkl.pullGate = gate()
        runner = realPull()
        WatchStateOwner.runOwedPullIfNeeded()
        runBlocking { withTimeout(10_000) { simkl.pullEntered.await() } }

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.MDBLIST))
        mdbList.fail = true
        mdbList.pullGate = gate()
        simkl.pullGate?.complete(Unit)
        eventually("the old job ended: $ends") { ends.size == 1 }
        runBlocking { withTimeout(10_000) { mdbList.pullEntered.await() } }
        assertEquals(2, realCalls.get(), "the old job's end pulled the new source")

        // The change's request, in WR.requestPull's hold (the transition's caller, made synchronously here so it is known to have joined).
        val (handle, binding) = assertIs<WatchedAdmission.Joined>(IdentityLocks.withCommit { WatchStateOwner.requestWatchedLocked(s, sourceMatches = true, snapshot = true) })
        assertEquals(2, realCalls.get(), "the change's request started a second MDBList pull")
        mdbList.pullGate?.complete(Unit)
        assertFalse(OwedPulls.callerResult(binding, runBlocking { withTimeout(10_000) { handle.await() } }), "a failed pull was reported refreshed")
        awaitOwnerJobsQuiet("the old job and its end's pull")
        assertEquals(listOf(OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged), OwedPullJobOutcome.Failed), ends.map { it?.outcome }, "the old job, then the one its end issued")
        assertEquals(2, realCalls.get(), "the Failed end issued a pull")
        assertEquals(1, simkl.pulls.get())
        assertEquals(1, mdbList.pulls.get(), "MDBList was fetched more than once")
        assertTrue(failureRecorded(), "the failure is recorded")
    }

    /**
     * 4.22, the step 1 ruling (I16): a watched job takes a ticket only under its launch generation. The
     * owed job of Simkl's generation is held after its launch and before its seq check; the source
     * changes to MDBList and the transition's request launches the job of the new key. When both run,
     * the first ends with no ticket: the load is fetched once, from MDBList, and owes nothing after.
     */
    @Test
    fun aJobLaunchedBeforeASourceChangeTakesNoTicketSoTheLoadIsFetchedOnce() {
        val s = enter()
        settle()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        mdbList.items = listOf(item("new"))
        val held = gate()
        val pull = realPull()
        runner = { seq, generation, snapshot -> held.await(); pull(seq, generation, snapshot) }
        val before = runnerCalls.get()
        WatchStateOwner.runOwedPullIfNeeded()
        eventually("the Simkl generation's job is held") { runnerCalls.get() == before + 1 }

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.MDBLIST))
        val request = CoroutineScope(Dispatchers.Default).async { WatchProgressSourceCoordinator.refreshWatchedFor(s, WatchProgressSource.MDBLIST, force = true) }
        eventually("the transition's request launched the new key's job") { runnerCalls.get() == before + 2 }
        held.complete(Unit)
        assertTrue(runBlocking { withTimeout(10_000) { request.await() } }, "the new key's job applied")
        eventually("both jobs ended") { ends.size == 2 }
        awaitOwnerJobsQuiet("the two jobs")
        assertEquals(1, ends.count { it == null }, "the old generation's job took a ticket: $ends")
        assertEquals(0, simkl.pulls.get(), "Simkl was fetched")
        assertEquals(1, mdbList.pulls.get(), "the load was fetched more than once")
        assertFalse(owed())
    }

    // ============================================================================ bound observer

    @Test
    fun aSourceSwitchBothWaysStartsAndStopsTheObserverWithoutAReinstall() {
        WatchedRepository.watchedAdapters = { listOf(trakt, simkl, mdbList) }
        val s = enter()
        WatchedRepository.activateSourceFor(s, WatchProgressSource.TRAKT)
        assertEquals(0, simkl.keys.subscriptionCount.value, "Trakt's observer is empty")

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        eventually("Trakt to Simkl starts a real observer in the same load") { simkl.keys.subscriptionCount.value == 1 }
        simkl.items = listOf(item("seen"))
        simkl.keys.value = setOf("alias-1")
        eventually("the emission applied") { "alias-1" in viewKeys() && watchedItemKey("movie", "seen") in viewKeys() }

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.TRAKT))
        eventually("Simkl to Trakt stops it") { simkl.keys.subscriptionCount.value == 0 }
        val memory = memory()
        simkl.keys.value = setOf("alias-2")
        Thread.sleep(200)
        assertEquals(memory, memory(), "a stopped observer applies nothing")

        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        eventually("and back again, still without a reinstall") { simkl.keys.subscriptionCount.value == 1 }
        eventually("the restarted observer applies") { "alias-2" in viewKeys() }
        assertEquals(s, seq(), "one load throughout")
    }

    // ==================================================== 4.15 (B-T5): refusal before a fetch

    /** The observer for Simkl on the current load, subscribed. */
    private fun observingSimkl(): Long {
        WatchedRepository.watchedAdapters = { listOf(trakt, simkl, mdbList) }
        val s = enter()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        eventually("observing") { simkl.keys.subscriptionCount.value == 1 }
        return s
    }

    /**
     * 4.15: a switch started while the observer is mid-collect. The pull in flight finishes and its
     * apply is refused; an emission after the switch began pulls nothing for the outgoing profile.
     */
    @Test
    fun aSwitchStartedMidCollectPullsNothingMoreForTheOutgoingProfile() {
        val s = observingSimkl()
        val inFlight = gate().also { simkl.pullGate = it }
        simkl.pullEntered = CompletableDeferred()
        simkl.items = listOf(item("old"))
        simkl.keys.value = setOf("alias-1")
        runBlocking { withTimeout(5_000) { simkl.pullEntered.await() } }
        val closed = OwnerFixture.applying() // the switch begins: the phase leaves Open, the old load stays Loaded until the install
        inFlight.complete(Unit)
        Thread.sleep(300)
        assertFalse("alias-1" in viewKeys(), "the in-flight pull's apply was not refused")
        simkl.pullGate = null
        simkl.keys.value = setOf("alias-2")
        Thread.sleep(300)
        assertEquals(1, simkl.pulls.get(), "an emission after the switch began pulled for the outgoing profile")
        OwnerFixture.loadInApply(1, transitionId = 2, open = closed)
        assertTrue(seq() > s)
        assertFalse("alias-1" in viewKeys() || "alias-2" in viewKeys(), "the outgoing load's emissions applied")
    }

    /** 4.15: a closed window with the same seq is not a drop: the emission waits and pulls after Open. */
    @Test
    fun aClosedWindowWithTheSameSeqMakesTheEmissionWaitAndPullAfterOpen() {
        val s = observingSimkl()
        OwnerFixture.applying()
        simkl.items = listOf(item("later"))
        simkl.keys.value = setOf("alias-w")
        Thread.sleep(300)
        assertEquals(0, simkl.pulls.get(), "pulled while the phase was closed")
        OwnerFixture.reopen()
        eventually("the emission pulled and applied after Open") { simkl.pulls.get() == 1 && "alias-w" in viewKeys() }
        assertEquals(s, seq())
        assertEquals(1, simkl.keys.subscriptionCount.value, "the observer is still running")
    }

    private fun heldThenEmit(rows: List<NuvioProfile>) {
        observingSimkl()
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows.firstOrNull())
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest())
        simkl.keys.value = setOf("alias-h")
        eventually("the observer ended") { simkl.keys.subscriptionCount.value == 0 }
        assertEquals(0, simkl.pulls.get(), "the emission pulled for a held slot")
        assertFalse("alias-h" in viewKeys())
    }

    /** 4.15: `Loaded -> Held` (the slot left the list): the next emission pulls nothing and the observer ends. */
    @Test
    fun heldBecauseTheSlotLeftTheListTheNextEmissionPullsNothingAndTheObserverEnds() =
        heldThenEmit(listOf(OwnerFixture.row(2)))

    /** 4.15: `Loaded -> Held` (the profile was replaced): the same. */
    @Test
    fun heldBecauseTheProfileWasReplacedTheNextEmissionPullsNothingAndTheObserverEnds() =
        heldThenEmit(listOf(OwnerFixture.row(1, id = "srv-replaced-1")))

    /**
     * 4.15: a stale `refreshWatchedFor` is refused before the provider and settings loads: no fetch,
     * no job end, and it reaches no failure handler (not counted as a Trakt retry).
     */
    @Test
    fun aStaleRefreshWatchedForLoadsNothingFetchesNothingAndIsNotCounted() {
        WatchedRepository.watchedAdapters = { listOf(trakt, simkl, mdbList) }
        val s = enter()
        settle()
        assertTrue(owed() && WatchStateOwner.pullCovered(OwnedStoreId.Watched), "the load owes its pull, with no failure")
        val callsBefore = nuvio.deltaCalls.get()
        TrackingSettingsRepository.clearLocalState()
        try {
            val end = runBlocking { WatchedRepository.refreshWatchedFor(s - 1, forceSnapshot = true) }
            assertNull(end, "a stale seq ended a job")
            assertFalse(TrackingSettingsRepository.isLoaded, "the stale pull loaded the tracking settings")
        } finally {
            TrackingSettingsRepository.ensureLoaded()
        }
        assertEquals(listOf(0, 0, 0), listOf(trakt, simkl, mdbList).map { it.pulls.get() }, "a provider was fetched")
        assertEquals(callsBefore, nuvio.deltaCalls.get(), "Nuvio was fetched")
        // Code review round 2 (2c-5): no "recorded no failure" check here. A stale seq takes no ticket, and
        // the stale rule refuses any failure of a seq that is not loaded, so coverage cannot change.
    }

    /**
     * 4.15: a dropped observer stops only itself. A newer binding (here set directly: in the app the
     * newer start cancels the older job first, so this guards the gap between the drop check and its
     * stop) keeps its job and its binding.
     */
    @Test
    fun aDroppedObserverDoesNotStopANewerOne() {
        val s = observingSimkl()
        val generation = IdentityLocks.withCommit { WatchStateOwner.sourceGenerationLocked(OwnedStoreId.Watched) }
        // The slot is replaced: Loaded -> Held, so the running observer's ticket drops (StaleLoad) at its next emission.
        val replaced = OwnerFixture.row(1, id = "srv-replaced-1")
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = listOf(replaced), activeProfile = replaced)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest())
        // A newer observer's binding and job, as a newer load's start would have set them.
        val newer = Job()
        fun field(name: String) = WatchedRepository::class.java.getDeclaredField(name).apply { isAccessible = true }
        IdentityLocks.withCommit {
            field("observerBinding").set(WatchedRepository, (s + 1) to generation)
            field("extraKeysObserverJob").set(WatchedRepository, newer)
        }
        try {
            simkl.keys.value = setOf("alias-d")
            eventually("the dropped observer ended itself") { simkl.keys.subscriptionCount.value == 0 }
            assertEquals(0, simkl.pulls.get(), "the dropped observer pulled")
            assertTrue(newer.isActive, "the newer observer's job was cancelled")
            assertEquals((s + 1) to generation, IdentityLocks.withCommit { field("observerBinding").get(WatchedRepository) }, "the newer binding was cleared")
        } finally {
            newer.cancel()
        }
    }

    @Test
    fun anInstallCancelsTheObserverAndBindsANewOneToTheNewSeq() {
        WatchedRepository.watchedAdapters = { listOf(trakt, simkl, mdbList) }
        val s = enter()
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        eventually("observing") { simkl.keys.subscriptionCount.value == 1 }
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(seq() > s)
        // The reinstall keeps the store's source from settings; if it is still Simkl the new load observes it again.
        eventually("one observer at most, bound to the new load") { simkl.keys.subscriptionCount.value <= 1 }
        WatchedRepository.activateSourceFor(seq(), WatchProgressSource.SIMKL)
        eventually("observing for the new load") { simkl.keys.subscriptionCount.value == 1 }
        simkl.items = listOf(item("after"))
        simkl.keys.value = setOf("alias-new")
        eventually("the new load's observer applies") { "alias-new" in viewKeys() }
    }

    // ============================================================================ delta by page

    private val pageSize = 900

    private fun event(id: Long) = WatchedDeltaEvent(
        eventId = id, operation = "upsert", contentId = "d$id", contentType = "movie", title = "Delta $id",
        season = null, episode = null, watchedAt = 1_700_000_000_000L + id,
    )

    private fun page(from: Long, count: Int) = (from until from + count).map(::event)

    private fun deltaKey(id: Long) = watchedItemKey("movie", "d$id")

    private fun cursorInMemory(): Long = IdentityLocks.withCommit {
        WatchedRepository::class.java.getDeclaredField("deltaCursorEventId").apply { isAccessible = true }.getLong(WatchedRepository)
    }

    @Suppress("UNCHECKED_CAST")
    private fun keysInMemory(): Set<String> = (memory()[0] as WatchedUiState).watchedKeys

    /** Nuvio Sync signed in, a snapshot pulled with cursor 10: the next unforced pull is a delta from 10. */
    private fun enterOnNuvioDelta(): Long {
        val s = enter()
        settle()
        savedAuth = authState.value
        authState.value = AuthState.Authenticated("delta-user", null, isAnonymous = false)
        WatchedRepository.syncAdapter = nuvio
        WatchedRepository.activateSourceFor(s, WatchProgressSource.NUVIO_SYNC)
        val seeded = runBlocking { WatchedRepository.refreshWatchedFor(s, forceSnapshot = true) }
        assertEquals(OwedPullJobOutcome.Succeeded, seeded?.outcome, "the seeding snapshot applied")
        assertEquals(10L, cursorInMemory())
        assertFalse(owed())
        return s
    }

    /**
     * Spec 4.9 and 4.11, F4 (code round 1): a failure on page 2 keeps page 1 and its cursor in memory (a
     * page with its cursor is a consistent state); the view and the file show page 1, the file's cursor
     * being page 1's end, written in the same request as page 1's marks.
     */
    @Test
    fun deltaAFailureOnPage2KeepsPage1AndItsCursor() {
        val s = enterOnNuvioDelta()
        nuvio.pages += { since -> assertEquals(10L, since); page(11, pageSize) }
        nuvio.pages += { error("page 2 fails") }
        val end = runBlocking { WatchedRepository.refreshWatchedFor(s, forceSnapshot = false) }
        assertEquals(OwedPullJobOutcome.Failed, end?.outcome)
        assertTrue(failureRecorded(), "the failure is recorded")
        assertEquals(910L, cursorInMemory(), "page 1's cursor is kept")
        val keys = keysInMemory()
        assertTrue(deltaKey(11) in keys && deltaKey(910) in keys, "page 1's rows are kept")
        queueIdle()
        assertTrue(deltaKey(11) in viewKeys() && deltaKey(910) in viewKeys(), "the view shows page 1")
        val stored = storedPayload()
        assertTrue(stored.items.any { it.id == "d11" } && stored.items.any { it.id == "d910" }, "the file holds page 1")
        assertEquals(910L, stored.deltaCursorEventId, "the file's cursor is page 1's end, never ahead of its marks")
        // The next pull starts from page 1's end.
        nuvio.pages += { since -> assertEquals(910L, since); page(911, 2) }
        assertEquals(OwedPullJobOutcome.Succeeded, runBlocking { WatchedRepository.refreshWatchedFor(s, forceSnapshot = false) }?.outcome)
        assertEquals(912L, cursorInMemory())
        queueIdle()
        assertTrue("\"d11\"" in file().orEmpty(), "the completed pull persisted what the pull before it applied")
    }

    private val payloadJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun storedPayload(): StoredWatchedPayload = payloadJson.decodeFromString(assertNotNull(file(), "no watched file"))

    /**
     * F4 (code round 1): a same-profile reload between page 1 and page 2 keeps page 1, which the person
     * has already seen, in the view and memory: page 1's section queued it (with its cursor), and the
     * reload reads it through. Before F4 the pages persisted only at the last page and the reload read
     * the old file. The pull's page 2 is then dropped as stale.
     */
    @Test
    fun deltaASameProfileReloadBetweenPagesKeepsPage1() {
        val s = enterOnNuvioDelta()
        val page2Entered = CompletableDeferred<Unit>()
        val page2 = gate()
        nuvio.pages += { page(11, pageSize) }
        nuvio.pages += { page2Entered.complete(Unit); page2.await(); page(911, 5) }
        val pull = CoroutineScope(Dispatchers.Default).async { WatchedRepository.refreshWatchedFor(s, forceSnapshot = false) }
        runBlocking { withTimeout(10_000) { page2Entered.await() } }
        assertTrue(deltaKey(11) in viewKeys(), "page 1 was published before the reload")
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertTrue(assertNotNull(WatchStateOwner.loadedSeq()) > s, "the reload installed a newer load")
        assertTrue(deltaKey(11) in viewKeys() && deltaKey(910) in viewKeys(), "the reload took back page 1 from the view")
        assertTrue(deltaKey(11) in keysInMemory() && deltaKey(910) in keysInMemory(), "the reload took back page 1 from memory")
        assertEquals(910L, cursorInMemory(), "the reload's cursor is page 1's end")
        page2.complete(Unit)
        val end = runBlocking { withTimeout(10_000) { pull.await() } }
        assertIs<OwedPullJobOutcome.Obsolete>(end?.outcome, "page 2 of the old load was not dropped")
        assertFalse(deltaKey(911) in keysInMemory(), "page 2 of the old load applied")
    }

    /** Spec 4.9: a source change between pages drops page 2 and leaves page 1 applied. */
    @Test
    fun deltaASourceChangeBetweenPagesDropsPage2AndLeavesPage1() {
        val s = enterOnNuvioDelta()
        val page2Entered = CompletableDeferred<Unit>()
        val page2 = gate()
        nuvio.pages += { page(11, pageSize) }
        nuvio.pages += { page2Entered.complete(Unit); page2.await(); page(911, 5) }
        val pull = CoroutineScope(Dispatchers.Default).async { WatchedRepository.refreshWatchedFor(s, forceSnapshot = false) }
        runBlocking { withTimeout(10_000) { page2Entered.await() } }
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        page2.complete(Unit)
        val end = runBlocking { withTimeout(10_000) { pull.await() } }
        assertEquals(OwedPullJobOutcome.Obsolete(PullDropReason.SourceChanged), end?.outcome)
        assertEquals(910L, cursorInMemory(), "the cursor stops at page 1's end")
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.NUVIO_SYNC))
        val keys = keysInMemory()
        assertTrue(deltaKey(11) in keys && deltaKey(910) in keys, "page 1 stays applied")
        assertFalse(deltaKey(911) in keys, "page 2 was dropped")
    }

    /** Spec 4.9: the observer debt is cleared only by the section of the last (short or empty) page. */
    @Test
    fun deltaTheObserverDebtIsClearedOnlyAfterTheLastPage() {
        val s = enterOnNuvioDelta()
        val emission = watchedTicket()
        OwnerFixture.applying()
        assertNull(WatchStateOwner.observerApply(emission, "test.observer") { error("applied") })
        OwnerFixture.reopen()
        assertTrue(owed(), "the refusal owes a pull")
        val page2Entered = CompletableDeferred<Unit>()
        val page2 = gate()
        nuvio.pages += { page(11, pageSize) }
        nuvio.pages += { page2Entered.complete(Unit); page2.await(); page(911, 3) }
        val pull = CoroutineScope(Dispatchers.Default).async { WatchedRepository.refreshWatchedFor(s, forceSnapshot = false) }
        runBlocking { withTimeout(10_000) { page2Entered.await() } }
        assertEquals(910L, cursorInMemory(), "page 1 is applied in its own section")
        assertTrue(owed(), "a pull is not complete before its last page")
        page2.complete(Unit)
        assertEquals(OwedPullJobOutcome.Succeeded, runBlocking { withTimeout(10_000) { pull.await() } }?.outcome)
        assertEquals(913L, cursorInMemory())
        assertFalse(owed(), "the last page's section cleared the debt")
    }

    /**
     * 4.22 (I): with the Nuvio source, the store owing nothing and the delta initialized, a non-forced
     * refresh (SyncManager's `pullWatchActivity`, `force = false`) is a sense-2 caller that launches with
     * its own flag and takes the delta pages; a forced one (`refreshActiveWatchSource`) takes the snapshot.
     */
    @Test
    fun deltaANonForcedRefreshOwingNothingKeepsTheDeltaAndAForcedOneTakesTheSnapshot() {
        val s = enterOnNuvioDelta()
        val flags = CopyOnWriteArrayList<Boolean>()
        val pull = realPull()
        runner = { seq, generation, snapshot -> flags += snapshot; pull(seq, generation, snapshot) }
        nuvio.pages += { since -> assertEquals(10L, since); page(11, 2) }
        assertTrue(runBlocking { withTimeout(10_000) { WatchProgressSourceCoordinator.refreshWatchedFor(s, WatchProgressSource.NUVIO_SYNC, force = false) } })
        assertEquals(1, nuvio.deltaCalls.get(), "the non-forced refresh did not take the delta branch")
        assertEquals(12L, cursorInMemory(), "the delta page applied")
        awaitOwnerJobsQuiet("the delta refresh")
        assertTrue(runBlocking { withTimeout(10_000) { WatchProgressSourceCoordinator.refreshWatchedFor(s, WatchProgressSource.NUVIO_SYNC, force = true) } })
        awaitOwnerJobsQuiet("the forced refresh")
        assertEquals(1, nuvio.deltaCalls.get(), "the forced refresh took the delta branch")
        assertEquals(listOf(false, true), flags.toList(), "each refresh launched with its own flag")
        assertFalse(owed())
    }

    // ============================================================================== wipe window

    /**
     * Round 5 #2: a wipe that lands between an activation's unlock and its observer start (here, while
     * the start resolves its adapters) launches nothing on the rebuilt scope: the job belongs to the
     * scope captured in the section, which the wipe cancelled.
     */
    @Test
    fun aWipeBetweenTheUnlockAndTheObserverStartLaunchesNothingOnTheNewScope() {
        val s = enter()
        settle()
        WatchedRepository.activateSourceFor(s, WatchProgressSource.TRAKT)
        val wiped = AtomicInteger()
        WatchedRepository.watchedAdapters = {
            if (wiped.getAndIncrement() == 0) WatchedRepository.clearLocalState()
            listOf(trakt, simkl, mdbList)
        }
        // Round 2, in place of a 300 ms sleep: what the start launched on WR's account scope (the old one
        // and the rebuilt one) has ended, and no observer job is alive.
        assertTrue(joinWatchedLaunches("the start with a wipe inside") { WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL) }.first)
        assertTrue(wiped.get() >= 1, "the wipe ran inside the start")
        assertTrue(watchedObserverJob()?.isActive != true, "an observer job runs after the wipe")
        assertEquals(0, simkl.keys.subscriptionCount.value, "no observer runs on the rebuilt scope")
        // Control: a later start (no wipe) observes again.
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.TRAKT))
        assertTrue(WatchedRepository.activateSourceFor(s, WatchProgressSource.SIMKL))
        eventually("a start with no wipe observes") { simkl.keys.subscriptionCount.value == 1 }
    }
}
