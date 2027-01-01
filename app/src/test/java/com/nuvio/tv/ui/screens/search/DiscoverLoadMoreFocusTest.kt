package com.nuvio.tv.ui.screens.search

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsController
import com.nuvio.tv.ui.components.posteroptions.PosterOptionsState
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Focus and auto-load around a next page that fails (Spec 218 L12-02): the real DiscoverScreen, driven with D-pad keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class DiscoverLoadMoreFocusTest {

    @get:Rule
    val screen = ScreenHarness()

    private val catalogs = GatedCatalogRepository()
    private val opened = mutableListOf<String>()

    @Test
    fun `a failing page is asked for once per move to another card`() {
        openDiscover()
        assertEquals("the first page, then one failed page", 2, catalogs.requests)
        screen.settle()
        assertEquals("no loop while focus stays", 2, catalogs.requests)

        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        val onGrid = catalogs.requests
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(onGrid + 1, catalogs.requests)
        screen.settle()
        assertEquals(onGrid + 1, catalogs.requests)
    }

    @Test
    fun `Load more keeps focus through a failure, and the first new card takes it when the page lands`() {
        openDiscover()
        focusLoadMore()
        // The second OK, on the Loading tile, asks nothing.
        repeat(2) { askWhileThePageHangs() }
        assertNotNull(screen.boundsOf("Loading..."))
        endThePage(failed = true)
        assertNotNull("the failed page leaves the tile", screen.boundsOf("Load more"))

        askWhileThePageHangs()
        endThePage(failed = false)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("m$PAGE"), opened)
    }

    @Test
    fun `a last page that brings nothing hands focus from the tile to the last card`() {
        openDiscover()
        focusLoadMore()
        catalogs.nextPageSize = 0
        askWhileThePageHangs()
        endThePage(failed = false)
        assertNull("the tile is gone", screen.boundsOf("Load more"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("m${PAGE - 1}"), opened)
    }

    @Test
    fun `a page that fails after focus left the tile does not pull it back`() = leavesTheTile(failed = true)

    @Test
    fun `a page that lands after focus left the tile does not pull it back`() = leavesTheTile(failed = false)

    private fun leavesTheTile(failed: Boolean) {
        openDiscover()
        focusLoadMore()
        askWhileThePageHangs()
        screen.press(KeyEvent.KEYCODE_DPAD_LEFT)
        endThePage(failed)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("m${PAGE - 1}"), opened)
    }

    /** From the pills to the tile after the last card: down the first column, then along the last row. */
    private fun focusLoadMore() {
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 3)
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT, times = PAGE % CARDS_A_ROW)
    }

    private fun askWhileThePageHangs() {
        val hanging = catalogs.gate != null
        if (!hanging) catalogs.gate = CompletableDeferred()
        val before = catalogs.requests
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(if (hanging) before else before + 1, catalogs.requests)
        assertTrue("no card was opened", opened.isEmpty())
    }

    private fun endThePage(failed: Boolean) {
        catalogs.failing = failed
        catalogs.gate?.complete(Unit)
        catalogs.gate = null
        screen.settle()
    }

    private fun openDiscover() {
        val viewModel = discoverViewModel()
        screen.show {
            // The app's top bar hands focus to the screen.
            val content = remember { FocusRequester() }
            Box(Modifier.focusRequester(content).focusGroup()) {
                DiscoverScreen(viewModel = viewModel, onNavigateToDetail = { id, _, _ -> opened += id })
            }
            LaunchedEffect(Unit) { content.requestFocusAfterFrames() }
        }
    }

    private fun discoverViewModel() = DiscoverViewModel(
        addonRepository = SingleAddonRepository(testAddon(testCatalog("top", listOf(CatalogExtra("skip"))))),
        catalogRepository = catalogs,
        metaPrefetcher = mockk(relaxed = true) { every { cachedBackdrop(any(), any()) } returns null },
        layoutPreferenceDataStore = mockk<LayoutPreferenceDataStore> {
            every { discoverLocation } returns flowOf(DiscoverLocation.IN_SEARCH)
            every { catalogTypeSuffixEnabled } returns flowOf(true)
            every { modernLandscapePostersEnabled } returns flowOf(false)
            every { hideUnreleasedContent } returns flowOf(false)
        },
        watchProgressRepository = mockk<WatchProgressRepository> { every { observeWatchedMovieIds() } returns flowOf(emptySet()) },
        watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder> {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        },
        posterOptions = mockk<PosterOptionsController>(relaxed = true) {
            every { state } returns MutableStateFlow(PosterOptionsState())
        },
        savedStateHandle = SavedStateHandle()
    )

    /** The first page always loads; a next page waits for [gate] while there is one, then fails while [failing]. */
    private class GatedCatalogRepository : CatalogRepository {
        private val pages = FailingCatalogRepository(pageSize = PAGE)
        var gate: CompletableDeferred<Unit>? = null
        var failing = true
        var nextPageSize = PAGE
        var requests = 0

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
            requests++
            if (skip > 0) gate?.await()
            if (skip > 0) pages.pageSize = nextPageSize
            pages.failure = "timeout".takeIf { skip > 0 && failing }
            emitAll(
                pages.getCatalog(
                    addonBaseUrl, addonId, addonName, catalogId, catalogName, type, skip, skipStep, extraArgs, supportsSkip, packGate,
                    networkLimit
                )
            )
        }

        override suspend fun clearCaches() = Unit
    }

    private companion object {
        /** Two full rows and four cards, the tile fifth on the last row. */
        const val CARDS_A_ROW = 7
        const val PAGE = 18
    }
}
