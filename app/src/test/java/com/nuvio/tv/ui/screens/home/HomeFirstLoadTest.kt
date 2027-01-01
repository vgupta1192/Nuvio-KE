package com.nuvio.tv.ui.screens.home

import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.CatalogRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 217 L7-02: Home's first load starts as soon as its stored settings are read, and not before. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeFirstLoadTest {
    private val dispatcher = StandardTestDispatcher()
    private val order = MutableSharedFlow<List<String>>(replay = 1)
    private val hidden = MutableSharedFlow<List<String>>(replay = 1)
    private val installed = MutableStateFlow(listOf(addon()))
    private val loaded = mutableListOf<String>()
    private val limits = mutableSetOf<Semaphore?>()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(): HomeViewModel {
        val layout = layoutPrefsStoreEmitting()
        every { layout.homeCatalogOrderKeys } returns order
        every { layout.disabledHomeCatalogKeys } returns hidden
        every { layout.followAddonsOrder } returns flowOf(false)
        every { layout.customCatalogTitles } returns flowOf(emptyMap())
        val catalogs = mockk<CatalogRepository> {
            every {
                getCatalog(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                loaded += arg<String>(3)
                limits += arg<Semaphore?>(11)
                flow { awaitCancellation() }
            }
        }
        return testHomeViewModel(
            layoutPreferences = layout,
            addonRepository = mockk<AddonRepository>(relaxed = true) { every { getInstalledAddons() } returns installed },
            catalogRepository = catalogs,
            collectionsDataStore = mockk<CollectionsDataStore>(relaxed = true) { every { collections } returns flowOf(emptyList()) }
        )
    }

    private fun HomeViewModel.start() {
        observeLayoutPreferencesPipeline()
        loadHomeCatalogOrderPreferencePipeline()
        loadFollowAddonsOrderPipeline()
        loadDisabledHomeCatalogPreferencePipeline()
        loadCustomCatalogTitlesPipeline()
        observeCollectionsPipeline()
        observeInstalledAddonsPipeline()
    }

    /**
     * The fake loads never end, so Home's background sweep polls for as long as the view model lives, and
     * runTest's final cleanup would advance virtual time through that poll forever.
     */
    private fun TestScope.withStartedHome(check: TestScope.(HomeViewModel) -> Unit) {
        val viewModel = viewModel()
        try {
            viewModel.start()
            check(viewModel)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `stored settings that are already read start the load without a timer`() = runTest(dispatcher) {
        order.tryEmit(emptyList())
        hidden.tryEmit(emptyList())
        withStartedHome { viewModel ->
            runCurrent()
            assertEquals(listOf("top", "new"), loaded)
            assertEquals(setOf<Semaphore?>(viewModel.catalogLoadSemaphore), limits)
            assertTrue(viewModel.collectionsLoadedOnce)
        }
    }

    @Test
    fun `the first load and the first collections pass wait for the order and the hidden rows`() = runTest(dispatcher) {
        withStartedHome { viewModel ->
            order.tryEmit(emptyList())
            testScheduler.advanceTimeBy(5_000)
            assertEquals(emptyList<String>(), loaded)
            assertFalse(viewModel.collectionsLoadedOnce)

            hidden.tryEmit(listOf(catalogKey(addonId = "addon", type = "movie", catalogId = "top")))
            runCurrent()
            // One load, already without the hidden row.
            assertEquals(listOf("new"), loaded)
            assertTrue(viewModel.collectionsLoadedOnce)
        }
    }

    @Test
    fun `an addon list still being read is not no addons`() = runTest(dispatcher) {
        order.tryEmit(emptyList())
        hidden.tryEmit(emptyList())
        installed.value = emptyList()
        withStartedHome { viewModel ->
            // Long enough for the collections' row pass to be drawn.
            testScheduler.advanceTimeBy(250)
            assertTrue(viewModel.collectionsLoadedOnce)
            assertTrue(viewModel._uiState.value.isLoading)
            assertNull(viewModel._uiState.value.error)

            installed.value = listOf(addon())
            runCurrent()
            assertEquals(listOf("top", "new"), loaded)
        }
    }

    @Test
    fun `a new addon without catalogs drops the enriched marks`() = runTest(dispatcher) {
        order.tryEmit(emptyList())
        hidden.tryEmit(emptyList())
        withStartedHome { viewModel ->
            runCurrent()
            viewModel.prefetchedExternalMetaIds += "tt1"
            installed.value = listOf(addon().copy(name = "Renamed")) // no reload
            runCurrent()
            assertTrue("tt1" in viewModel.prefetchedExternalMetaIds)

            installed.value = listOf(addon().copy(id = "meta", baseUrl = "https://meta.example", catalogs = emptyList()), addon())
            runCurrent()
            assertFalse("tt1" in viewModel.prefetchedExternalMetaIds)
        }
    }

    @Test
    fun `no addons at all ends the loading state`() = runTest(dispatcher) {
        order.tryEmit(emptyList())
        hidden.tryEmit(emptyList())
        installed.value = emptyList()
        withStartedHome { viewModel ->
            testScheduler.advanceTimeBy(1_000)
            assertFalse(viewModel._uiState.value.isLoading)
            assertNotNull(viewModel._uiState.value.error)
        }
    }

    private fun addon() = Addon(
        id = "addon",
        name = "Addon",
        version = "1",
        description = null,
        logo = null,
        baseUrl = "https://addon.example",
        catalogs = listOf("top", "new").map { CatalogDescriptor(type = ContentType.MOVIE, rawType = "movie", id = it, name = it) },
        types = listOf(ContentType.MOVIE),
        resources = emptyList()
    )
}
