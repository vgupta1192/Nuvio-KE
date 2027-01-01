package com.nuvio.tv.ui.screens.library

import android.app.Application
import android.os.Looper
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
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.MetaFocusPrefetcher
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Back from Details returns to the title opened in Library, every time (Spec 207 S5, Search's F41), also when it moved
 * while away (Spec 208). Drives the real LibraryScreen in a NavHost with D-pad keys; OK after each Back must open the
 * same title again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class LibraryFocusReturnTest {

    @get:Rule
    val screen = ScreenHarness()

    private val opened = mutableListOf<String>()
    private lateinit var nav: NavHostController
    private val viewModel by lazy { libraryViewModel() }

    /** Unwatched movies, `movie0` added last (first on its shelf): a Not watched yet shelf and a Movies shelf, the same titles in both. */
    private val library = MutableStateFlow(movies(MOVIE_COUNT))
    private val progress = MutableStateFlow(emptyList<WatchProgress>())

    /** Details takes focus only once it has loaded; by then Library has left the screen. */
    private var detailsLoadMs = 0L

    @Test
    fun `every Back from Details returns to the opened card`() = opensAndReturns()

    @Test
    fun `every Back from a slow Details returns to the opened card`() {
        detailsLoadMs = 1_000
        opensAndReturns()
    }

    @Test
    fun `Back from Details opened in a card's options returns to that card`() {
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        // Menu opens the options; their first action is Details.
        screen.press(KeyEvent.KEYCODE_MENU)
        openDetailsAndReturn()
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie2"), opened)
    }

    @Test
    fun `Back from Details returns to the card in a See all grid`() {
        openLibrary()
        // The first shelf's See all tile; the grid takes focus on its card 1.
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = MOVIE_COUNT)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        gridOpensAndReturns()
    }

    @Test
    fun `Back from Details returns to the card in a filtered grid`() {
        viewModel.onSelectWatchedFilter(LibraryWatchedFilter.UNWATCHED)
        openLibrary()
        // Focus starts on the filter pill, over the grid's right end.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT, times = 7)
        gridOpensAndReturns()
    }

    @Test
    fun `a title that moved along its shelf while away keeps focus`() {
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        openDetailsAndReturn { library.update { listOf(movie("new", addedAt = 1_000)) + it } }
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie2"), opened)
    }

    @Test
    fun `a title played from History's Today row is focused at the front`() {
        val now = System.currentTimeMillis()
        progress.value = List(MOVIE_COUNT) { watched("movie$it", at = now - it) }
        openHistory()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 9)
        openDetailsAndReturn { play("movie9") }
        openDetailsAndReturn()
        assertEquals(listOf("movie9", "movie9"), opened)
        // At the front of the row: the title played before it is next.
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        openDetailsAndReturn()
        assertEquals("movie0", opened.last())
    }

    @Test
    fun `a title played from an old month in History is focused in the Today row`() {
        val now = System.currentTimeMillis()
        progress.value = listOf(watched("today", at = now)) + List(OLD_MONTHS) { month ->
            // Card 1 and card 2 of the month's row.
            val at = ZonedDateTime.of(2020, 12 - month, 10, 12, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli()
            listOf(watched("month$month-a", at + 1), watched("month$month-b", at))
        }.flatten()
        openHistory()
        // The last month's row: by then the Today row has left the screen.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = OLD_MONTHS)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        val played = "month${OLD_MONTHS - 1}-b"
        openDetailsAndReturn { play(played) }
        openDetailsAndReturn()
        assertEquals(listOf(played, played), opened)
    }

    @Test
    fun `a title played from a Recently watched grid is focused at the front`() {
        val now = System.currentTimeMillis()
        library.value = movies(GRID_COUNT)
        progress.value = List(GRID_COUNT) { watched("movie$it", at = now - it) }
        viewModel.onSelectSortOption(LibrarySortOption.RECENTLY_WATCHED)
        openLibrary()
        // From the pill to a card several rows down: by then the grid's first row has left the screen.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 5)
        openDetailsAndReturn { play(opened.single()) }
        openDetailsAndReturn()
        assertEquals(opened[0], opened[1])
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        openDetailsAndReturn()
        assertEquals("movie0", opened.last())
    }

    @Test
    fun `a title that left its shelf while away gives focus to the card at its place`() {
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        openDetailsAndReturn { remove("movie2") }
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie3"), opened)
    }

    @Test
    fun `a title that left the grid while away gives focus to the card at its place`() {
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = MOVIE_COUNT)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        openDetailsAndReturn { remove("movie2") }
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie3"), opened)
    }

    @Test
    fun `the last card of a long shelf leaving gives focus to the new last card, not to See all`() {
        library.value = movies(MOVIE_COUNT + 1)
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = MOVIE_COUNT)
        openDetailsAndReturn { remove("movie$MOVIE_COUNT") }
        openDetailsAndReturn()
        assertEquals(listOf("movie$MOVIE_COUNT", "movie${MOVIE_COUNT - 1}"), opened)
    }

    /** From the grid's card 1: card 3 by OK, then from its options, then by OK again. */
    private fun gridOpensAndReturns() {
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        openDetailsAndReturn()
        screen.press(KeyEvent.KEYCODE_MENU)
        openDetailsAndReturn()
        openDetailsAndReturn()
        assertEquals(listOf("movie2", "movie2", "movie2"), opened)
    }

    /** On the first shelf (focus starts on its card 1), card 3 twice and card 4 twice; then card 2 of the next shelf twice. */
    private fun opensAndReturns() {
        openLibrary()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = 2)
        repeat(2) { openDetailsAndReturn() }
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { openDetailsAndReturn() }
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        repeat(2) { openDetailsAndReturn() }
        assertEquals(listOf("movie2", "movie2", "movie3", "movie3", "movie1", "movie1"), opened)
    }

    /** [whileAway] happens once Library has left the screen. */
    private fun openDetailsAndReturn(whileAway: () -> Unit = {}) {
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        whileAway()
        screen.settle()
        nav.popBackStack()
        screen.settle()
    }

    private fun play(id: String) {
        progress.update { list -> list.filterNot { it.contentId == id } + watched(id, at = System.currentTimeMillis()) }
        awaitHistory()
    }

    /** The ViewModel sorts the history on a real background thread, which the screen's fake time does not wait for. */
    private fun awaitHistory() {
        val expected = progress.value.associate { it.contentId to it.lastWatched }
        val deadline = System.nanoTime() + HISTORY_WAIT_NANOS
        while (!viewModel.uiState.value.historyLoaded || viewModel.uiState.value.lastWatchedById != expected) {
            check(System.nanoTime() < deadline) { "the history never reached the ViewModel" }
            Thread.sleep(1)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun remove(id: String) = library.update { list -> list.filterNot { it.id == id } }

    /** On the History tab, focus on the first row's card 1. */
    private fun openHistory() {
        viewModel.onSelectTypeTab(LibraryTypeTab.HISTORY_KEY)
        openLibrary()
    }

    private fun openLibrary() {
        awaitHistory()
        screen.show {
            nav = rememberNavController()
            val contentFocusRequester = remember { FocusRequester() }
            // The app's NavHost fades between destinations.
            NavHost(nav, startDestination = "library", enterTransition = { fadeIn(tween(200)) }, exitTransition = { fadeOut(tween(200)) }) {
                composable("library") {
                    CompositionLocalProvider(LocalContentFocusRequester provides contentFocusRequester) {
                        LibraryScreen(
                            viewModel = viewModel,
                            onNavigateToDetail = { id, _, _ ->
                                opened += id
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
    }

    private fun libraryViewModel() = LibraryViewModel(
        libraryRepository = mockk(relaxed = true) {
            every { isSyncing } returns flowOf(false)
            every { libraryItems } returns library
        },
        metaPrefetcher = mockk<MetaFocusPrefetcher>(relaxed = true) {
            every { cachedBackdrop(any(), any()) } returns null
            every { cachedLandscapeBackdrop(any(), any()) } returns null
            coEvery { landscapeBackdrop(any(), any()) } returns null
        },
        layoutPreferenceDataStore = mockk(relaxed = true) { every { modernLandscapePostersEnabled } returns flowOf(false) },
        libraryPreferences = mockk(relaxed = true) { every { lastSelectedType } returns flowOf(null) },
        authManager = mockk(relaxed = true) { every { authState } returns MutableStateFlow(AuthState.SignedOut) },
        watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { allProgress } returns progress
            every { watchedItems } returns MutableStateFlow(emptyList())
            every { observeWatchedMovieIds() } returns flowOf(emptySet())
        },
        watchedSeriesStateHolder = mockk(relaxed = true) { every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet()) },
        continueWatchingSettings = mockk<ContinueWatchingSettingsDataStore>(relaxed = true) {
            every { dismissedNextUpKeys } returns flowOf(emptySet())
        },
        watchCountDataStore = mockk(relaxed = true) { every { counts } returns flowOf(emptyMap()) },
        trackingSourceController = mockk { every { activeLibraryTracker } returns flowOf(null) },
        posterOptions = openablePosterOptions()
    )

    /** Only shows and closes the options, as the real controller does. */
    private fun openablePosterOptions(): PosterOptionsController {
        val options = MutableStateFlow(PosterOptionsState())
        return mockk(relaxed = true) {
            every { state } returns options
            every { show(any(), any()) } answers {
                options.value = PosterOptionsState(target = firstArg(), addonBaseUrl = secondArg<String?>().orEmpty())
            }
            every { dismiss() } answers { options.value = PosterOptionsState() }
        }
    }

    private fun movies(count: Int) = List(count) { movie("movie$it", addedAt = (count - it).toLong()) }

    private fun watched(id: String, at: Long) = WatchProgress(
        contentId = id,
        contentType = "movie",
        name = id,
        poster = null,
        backdrop = null,
        logo = null,
        videoId = id,
        season = null,
        episode = null,
        episodeTitle = null,
        position = 50,
        duration = 100,
        lastWatched = at
    )

    private fun movie(id: String, addedAt: Long) = LibraryEntry(
        id = id,
        type = "movie",
        name = id,
        poster = null,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        listedAt = addedAt
    )
}

/** Enough for a shelf to end in See all. */
private const val MOVIE_COUNT = LIBRARY_SEE_ALL_MIN_TITLES

/** Enough grid rows and History rows that the first leaves the screen before the last. */
private const val GRID_COUNT = 60
private const val OLD_MONTHS = 6
private const val HISTORY_WAIT_NANOS = 30_000_000_000L
