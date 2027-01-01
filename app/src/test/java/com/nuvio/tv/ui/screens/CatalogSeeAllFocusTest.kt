package com.nuvio.tv.ui.screens

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.screens.search.CatalogGridBand
import com.nuvio.tv.ui.screens.search.SearchUiState
import com.nuvio.tv.ui.screens.search.SearchViewModel
import com.nuvio.tv.ui.screens.search.rememberCatalogGridBand
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 217 L12-04: See All, on screen when the process was killed, comes back with a focused card. Driven with keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class CatalogSeeAllFocusTest {

    @get:Rule
    val screen = ScreenHarness()

    private val opened = mutableListOf<String>()
    private val uiState = MutableStateFlow(SearchUiState())
    private val searchFinished = MutableStateFlow(true)

    /** Null between two processes: no key() around the screen, which would change its saved-state keys. */
    private var registry by mutableStateOf<SaveableStateRegistry?>(SaveableStateRegistry(null) { true })

    @Test
    fun `after a process kill the card that had focus has it again`() {
        showSeeAll()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)

        killAndRestore(resultCount = 12)

        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("movie2"), opened)
        // The grid is live: a move goes on from that card.
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("movie2", "movie1"), opened)
    }

    @Test
    fun `after a process kill a shorter result focuses its last card`() {
        showSeeAll()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 4)

        killAndRestore(resultCount = 3)

        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("movie2"), opened)
    }

    @Test
    fun `a first open focuses card 1`() {
        showSeeAll()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("movie0"), opened)
    }

    @Test
    fun `a process kill behind an opened Details comes back to the opened card`() {
        showSeeAll()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)

        killAndRestore(resultCount = 12)

        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("movie2", "movie2"), opened)
    }

    @Test
    fun `after a process kill only a grid without a header asks for focus`() {
        assertEquals(true, asksForFocusAfterKill(header = null))
        assertEquals(false, asksForFocusAfterKill(header = FocusRequester()))
    }

    /** Whether a band whose first focus is settled wants its card focused in the next process. */
    private fun asksForFocusAfterKill(header: FocusRequester?): Boolean {
        registry = SaveableStateRegistry(null) { true }
        lateinit var band: CatalogGridBand
        val content: @Composable () -> Unit = {
            registry?.let { current ->
                CompositionLocalProvider(LocalSaveableStateRegistry provides current) {
                    band = rememberCatalogGridBand(
                        row = null,
                        rowKey = "row",
                        loading = true,
                        landscapeSetting = false,
                        listState = rememberLazyListState(),
                        firstGridItem = 1,
                        active = false,
                        headerFocusRequester = header,
                        isItemWatched = { false },
                        onLoadMore = {},
                        onPrefetch = {},
                        onLongPress = { _, _ -> },
                        onOpenDetail = { _, _ -> }
                    )
                }
            }
        }
        shown = content
        if (!hostShown) screen.show { shown?.invoke() } else screen.settle()
        hostShown = true
        band.cancelInitialFocus()
        killAndRestore(resultCount = 0)
        return band.focusPending.also {
            shown = null
            screen.settle()
        }
    }

    private var shown by mutableStateOf<(@Composable () -> Unit)?>(null)
    private var hostShown = false

    private fun showSeeAll() {
        uiState.value = results(12)
        val viewModel = mockk<SearchViewModel>(relaxed = true) {
            every { uiState } returns this@CatalogSeeAllFocusTest.uiState
            every { searchFinished } returns this@CatalogSeeAllFocusTest.searchFinished
            every { watchedMovieIds } returns MutableStateFlow(emptySet())
            every { watchedSeriesIds } returns MutableStateFlow(emptySet())
            every { posterOptions } returns mockk(relaxed = true) {
                every { state } returns MutableStateFlow(PosterOptionsState())
            }
        }
        screen.show {
            registry?.let { current ->
                CompositionLocalProvider(LocalSaveableStateRegistry provides current) {
                    CatalogSeeAllScreen(
                        catalogId = "top",
                        addonId = "a",
                        type = "movie",
                        searchViewModel = viewModel,
                        onNavigateToDetail = { id, _, _ -> opened += id },
                        onBackPress = {}
                    )
                }
            }
        }
    }

    /** A new process: the saved state only, the search running again, then its results. */
    private fun killAndRestore(resultCount: Int) {
        val saved = checkNotNull(registry).performSave()
        registry = null
        screen.settle()
        uiState.value = SearchUiState(submittedQuery = "toy", isSearching = true)
        searchFinished.value = false
        registry = SaveableStateRegistry(saved) { true }
        screen.settle()
        uiState.value = results(resultCount)
        searchFinished.value = true
        screen.settle()
    }

    private fun results(count: Int) = SearchUiState(
        submittedQuery = "toy",
        catalogRows = listOf(
            CatalogRow(
                addonId = "a",
                addonName = "Addon",
                addonBaseUrl = "https://a.example",
                catalogId = "top",
                catalogName = "Movies",
                type = ContentType.MOVIE,
                items = List(count) { title("movie$it") },
                hasMore = false
            )
        )
    )

    private fun title(id: String) = MetaPreview(
        id = id,
        type = ContentType.MOVIE,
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
