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
 * manifest, and none offers a Home catalog. Such a call drops the catalog rows from Home Rows at
 * once and writes NOTHING: no storage write, no change to the in-memory preferences, no change to
 * the sync payload. A reinstall or a re-enable then finds every saved order, title and on/off.
 *
 * Storage writes are observed directly through [HomeCatalogSettingsRepository.saveObserver]: a
 * `persist()` writing byte-identical bytes is invisible to a payload comparison. The fixture
 * carries a collection with NO stored preference, which `normalizePreferences()` would add, so a
 * normalising clear shows up in [HomeCatalogSettingsRepository.snapshot] even though it writes
 * memory only.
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
     * row), synced into Home Rows; then a collection arrives with no stored preference.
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
        // The collection lands after the last normalising pass, so it holds no stored preference.
        CollectionRepository.setCollections(listOf(collection))
        assertFalse(
            "collection_${collection.id}" in HomeCatalogSettingsRepository.snapshot().preferences,
            "precondition: the collection has no stored preference yet",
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
     * Codex r1 F2, declined under limit B5: after a clear, Settings' own (unsettled) sync of a
     * stream-only ready set may normalise and save locally, as a stream-only launch does today. What
     * Christian was told must still hold: the removed add-on's saved order, title and on/off stay in
     * the stored payload, and a reinstall restores them.
     */
    @Test
    fun settingsSyncAfterClearKeepsTheRemovedAddonsStoredSettings() {
        seedCatalogsThenCollection()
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
        assertTrue(catalogRowKeys().isEmpty(), "the Settings sync must not bring the catalog rows back")

        val stored = Json.parseToJsonElement(HomeCatalogSettingsStorage.loadPayload().orEmpty())
            .jsonObject.getValue("items").jsonArray
            .map { it.jsonObject }
            .associateBy { it.getValue("key").jsonPrimitive.content }
        fun field(k: String, f: String) = stored[key(k)]?.get(f)?.jsonPrimitive?.content
        assertTrue(listOf("new", "top", "old").all { key(it) in stored }, "every saved row must stay stored")
        assertEquals("Fresh Picks", field("new", "customTitle"), "the saved title must stay stored")
        assertEquals("false", field("old", "enabled"), "the saved off state must stay stored")
        assertEquals(listOf("new", "top", "old"),
            listOf("new", "top", "old").sortedBy { field(it, "order")?.toIntOrNull() ?: Int.MAX_VALUE },
            "the saved order must stay stored")

        HomeCatalogSettingsRepository.syncCatalogs(listOf(catalogAddon(), streamOnly))
        val restored = HomeCatalogSettingsRepository.uiState.value.items.filterNot { it.isCollection }
            .associate { it.key to Triple(it.order, it.customTitle, it.enabled) }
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
}
