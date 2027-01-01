package com.nuvio.tv.ui.screens.search

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.SearchHistoryDataStore
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec 207 S1 (F41): Back from Details returns to the result that was opened, every time. Drives the real
 * SearchScreen in a NavHost with D-pad keys; OK after each Back must open the same card again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class SearchFocusReturnTest {

    @get:Rule
    val screen = ScreenHarness()

    private val opened = mutableListOf<String>()
    private lateinit var nav: NavHostController
    private lateinit var viewModel: SearchViewModel

    /** Details takes focus only once it has loaded; by then Search may have left the screen. */
    private var detailsLoadMs = 0L

    private var resultsLoadMs = 0L

    @Test
    fun `every Back from Details returns to the opened card`() {
        openSearchWithResults()
        opensAndReturns()
    }

    @Test
    fun `every Back from a slow Details returns to the opened card`() {
        detailsLoadMs = 1_000
        openSearchWithResults()
        opensAndReturns()
    }

    @Test
    fun `Back returns to the opened card after leaving the results for the field and coming back`() {
        openSearchWithResults()
        visitResultsAndField()
        opensAndReturns()
    }

    @Test
    fun `Back from a slow Details returns to the opened card after leaving the results for the field and coming back`() {
        detailsLoadMs = 1_000
        openSearchWithResults()
        visitResultsAndField()
        opensAndReturns()
    }

    @Test
    fun `Back from Details opened in a card's options returns to that card`() {
        openSearchWithResults()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        // Menu opens the options; their first action is Details.
        screen.press(KeyEvent.KEYCODE_MENU)
        openDetailsAndReturn()
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie2"), opened)
    }

    @Test
    fun `Down after a new query lands on its first result`() {
        openSearchWithResults()
        openThirdCardAndReturnToField()
        search(OTHER_QUERY)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "other-movie0"), opened)
    }

    @Test
    fun `Down after a new query lands on its first result when a card had focus as it was submitted`() {
        openSearchWithResults()
        openThirdCardAndReturnToField()
        // Down before the typed query is submitted: the last query's card takes focus. Up before its results are in.
        resultsLoadMs = 3_000
        viewModel.onEvent(SearchEvent.QueryChanged(OTHER_QUERY))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "other-movie0"), opened)
    }

    @Test
    fun `a row scrolled under the last query starts at its first result under a new one`() {
        openSearchWithResults()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 9)
        openDetailsAndReturn()
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2)
        search(OTHER_QUERY)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        openDetailsAndReturn()
        assertEquals(listOf("series9", "other-series0"), opened)
    }

    @Test
    fun `Back lands on the last card when the row got shorter while Details was open`() {
        openSearchWithResults()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 5)
        openDetailsAndReturn()
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        // Down and OK on the last query's card; the new query's shorter row arrives behind Details.
        resultsLoadMs = 5_000
        viewModel.onEvent(SearchEvent.QueryChanged(SHORT_ROW_QUERY))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.settle()
        nav.popBackStack()
        screen.settle()
        openDetailsAndReturn()
        assertEquals(listOf("movie5", "movie5", "movie2"), opened)
    }

    @Test
    fun `Down under the same query returns to the last card`() {
        openSearchWithResults()
        openThirdCardAndReturnToField()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie2"), opened)
    }

    @Test
    fun `Back from See All returns to its tile`() {
        openSearchWithResults()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = SERIES_COUNT)
        repeat(2) { openDetailsAndReturn() }
        assertEquals(listOf("seeAll", "seeAll"), opened)
    }

    /** Opens card 3 twice, the card after it twice, then a card of the second row twice; each Back lands on it. */
    private fun opensAndReturns() {
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        repeat(2) { openDetailsAndReturn() }
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { openDetailsAndReturn() }
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { openDetailsAndReturn() }
        assertEquals(listOf("movie2", "movie2", "movie3", "movie3", "series1", "series1"), opened)
    }

    private fun visitResultsAndField() {
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
    }

    private fun openThirdCardAndReturnToField() {
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        openDetailsAndReturn()
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
    }

    private fun search(query: String) {
        viewModel.onEvent(SearchEvent.QueryChanged(query))
        screen.settle()
    }

    private fun openDetailsAndReturn() {
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        nav.popBackStack()
        screen.settle()
    }

    private fun openSearchWithResults() {
        viewModel = searchViewModel()
        val discoverViewModel = mockk<DiscoverViewModel>(relaxed = true) {
            every { uiState } returns MutableStateFlow(DiscoverUiState())
            every { watchedMovieIds } returns MutableStateFlow(emptySet())
            every { watchedSeriesIds } returns MutableStateFlow(emptySet())
            every { posterOptions } returns idlePosterOptions()
        }
        screen.show {
            nav = rememberNavController()
            val contentFocusRequester = remember { FocusRequester() }
            // The app's NavHost fades between destinations.
            NavHost(nav, startDestination = "search", enterTransition = { fadeIn(tween(200)) }, exitTransition = { fadeOut(tween(200)) }) {
                composable("search") {
                    CompositionLocalProvider(LocalContentFocusRequester provides contentFocusRequester) {
                        SearchScreen(
                            viewModel = viewModel,
                            discoverViewModel = discoverViewModel,
                            underTopBar = true,
                            onNavigateToDetail = { id, _, _ ->
                                opened += id
                                nav.navigate("details")
                            },
                            onNavigateToSeeAll = { _, _, _ ->
                                opened += "seeAll"
                                nav.navigate("details")
                            }
                        )
                    }
                }
                composable("details") {
                    val play = remember { FocusRequester() }
                    LaunchedEffect(Unit) {
                        delay(detailsLoadMs)
                        play.requestFocusAfterFrames()
                    }
                    Box(Modifier.fillMaxSize().focusRequester(play).focusable())
                }
            }
        }
        search("toy")
    }

    private fun idlePosterOptions() = mockk<PosterOptionsController>(relaxed = true) {
        every { state } returns MutableStateFlow(PosterOptionsState())
    }

    /** Only shows and closes the options, as the real controller does. */
    private fun openablePosterOptions(): PosterOptionsController {
        val options = MutableStateFlow(PosterOptionsState())
        return mockk(relaxed = true) {
            every { state } returns options
            every { show(any(), any()) } answers { options.value = PosterOptionsState(target = firstArg(), addonBaseUrl = secondArg()) }
            every { dismiss() } answers { options.value = PosterOptionsState() }
        }
    }

    private fun searchViewModel(): SearchViewModel {
        val search = listOf(CatalogExtra("search", isRequired = true))
        val addon = testAddon(
            testCatalog("movies", search),
            testCatalog("series", search, ContentType.SERIES)
        )
        val layoutPreferences = mockk<LayoutPreferenceDataStore> {
            every { discoverLocation } returns flowOf(DiscoverLocation.OFF)
            every { catalogAddonNameEnabled } returns flowOf(true)
            every { catalogTypeSuffixEnabled } returns flowOf(true)
            every { modernLandscapePostersEnabled } returns flowOf(false)
            every { hideUnreleasedContent } returns flowOf(false)
        }
        return SearchViewModel(
            addonRepository = SingleAddonRepository(addon),
            catalogRepository = ToyCatalogRepository { resultsLoadMs },
            metaPrefetcher = mockk(relaxed = true) { every { cachedBackdrop(any(), any()) } returns null },
            layoutPreferenceDataStore = layoutPreferences,
            searchHistoryDataStore = mockk<SearchHistoryDataStore>(relaxed = true) {
                every { recentSearches } returns flowOf(emptyList())
            },
            watchProgressRepository = mockk<WatchProgressRepository> {
                every { observeWatchedMovieIds() } returns flowOf(emptySet())
            },
            watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder> {
                every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
            },
            posterOptions = openablePosterOptions(),
            context = mockk<Context>(relaxed = true),
            savedStateHandle = SavedStateHandle()
        )
    }

    /** Six movies (`movie0`..) and enough series (`series0`..) for a See All tile; other ids for [OTHER_QUERY], three movies for [SHORT_ROW_QUERY]. */
    private class ToyCatalogRepository(private val loadMs: () -> Long) : CatalogRepository {
        override fun getCatalog(
            addonBaseUrl: String,
            addonId: String,
            addonName: String,
            catalogId: String,
            catalogName: String,
            type: String,
            skip: Int,
            skipStep: Int,
            extraArgs: Map<String, String>,
            supportsSkip: Boolean,
            packGate: Boolean,
            networkLimit: Semaphore?
        ): Flow<NetworkResult<CatalogRow>> = flow {
            delay(loadMs())
            val prefix = if (extraArgs["search"] == OTHER_QUERY) "other-" else ""
            val contentType = if (type == "series") ContentType.SERIES else ContentType.MOVIE
            val count = when {
                contentType == ContentType.SERIES -> SERIES_COUNT
                extraArgs["search"] == SHORT_ROW_QUERY -> 3
                else -> 6
            }
            emit(
                NetworkResult.Success(
                    CatalogRow(
                        addonId = addonId,
                        addonName = addonName,
                        addonBaseUrl = addonBaseUrl,
                        catalogId = catalogId,
                        catalogName = catalogName,
                        type = contentType,
                        items = List(count) { result("$prefix$type$it", contentType) }
                    )
                )
            )
        }

        override suspend fun clearCaches() = Unit

        private fun result(id: String, type: ContentType) = MetaPreview(
            id = id,
            type = type,
            name = id,
            poster = null,
            posterShape = PosterShape.POSTER,
            background = null,
            logo = null,
            description = null,
            releaseInfo = null,
            imdbRating = null,
            genres = emptyList()
        )
    }
}

/** A full page: the row ends in See All (searchRowShowsSeeAll). */
private const val SERIES_COUNT = 15

private const val OTHER_QUERY = "woody"
private const val SHORT_ROW_QUERY = "toys"
