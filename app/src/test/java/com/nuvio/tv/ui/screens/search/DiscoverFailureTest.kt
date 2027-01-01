package com.nuvio.tv.ui.screens.search

import android.speech.SpeechRecognizer
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogExtra
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.navigation.Screen
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Discover when an addon fails (Spec 218 L12-02) or the addons change (L12-03); voice search's language (X3-04). */
@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverFailureTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val top = testCatalog(id = "top", extra = listOf(CatalogExtra(name = "skip")))
    private val popular = testCatalog(id = "popular", extra = listOf(CatalogExtra(name = "skip")))

    @Test
    fun `a failed first page says so, and Retry loads it`() = runTest(mainDispatcherRule.dispatcher) {
        val catalogs = FailingCatalogRepository().apply { failure = "timeout" }
        val viewModel = viewModel(FlowAddonRepository(flowOf(listOf(testAddon(top)))), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()
        with(viewModel.uiState.value) {
            assertEquals("timeout", discoverError)
            assertFalse(discoverLoading)
            assertTrue(discoverResults.isEmpty())
        }

        catalogs.failure = null
        viewModel.retryDiscover()
        advanceUntilIdle()
        with(viewModel.uiState.value) {
            assertNull(discoverError)
            assertEquals(20, discoverResults.size)
        }
    }

    @Test
    fun `an empty first page is no failure`() = runTest(mainDispatcherRule.dispatcher) {
        val catalogs = FailingCatalogRepository(pageSize = 0)
        val viewModel = viewModel(FlowAddonRepository(flowOf(listOf(testAddon(top)))), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.discoverError)
    }

    @Test
    fun `a failed next page keeps the results and can be asked for again`() = runTest(mainDispatcherRule.dispatcher) {
        val catalogs = FailingCatalogRepository()
        val viewModel = viewModel(FlowAddonRepository(flowOf(listOf(testAddon(top)))), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()

        catalogs.failure = "timeout"
        repeat(2) { failures ->
            viewModel.loadNextDiscoverResults()
            advanceUntilIdle()
            with(viewModel.uiState.value) {
                assertEquals(failures + 1, discoverPageFailures)
                assertTrue(discoverHasMore)
                assertFalse(discoverLoadingMore)
                assertNull(discoverError)
                assertEquals(20, discoverResults.size)
            }
        }

        catalogs.failure = null
        viewModel.loadNextDiscoverResults()
        advanceUntilIdle()
        assertEquals(listOf(0, 20, 20, 20), catalogs.skips)
        assertEquals(40, viewModel.uiState.value.discoverResults.size)
        assertEquals(0, viewModel.uiState.value.discoverPageFailures)
    }

    @Test
    fun `after a failed page only another card asks again`() {
        assertFalse("still on the same card", discoverAsksAgain(cell = 18, from = 18, cardCount = 20))
        assertTrue(discoverAsksAgain(cell = 19, from = 18, cardCount = 20))
        assertFalse("the Load more tile", discoverAsksAgain(cell = 20, from = 19, cardCount = 20))
    }

    @Test
    fun `an addon read that fails says so, and Retry reads again`() = runTest(mainDispatcherRule.dispatcher) {
        var broken = true
        val addons = FlowAddonRepository(flow {
            if (broken) error("no store")
            emit(listOf(testAddon(top)))
        })
        val viewModel = viewModel(addons, FailingCatalogRepository())
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()
        assertEquals("", viewModel.uiState.value.discoverError)

        broken = false
        viewModel.retryDiscover()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.discoverError)
        assertEquals(20, viewModel.uiState.value.discoverResults.size)
    }

    @Test
    fun `an addon added while Discover stays open joins the pills, the grid untouched`() = runTest(mainDispatcherRule.dispatcher) {
        val installed = MutableStateFlow(listOf(testAddon(top)))
        val catalogs = FailingCatalogRepository()
        val viewModel = viewModel(FlowAddonRepository(installed), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()
        viewModel.loadNextDiscoverResults()
        advanceUntilIdle()

        installed.value = listOf(testAddon(top), testAddon(popular).copy(id = "second"))
        advanceUntilIdle()
        with(viewModel.uiState.value) {
            assertEquals(listOf("addon_movie_top", "second_movie_popular"), discoverCatalogs.map { it.key })
            assertEquals("addon_movie_top", selectedDiscoverCatalogKey)
            assertEquals(40, discoverResults.size)
        }
        assertEquals("no request for a list change", listOf(0, 20), catalogs.skips)
    }

    @Test
    fun `removing the shown catalog's addon moves to one that is left, or to none`() = runTest(mainDispatcherRule.dispatcher) {
        val second = testAddon(popular).copy(id = "second")
        val installed = MutableStateFlow(listOf(testAddon(top), second))
        val catalogs = FailingCatalogRepository()
        val viewModel = viewModel(FlowAddonRepository(installed), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()

        installed.value = listOf(second)
        advanceUntilIdle()
        assertEquals("second_movie_popular", viewModel.uiState.value.selectedDiscoverCatalogKey)
        assertEquals(listOf("top", "popular"), catalogs.catalogIds)

        installed.value = emptyList()
        advanceUntilIdle()
        with(viewModel.uiState.value) {
            assertNull(selectedDiscoverCatalogKey)
            assertTrue(discoverResults.isEmpty())
            assertFalse(discoverLoading)
            assertNull(discoverError)
        }
    }

    @Test
    fun `the shown catalog reloads when its addon address changes, not when only its genres do`() = runTest(mainDispatcherRule.dispatcher) {
        val installed = MutableStateFlow(listOf(testAddon(top)))
        val catalogs = FailingCatalogRepository()
        val viewModel = viewModel(FlowAddonRepository(installed), catalogs)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()

        val withGenres = top.copy(extra = top.extra + CatalogExtra(name = "genre", options = listOf("Drama")))
        installed.value = listOf(testAddon(withGenres))
        advanceUntilIdle()
        assertEquals(listOf("Drama"), viewModel.uiState.value.discoverCatalogs.single().genres)
        assertEquals("no request for a genre list", listOf(0), catalogs.skips)

        viewModel.selectDiscoverGenre("Drama")
        advanceUntilIdle()
        // The same addon installed twice, the other copy moved first: its key now names that copy.
        installed.value = listOf(testAddon(withGenres).copy(baseUrl = "https://second.test"), testAddon(withGenres))
        advanceUntilIdle()
        assertEquals(listOf(0, 0, 0), catalogs.skips)
        assertEquals("Drama", viewModel.uiState.value.selectedDiscoverGenre)
    }

    @Test
    fun `a genre opened from Details waits for the addon list`() = runTest(mainDispatcherRule.dispatcher) {
        val installed = MutableStateFlow(emptyList<Addon>())
        val route = SavedStateHandle(mapOf(Screen.Discover.TYPE_ARG to "movie", Screen.Discover.GENRE_ARG to "Drama"))
        val viewModel = viewModel(FlowAddonRepository(installed), FailingCatalogRepository(), route)
        viewModel.ensureDiscoverLoaded()
        advanceUntilIdle()

        installed.value = listOf(testAddon(top.copy(extra = top.extra + CatalogExtra(name = "genre", options = listOf("Drama")))))
        advanceUntilIdle()
        assertEquals("Drama", viewModel.uiState.value.selectedDiscoverGenre)
    }

    @Test
    fun `voice search listens in the chosen app language until the recogniser refuses it`() {
        assertEquals("ur", voiceLanguage("ur", refused = false))
        assertEquals("pt-BR", voiceLanguage("pt-BR", refused = false))
        assertNull("the system language is in use", voiceLanguage("", refused = false))
        assertNull(voiceLanguage(LocaleCache.UNSET, refused = false))
        assertNull(voiceLanguage("ur", refused = true))
        assertTrue(isVoiceLanguageRefusal(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
        assertTrue(isVoiceLanguageRefusal(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertFalse(isVoiceLanguageRefusal(SpeechRecognizer.ERROR_NO_MATCH))
    }

    private fun viewModel(
        addons: AddonRepository,
        catalogs: CatalogRepository,
        route: SavedStateHandle = SavedStateHandle()
    ) = DiscoverViewModel(
        addonRepository = addons,
        catalogRepository = catalogs,
        metaPrefetcher = mockk(relaxed = true),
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
        posterOptions = mockk(relaxed = true),
        savedStateHandle = route
    )

    private class FlowAddonRepository(private val installed: Flow<List<Addon>>) :
        AddonRepository by SingleAddonRepository(testAddon()) {
        override fun getInstalledAddons(): Flow<List<Addon>> = installed
    }
}

/** Serves [pageSize] titles a page, or [failure] while it is set. */
internal class FailingCatalogRepository(var pageSize: Int = 20) : CatalogRepository {
    var failure: String? = null
    val skips = mutableListOf<Int>()
    val catalogIds = mutableListOf<String>()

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
        skips += skip
        catalogIds += catalogId
        emit(NetworkResult.Loading)
        failure?.let {
            emit(NetworkResult.Error(it))
            return@flow
        }
        emit(
            NetworkResult.Success(
                CatalogRow(
                    addonId = addonId, addonName = addonName, addonBaseUrl = addonBaseUrl, catalogId = catalogId,
                    catalogName = catalogName, type = ContentType.MOVIE, items = (skip until skip + pageSize).map(::title),
                    hasMore = true, supportsSkip = true, skipStep = skipStep, nextSkip = skip + pageSize, extraArgs = extraArgs
                )
            )
        )
    }

    override suspend fun clearCaches() = Unit

    private fun title(number: Int) = MetaPreview(
        id = "m$number", type = ContentType.MOVIE, name = "m$number", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
    )
}
