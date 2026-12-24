package com.nuvio.app.features.home

import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.collection.Collection
import com.nuvio.app.features.collection.CollectionFolder
import com.nuvio.app.features.collection.CollectionRepository
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * S3 revision 3a (BUG-248, KD = B): what a settled clear leaves behind while the catalog rows are
 * hidden. The clear keeps `definitions` and hides the rows; every reader other than the published
 * catalog list and the reorders' index space acts as at the base (I8), and a reorder moves only the
 * shown rows, among the shown positions (I9).
 *
 * The fixture is delivered as the app does (`syncCatalogs`, then `syncCollections`): stored order
 * C1 0, A1 1, C2 2, A2 3, C3 4, where A1 and A2 are one add-on's catalogs and C1 to C3 are
 * collections, with stored titles and an off state on A2. A case marked "equals the base" runs the
 * same step once hidden and once with the flag never set, and compares the stored payload,
 * `snapshot()`, `exportToSyncPayload()` and the save count.
 */
class HomeCatalogSettingsHiddenRowsTest {

    /** A colon id by default; the pull case also runs a plain one (see there). */
    private var addonId = "foo:sub"
    private val a1 get() = "$addonId:movie:a1"
    private val a2 get() = "$addonId:movie:a2"
    private val c1 = "collection_c1"
    private val c2 = "collection_c2"
    private val c3 = "collection_c3"
    private val collections = listOf("c1", "c2", "c3").map { id ->
        Collection(id = id, title = id.uppercase(), folders = listOf(CollectionFolder(id = "f-$id", title = "Folder")))
    }
    private var saves = 0

    @Volatile private var holdArmed = false
    @Volatile private var holding = false
    @Volatile private var releaseHold = false
    @Volatile private var clearDone = false

    private val fixturePayload get() = """
        {"heroEnabled":true,"showCatalogType":true,"hideUnreleasedContent":false,
         "hideCatalogUnderline":false,"hideDiscover":false,"items":[
          {"key":"$c1","customTitle":"Firsts","enabled":true,"heroSourceEnabled":false,"order":0,"addonId":""},
          {"key":"$a1","customTitle":"Alpha","enabled":true,"heroSourceEnabled":true,"order":1,"addonId":"$addonId"},
          {"key":"$c2","customTitle":"","enabled":true,"heroSourceEnabled":false,"order":2,"addonId":""},
          {"key":"$a2","customTitle":"Beta","enabled":false,"heroSourceEnabled":true,"order":3,"addonId":"$addonId"},
          {"key":"$c3","customTitle":"","enabled":true,"heroSourceEnabled":false,"order":4,"addonId":""}
        ]}
    """.trimIndent()

    @BeforeTest
    fun setUp() {
        reset()
        HomeCatalogSettingsRepository.saveObserver = { saves += 1 }
    }

    @AfterTest
    fun tearDown() {
        HomeCatalogSettingsRepository.saveObserver = null
        HomeCatalogSettingsRepository.clearLocalState()
        HomeCatalogSettingsStorage.savePayload("")
        CollectionRepository.setCollections(emptyList())
        CollectionRepository.clearLocalState()
    }

    private fun reset() {
        HomeCatalogSettingsRepository.clearLocalState()
        CollectionRepository.clearLocalState()
        CollectionRepository.setCollections(emptyList())
        HomeCatalogSettingsStorage.savePayload("")
        saves = 0
    }

    private fun addon(manifestId: String = addonId, catalogIds: List<String> = listOf("a1", "a2")): ManagedAddon {
        val url = "https://example.com/${manifestId.replace(':', '_')}/manifest.json"
        val manifest = AddonManifest(
            id = manifestId, name = "Addon $manifestId", description = "", version = "1.0.0",
            resources = listOf(AddonResource(name = "catalog", types = listOf("movie"))),
            types = listOf("movie"),
            catalogs = catalogIds.map { AddonCatalog(type = "movie", id = it, name = it) },
            transportUrl = url,
        )
        return ManagedAddon(manifestUrl = url, manifest = manifest, enabled = true)
    }

    /** The fixture, delivered as the app does; then, when [hide], the settled clear. Saves start at 0. */
    private fun seed(hide: Boolean) {
        reset()
        HomeCatalogSettingsStorage.savePayload(fixturePayload)
        HomeCatalogSettingsRepository.clearLocalState()
        CollectionRepository.setCollections(collections)
        HomeCatalogSettingsRepository.syncCatalogs(listOf(addon()))
        HomeCatalogSettingsRepository.syncCollections(CollectionRepository.collections.value)
        assertEquals(listOf(c1, a1, c2, a2, c3), keys(), "precondition: the stored order")
        if (hide) {
            HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
            assertEquals(listOf(c1, c2, c3), keys(), "precondition: the catalog rows are hidden")
        }
        saves = 0
    }

    private fun keys() = HomeCatalogSettingsRepository.uiState.value.items.map { it.key }

    private fun catalogRowKeys() =
        HomeCatalogSettingsRepository.uiState.value.items.filterNot { it.isCollection }.mapTo(mutableSetOf()) { it.key }

    private fun orders() = HomeCatalogSettingsRepository.snapshot().preferences.mapValues { it.value.order }

    private fun exported(key: String) =
        HomeCatalogSettingsRepository.exportToSyncPayload().items.single { it.key == key }

    private data class Written(
        val stored: String?,
        val snapshot: HomeCatalogSettingsSnapshot,
        val export: SyncHomeCatalogPayload,
        val saves: Int,
    )

    private fun written() = Written(
        stored = HomeCatalogSettingsStorage.loadPayload(),
        snapshot = HomeCatalogSettingsRepository.snapshot(),
        export = HomeCatalogSettingsRepository.exportToSyncPayload(),
        saves = saves,
    )

    private fun assertEqualsBase(step: String, action: () -> Unit) {
        seed(hide = true)
        action()
        val hidden = written()
        seed(hide = false)
        action()
        val base = written()
        assertEquals(base, hidden, "$step while hidden must write exactly what the base writes")
    }

    private fun waitFor(timeout: Duration = 10.seconds, condition: () -> Boolean): Boolean {
        val mark = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (mark.elapsedNow() > timeout) return false
        }
        return true
    }

    @Test
    fun syncCatalogsDecisionTable() {
        for (settled in listOf(false, true)) for (incomingPresent in listOf(false, true))
        for (held in listOf(false, true)) for (flagBefore in listOf(false, true)) {
            val case = "settled=$settled incoming=${if (incomingPresent) "present" else "empty"} " +
                "definitions=${if (held) "held" else "empty"} flagBefore=$flagBefore"
            reset()
            HomeCatalogSettingsStorage.savePayload(fixturePayload)
            HomeCatalogSettingsRepository.clearLocalState()
            CollectionRepository.setCollections(collections)
            if (held) HomeCatalogSettingsRepository.syncCatalogs(listOf(addon()))
            HomeCatalogSettingsRepository.syncCollections(CollectionRepository.collections.value)
            if (flagBefore) HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
            saves = 0

            HomeCatalogSettingsRepository.syncCatalogs(if (incomingPresent) listOf(addon()) else emptyList(), settled)

            val hides = settled && !incomingPresent
            val refused = !settled && !incomingPresent && held
            val flagAfter = if (hides) true else if (refused) flagBefore else false
            val definitionsKnown = if (hides || refused) held else incomingPresent
            assertEquals(if (hides || refused) 0 else 1, saves, "$case: save count")
            assertEquals(
                if (definitionsKnown && !flagAfter) setOf(a1, a2) else emptySet(),
                catalogRowKeys(),
                "$case: catalog rows shown",
            )
            // The export takes A1's ids from `definitions` when they are known, else from the key split.
            assertEquals(
                if (definitionsKnown) Triple(addonId, "movie", "a1") else Triple("foo", "sub", "movie:a1"),
                exported(a1).let { Triple(it.addonId, it.type, it.catalogId) },
                "$case: definitions ${if (definitionsKnown) "kept" else "not known"}",
            )
            assertEquals(setOf(c1, c2, c3), keys().toSet() - setOf(a1, a2), "$case: the collections stay")
        }
    }

    /**
     * Runs for a plain add-on id and a colon one. A key with more than two colons is kept by the
     * pull whether or not `definitions` know it, so only the plain id shows that a clear must keep
     * `definitions` for the pull to keep the hidden rows' settings.
     */
    @Test
    fun pullOmittingHiddenRowsKeepsTheirSettings() {
        for (id in listOf("plain", "foo:sub")) {
            addonId = id
            pullOmittingHiddenRowsKeepsTheirSettingsFor(id)
        }
        addonId = "foo:sub"
    }

    private fun pullOmittingHiddenRowsKeepsTheirSettingsFor(id: String) {
        seed(hide = true)
        fun assertCatalogSettingsExported(step: String) {
            assertEquals(Triple("Alpha", true, 1), exported(a1).let { Triple(it.customTitle, it.enabled, it.order) }, "$id, $step: A1")
            assertEquals(Triple("Beta", false, 3), exported(a2).let { Triple(it.customTitle, it.enabled, it.order) }, "$id, $step: A2")
        }
        assertCatalogSettingsExported("hidden")

        HomeCatalogSettingsRepository.applyFromRemote(
            SyncHomeCatalogPayload(
                items = listOf("c1" to 0, "c2" to 2, "c3" to 4).map { (id, order) ->
                    SyncCatalogItem(
                        addonId = "", type = "", catalogId = "", order = order,
                        isCollection = true, collectionId = id, key = "collection_$id",
                    )
                },
            ),
        )
        assertEquals(listOf(c1, c2, c3), keys(), "the pull keeps the catalog rows hidden")
        assertCatalogSettingsExported("after the pull")

        HomeCatalogSettingsRepository.syncCatalogs(listOf(addon()))
        assertEquals(listOf(c1, a1, c2, a2, c3), keys(), "a re-enable shows the rows where they were")
        val items = HomeCatalogSettingsRepository.uiState.value.items.associateBy { it.key }
        assertEquals("Alpha", items.getValue(a1).customTitle)
        assertEquals("Beta", items.getValue(a2).customTitle)
        assertFalse(items.getValue(a2).enabled, "A2 stays off")
        assertCatalogSettingsExported("after the re-enable")
    }

    @Test
    fun moveWhileHiddenKeepsHiddenOrders() {
        seed(hide = true)
        assertTrue(HomeCatalogSettingsRepository.moveDown(c1))
        assertEquals(listOf(c2, c1, c3), keys())
        assertEquals(mapOf(c2 to 0, a1 to 1, c1 to 2, a2 to 3, c3 to 4), orders())
        assertEquals(1, saves, "one write")
        HomeCatalogSettingsRepository.syncCatalogs(listOf(addon()))
        assertEquals(listOf(c2, a1, c1, a2, c3), keys(), "after a reinstall")
    }

    @Test
    fun moveByIndexWhileHiddenUsesShownIndices() {
        seed(hide = true)
        HomeCatalogSettingsRepository.moveByIndex(0, 2)
        assertEquals(listOf(c2, c3, c1), keys())
        assertEquals(mapOf(c2 to 0, a1 to 1, c3 to 2, a2 to 3, c1 to 4), orders())
    }

    @Test
    fun restoreAfterMoveWhileHiddenRestoresTheFullOrder() {
        seed(hide = true)
        val before = orders()
        assertTrue(HomeCatalogSettingsRepository.moveDown(c1))
        assertTrue(HomeCatalogSettingsRepository.restoreKeyAfter(c1, emptySet()))
        assertEquals(before, orders())
        assertEquals(listOf(c1, c2, c3), keys())
    }

    /** Replays `RemoteSetupViewModel.applyRows`' row-order algorithm (`RemoteSetupViewModel.swift`:543-566). */
    @Test
    fun remoteSetupRowOrderWhileHiddenTouchesOnlyShownRows() {
        seed(hide = true)
        val rows = keys()
        val proposal = listOf(a2, c3, a1, c1, c2)
        val simulated = rows.toMutableList()
        val seen = mutableSetOf<String>()
        val desired = proposal.filter { it in simulated && seen.add(it) }
        for (targetIndex in desired.indices) {
            val fromIndex = simulated.indexOf(desired[targetIndex])
            if (fromIndex == -1 || fromIndex == targetIndex) continue
            HomeCatalogSettingsRepository.moveByIndex(fromIndex, targetIndex)
            simulated.removeAt(fromIndex)
            simulated.add(targetIndex, desired[targetIndex])
        }
        assertEquals(listOf(c3, c1, c2), keys(), "the collections follow the asked order")
        val after = orders()
        assertEquals(1, after.getValue(a1), "A1 keeps its index")
        assertEquals(3, after.getValue(a2), "A2 keeps its index")
    }

    @Test
    fun resetWhileHiddenEqualsBase() =
        assertEqualsBase("Reset") { HomeCatalogSettingsRepository.resetToDefaults() }

    @Test
    fun pinCollectionWhileHiddenEqualsBase() =
        assertEqualsBase("Pinning C3") {
            HomeCatalogSettingsRepository.syncCollections(
                collections.map { if (it.id == "c3") it.copy(pinToTop = true) else it },
            )
        }

    @Test
    fun toggleAndRenameCollectionWhileHiddenEqualsBase() =
        assertEqualsBase("Toggling and renaming C2") {
            HomeCatalogSettingsRepository.setEnabled(c2, false)
            HomeCatalogSettingsRepository.setCustomTitle(c2, "Second")
        }

    @Test
    fun heroKeysUnchangedByHide() {
        seed(hide = false)
        val before = HomeCatalogSettingsRepository.heroSourceKeys() to
            HomeCatalogSettingsRepository.heroSourceSelectionIsAllOff()
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertEquals(
            before,
            HomeCatalogSettingsRepository.heroSourceKeys() to HomeCatalogSettingsRepository.heroSourceSelectionIsAllOff(),
        )
    }

    @Test
    fun differentCatalogAddonClearsTheFlag() {
        val other = addon(manifestId = "bar", catalogIds = listOf("b1"))
        fun run(hide: Boolean): Map<String, HomeCatalogPreference> {
            seed(hide)
            val before = HomeCatalogSettingsRepository.snapshot().preferences.filterKeys { it == a1 || it == a2 }
            HomeCatalogSettingsRepository.syncCatalogs(listOf(other))
            assertEquals(setOf("bar:movie:b1"), catalogRowKeys(), "hide=$hide: only the other add-on's rows show")
            val after = HomeCatalogSettingsRepository.snapshot().preferences.filterKeys { it == a1 || it == a2 }
            assertEquals(before, after, "hide=$hide: A1 and A2 stay stored verbatim")
            return HomeCatalogSettingsRepository.snapshot().preferences
        }
        assertEquals(run(hide = false), run(hide = true), "the same preferences as the base")
    }

    @Test
    fun everyShownKeyHasAPreferenceWhileHidden() {
        seed(hide = true)
        val stored = HomeCatalogSettingsRepository.snapshot().preferences.keys
        assertTrue(keys().all { it in stored }, "every shown key has a stored preference")
        assertTrue(a1 in stored && a2 in stored, "every hidden key has a stored preference")
        assertTrue(HomeCatalogSettingsRepository.moveDown(c2))
        assertEquals((0..4).toSet(), orders().values.toSet(), "a move gives every key a unique order")
    }

    /**
     * B8: an observer resumed inline on a publishing thread holds that publish inside
     * `preferencesMutationLock` while the clear runs on another thread. The hide's own publish must
     * wait for it, and the last published state lists no catalog row.
     */
    @Test
    fun stalePublishCannotUndoTheHide() = runBlocking {
        seed(hide = false)
        val observer = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        observer.launch {
            HomeCatalogSettingsRepository.uiState.collect { state ->
                if (holdArmed && state.items.any { it.key == a1 && it.customTitle == "Held" }) {
                    holdArmed = false
                    holding = true
                    waitFor { releaseHold }
                }
            }
        }
        try {
            holdArmed = true
            val publisher = launch(Dispatchers.Default) { HomeCatalogSettingsRepository.setCustomTitle(a1, "Held") }
            assertTrue(waitFor { holding }, "precondition: a publish is held inside the lock")
            val clear = launch(Dispatchers.Default) {
                HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
                clearDone = true
            }
            val clearWaited = !waitFor(1.seconds) { clearDone }
            releaseHold = true
            withTimeout(10_000) {
                publisher.join()
                clear.join()
            }
            assertTrue(clearWaited, "the hide's publish must wait while another publish holds the lock")
            assertTrue(catalogRowKeys().isEmpty(), "the last published state lists no catalog row")
        } finally {
            releaseHold = true
            observer.cancel()
        }
    }
}
