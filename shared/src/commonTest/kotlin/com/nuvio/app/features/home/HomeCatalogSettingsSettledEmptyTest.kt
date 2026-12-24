package com.nuvio.app.features.home

import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.collection.Collection
import com.nuvio.app.features.collection.CollectionFolder
import com.nuvio.app.features.collection.CollectionRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * S3 (BUG-248): the settled exception to the `syncCatalogs()` empty-set guard. The tvOS Home
 * handler marks an empty set `settled` only when every enabled add-on is accounted for, with a
 * manifest, and none offers a Home catalog. Such a call hides the catalog rows in Home Rows at
 * once, keeps the definitions (revision 3a, KD = B) and writes NOTHING: no storage write, no change
 * to the in-memory preferences, no change to the sync payload. A reinstall or a re-enable then
 * finds every saved order, title and on/off.
 *
 * Storage writes are observed directly through [HomeCatalogSettingsRepository.saveObserver]: a
 * `persist()` writing byte-identical bytes is invisible to a payload comparison. The fixture
 * delivers its collection through `syncCollections`, as Home's collection watcher does on every
 * collection change, so every key holds a stored preference before the clear (brief P13).
 */
class HomeCatalogSettingsSettledEmptyTest {

    private val addonId = "settled-empty-addon"
    private val collection = Collection(
        id = "settled-empty-collection",
        title = "Weekend",
        folders = listOf(CollectionFolder(id = "f1", title = "Folder")),
    )
    private var saves = 0

    @BeforeTest
    fun setUp() {
        HomeCatalogSettingsRepository.clearLocalState()
        HomeCatalogSettingsStorage.savePayload("")
        CollectionRepository.clearLocalState()
        CollectionRepository.setCollections(emptyList())
        saves = 0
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

    private fun catalogAddon(): ManagedAddon {
        val manifest = AddonManifest(
            id = addonId,
            name = "Settled Empty Addon",
            description = "",
            version = "1.0.0",
            resources = listOf(AddonResource(name = "catalog", types = listOf("movie"))),
            types = listOf("movie"),
            catalogs = listOf("top", "new", "old").map { id -> AddonCatalog(type = "movie", id = id, name = id) },
            transportUrl = "https://example.com/$addonId/manifest.json",
        )
        return ManagedAddon(manifestUrl = manifest.transportUrl, manifest = manifest, enabled = true)
    }

    private fun key(catalogId: String) = "$addonId:movie:$catalogId"

    /**
     * One catalog add-on with stored preferences (a custom title, a disabled row, a reordered
     * row), synced into Home Rows; then a collection, delivered as the app does (`syncCollections`).
     */
    private fun seedCatalogsThenCollection() {
        HomeCatalogSettingsStorage.savePayload(
            """
            {"heroEnabled":true,"showCatalogType":true,"hideUnreleasedContent":false,
             "hideCatalogUnderline":false,"hideDiscover":false,"items":[
              {"key":"${key("new")}","customTitle":"Fresh Picks","enabled":true,"heroSourceEnabled":true,"order":0,"addonId":"$addonId"},
              {"key":"${key("top")}","customTitle":"","enabled":true,"heroSourceEnabled":true,"order":1,"addonId":"$addonId"},
              {"key":"${key("old")}","customTitle":"","enabled":false,"heroSourceEnabled":false,"order":2,"addonId":"$addonId"}
            ]}
            """.trimIndent(),
        )
        HomeCatalogSettingsRepository.clearLocalState()
        HomeCatalogSettingsRepository.syncCatalogs(listOf(catalogAddon()))
        assertEquals(
            setOf(key("top"), key("new"), key("old")),
            catalogRowKeys(),
            "precondition: Home Rows lists the add-on's catalogs",
        )
        CollectionRepository.setCollections(listOf(collection))
        HomeCatalogSettingsRepository.syncCollections(CollectionRepository.collections.value)
        assertTrue(
            "collection_${collection.id}" in HomeCatalogSettingsRepository.snapshot().preferences,
            "precondition: the collection holds a stored preference (P13)",
        )
    }

    private fun catalogRowKeys(): Set<String> =
        HomeCatalogSettingsRepository.uiState.value.items
            .filterNot { it.isCollection }
            .mapTo(mutableSetOf()) { it.key }

    private fun collectionRowKeys(): Set<String> =
        HomeCatalogSettingsRepository.uiState.value.items
            .filter { it.isCollection }
            .mapTo(mutableSetOf()) { it.key }

    private data class Written(
        val saves: Int,
        val snapshot: HomeCatalogSettingsSnapshot,
        val syncPayload: SyncHomeCatalogPayload,
    )

    private fun written() = Written(
        saves = saves,
        snapshot = HomeCatalogSettingsRepository.snapshot(),
        syncPayload = HomeCatalogSettingsRepository.exportToSyncPayload(),
    )

    private fun assertNothingWritten(before: Written, step: String) {
        val after = written()
        assertEquals(before.saves, after.saves, "$step: a clear must not write storage")
        assertEquals(before.snapshot, after.snapshot, "$step: a clear must not change the in-memory preferences")
        assertEquals(before.syncPayload, after.syncPayload, "$step: a clear must not change the sync payload")
    }

    private fun assertCleared(step: String) {
        assertTrue(catalogRowKeys().isEmpty(), "$step: Home Rows must hold no add-on catalog row")
        assertEquals(
            setOf("collection_${collection.id}"),
            collectionRowKeys(),
            "$step: Home Rows must keep the collection row",
        )
    }

    @Test
    fun settledEmptyAfterCatalogsWritesNothing() {
        seedCatalogsThenCollection()
        val before = written()

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)

        assertCleared("settled clear")
        assertNothingWritten(before, "settled clear")
    }

    @Test
    fun repeatedSettledEmptyCallsWithCollectionsPresentWriteNothing() {
        seedCatalogsThenCollection()
        val before = written()

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("first clear")
        assertNothingWritten(before, "first clear")

        // Definitions are already empty now: the second and third calls must take the same
        // non-mutating branch, not today's `currentCount == 0` path that normalises and saves.
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("second clear")
        assertNothingWritten(before, "second clear")

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("third clear")
        assertNothingWritten(before, "third clear")
    }

    @Test
    fun unsettledEmptyKeepsEveryRow() {
        seedCatalogsThenCollection()
        val rowsBefore = HomeCatalogSettingsRepository.uiState.value.items.map { it.key }
        val before = written()

        HomeCatalogSettingsRepository.syncCatalogs(emptyList())
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = false)

        assertEquals(
            setOf(key("top"), key("new"), key("old")),
            catalogRowKeys(),
            "an unsettled empty set must keep every catalog row (the 2026-08-29 guard)",
        )
        assertEquals(rowsBefore, HomeCatalogSettingsRepository.uiState.value.items.map { it.key })
        assertNothingWritten(before, "unsettled empty")
    }

    @Test
    fun reinstallRestoresSavedSettings() {
        seedCatalogsThenCollection()
        fun saved() = HomeCatalogSettingsRepository.uiState.value.items
            .filterNot { it.isCollection }
            .associate { it.key to Triple(it.order, it.customTitle, it.enabled) }
        val savedBefore = saved()
        assertEquals("Fresh Picks", savedBefore.getValue(key("new")).second, "precondition: custom title")
        assertFalse(savedBefore.getValue(key("old")).third, "precondition: a disabled row")

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("clear")

        // The add-on comes back (a reinstall or a re-enable): its manifest loads and the normal
        // sync runs.
        HomeCatalogSettingsRepository.syncCatalogs(listOf(catalogAddon()))

        assertEquals(savedBefore, saved(), "every row's saved order, title and on/off must come back")
    }

    /**
     * Revision 3a (B5 closed): after a clear, Settings' own (unsettled) sync of a stream-only ready
     * set is an unsettled empty set while definitions are held, so the base guard refuses it. It
     * writes nothing, the rows stay hidden, and a reinstall restores every saved setting.
     */
    @Test
    fun settingsSyncAfterClearWritesNothing() {
        seedCatalogsThenCollection()
        val before = written()
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("clear")

        val streamOnly = ManagedAddon(
            manifestUrl = "https://example.com/stream-only/manifest.json",
            manifest = AddonManifest(
                id = "stream-only", name = "Stream Only", description = "", version = "1.0.0",
                resources = listOf(AddonResource(name = "stream", types = listOf("movie"))),
                types = listOf("movie"), catalogs = emptyList(),
                transportUrl = "https://example.com/stream-only/manifest.json",
            ),
            enabled = true,
        )
        HomeCatalogSettingsRepository.syncCatalogs(listOf(streamOnly), settled = false)
        assertCleared("Settings sync after the clear")
        assertNothingWritten(before, "Settings sync after the clear")

        val stored = Json.parseToJsonElement(HomeCatalogSettingsStorage.loadPayload().orEmpty())
            .jsonObject.getValue("items").jsonArray
            .map { it.jsonObject }
            .associateBy { it.getValue("key").jsonPrimitive.content }
        fun field(k: String, f: String) = stored[key(k)]?.get(f)?.jsonPrimitive?.content
        assertTrue(listOf("new", "top", "old").all { key(it) in stored }, "every saved row must stay stored")
        assertEquals("Fresh Picks", field("new", "customTitle"), "the saved title must stay stored")
        assertEquals("false", field("old", "enabled"), "the saved off state must stay stored")

        HomeCatalogSettingsRepository.syncCatalogs(listOf(catalogAddon(), streamOnly))
        val restored = HomeCatalogSettingsRepository.uiState.value.items.filterNot { it.isCollection }
            .associate { it.key to Triple(it.order, it.customTitle, it.enabled) }
        assertEquals(listOf(key("new"), key("top"), key("old")),
            listOf("new", "top", "old").map(::key).sortedBy { restored.getValue(it).first },
            "a reinstall restores the saved order")
        assertEquals("Fresh Picks", restored.getValue(key("new")).second, "a reinstall restores the title")
        assertFalse(restored.getValue(key("old")).third, "a reinstall restores the off state")
    }

    @Test
    fun staleThenSettledEmptyClearsAgain() {
        seedCatalogsThenCollection()
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("first clear")

        // An older non-empty emission arrives after the clear and rebuilds the rows.
        HomeCatalogSettingsRepository.syncCatalogs(listOf(catalogAddon()))
        assertEquals(setOf(key("top"), key("new"), key("old")), catalogRowKeys())

        // The next settled-empty emission clears again, and writes nothing.
        val before = written()
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertCleared("second clear")
        assertNothingWritten(before, "second clear")
    }

    // MARK: Codex r2: what a clear leaves visible to a later export or push (I1, structurally)

    private fun addonWith(manifestId: String, vararg catalogs: Pair<String, String>): ManagedAddon {
        val url = "https://example.com/${manifestId.replace(':', '_')}/manifest.json"
        val manifest = AddonManifest(
            id = manifestId, name = "Addon", description = "", version = "1.0.0",
            resources = listOf(AddonResource(name = "catalog", types = catalogs.map { it.first }.distinct())),
            types = catalogs.map { it.first }.distinct(),
            catalogs = catalogs.map { (type, id) -> AddonCatalog(type = type, id = id, name = id) },
            transportUrl = url,
        )
        return ManagedAddon(manifestUrl = url, manifest = manifest, enabled = true)
    }

    private fun exportedCatalogRows(): Map<String, Triple<String, String, String>> =
        HomeCatalogSettingsRepository.exportToSyncPayload().items.filterNot { it.isCollection }
            .associate { it.key to Triple(it.addonId, it.type, it.catalogId) }

    /** Ids with colons in the add-on id, the type and the catalog id, alone and together, plus a plain id. */
    private val colonCases = listOf(
        "plain" to ("movie" to "top"),
        "foo:sub" to ("movie" to "top"),
        "foo" to ("movie:hd" to "top"),
        "foo" to ("movie" to "top:new"),
        "foo:sub" to ("movie:hd" to "top:new"),
    )

    @Test
    fun settledClearKeepsTheExportedIdsForEveryColonCase() {
        for ((manifestId, catalog) in colonCases) {
            HomeCatalogSettingsRepository.clearLocalState()
            HomeCatalogSettingsStorage.savePayload("")
            val addon = addonWith(manifestId, catalog)
            HomeCatalogSettingsRepository.syncCatalogs(listOf(addon))
            val before = HomeCatalogSettingsRepository.exportToSyncPayload()
            assertEquals(Triple(manifestId, catalog.first, catalog.second),
                exportedCatalogRows().values.single(), "precondition $manifestId/${catalog.first}/${catalog.second}")

            HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)

            assertEquals(before, HomeCatalogSettingsRepository.exportToSyncPayload(),
                "a clear must not change the sync payload: $manifestId / ${catalog.first} / ${catalog.second}")
        }
    }

    @Test
    fun settingsSyncAfterClearKeepsTheRemovedRowsExportedIds() {
        val addon = addonWith("foo:sub", "movie:hd" to "top:new", "movie" to "top")
        HomeCatalogSettingsRepository.syncCatalogs(listOf(addon))
        CollectionRepository.setCollections(listOf(collection))
        val removedKeys = buildHomeCatalogDefinitions(listOf(addon)).map { it.key }.toSet()
        fun removedRows() = HomeCatalogSettingsRepository.exportToSyncPayload().items
            .filter { it.key in removedKeys }.associateBy { it.key }
        val before = removedRows()
        assertEquals(removedKeys, before.keys, "precondition: both rows exported")

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        HomeCatalogSettingsRepository.syncCatalogs(
            listOf(addonWith("stream-only")), settled = false,
        )

        assertEquals(before, removedRows(), "Settings' sync after a clear must not change the removed add-on's exported rows")
    }

    @Test
    fun currentDefinitionsWinOverClearedOnesForTheSameKey() {
        // Two definitions with the same key and different fields: "x:movie" + "top" / "all", then
        // "x" + "movie" / "top:all". Both build key "x:movie:top:all".
        val first = addonWith("x:movie", "top" to "all")
        val second = addonWith("x", "movie" to "top:all")
        assertEquals(buildHomeCatalogDefinitions(listOf(first)).single().key,
            buildHomeCatalogDefinitions(listOf(second)).single().key, "precondition: one key")
        HomeCatalogSettingsRepository.syncCatalogs(listOf(first))
        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertEquals(Triple("x:movie", "top", "all"), exportedCatalogRows().values.single(), "first clear")

        HomeCatalogSettingsRepository.syncCatalogs(listOf(second))
        assertEquals(Triple("x", "movie", "top:all"), exportedCatalogRows().values.single(),
            "the reinstall's current definition wins over the cleared one")

        HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
        assertEquals(Triple("x", "movie", "top:all"), exportedCatalogRows().values.single(),
            "after the second clear the newer definition still wins")
    }

    /**
     * Revision 3a (D4): a profile change or a wipe while the rows are hidden acts as at the base,
     * checked at once, before any catalog sync: the flag is left set, but with `definitions` empty
     * nothing can see it. A `syncCollections` lists no catalog row, and a `moveByIndex` over the
     * collections writes the same orders as a run that never hid. Then a catalog sync shows the rows.
     */
    @Test
    fun profileChangeOrWipeWhileHiddenActsAsTheBase() {
        val addon = addonWith("foo:sub", "movie" to "top", "movie" to "new")
        val collections = listOf("c1", "c2", "c3").map { Collection(id = it, title = it) }
        fun run(reset: String, hide: Boolean): Pair<String?, List<String>> {
            HomeCatalogSettingsRepository.clearLocalState()
            HomeCatalogSettingsStorage.savePayload("")
            HomeCatalogSettingsRepository.syncCatalogs(listOf(addon))
            HomeCatalogSettingsRepository.syncCollections(collections)
            if (hide) {
                HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
                assertTrue(catalogRowKeys().isEmpty(), "$reset: precondition, hidden")
            }
            HomeCatalogSettingsStorage.savePayload("")
            if (reset == "onProfileChanged") HomeCatalogSettingsRepository.onProfileChanged()
            else HomeCatalogSettingsRepository.clearLocalState()
            HomeCatalogSettingsRepository.syncCollections(collections)
            assertTrue(catalogRowKeys().isEmpty(), "$reset hide=$hide: a syncCollections lists no catalog row")
            HomeCatalogSettingsRepository.moveByIndex(0, 2)
            return HomeCatalogSettingsStorage.loadPayload() to HomeCatalogSettingsRepository.uiState.value.items.map { it.key }
        }
        for (reset in listOf("onProfileChanged", "clearLocalState")) {
            val base = run(reset, hide = false)
            val hidden = run(reset, hide = true)
            assertEquals(base, hidden, "$reset: the move writes the same orders as a run that never hid")
            HomeCatalogSettingsRepository.syncCatalogs(listOf(addon))
            assertEquals(buildHomeCatalogDefinitions(listOf(addon)).map { it.key }.toSet(), catalogRowKeys(),
                "$reset: a catalog sync shows the rows")
        }
    }

    // MARK: Codex r3: clear and re-enable cycles, and no change without a clear

    @Test
    fun clearReenableCyclesKeepExactExport() {
        val a = addonWith("foo:sub", "movie:hd" to "top:new", "movie" to "top")
        val b = addonWith("bar", "series" to "pop:all")
        val expected = (buildHomeCatalogDefinitions(listOf(a)) + buildHomeCatalogDefinitions(listOf(b)))
            .associate { it.key to Triple(it.key.removeSuffix(":${it.type}:${it.catalogId}"), it.type, it.catalogId) }
        repeat(20) { cycle ->
            val current = if (cycle % 2 == 0) listOf(a) else listOf(a, b)
            HomeCatalogSettingsRepository.syncCatalogs(current)
            HomeCatalogSettingsRepository.syncCatalogs(emptyList(), settled = true)
            for ((k, ids) in exportedCatalogRows()) {
                if (k in buildHomeCatalogDefinitions(current).map { it.key }) {
                    assertEquals(expected.getValue(k), ids, "cycle $cycle: $k exports exactly")
                }
            }
        }
    }

    /**
     * With no settled clear, export is exactly what the base computes from `definitions`: a row
     * whose key the accepted definitions know takes their ids, any other row the key split.
     */
    @Test
    fun withoutASettledClearExportMatchesTheBase() {
        val pool = listOf(
            addonWith("plain", "movie" to "top"),
            addonWith("foo:sub", "movie:hd" to "top:new"),
            addonWith("baz", "series" to "a:b"),
            addonWith("stream-only"),
        )
        var accepted: List<HomeCatalogDefinition> = emptyList()
        var seed = 7
        fun next(n: Int): Int { seed = (seed * 1103515245 + 12345) and 0x7fffffff; return seed % n }
        repeat(200) { step ->
            val incoming = pool.filter { next(2) == 0 }
            HomeCatalogSettingsRepository.syncCatalogs(incoming)
            val defs = buildHomeCatalogDefinitions(incoming)
            if (defs.isNotEmpty() || accepted.isEmpty()) accepted = defs   // the base guard
            val byKey = accepted.associateBy { it.key }
            for (item in HomeCatalogSettingsRepository.exportToSyncPayload().items.filterNot { it.isCollection }) {
                val def = byKey[item.key]
                val parts = item.key.split(':', limit = 3)
                val want = if (def != null) Triple(item.key.removeSuffix(":${def.type}:${def.catalogId}"), def.type, def.catalogId)
                    else Triple(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
                assertEquals(want, Triple(item.addonId, item.type, item.catalogId), "step $step: ${item.key}")
            }
        }
    }
}
