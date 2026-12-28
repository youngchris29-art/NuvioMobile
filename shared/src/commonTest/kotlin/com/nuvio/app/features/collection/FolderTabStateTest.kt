package com.nuvio.app.features.collection

import com.nuvio.app.features.catalog.CatalogPage
import com.nuvio.app.features.catalog.catalogPageNeedsAutoAdvance
import com.nuvio.app.features.catalog.nextCatalogPaginationState
import com.nuvio.app.features.home.MetaPreview
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FolderTabStateTest {

    private fun items(vararg ids: String) = ids.map { MetaPreview(id = it, type = "movie", name = it) }

    private fun source(
        label: String,
        vararg ids: String,
        isLoading: Boolean = false,
        isLoadingMore: Boolean = false,
        error: String? = null,
    ) = FolderTab(
        label = label,
        supportsPagination = true,
        items = items(*ids),
        isLoading = isLoading,
        isLoadingMore = isLoadingMore,
        nextSkip = 40,
        error = error,
    )

    private val all = FolderTab(label = "All", isAllTab = true)

    private fun state(vararg sources: FolderTab, showAllTab: Boolean = true) =
        FolderDetailUiState(tabs = listOf(all) + sources, showAllTab = showAllTab)

    @Test
    fun allTabMergesRoundRobinWithoutDuplicates() {
        val rebuilt = state(source("A", "1", "2", "3"), source("B", "4", "1")).withRebuiltAllTab()
        assertEquals(listOf("1", "4", "2", "3"), rebuilt.tabs[0].items.map { it.id })
    }

    @Test
    fun rebuildLeavesTheSourceTabsAlone() {
        val before = state(source("A", "1", isLoadingMore = true), source("B", isLoading = true, error = "no"))
        val rebuilt = before.withRebuiltAllTab()
        assertEquals(before.tabs.drop(1), rebuilt.tabs.drop(1))
        assertTrue(rebuilt.tabs[0].isLoading)
        assertTrue(rebuilt.tabs[0].isLoadingMore)
    }

    @Test
    fun allTabShowsAnErrorOnlyWhenNothingMerged() {
        assertEquals("no", state(source("A", error = "no")).withRebuiltAllTab().tabs[0].error)
        assertNull(state(source("A", error = "no"), source("B", "1")).withRebuiltAllTab().tabs[0].error)
    }

    @Test
    fun withoutAnAllTabTheStateIsReturnedUnchanged() {
        val before = state(source("A", "1"), showAllTab = false)
        assertSame(before, before.withRebuiltAllTab())
    }

    @Test
    fun theThirdPageFailureInARowStopsPagingAndKeepsTheCursor() {
        val first = source("A", "1").withPageFailure(reset = false, message = "no")
        val second = first.withPageFailure(reset = false, message = "no")
        val third = second.withPageFailure(reset = false, message = "no")
        assertTrue(first.canLoadMore)
        assertTrue(second.canLoadMore)
        assertFalse(third.canLoadMore)
        assertEquals(listOf(40, 40, 40), listOf(first, second, third).map { it.nextSkip })
        assertFalse(state(third).copy(selectedTabIndex = 0).selectedTabCanLoadMore)
        assertFalse(state(third).copy(selectedTabIndex = 1).selectedTabCanLoadMore)
    }

    @Test
    fun clearingTheFailuresAllowsPagingAgain() {
        var tab = source("A", "1")
        repeat(MAX_CONSECUTIVE_PAGE_FAILURES) { tab = tab.withPageFailure(reset = false, message = "no") }
        val cleared = tab.withPageFailuresCleared()
        assertEquals(0, cleared.consecutivePageFailures)
        assertTrue(cleared.canLoadMore)
        assertEquals(40, cleared.nextSkip)
    }

    @Test
    fun onlyAnEmptyTabWithAFailedLaterPageIsStranded() {
        val empty = source("A").withPageFailure(reset = false, message = "no")
        assertTrue(empty.isStrandedByPageFailure)
        assertFalse(empty.copy(items = items("1")).isStrandedByPageFailure)
        assertFalse(empty.copy(isLoading = true).isStrandedByPageFailure)
        assertFalse(empty.copy(isLoadingMore = true).isStrandedByPageFailure)
        assertFalse(source("A").withPageFailure(reset = true, message = "no").isStrandedByPageFailure)
    }

    @Test
    fun aFailureWithoutAMessageStrandsAnEmptyTabToo() {
        assertTrue(source("A").withPageFailure(reset = false, message = null).isStrandedByPageFailure)
    }

    @Test
    fun anEmptyTabStoppedByTheCapIsStranded() {
        var tab = source("A")
        repeat(MAX_CONSECUTIVE_PAGE_FAILURES) { tab = tab.withPageFailure(reset = false, message = null) }
        assertFalse(tab.canLoadMore)
        assertTrue(tab.isStrandedByPageFailure)
    }

    @Test
    fun aPageThatAddsNothingNeverLeavesAnIdleTabWithACursor() {
        for (supports in listOf(true, false)) for (raw in listOf(0, 20)) for (next in listOf(null, 0, 40, 60)) for (empties in 0..3) {
            val cursor = nextCatalogPaginationState(
                supportsPagination = supports,
                requestedSkip = 40,
                page = CatalogPage(items = emptyList(), rawItemCount = raw, nextSkip = next),
                loadedNewItems = false,
                consecutiveDuplicatePages = empties,
            ).nextSkip
            assertEquals(cursor != null, catalogPageNeedsAutoAdvance(loadedNewItems = false, nextSkip = cursor))
        }
    }

    @Test
    fun aNewTabIsNotStranded() {
        assertFalse(FolderTab(label = "A").isStrandedByPageFailure)
    }

    @Test
    fun aFailedResetIsNotCounted() {
        val failed = source("A").withPageFailure(reset = true, message = "no")
        assertEquals(0, failed.consecutivePageFailures)
        assertNull(failed.nextSkip)
        assertEquals("no", failed.error)
    }
}
