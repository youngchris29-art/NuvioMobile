package com.nuvio.app.features.watched

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.WatchProgressSource
import com.nuvio.app.features.watchprogress.ContinueWatchingNextUp
import com.nuvio.app.features.watching.sync.WatchedSyncAdapter
import com.nuvio.app.features.watchstate.LoadState
import com.nuvio.app.features.watchstate.OwnerFixture
import com.nuvio.app.features.watchstate.ProfileRef
import com.nuvio.app.features.watchstate.SectionResult
import com.nuvio.app.features.watchstate.WatchStateOwner
import com.nuvio.app.features.watchstate.awaitWatchedPersisted
import com.nuvio.app.testing.PersistedSignInKeys
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.Volatile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * O1b B-T2 (spec D3; D1 rev 4.3, the W1-to-W3 window): in barrier mode only the owner's load step
 * loads the watched store, and a legacy write that lands between the load step's `readSlot` and its
 * install (the window D1 names: WA's asynchronous poster action, a legacy pull applying during the
 * apply) is refused and logged; the file stays byte-unchanged and the installed view equals what
 * `readSlot` read. That case fails at any commit where the window is still open (W1 to W3's sections).
 */
class WatchedLazyLoadWipeTest {
    private class QuietAdapter : WatchedSyncAdapter {
        override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> = emptyList()
        override suspend fun push(profileId: Int, items: Collection<WatchedItem>) = Unit
        override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) = Unit
    }

    private val json = Json { encodeDefaults = false }
    private val key = watchedPayloadKey(1)
    private val indexKey = "watched_quarantine_index"
    private lateinit var originalAdapter: WatchedSyncAdapter
    private var savedWriters: List<LogWriter> = emptyList()
    private val lines = CopyOnWriteArrayList<String>()

    /** True only while the injected write runs, so only its own log lines are kept. */
    @Volatile
    private var capturing = false

    @BeforeTest
    fun enter() {
        PersistedSignInKeys.blank("WatchedLazyLoadWipeTest")
        originalAdapter = WatchedRepository.syncAdapter
        WatchedRepository.syncAdapter = QuietAdapter()
        WatchedRepository.clearLocalState()
        cleanWatchedStorage()
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (capturing && "[WatchState]" in message) lines += message
            }
        })
    }

    @AfterTest
    fun leave() {
        try {
            if (savedWriters.isNotEmpty()) Logger.setLogWriters(savedWriters)
            WatchedRepository.syncAdapter = originalAdapter
            // G4: unconditional; exit skips the owner's clear when barrier mode is already off.
            OwnerFixture.exit(slot = 1)
            WatchedRepository.clearLocalState()
            cleanWatchedStorage()
        } finally {
            PersistedSignInKeys.blank("WatchedLazyLoadWipeTest")
        }
    }

    private fun cleanWatchedStorage() {
        WatchedStorage.loadKey(indexKey)?.let { raw -> Json.parseToJsonElement(raw).jsonObject.keys.forEach(WatchedStorage::removeKey) }
        WatchedStorage.removeKey(indexKey)
        WatchedStorage.removeKey(key)
    }

    private fun item(id: String) = WatchedItem(id = id, type = "movie", name = "Movie $id", markedAtEpochMs = 1_700_000_000_000L)

    private fun writeWatchedFile(ids: List<String>): String {
        val raw = json.encodeToString(StoredWatchedPayload(items = ids.map(::item)))
        WatchedStorage.saveKey(key, raw)
        return raw
    }

    @Test
    fun aLegacyWriteBetweenReadSlotAndTheInstallIsRefusedAndTheFileIsUnchanged() {
        writeWatchedFile(listOf("tt-file"))
        val ref = OwnerFixture.enter(slot = 1)
        awaitWatchedPersisted("WatchedLazyLoadWipeTest.aLegacyWriteBetweenReadSlotAndTheInstall(before)")
        val raw = checkNotNull(WatchedStorage.loadKey(key)) { "the watched file is there before the reload" }
        val read = WatchedRepository.ownedWatchedStore.readSlot(1)
        val readIds = (read.decoded as StoredWatchedPayload).items.map { it.id }
        assertEquals(listOf("tt-file"), readIds)

        // The reload's load step: the injected legacy write runs after both readSlots, before the install section.
        WatchStateOwner.beforeInstallForTest = {
            capturing = true
            try {
                WatchedRepository.markWatched(item("tt-injected"), ref)
            } finally {
                capturing = false
            }
        }
        OwnerFixture.loadInApply(1, transitionId = 2)
        WatchStateOwner.beforeInstallForTest = {}
        assertIs<LoadState.Loaded>(WatchStateOwner.loadStateForTest())

        assertTrue(
            lines.any { it.startsWith("[WatchState] section watched.mark: PhaseRejected(") },
            "B-T2: the write during the apply is refused and logged; [WatchState] lines during it: $lines",
        )
        awaitWatchedPersisted("WatchedLazyLoadWipeTest.aLegacyWriteBetweenReadSlotAndTheInstall(after)")
        assertEquals(raw, WatchedStorage.loadKey(key), "B-T2: the watched file is byte-unchanged")
        val view = WatchStateOwner.view.value
        assertEquals(readIds, view.watched.items.map { it.id }, "B-T2: the installed view equals what readSlot read")
        assertTrue(!view.isWatched(WatchStateOwner.displayedActive(OwnerFixture.profiles), "tt-injected", "movie"))
    }

    /** O1b W5: the frame's ref the actions carry (the fixture's row; reloads keep it). */
    private lateinit var fixtureRef: ProfileRef

    /** WR's legacy flows, which stay at their initial empty values in barrier mode (D3). */
    private fun assertFlowsDark(stage: String) {
        assertEquals(WatchedUiState(), WatchedRepository.uiState.value, "B-T2: WR's uiState was assigned ($stage)")
        assertTrue(WatchedRepository.fullyWatchedSeriesKeys.value.isEmpty(), "B-T2: WR's series keys were assigned ($stage)")
    }

    /**
     * Every central entry point and a route per shared caller, against a store the owner has not loaded
     * for the displayed profile: nothing loads, reads are empty, writes are refused and logged, the file
     * is byte-unchanged and the legacy flows stay dark. [loadName]: the load state's name in the log.
     */
    private fun assertCentralEntryPointsInert(stage: String, loadName: String, raw: String?) {
        lines.clear()
        capturing = true
        try {
            val profileId = ProfileRepository.activeProfileId
            WatchedRepository.ensureLoaded()
            WatchedRepository.onProfileChanged(1)
            WatchedRepository.activateSource(WatchProgressSource.TRAKT)
            runBlocking {
                assertFalse(WatchedRepository.refreshForSource(profileId, WatchProgressSource.NUVIO_SYNC), "refreshForSource ($stage)")
                WatchedRepository.pullFromServer(profileId)
                WatchedRepository.forceSnapshotRefreshFromServer(profileId)
            }
            // O1b W5 (D5): the actions with the frame's ref; the series state and the cascade as leaves of a caller's section.
            WatchedRepository.markWatched(item("tt-write"), fixtureRef)
            WatchedRepository.unmarkWatched(item("tt-file"), fixtureRef)
            WatchedRepository.toggleWatched(item("tt-file"), fixtureRef)
            WatchedRepository.inActionSection("watched.fullySeries", fixtureRef) { WatchedRepository.updateFullyWatchedSeries("tt-series", "series", isFullyWatched = true) }
            WatchedRepository.markWatched(item("tt-write")) // without a ref: refused before any section
            val cascade = WatchStateOwner.sectionCurrent("test.cascade") { txn -> WatchedRepository.markFromCompletionLocked(txn, item("tt-cascade"), syncRemote = false) }
            assertTrue(cascade !is SectionResult.Done, "cascade ($stage): $cascade")
        } finally {
            capturing = false
        }
        for (op in listOf("activateSource", "pullFromServer", "forceSnapshotRefreshFromServer")) {
            assertTrue(lines.any { it.startsWith("[WatchState] watched refused op=$op load=$loadName") }, "B-T2: $op not refused and logged ($stage): $lines")
        }
        if (ProfileRepository.activeProfileId == 1 || loadName != "Loaded") {
            assertTrue(lines.any { it.startsWith("[WatchState] watched refused op=refreshForSource load=$loadName") }, "B-T2: refreshForSource not refused ($stage): $lines")
        }
        for (site in listOf("watched.mark", "watched.unmark", "watched.toggle", "watched.fullySeries", "test.cascade")) {
            assertTrue(lines.any { it.startsWith("[WatchState] section $site: ") }, "B-T2: $site not refused and logged ($stage): $lines")
        }
        assertTrue(lines.any { it.startsWith("[WatchState] watched action refused op=watched.mark ref=none") }, "D5: an action without a ref not refused ($stage): $lines")
        // Reads: WR's own and each shared caller's route (Shuffle and the resume prompt read
        // watchPartsNow; CWN and the library rows resolve from the view).
        assertFalse(WatchedRepository.isWatched("tt-file", "movie"), "B-T2: a read saw the file's row ($stage)")
        assertFalse(WatchedRepository.isWatched("tt-write", "movie"), "B-T2: a refused write is visible ($stage)")
        assertFalse(WatchedRepository.isFullyWatchedSeries("tt-series", "series"))
        val (watched, progress) = WatchedRepository.watchPartsNow()
        assertFalse(watched.items.any { it.id == "tt-write" || it.id == "tt-cascade" }, "B-T2: the shared readers' parts hold a refused write ($stage)")
        assertTrue(watched.items.isEmpty(), "B-T2: the shared readers' parts are not empty ($stage): ${watched.items.map { it.id }}")
        assertTrue(progress.entries.isEmpty())
        if (WatchStateOwner.view.value.ref == null) {
            assertTrue(runBlocking { ContinueWatchingNextUp.resolveEntries(10, WatchStateOwner.view.value, emptyList()) }.isEmpty())
        }
        awaitWatchedPersisted("WatchedLazyLoadWipeTest.assertCentralEntryPointsInert($stage)")
        assertEquals(raw, WatchedStorage.loadKey(key), "B-T2: the watched file changed ($stage)")
        assertFlowsDark(stage)
    }

    @Test
    fun theCentralEntryPointsLoadNothingAcrossTheWipeTheHoldAndTheSwitch() {
        val raw = writeWatchedFile(listOf("tt-file"))
        assertFlowsDark("before the load")
        fixtureRef = OwnerFixture.enter(slot = 1)
        assertEquals(listOf("tt-file"), WatchStateOwner.view.value.watched.items.map { it.id })
        assertFlowsDark("load")

        // The wipe's clear step: Unloaded.
        WatchStateOwner.clear()
        WatchedRepository.clearLocalState()
        assertIs<LoadState.Unloaded>(WatchStateOwner.loadStateForTest())
        assertCentralEntryPointsInert("wipe", "Unloaded", raw)

        // Reloaded, then the slot's row leaves the list: Held.
        OwnerFixture.loadInApply(1, transitionId = 2)
        assertEquals(listOf("tt-file"), WatchStateOwner.view.value.watched.items.map { it.id })
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = emptyList(), activeProfile = null)
        IdentityLocks.withCommit { WatchStateOwner.onListPublishedLocked() }
        assertIs<LoadState.Held>(WatchStateOwner.loadStateForTest())
        assertCentralEntryPointsInert("hold", "Held", raw)

        // A switch to slot 2: slot 1's store is not loaded; its file and rows stay out of reach.
        val rows = listOf(OwnerFixture.row(1), OwnerFixture.row(2))
        OwnerFixture.profiles = OwnerFixture.profiles.copy(profiles = rows, activeProfile = rows[1])
        IdentityRuntime.activeSlot = { 2 }
        OwnerFixture.loadInApply(2, transitionId = 3)
        assertEquals(2, (WatchStateOwner.loadStateForTest() as LoadState.Loaded).ref.slot)
        lines.clear()
        capturing = true
        try {
            runBlocking { WatchedRepository.pullFromServer(1) }
        } finally {
            capturing = false
        }
        assertTrue(lines.any { it.startsWith("[WatchState] watched refused op=pullFromServer load=Loaded") }, "B-T2: a pull of slot 1 under slot 2's load: $lines")
        assertFalse(WatchedRepository.isWatched("tt-file", "movie"), "B-T2: slot 1's row visible after the switch")
        awaitWatchedPersisted("WatchedLazyLoadWipeTest.theCentralEntryPointsLoadNothing(switch)")
        assertEquals(raw, WatchedStorage.loadKey(key), "B-T2: slot 1's file changed across the switch")
        assertFlowsDark("switch")
    }

    /** D3: the shared readers read the owner's view in barrier mode; WR's flow is left only as a base-mode fallback. */
    @Test
    fun theSharedReadersNoLongerReadTheDarkFlowInBarrierMode() {
        val root = "src/commonMain/kotlin/com/nuvio/app/features"
        fun uses(path: String) = File("$root/$path").readLines().filter { "WatchedRepository.uiState" in it.substringBefore("//") && !it.trim().startsWith("*") }
        assertEquals(emptyList(), uses("shuffle/ShuffleNextEpisode.kt"))
        assertEquals(emptyList(), uses("watchprogress/ResumePromptRepository.kt"))
        val cwn = uses("watchprogress/ContinueWatchingNextUp.kt")
        assertEquals(1, cwn.size, "$cwn")
        assertTrue("frameHistory ?: WatchedRepository.uiState" in cwn.single(), "CWN keeps the flow only as base mode's fallback: $cwn")
    }

    /**
     * D3, spec 5: the profile fan-out's `watched` step (`TvOsProviderInstaller`, the step body
     * `WatchedRepository.onProfileChanged(profileIndex)`) does nothing in barrier mode, for the loaded
     * slot or another: the owner's load step is the only load. (A JVM pin: the appleTest order suite
     * replaces every step body and is outside this wave's runs.)
     */
    @Test
    fun theFanOutsWatchedStepIsANoOpInBarrierMode() {
        val raw = writeWatchedFile(listOf("tt-file"))
        OwnerFixture.enter(slot = 1)
        val view = WatchStateOwner.view.value
        val load = WatchStateOwner.loadStateForTest()
        for (slot in listOf(1, 2)) WatchedRepository.onProfileChanged(slot)
        assertSame(view, WatchStateOwner.view.value, "the step published")
        assertEquals(load, WatchStateOwner.loadStateForTest())
        assertEquals(1, WatchedRepository.loadedProfileId, "the step loaded another slot")
        awaitWatchedPersisted("WatchedLazyLoadWipeTest.theFanOutsWatchedStepIsANoOpInBarrierMode")
        assertEquals(raw, WatchedStorage.loadKey(key))
        assertFlowsDark("fan-out step")
    }
}

