package com.nuvio.app.features.home

import com.nuvio.app.core.sync.LaunchSyncSignal
import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Real time on Default: the gate's watchers publish from HomeRepository's own Default scope. */
private fun real(block: suspend CoroutineScope.() -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

/**
 * S3 (BUG-248), row KI = B: what Home's own rows do when the last catalog add-on's rows are cleared
 * (`refresh(addons = [], force = true)`) while Home's commit gate is still ARMED, i.e. in a
 * profile's first seconds, before the launch sync burst has settled.
 *
 * An empty definition set releases the hero at once as `noSources`, and the hero origins evict the
 * removed catalog's items in the same publish. The ROWS keep waiting on the burst (the BUG-86 rows
 * wait), so the catalog section may stay painted until the burst settles or the 4 s backstop ends
 * the wait (limit B6). These tests prove the rows do leave then.
 *
 * Unlike `HomeRepositoryGateReleaseTest` this drives the repository itself. The fixture (seam K2)
 * writes the repository's own fields under its publish lock instead of running a catalog fan-out,
 * so nothing here touches the network: one definition, its cached section, a published state with
 * a committed hero item from it, then the gate armed with the burst running.
 */
class HomeRepositoryClearUnderGateTest {

    private val profileId = 9_301
    private val addonId = "clear-gate-addon"

    private val manifest = AddonManifest(
        id = addonId,
        name = "Clear Gate Addon",
        description = "",
        version = "1.0.0",
        resources = listOf(AddonResource(name = "catalog", types = listOf("movie"))),
        types = listOf("movie"),
        catalogs = listOf(AddonCatalog(type = "movie", id = "top", name = "Top")),
        transportUrl = "https://example.com/$addonId/manifest.json",
    )
    private val addon = ManagedAddon(manifestUrl = manifest.transportUrl, manifest = manifest, enabled = true)
    private val definition = buildHomeCatalogDefinitions(listOf(addon)).single()
    private val items = (1..3).map { index -> MetaPreview(id = "tt-clear-$index", type = "movie", name = "Title $index") }
    private val itemKeys = items.mapTo(mutableSetOf()) { it.stableKey() }
    private val section = HomeCatalogSection(
        key = definition.key,
        title = "Top",
        subtitle = manifest.name,
        addonName = manifest.name,
        target = CatalogTarget.Addon(manifestUrl = addon.manifestUrl, contentType = "movie", catalogId = "top"),
        items = items,
    )

    @BeforeTest
    fun setUp() {
        reset()
    }

    @AfterTest
    fun tearDown() {
        reset()
    }

    private fun reset() {
        LaunchSyncSignal.reset()
        HomeRepository.clear()
        HomeCatalogSettingsRepository.clearLocalState()
        HomeCatalogSettingsStorage.savePayload("")
        CollectionRepository.clearLocalState()
    }

    /**
     * The published state with the catalog's row and a committed hero item from it, then the gate
     * armed (at [armedAt]) with the launch burst running.
     */
    private fun publishCatalogThenArm(armedAt: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()) {
        assertFalse(TmdbSettingsRepository.snapshot().enabled, "precondition: TMDB off, so no enrichment fetch")
        assertFalse(
            AddonRepository.uiState.value.addons.hasUnresolvedEnabledManifests(),
            "precondition: no manifest pending, so an empty definition set settles the hero",
        )
        synchronized(HomeRepository.heroSelectionLock) {
            HomeRepository.currentDefinitions = listOf(definition)
            HomeRepository.cachedSections = mapOf(definition.key to section)
            HomeRepository.catalogOutcomes = mapOf(definition.key to CatalogOutcome.Loaded)
            HomeRepository.heroGateState = HeroGateState.Released
        }
        HomeRepository.applyCurrentSettings()
        val painted = HomeRepository.uiState.value
        assertEquals(listOf(definition.key), painted.sections.map { it.key }, "precondition: the catalog row is painted")
        assertTrue(painted.heroItems.any { it.stableKey() in itemKeys }, "precondition: the hero holds an item from the catalog")

        LaunchSyncSignal.markRunning(profileId)
        synchronized(HomeRepository.heroSelectionLock) {
            HomeRepository.heroGateState = HeroGateState.Armed
            HomeRepository.heroGateArmedAt = armedAt
        }
    }

    private fun clearCatalogRows() = HomeRepository.refresh(addons = emptyList(), force = true)

    private fun HomeUiState.holdsCatalogSection() = sections.any { it.key == definition.key }

    private suspend fun awaitRowsReleased(timeoutMs: Long): HomeUiState =
        withTimeout(timeoutMs) { HomeRepository.uiState.first { state -> state.rowsGateReleased } }

    @Test
    fun clearReleasesHeroAsNoSourcesAtOnce() = real {
        publishCatalogThenArm()

        clearCatalogRows()

        val state = HomeRepository.uiState.value
        assertTrue(state.heroGateReleased, "an empty definition set must release the hero at once")
        assertEquals(HeroGateReason.NO_SOURCES, state.heroGateReason)
        assertTrue(
            state.heroItems.none { it.stableKey() in itemKeys },
            "no hero item from the removed catalog may remain",
        )
    }

    @Test
    fun heldRowsLeaveWhenTheBurstSettles() = real {
        publishCatalogThenArm()

        clearCatalogRows()
        // KI = B: the rows wait on the burst, so the catalog row may still be painted here.
        val held = HomeRepository.uiState.value
        assertFalse(held.rowsGateReleased, "the rows wait on the launch burst after a noSources release")
        assertTrue(held.holdsCatalogSection(), "the held rows are the previous ones")

        LaunchSyncSignal.markSettled(profileId)

        // Well inside the 4 s backstop, so it is the settle that ends the wait.
        val released = awaitRowsReleased(timeoutMs = 2_000)
        assertFalse(released.holdsCatalogSection(), "the catalog row must leave when the burst settles")
        assertTrue(released.sections.isEmpty(), "no other row was defined")
        assertEquals(HeroGateRowsWait.SETTLED, released.rowsGateReason)
        assertTrue(released.heroItems.none { it.stableKey() in itemKeys })
    }

    @Test
    fun heldRowsLeaveAtTheBackstop() = real {
        // The gate armed 3 s ago, so the clear's release still holds the rows (3 s < 4 s) and the
        // rows' own backstop job is armed with the 1 s that is left of the budget. No 4 s sleep.
        val armedAt = TimeSource.Monotonic.markNow() - (HERO_COMMIT_GATE_TIMEOUT_MS - 1_000).milliseconds
        publishCatalogThenArm(armedAt = armedAt)

        clearCatalogRows()
        val held = HomeRepository.uiState.value
        assertEquals(HeroGateReason.NO_SOURCES, held.heroGateReason, "the hero did not time out first")
        assertFalse(held.rowsGateReleased, "the rows wait on the burst")
        assertTrue(held.holdsCatalogSection())

        // The burst never settles.
        val released = awaitRowsReleased(timeoutMs = 3_000)
        assertEquals(LaunchSyncSignal.LaunchSyncState.Running, LaunchSyncSignal.state.value)
        assertEquals(HeroGateRowsWait.TIMEOUT, released.rowsGateReason, "the backstop ended the wait")
        assertFalse(released.holdsCatalogSection(), "the catalog row must leave at the backstop")
        assertTrue(released.sections.isEmpty())
    }
}
