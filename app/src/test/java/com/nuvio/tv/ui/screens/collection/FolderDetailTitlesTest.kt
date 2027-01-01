package com.nuvio.tv.ui.screens.collection

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbApiKeyProvider
import com.nuvio.tv.core.tmdb.TmdbCollectionSourceResolver
import com.nuvio.tv.core.tmdb.TmdbKeyState
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.trailer.TrailerService
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.ui.screens.home.TEST_LAYOUT_PREFS
import com.nuvio.tv.ui.screens.home.layoutPrefsStoreEmitting
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Which titles a TMDB folder holds and whose details they show: Hide unreleased paging (Spec 218 L11-08), equal TMDB
 * numbers (L11-11, F-4), a failed lookup (F-1), the id Details asks for (F-2) and a trailer miss that expires.
 */
class FolderDetailTitlesTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val films = TmdbCollectionSource(sourceType = TmdbCollectionSourceType.DISCOVER, title = "Films")
    private val shows = films.copy(title = "Shows", mediaType = TmdbCollectionMediaType.TV)

    @Test
    fun `a later page of unreleased titles only keeps paging, a repeated page ends it`() = runTest(mainDispatcherRule.dispatcher) {
        // Strict: the setting must reach the resolver.
        val resolver = mockk<TmdbCollectionSourceResolver> {
            every { resolve(films, 1, true) } returns flowOf(NetworkResult.Success(row(1, title("tmdb:1", "2001-01-01"))))
            every { resolve(films, 2, true) } returns flowOf(NetworkResult.Success(row(2, title("tmdb:2", "2999-01-01"))))
            every { resolve(films, 3, true) } returns flowOf(NetworkResult.Success(row(3, title("tmdb:1", "2001-01-01"))))
        }
        val viewModel = viewModel(listOf(films), resolver, hideUnreleased = true)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        viewModel.loadMoreItems(0)
        val second = viewModel.uiState.first { it.tabs[0].catalogRow?.currentPage == 2 }.tabs[0].catalogRow!!
        assertEquals(listOf("tmdb:1"), second.items.map { it.id })
        assertTrue("released titles may follow", second.hasMore)

        viewModel.loadMoreItems(0)
        val third = viewModel.uiState.first { it.tabs[0].catalogRow?.currentPage == 3 }.tabs[0].catalogRow!!
        assertEquals(false, third.hasMore)
    }

    @Test
    fun `details fetched for a show leave the film with its number alone`() = runTest(mainDispatcherRule.dispatcher) {
        val film = title("tmdb:7", "2001-01-01")
        val show = film.copy(type = ContentType.SERIES, rawType = "series")
        val resolver = mockk<TmdbCollectionSourceResolver> {
            every { resolve(films, 1, false) } returns flowOf(NetworkResult.Success(row(1, film)))
            every { resolve(shows, 1, false) } returns flowOf(NetworkResult.Success(row(1, show).copy(type = ContentType.SERIES)))
        }
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("series", "tmdb:7", any()) } returns flowOf(NetworkResult.Success(meta("Show details")))
            every { getMetaFromAllAddons("movie", "tmdb:7", any()) } returns flowOf(NetworkResult.Success(meta("Film details")))
        }
        val viewModel = viewModel(listOf(films, shows), resolver, metaRepository = metaRepository)
        // The All tab holds both.
        val loaded = viewModel.uiState.first { s -> s.tabs.size == 3 && s.tabs.all { it.catalogRow != null } }
        assertEquals(listOf("movie", "series"), loaded.tabs[0].catalogRow!!.items.map { it.apiType })

        viewModel.onItemFocused(show)
        viewModel.enrichedPreviews.first { it["tmdb:7"]?.name == "Show details" }
        val names = viewModel.uiState.value.tabs[0].catalogRow!!.items.map { it.name }
        assertEquals(listOf("tmdb:7", "Show details"), names)

        // The film is not "already fetched" because the show was.
        viewModel.onItemFocused(film)
        viewModel.enrichedPreviews.first { it["tmdb:7"]?.name == "Film details" }
        viewModel.onItemFocused(show)
        assertEquals("Show details", viewModel.enrichedPreviews.value["tmdb:7"]?.name)
    }

    @Test
    fun `a lookup that failed is asked again on the next focus, the title still showing`() = runTest(mainDispatcherRule.dispatcher) {
        var answer: Flow<NetworkResult<Meta>> = flowOf(NetworkResult.Error("timeout"))
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", "tmdb:1", any()) } answers { answer }
        }
        val film = title("tmdb:1", "2001-01-01")
        val viewModel = viewModel(listOf(films), resolverWith(film), metaRepository = metaRepository, viewMode = FolderViewMode.ROWS)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        viewModel.onItemFocused(film)
        assertEquals("tmdb:1", viewModel.enrichedPreviews.first { "tmdb:1" in it }.getValue("tmdb:1").name)
        assertNull(viewModel.enrichingItemId.value)

        val asked = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        answer = flow {
            asked.complete(Unit)
            reply.await()
            emit(NetworkResult.Success(meta("Details")))
        }
        viewModel.onItemFocused(film)
        asked.await()
        // The hero hides its text while this id is set: a retry must not blank a title already shown.
        assertNull(viewModel.enrichingItemId.value)
        reply.complete(Unit)
        viewModel.enrichedPreviews.first { it["tmdb:1"]?.name == "Details" }
    }

    @Test
    fun `a neighbour whose lookup failed is asked again, one no addon has is not`() = runTest(mainDispatcherRule.dispatcher) {
        val asks = AtomicInteger()
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", "tmdb:1", any()) } answers {
                flowOf(if (asks.incrementAndGet() == 1) NetworkResult.Error("timeout") else NetworkResult.Success(meta("Details")))
            }
            every { getMetaFromAllAddons("movie", "tmdb:2", any()) } answers {
                asks.incrementAndGet()
                flowOf(NetworkResult.Error("no such title", NetworkResult.META_NOT_FOUND_CODE))
            }
        }
        val film = title("tmdb:1", "2001-01-01")
        val unknown = title("tmdb:2", "2001-01-01")
        val viewModel = viewModel(listOf(films), resolverWith(film, unknown), metaRepository = metaRepository)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        // Asked repeatedly: a request made while the first is still running shares it.
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                while (viewModel.enrichedPreviews.value["tmdb:1"]?.name != "Details") {
                    withContext(Dispatchers.Main) { viewModel.preloadAdjacentItem(film) }
                    delay(50)
                }
                asks.set(0)
                repeat(40) {
                    withContext(Dispatchers.Main) { viewModel.preloadAdjacentItem(unknown) }
                    delay(50)
                }
            }
        }
        assertEquals(1, asks.get())
    }

    @Test
    fun `a show's late details leave the focused film with its number alone`() = runTest(mainDispatcherRule.dispatcher) {
        val film = title("tmdb:7", "2001-01-01")
        val show = film.copy(type = ContentType.SERIES, rawType = "series")
        val resolver = mockk<TmdbCollectionSourceResolver> {
            every { resolve(films, 1, false) } returns flowOf(NetworkResult.Success(row(1, film)))
            every { resolve(shows, 1, false) } returns flowOf(NetworkResult.Success(row(1, show).copy(type = ContentType.SERIES)))
        }
        val reply = CompletableDeferred<Unit>()
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", "tmdb:7", any()) } returns flowOf(NetworkResult.Success(meta("Film details")))
            every { getMetaFromAllAddons("series", "tmdb:7", any()) } returns flow {
                reply.await()
                emit(NetworkResult.Success(meta("Show details")))
            }
        }
        val viewModel = viewModel(listOf(films, shows), resolver, metaRepository = metaRepository, viewMode = FolderViewMode.ROWS)
        viewModel.uiState.first { s -> s.tabs.size == 3 && s.tabs.all { it.catalogRow != null } }
        viewModel.onItemFocused(film)
        viewModel.enrichedPreviews.first { it["tmdb:7"]?.name == "Film details" }

        viewModel.onItemFocused(show)
        viewModel.enrichingItemId.first { it == "tmdb:7" }
        viewModel.onItemFocused(film)
        assertNull("the film is not the title being looked up", viewModel.enrichingItemId.value)

        reply.complete(Unit)
        viewModel.uiState.first { s -> s.tabs[2].catalogRow!!.items.single().name == "Show details" }
        withContext(Dispatchers.Default) { delay(200) }
        assertEquals("Film details", viewModel.enrichedPreviews.value["tmdb:7"]?.name)
        viewModel.onItemFocused(show)
        assertEquals("Show details", viewModel.enrichedPreviews.value["tmdb:7"]?.name)
    }

    @Test
    fun `a neighbour's details leave the focused film with its number alone`() = runTest(mainDispatcherRule.dispatcher) {
        val film = title("tmdb:7", "2001-01-01")
        val show = film.copy(type = ContentType.SERIES, rawType = "series")
        val resolver = mockk<TmdbCollectionSourceResolver> {
            every { resolve(films, 1, false) } returns flowOf(NetworkResult.Success(row(1, film)))
            every { resolve(shows, 1, false) } returns flowOf(NetworkResult.Success(row(1, show).copy(type = ContentType.SERIES)))
        }
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", "tmdb:7", any()) } returns flowOf(NetworkResult.Success(meta("Film details")))
            every { getMetaFromAllAddons("series", "tmdb:7", any()) } returns flowOf(NetworkResult.Success(meta("Show details")))
        }
        val viewModel = viewModel(listOf(films, shows), resolver, metaRepository = metaRepository)
        viewModel.uiState.first { s -> s.tabs.size == 3 && s.tabs.all { it.catalogRow != null } }
        viewModel.onItemFocused(film)
        viewModel.enrichedPreviews.first { it["tmdb:7"]?.name == "Film details" }

        viewModel.preloadAdjacentItem(show)
        viewModel.uiState.first { s -> s.tabs[2].catalogRow!!.items.single().name == "Show details" }
        withContext(Dispatchers.Default) { delay(200) }
        assertEquals("Film details", viewModel.enrichedPreviews.value["tmdb:7"]?.name)
    }

    @Test
    fun `a focused title is prefetched under the id Details asks for, also once its details show`() = runTest(mainDispatcherRule.dispatcher) {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", any(), any()) } returns flowOf(NetworkResult.Success(meta("Details")))
        }
        val tmdbService = mockk<TmdbService> {
            coEvery { tmdbToImdb(603, "movie") } returns "tt0133093"
            coEvery { tmdbToImdb(1, "movie") } returns null
        }
        val known = title("tmdb:603", "1999-03-31")
        val unknown = title("tmdb:1", "2001-01-01")
        val viewModel = viewModel(
            listOf(films), resolverWith(known, unknown), metaRepository = metaRepository, tmdbService = tmdbService
        )
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        // Its details arrive as a neighbour's first: focus then finds nothing left to look up for the hero.
        viewModel.preloadAdjacentItem(known)
        viewModel.enrichedPreviews.first { it["tmdb:603"]?.name == "Details" }
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons("movie", "tt0133093", any()) }
        viewModel.onItemFocused(known)
        // Passed within the settle time: not asked for.
        viewModel.onItemFocused(unknown)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons("movie", "tt0133093", any()) }
        coVerify(exactly = 1) { tmdbService.tmdbToImdb(1, "movie") }

        viewModel.onItemFocused(known)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tt0133093", any()) }
    }

    @Test
    fun `an addon title is asked for once per settled focus, also when its lookup fails`() = runTest(mainDispatcherRule.dispatcher) {
        val source = "https://addon.example"
        val reply = CompletableDeferred<NetworkResult<Meta>>()
        var answer: Flow<NetworkResult<Meta>> = flowOf(NetworkResult.Error("timeout"))
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", "tt0000001", any()) } answers { answer }
        }
        val film = title("tt0000001", "2001-01-01").copy(sourceAddonBaseUrl = source)
        val viewModel = viewModel(listOf(films), resolverWith(film), metaRepository = metaRepository)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        repeat(2) { settled ->
            viewModel.onItemFocused(film)
            withContext(Dispatchers.Default) { delay(600) }
            verify(exactly = settled + 1) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", any()) }
        }

        // The prefetch names no source, so the repository could not join it to a hero lookup still running.
        answer = flow { emit(reply.await()) }
        viewModel.onItemFocused(film)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", null) }
        reply.complete(NetworkResult.Success(meta("Details")))
        withContext(Dispatchers.Default) { delay(200) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", null) }
    }

    @Test
    fun `a tmdb title whose lookup failed is still asked for once under its IMDb id`() = runTest(mainDispatcherRule.dispatcher) {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", any(), any()) } returns flowOf(NetworkResult.Error("timeout"))
        }
        val tmdbService = mockk<TmdbService> { coEvery { tmdbToImdb(603, "movie") } returns "tt0133093" }
        val film = title("tmdb:603", "1999-03-31")
        val viewModel = viewModel(listOf(films), resolverWith(film), metaRepository = metaRepository, tmdbService = tmdbService)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        viewModel.onItemFocused(film)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tmdb:603", any()) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tt0133093", any()) }
    }

    @Test
    fun `a title passed on the way to one already enriched is not asked for`() = runTest(mainDispatcherRule.dispatcher) {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", any(), any()) } returns flowOf(NetworkResult.Success(meta("Details")))
        }
        val passed = title("tt0000001", "2001-01-01")
        val enriched = title("tt0000002", "2001-01-01")
        val viewModel = viewModel(listOf(films), resolverWith(passed, enriched), metaRepository = metaRepository)
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }
        viewModel.onItemFocused(enriched)
        viewModel.enrichedPreviews.first { it["tt0000002"]?.name == "Details" }

        viewModel.onItemFocused(passed)
        viewModel.onItemFocused(enriched)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", any()) }
    }

    @Test
    fun `with external details off, Rows prefetch an addon title as Home does`() = runTest(mainDispatcherRule.dispatcher) {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", any(), any()) } returns flowOf(NetworkResult.Success(meta("Details")))
        }
        val film = title("tt0000001", "2001-01-01").copy(sourceAddonBaseUrl = "https://addon.example")
        val viewModel = viewModel(
            listOf(films), resolverWith(film), metaRepository = metaRepository, viewMode = FolderViewMode.ROWS, externalMeta = false
        )
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        viewModel.onItemFocused(film)
        withContext(Dispatchers.Default) { delay(600) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", null) }
    }

    @Test
    fun `with external details off, Tabs prefetch only what Details asks every addon for`() = runTest(mainDispatcherRule.dispatcher) {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromAllAddons("movie", any(), any()) } returns flowOf(NetworkResult.Success(meta("Details")))
        }
        val addonTitle = title("tt0000001", "2001-01-01").copy(sourceAddonBaseUrl = "https://addon.example")
        val sourceless = title("tt0000002", "2001-01-01")
        val viewModel = viewModel(
            listOf(films), resolverWith(addonTitle, sourceless), metaRepository = metaRepository, externalMeta = false
        )
        viewModel.uiState.first { it.tabs.singleOrNull()?.catalogRow != null }

        for (film in listOf(addonTitle, sourceless)) {
            viewModel.onItemFocused(film)
            withContext(Dispatchers.Default) { delay(600) }
        }
        verify(exactly = 0) { metaRepository.getMetaFromAllAddons("movie", "tt0000001", any()) }
        verify(exactly = 1) { metaRepository.getMetaFromAllAddons("movie", "tt0000002", any()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a title without a trailer is asked again after five minutes`() = runTest(mainDispatcherRule.dispatcher) {
        val trailerService = mockk<TrailerService> {
            coEvery { getTrailerPlaybackSourceForItem(any(), any(), any(), any()) } returns null
        }
        val film = title("tmdb:1", "2001-01-01")
        val viewModel = viewModel(listOf(films), resolverWith(film), trailerService = trailerService)
        var now = 0L
        mockkStatic(SystemClock::class)
        try {
            every { SystemClock.elapsedRealtime() } answers { now }
            fun ask() {
                viewModel.requestTrailerPreview("tmdb:1", "tmdb:1", "2001", "movie")
                runCurrent()
            }
            ask()
            now = 5 * 60_000L - 1
            ask()
            coVerify(exactly = 1) { trailerService.getTrailerPlaybackSourceForItem(any(), any(), any(), any()) }
            now++
            ask()
            coVerify(exactly = 2) { trailerService.getTrailerPlaybackSourceForItem(any(), any(), any(), any()) }
        } finally {
            unmockkStatic(SystemClock::class)
        }
    }

    private fun resolverWith(vararg items: MetaPreview) = mockk<TmdbCollectionSourceResolver> {
        every { resolve(films, 1, false) } returns flowOf(NetworkResult.Success(row(1, *items)))
    }

    private fun viewModel(
        sources: List<TmdbCollectionSource>,
        resolver: TmdbCollectionSourceResolver,
        hideUnreleased: Boolean = false,
        metaRepository: MetaRepository = mockk(relaxed = true),
        viewMode: FolderViewMode = FolderViewMode.TABBED_GRID,
        tmdbService: TmdbService = mockk(relaxed = true),
        trailerService: TrailerService = mockk(relaxed = true),
        externalMeta: Boolean = true
    ) = FolderDetailViewModel(
        appContext = mockk(relaxed = true),
        savedStateHandle = SavedStateHandle(mapOf("collectionId" to "c", "folderId" to "f")),
        collectionsDataStore = mockk<CollectionsDataStore> {
            every { collections } returns flowOf(
                listOf(
                    Collection(
                        id = "c", title = "Collection", viewMode = viewMode,
                        folders = listOf(CollectionFolder(id = "f", title = "Folder", sources = sources))
                    )
                )
            )
        },
        addonRepository = mockk { every { getInstalledAddons() } returns flowOf(emptyList()) },
        catalogRepository = mockk(relaxed = true),
        layoutPreferenceDataStore = layoutPrefsStoreEmitting(TEST_LAYOUT_PREFS.copy(hideUnreleasedContent = hideUnreleased)).also {
            every { it.preferExternalMetaAddonDetail } returns MutableStateFlow(externalMeta)
        },
        watchProgressRepository = mockk(relaxed = true) {
            every { observeWatchedMovieIds() } returns MutableStateFlow(emptySet())
        },
        watchedSeriesStateHolder = mockk(relaxed = true) {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        },
        metaRepository = metaRepository,
        trailerService = trailerService,
        tmdbCollectionSourceResolver = resolver,
        tmdbApiKeys = mockk<TmdbApiKeyProvider> {
            every { state } returns MutableStateFlow(TmdbKeyState(userKey = "", effectiveKey = ""))
        },
        tmdbService = tmdbService,
        posterOptions = mockk(relaxed = true)
    )

    private fun meta(title: String) = mockk<Meta>(relaxed = true) {
        every { name } returns title
        every { description } returns null
        every { background } returns null
        every { logo } returns null
        every { genres } returns emptyList()
        every { imdbRating } returns null
        every { releaseInfo } returns null
    }

    private fun title(id: String, released: String) = MetaPreview(
        id = id, type = ContentType.MOVIE, name = id, poster = null, posterShape = PosterShape.POSTER, background = null,
        logo = null, description = null, releaseInfo = released.take(4), released = released, imdbRating = null,
        genres = emptyList()
    )

    private fun row(page: Int, vararg items: MetaPreview) = CatalogRow(
        addonId = "tmdb", addonName = "TMDB", addonBaseUrl = "", catalogId = "tmdb_discover", catalogName = "Films",
        type = ContentType.MOVIE, items = items.toList(), hasMore = true, currentPage = page
    )
}
