package com.nuvio.tv.ui.screens.collection

import android.app.Application
import android.view.KeyEvent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.screens.home.HomeScreenFocusState
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec 207 S4 (F42): a Tabs folder opened for the first time gives focus to card 1 once its first page is in, unless the
 * user moved to another tab meanwhile. Opens the real FolderDetailScreen from another page, as the app does.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class FolderTabsFocusTest {

    @get:Rule
    val screen = ScreenHarness()

    private val opened = mutableListOf<String>()
    private val openedFrom = mutableListOf<String>()
    private lateinit var nav: NavHostController
    private val viewModel = mockk<FolderDetailViewModel>(relaxed = true)
    private val uiState = MutableStateFlow(FolderDetailUiState())

    @Test
    fun `card 1 takes focus when the first page arrives`() {
        openLoadingFolder()
        pageArrives()
        // The focused card, not a neighbour: only that call warms Details (Spec 218 F-2).
        verify { viewModel.onItemFocused(match { it.id == "tab0-movie0" }) }
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("tab0-movie0"), opened)
        assertEquals("in All a title without an addon does not name the row's", listOf(""), openedFrom)
    }

    @Test
    fun `card 1 takes focus when the pages were cached`() {
        openLoadingFolder(cached = true)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("tab0-movie0"), opened)
    }

    @Test
    fun `a tab the user moved to while the pages loaded keeps focus`() {
        openLoadingFolder()
        // Down puts focus on the tabs if nothing has it yet.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(1, uiState.value.selectedTabIndex)
        pageArrives()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(emptyList<String>(), opened)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(2, uiState.value.selectedTabIndex)
    }

    @Test
    fun `the tab keeps focus when a page that failed arrives after Retry`() {
        openLoadingFolder()
        updateTabs { it.copy(isLoading = false, error = "No network") }
        // The tabs, then Retry.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("Retry was pressed", true, uiState.value.tabs[0].isLoading)
        pageArrives()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(emptyList<String>(), opened)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(1, uiState.value.selectedTabIndex)
    }

    @Test
    fun `a move to another tab and back within a frame keeps the tab too`() {
        openLoadingFolder()
        screen.pressWithinAFrame(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(0, uiState.value.selectedTabIndex)
        pageArrives()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(emptyList<String>(), opened)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(1, uiState.value.selectedTabIndex)
    }

    @Test
    fun `card 1 takes focus when an empty source answers first`() {
        openLoadingFolder()
        updateTabs { if (it.isAllTab) it.copy(isLoading = false, catalogRow = page("tab0").copy(items = emptyList())) else it }
        pageArrives()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("tab0-movie0"), opened)
    }

    /** From a page with focus, as OK on a folder tile: the folder's loading state, then its tabs. */
    private fun openLoadingFolder(cached: Boolean = false) {
        every { viewModel.uiState } returns uiState
        every { viewModel.followLayoutFocusState } returns MutableStateFlow(HomeScreenFocusState())
        every { viewModel.enrichingItemId } returns MutableStateFlow(null)
        every { viewModel.enrichedPreviews } returns MutableStateFlow(emptyMap())
        every { viewModel.failedEnrichmentIds } returns MutableStateFlow(emptySet())
        every { viewModel.trailerPreviewUrls } returns MutableStateFlow(emptyMap())
        every { viewModel.trailerPreviewAudioUrls } returns MutableStateFlow(emptyMap())
        every { viewModel.posterOptions } returns mockk<PosterOptionsController>(relaxed = true) {
            every { state } returns MutableStateFlow(PosterOptionsState())
        }
        every { viewModel.retrySource(any()) } answers { updateTabs { it.copy(isLoading = true, error = null) } }
        every { viewModel.selectTab(any()) } answers { uiState.update { it.copy(selectedTabIndex = firstArg()) } }
        screen.show {
            nav = rememberNavController()
            // The app's NavHost fades between destinations.
            NavHost(nav, startDestination = "home", enterTransition = { fadeIn(tween(200)) }, exitTransition = { fadeOut(tween(200)) }) {
                composable("home") {
                    val tile = remember { FocusRequester() }
                    LaunchedEffect(Unit) { tile.requestFocusAfterFrames() }
                    Box(Modifier.fillMaxSize().focusRequester(tile).focusable())
                }
                composable("folder") {
                    FolderDetailScreen(
                        viewModel = viewModel,
                        onNavigateToDetail = { id, _, addonBaseUrl ->
                            opened += id
                            openedFrom += addonBaseUrl
                        },
                        onBack = {}
                    )
                }
            }
        }
        nav.navigate("folder")
        uiState.value = FolderDetailUiState(
            isLoading = false,
            folder = CollectionFolder(id = "2010s", title = "2010s"),
            collectionTitle = "Decades",
            tabs = List(3) { FolderTab(label = "Tab $it", isAllTab = it == 0) }
        )
        if (cached) pageArrives() else screen.settle()
    }

    private fun updateTabs(change: (FolderTab) -> FolderTab) {
        uiState.update { state -> state.copy(tabs = state.tabs.map(change)) }
        screen.settle()
    }

    private fun pageArrives() {
        uiState.update { state ->
            state.copy(tabs = state.tabs.mapIndexed { index, tab -> tab.copy(isLoading = false, error = null, catalogRow = page("tab$index")) })
        }
        screen.settle()
    }

    private fun page(tab: String) = CatalogRow(
        addonId = "addon",
        addonName = "Addon",
        addonBaseUrl = "https://addon.example",
        catalogId = tab,
        catalogName = tab,
        type = ContentType.MOVIE,
        items = List(8) { movie("$tab-movie$it") }
    )

    private fun movie(id: String) = MetaPreview(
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
