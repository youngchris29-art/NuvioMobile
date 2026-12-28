package com.nuvio.app.features.collection

import com.nuvio.app.features.home.HomeCatalogSettingsRepository
import com.nuvio.app.features.watchstate.FakeTraktHttps
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

class FolderReentryAfterPageFailureTest {
    private lateinit var server: FakeTraktHttps
    private lateinit var previousVerifier: HostnameVerifier
    private val previousWriter = CollectionRepository.payloadWriter
    private val previousHide = HomeCatalogSettingsRepository.snapshot().hideUnreleasedContent

    @BeforeTest
    fun aFolderWithOneTmdbList() {
        server = FakeTraktHttps()
        // The fake's certificate names api.trakt.tv; the list is on another host.
        previousVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        HomeCatalogSettingsRepository.setHideUnreleasedContent(true)
        CollectionRepository.payloadWriter = { true }
        saveFolder(title = "F")
    }

    private fun saveFolder(title: String) {
        val source = CollectionSource(provider = "tmdb", tmdbSourceType = "LIST", tmdbId = 7, mediaType = "MOVIE")
        val folder = CollectionFolder(id = "f", title = title, sources = listOf(source))
        CollectionRepository.setCollections(listOf(Collection(id = "c", title = "C", folders = listOf(folder))))
    }

    @AfterTest
    fun restore() {
        FolderDetailRepository.clear()
        CollectionRepository.clearLocalState()
        CollectionRepository.payloadWriter = previousWriter
        HomeCatalogSettingsRepository.setHideUnreleasedContent(previousHide)
        server.close()
        HttpsURLConnection.setDefaultHostnameVerifier(previousVerifier)
    }

    @Test
    fun aFolderWhoseFirstPageWasFilteredOutLoadsAgainOnReentry() {
        openToTheSecondPage(503).release()
        awaitTab { it.isStrandedByPageFailure }

        FolderDetailRepository.detach()
        reenterWithAReleasedFilm()
    }

    @Test
    fun aCancelledSecondPageStaysLoadingAndIsLoadedAgainOnReentry() {
        val secondPage = openToTheSecondPage(503)
        FolderDetailRepository.detach()
        secondPage.release()
        assertTrue(tab().isLoading)
        assertFalse(tab().isStrandedByPageFailure)

        reenterWithAReleasedFilm()
    }

    @Test
    fun aFolderEditedWhileAPageLoadsStartsWithoutACursor() {
        val secondPage = openToTheSecondPage(503)
        saveFolder(title = "Renamed")
        val fresh = server.hold(LIST, 200, page("2001-01-01"))
        FolderDetailRepository.initialize("c", "f")
        assertNull(tab().nextSkip)
        assertFalse(tab().isStrandedByPageFailure)
        secondPage.release()
        fresh.release()
        assertEquals(listOf("Film"), awaitTab { !it.isLoading }.items.map { it.name })
    }

    @Test
    fun aListThatEndsWithNothingToShowIsNotLoadedAgain() {
        server.reply(LIST, 200, page("2999-01-01"))
        FolderDetailRepository.initialize("c", "f")
        val ended = awaitTab { !it.isLoading && !it.isLoadingMore }
        assertTrue(ended.items.isEmpty())
        assertNull(ended.nextSkip)

        FolderDetailRepository.detach()
        FolderDetailRepository.initialize("c", "f")
        assertFalse(tab().isLoading || tab().isLoadingMore)
    }

    /** Opens the folder: its first page is all upcoming titles, and the request for the second is parked. */
    private fun openToTheSecondPage(status: Int): FakeTraktHttps.Hold {
        val firstPage = server.hold(LIST, 200, page("2999-01-01"))
        FolderDetailRepository.initialize("c", "f")
        assertTrue(firstPage.awaitArrived())
        val secondPage = server.hold(LIST, status, "busy")
        firstPage.release()
        assertTrue(secondPage.awaitArrived())
        return secondPage
    }

    private fun reenterWithAReleasedFilm() {
        server.hold(LIST, 200, page("2001-01-01")).release()
        FolderDetailRepository.initialize("c", "f")
        assertEquals(listOf("Film"), awaitTab { it.items.isNotEmpty() }.items.map { it.name })
    }

    private fun tab(): FolderTab = FolderDetailRepository.uiState.value.tabs.single()

    private fun awaitTab(condition: (FolderTab) -> Boolean): FolderTab = runBlocking {
        withTimeout(20_000) {
            FolderDetailRepository.uiState.first { state -> state.tabs.singleOrNull()?.let(condition) == true }.tabs.single()
        }
    }

    private fun page(releaseDate: String) =
        """{"page":1,"total_pages":2,"items":[{"id":1,"media_type":"movie","title":"Film","release_date":"$releaseDate"}]}"""

    private companion object {
        const val LIST = "/3/list/7"
    }
}
