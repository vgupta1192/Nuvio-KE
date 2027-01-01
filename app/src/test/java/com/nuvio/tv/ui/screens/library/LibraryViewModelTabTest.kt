package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Spec 218 L11-06: a tab is saved once focus rests on it, and the saved tab only seeds the first one shown. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTabTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val saved = MutableStateFlow<String?>("series")
    private val writes = mutableListOf<String>()
    private val preferences = mockk<LibraryPreferences>(relaxed = true) {
        every { lastSelectedType } returns saved
        coEvery { setLastSelectedType(any()) } answers {
            writes += firstArg<String>()
            saved.value = firstArg()
        }
    }

    @Test
    fun `moving along the tabs saves only the one focus rests on`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = viewModel()
        runCurrent()
        assertEquals("the saved tab opens", "series", viewModel.uiState.value.activeTypeKey)
        assertEquals("and is no longer watched", 0, saved.subscriptionCount.value)

        viewModel.onSelectTypeTab("movie")
        assertEquals("the tab itself changes at once", "movie", viewModel.uiState.value.activeTypeKey)
        advanceTimeBy(TAB_PERSIST_DELAY_MS / 2)
        viewModel.onSelectTypeTab(LibraryTypeTab.ALL_KEY)
        advanceTimeBy(TAB_PERSIST_DELAY_MS / 2)
        viewModel.onSelectTypeTab(LibraryTypeTab.HISTORY_KEY)
        advanceTimeBy(TAB_PERSIST_DELAY_MS - 1)
        runCurrent()
        assertEquals(emptyList<String>(), writes)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(LibraryTypeTab.HISTORY_KEY), writes)
        assertEquals(LibraryTypeTab.HISTORY_KEY, viewModel.uiState.value.activeTypeKey)
    }

    @Test
    fun `a filter chosen on History saves the All tab, not History`() = runTest(mainDispatcherRule.dispatcher) {
        val viewModel = viewModel()
        runCurrent()
        viewModel.onSelectTypeTab(LibraryTypeTab.HISTORY_KEY)
        viewModel.onSelectSortOption(LibrarySortOption.TITLE_ASC)
        advanceTimeBy(TAB_PERSIST_DELAY_MS)
        runCurrent()
        assertEquals(listOf(LibraryTypeTab.ALL_KEY), writes)
    }

    private fun viewModel() = LibraryViewModel(
        libraryRepository = mockk(relaxed = true) {
            every { isSyncing } returns flowOf(false)
            every { libraryItems } returns flowOf(listOf(entry("tt1", "movie"), entry("tt2", "series")))
        },
        metaPrefetcher = mockk(relaxed = true),
        layoutPreferenceDataStore = mockk(relaxed = true) {
            every { modernLandscapePostersEnabled } returns flowOf(false)
        },
        libraryPreferences = preferences,
        authManager = mockk(relaxed = true) { every { authState } returns MutableStateFlow(AuthState.SignedOut) },
        watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { allProgress } returns flowOf(emptyList())
            every { watchedItems } returns MutableStateFlow(emptyList())
            every { observeWatchedMovieIds() } returns flowOf(emptySet())
        },
        watchedSeriesStateHolder = mockk(relaxed = true) { every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet()) },
        continueWatchingSettings = mockk<ContinueWatchingSettingsDataStore>(relaxed = true) {
            every { dismissedNextUpKeys } returns flowOf(emptySet())
        },
        watchCountDataStore = mockk(relaxed = true) { every { counts } returns flowOf(emptyMap()) },
        trackingSourceController = mockk { every { activeLibraryTracker } returns flowOf(null) },
        posterOptions = mockk(relaxed = true)
    )

    private fun entry(id: String, type: String) = LibraryEntry(
        id = id, type = type, name = id, poster = null, background = null, logo = null, description = null,
        releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null
    )
}
