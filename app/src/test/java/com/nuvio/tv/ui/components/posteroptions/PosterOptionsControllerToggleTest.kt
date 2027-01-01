package com.nuvio.tv.ui.components.posteroptions

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

@OptIn(ExperimentalCoroutinesApi::class)
class PosterOptionsControllerToggleTest {

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `series mark with failed meta fetch reverts the optimistic badge and writes nothing`() = runTest {
        val holderUpdates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(emptySet<String>())
        val watchedSeriesStateHolder = holderMock(seriesIds, holderUpdates)
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true)
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            metaResult = flowOf(NetworkResult.Error("addon down"))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()

        // Optimistic add was applied, then reverted: the badge never persists the lie.
        assertEquals(listOf(setOf(SERIES_ID), emptySet<String>()), holderUpdates)
        coVerify(exactly = 0) { watchProgressRepository.markAsCompletedBatch(any()) }
        coVerify(exactly = 0) { watchProgressRepository.markAsCompleted(any()) }
        assertEquals(false, controller.state.value.isWatchedPending)
        bindScope.cancel()
    }

    @Test
    fun `failed series mark revert keeps a badge change made while the fetch ran`() = runTest {
        val holderUpdates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(emptySet<String>())
        val watchedSeriesStateHolder = holderMock(seriesIds, holderUpdates)
        val controller = newController(
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            metaResult = flowOf(NetworkResult.Error("addon down"))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        // The CW badge pass marks another series before the toggle's fetch completes.
        seriesIds.value = seriesIds.value + OTHER_SERIES_ID
        runCurrent()

        // Only the toggled id is reverted; the concurrent badge survives.
        assertEquals(setOf(OTHER_SERIES_ID), seriesIds.value)
        bindScope.cancel()
    }

    @Test
    fun `series mark with successful meta keeps the badge and writes episode progress`() = runTest {
        val holderUpdates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(emptySet<String>())
        val watchedSeriesStateHolder = holderMock(seriesIds, holderUpdates)
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true)
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            metaResult = flowOf(NetworkResult.Success(metaWithTwoEpisodes()))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()

        assertEquals(listOf(setOf(SERIES_ID)), holderUpdates)
        coVerify(exactly = 1) {
            watchProgressRepository.markAsCompletedBatch(withArg { batch ->
                assertEquals(listOf(1 to 1, 1 to 2), batch.map { it.season to it.episode })
            })
        }
        bindScope.cancel()
    }

    @Test
    fun `series mark leaves unaired episodes unwatched and a series with none aired untouched`() = runTest {
        val upcoming = Instant.now().plus(7, ChronoUnit.DAYS).toString()
        val meta = metaWithTwoEpisodes()
        suspend fun mark(meta: Meta): Pair<Set<String>, List<Int?>> {
            val seriesIds = MutableStateFlow(emptySet<String>())
            val marked = mutableListOf<Int?>()
            val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
                coEvery { markAsCompletedBatch(any()) } answers { marked += firstArg<List<WatchProgress>>().map { it.episode } }
            }
            val controller = newController(
                watchProgressRepository = watchProgressRepository,
                watchedSeriesStateHolder = holderMock(seriesIds, mutableListOf()),
                metaResult = flowOf(NetworkResult.Success(meta))
            )
            val bindScope = CoroutineScope(coroutineContext + Job())
            controller.bind(bindScope)
            controller.show(seriesPreview(), addonBaseUrl = null)
            runCurrent()
            controller.toggleSeriesWatched()
            runCurrent()
            coVerify(exactly = 0) { watchProgressRepository.markAsCompleted(any()) }
            bindScope.cancel()
            return seriesIds.value to marked
        }

        val airing = meta.copy(videos = listOf(meta.videos[0], meta.videos[1].copy(released = upcoming)))
        assertEquals(setOf(SERIES_ID) to listOf(1), mark(airing))

        val unaired = meta.copy(videos = meta.videos.map { it.copy(released = upcoming) })
        assertEquals(emptySet<String>() to emptyList<Int>(), mark(unaired))
    }

    @Test
    fun `anime unmark passes each episode's video id and the type its marks were built with, not the fetch type`() = runTest {
        val seriesIds = MutableStateFlow(setOf(ANIME_ID))
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true)
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = holderMock(seriesIds, mutableListOf()),
            metaResult = flowOf(NetworkResult.Success(metaWithTwoEpisodes()))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(animePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()

        coVerify(exactly = 1) {
            watchProgressRepository.removeFromHistoryBatch(
                ANIME_ID,
                listOf(1 to 1, 1 to 2),
                mapOf((1 to 1) to "e1", (1 to 2) to "e2"),
                "anime"
            )
        }
        bindScope.cancel()
    }

    @Test
    fun `series unmark with failed meta fetch removes whole-series history`() = runTest {
        val holderUpdates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(setOf(SERIES_ID))
        val watchedSeriesStateHolder = holderMock(seriesIds, holderUpdates)
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true)
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            metaResult = flowOf(NetworkResult.Error("addon down"))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        assertEquals(true, controller.state.value.isWatched)
        controller.toggleSeriesWatched()
        runCurrent()

        // Fetch failed but the removal still applies (series-level key), so no revert:
        // the badge ends unwatched and the fallback removal ran.
        assertEquals(listOf(emptySet<String>()), holderUpdates)
        coVerify(exactly = 1) {
            watchProgressRepository.removeFromHistory(SERIES_ID, season = null, episode = null)
        }
        bindScope.cancel()
    }

    @Test
    fun `library toggle writes through the local library and clears pending`() = runTest {
        val libraryRepository = baseLibraryMock()
        val controller = newController(libraryRepository = libraryRepository)
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(moviePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleLibrary()
        runCurrent()

        assertEquals(false, controller.state.value.isLibraryPending)
        coVerify(exactly = 1) {
            libraryRepository.setInLibrary(match { it.itemId == MOVIE_ID && it.itemType == "movie" }, true)
        }
        bindScope.cancel()
    }

    @Test
    fun `library toggle on a landscape item saves the portrait poster and shape`() = runTest {
        // B2 (Home poster options): an addon row with posterShape=landscape carries the
        // backdrop in `poster`; the library entry must store the portrait rawPosterUrl.
        val libraryRepository = baseLibraryMock()
        val controller = newController(libraryRepository = libraryRepository)
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(
            moviePreview().copy(
                poster = LANDSCAPE_URL,
                posterShape = PosterShape.LANDSCAPE,
                rawPosterUrl = PORTRAIT_URL
            ),
            addonBaseUrl = "https://addon.example"
        )
        runCurrent()
        controller.toggleLibrary()
        runCurrent()

        coVerify(exactly = 1) {
            libraryRepository.setInLibrary(match {
                it.poster == PORTRAIT_URL &&
                    it.posterShape == PosterShape.POSTER &&
                    it.addonBaseUrl == "https://addon.example"
            }, true)
        }
        bindScope.cancel()
    }

    @Test
    fun `anime mark watched writes episode progress instead of no-op`() = runTest {
        // Home's old copy offered "mark watched" for anime but rejected it silently.
        val holderUpdates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(emptySet<String>())
        val watchedSeriesStateHolder = holderMock(seriesIds, holderUpdates)
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true)
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            metaResult = flowOf(NetworkResult.Success(metaWithTwoEpisodes()))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(animePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()

        assertEquals(listOf(setOf(ANIME_ID)), holderUpdates)
        coVerify(exactly = 1) {
            watchProgressRepository.markAsCompletedBatch(withArg { batch ->
                assertTrue(batch.all { it.contentId == ANIME_ID && it.contentType == "anime" })
                assertEquals(listOf(1 to 1, 1 to 2), batch.map { it.season to it.episode })
            })
        }
        assertEquals(false, controller.state.value.isWatchedPending)
        bindScope.cancel()
    }

    @Test
    fun `library toggle failure resets pending without leaving state behind`() = runTest {
        val libraryRepository = baseLibraryMock().apply {
            coEvery { setInLibrary(any(), any()) } throws IllegalStateException("library write failed")
        }
        val controller = newController(libraryRepository = libraryRepository)
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(moviePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleLibrary()
        runCurrent()

        assertEquals(false, controller.state.value.isLibraryPending)
        bindScope.cancel()
    }

    @Test
    fun `movie watched toggle failure reverts the optimistic overlay`() = runTest {
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
            coEvery { markAsCompleted(any()) } throws IllegalStateException("disk full")
        }
        val controller = newController(watchProgressRepository = watchProgressRepository)
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(moviePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleMovieWatched()
        runCurrent()

        coVerify(exactly = 1) {
            watchProgressRepository.revertOptimisticWatchedMovie(setOf(MOVIE_ID), add = true)
        }
        assertEquals(false, controller.state.value.isWatchedPending)
        bindScope.cancel()
    }

    @Test
    fun `leaving the screen before the mark is saved reverts it and writes nothing`() = runTest {
        // The id lookup is still running when the screen goes.
        val slowLookup = mockk<TmdbService>(relaxed = true) { coEvery { tmdbToImdb(any(), any()) } returns null }
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
        }
        val seriesIds = MutableStateFlow(emptySet<String>())
        fun controller() = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = holderMock(seriesIds, mutableListOf()),
            metaResult = flowOf(NetworkResult.Success(metaWithTwoEpisodes())),
            tmdbService = slowLookup
        )
        val filmScope = CoroutineScope(coroutineContext + Job())
        val seriesScope = CoroutineScope(coroutineContext + Job())
        val film = controller().apply { bind(filmScope); show(moviePreview().copy(id = "tmdb:1"), addonBaseUrl = null) }
        val series = controller().apply { bind(seriesScope); show(seriesPreview().copy(id = "tmdb:2"), addonBaseUrl = null) }
        runCurrent()
        coEvery { slowLookup.tmdbToImdb(any(), any()) } coAnswers { awaitCancellation() }

        film.toggleMovieWatched()
        series.toggleSeriesWatched()
        runCurrent()
        assertEquals(setOf("tmdb:2"), seriesIds.value)
        filmScope.cancel()
        seriesScope.cancel()
        runCurrent()

        coVerify(exactly = 1) { watchProgressRepository.revertOptimisticWatchedMovie(setOf("tmdb:1"), add = true) }
        assertEquals(emptySet<String>(), seriesIds.value)
        coVerify(exactly = 0) { watchProgressRepository.markAsCompleted(any()) }
        coVerify(exactly = 0) { watchProgressRepository.markAsCompletedBatch(any()) }
    }

    @Test
    fun `leaving the screen while the mark is being saved lets it finish and keeps the badge`() = runTest {
        val disk = CompletableDeferred<Unit>()
        var saved = 0
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
            coEvery { markAsCompleted(any()) } coAnswers { disk.await(); saved++ }
            coEvery { markAsCompletedBatch(any()) } coAnswers { disk.await(); saved++ }
        }
        val seriesIds = MutableStateFlow(emptySet<String>())
        val controller = newController(
            watchProgressRepository = watchProgressRepository,
            watchedSeriesStateHolder = holderMock(seriesIds, mutableListOf()),
            metaResult = flowOf(NetworkResult.Success(metaWithTwoEpisodes()))
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)
        controller.show(moviePreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleMovieWatched()
        runCurrent()
        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()

        bindScope.cancel()
        disk.complete(Unit)
        runCurrent()

        assertEquals(2, saved)
        assertEquals(setOf(SERIES_ID), seriesIds.value)
        coVerify(exactly = 0) { watchProgressRepository.revertOptimisticWatchedMovie(any(), any()) }
    }

    @Test
    fun `leaving the screen around an unmark reverts it before the write, and lets a started write finish`() = runTest {
        for (metaLoads in listOf(true, false)) {
            val lookup = CompletableDeferred<Unit>()
            val disk = CompletableDeferred<Unit>()
            var removed = 0
            val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
                every { isWatched(any(), any(), any()) } returns flowOf(true)
                coEvery { removeFromHistory(any(), any(), any(), any(), any()) } coAnswers { disk.await(); removed++ }
                coEvery { removeFromHistoryBatch(any(), any(), any(), any()) } coAnswers { disk.await(); removed++ }
            }
            val seriesIds = MutableStateFlow(setOf(SERIES_ID, ANIME_ID))
            fun controller(gated: Boolean) = newController(
                watchProgressRepository = watchProgressRepository,
                watchedSeriesStateHolder = holderMock(seriesIds, mutableListOf()),
                metaResult = flow {
                    if (gated) lookup.await()
                    emit(if (metaLoads) NetworkResult.Success(metaWithTwoEpisodes()) else NetworkResult.Error("addon down"))
                }
            )
            val bindScope = CoroutineScope(coroutineContext + Job())
            val early = controller(gated = true).apply { bind(bindScope); show(animePreview(), addonBaseUrl = null) }
            val late = controller(gated = false).apply { bind(bindScope); show(seriesPreview(), addonBaseUrl = null) }
            val film = controller(gated = false).apply { bind(bindScope); show(moviePreview(), addonBaseUrl = null) }
            runCurrent()
            early.toggleSeriesWatched()
            late.toggleSeriesWatched()
            film.toggleMovieWatched()
            runCurrent()
            assertEquals(emptySet<String>(), seriesIds.value)

            bindScope.cancel()
            disk.complete(Unit)
            runCurrent()

            assertEquals(setOf(ANIME_ID), seriesIds.value)
            assertEquals(2, removed)
            coVerify(exactly = 0) { watchProgressRepository.revertOptimisticWatchedMovie(any(), any()) }
        }
    }

    @Test
    fun `a title opened again while its toggle is being saved takes no second one`() = runTest {
        val fetch = CompletableDeferred<Unit>()
        val updates = mutableListOf<Set<String>>()
        val seriesIds = MutableStateFlow(emptySet<String>())
        val controller = newController(
            watchedSeriesStateHolder = holderMock(seriesIds, updates),
            metaResult = flow { fetch.await(); emit(NetworkResult.Success(metaWithTwoEpisodes())) }
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)
        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        controller.toggleSeriesWatched()
        runCurrent()
        controller.dismiss()

        controller.show(moviePreview(), addonBaseUrl = null)
        runCurrent()
        assertEquals(false, controller.state.value.isWatchedPending)
        controller.show(seriesPreview(), addonBaseUrl = null)
        runCurrent()
        assertEquals(true, controller.state.value.isWatchedPending)
        controller.toggleSeriesWatched()
        runCurrent()
        assertEquals(listOf(setOf(SERIES_ID)), updates)

        fetch.complete(Unit)
        runCurrent()
        assertEquals(false, controller.state.value.isWatchedPending)
        assertEquals(setOf(SERIES_ID), seriesIds.value)
        bindScope.cancel()
    }

    private fun holderMock(
        seriesIds: MutableStateFlow<Set<String>>,
        updates: MutableList<Set<String>>
    ): WatchedSeriesStateHolder = mockk(relaxed = true) {
        every { fullyWatchedSeriesIds } returns seriesIds
        // Applies the controller's transform to the current ids, as the holder does under its lock.
        every { update(any()) } answers {
            val transform = firstArg<(Set<String>) -> Set<String>>()
            seriesIds.value = transform(seriesIds.value)
            updates += seriesIds.value
        }
    }

    private fun baseLibraryMock(): LibraryRepository = mockk(relaxed = true) {
        every { isInLibrary(any(), any()) } returns flowOf(false)
    }

    private fun newController(
        libraryRepository: LibraryRepository = baseLibraryMock(),
        watchProgressRepository: WatchProgressRepository = mockk(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
        },
        watchedSeriesStateHolder: WatchedSeriesStateHolder = mockk(relaxed = true) {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet<String>())
        },
        metaResult: kotlinx.coroutines.flow.Flow<NetworkResult<Meta>> = flowOf(NetworkResult.Error("no meta")),
        tmdbService: TmdbService = mockk(relaxed = true)
    ): PosterOptionsController {
        val metaRepository = mockk<MetaRepository>(relaxed = true) {
            every { getMetaFromPrimaryAddon(any(), any()) } returns metaResult
        }
        return PosterOptionsController(
            libraryRepository = libraryRepository,
            watchProgressRepository = watchProgressRepository,
            metaRepository = metaRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            tmdbService = tmdbService
        )
    }

    private fun moviePreview(): MetaPreview = MetaPreview(
        id = MOVIE_ID,
        type = ContentType.MOVIE,
        name = "Sample Movie",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList()
    )

    private fun seriesPreview(): MetaPreview = MetaPreview(
        id = SERIES_ID,
        type = ContentType.SERIES,
        name = "Sample Series",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList()
    )

    private fun animePreview(): MetaPreview = MetaPreview(
        id = ANIME_ID,
        type = ContentType.UNKNOWN,
        rawType = "anime",
        name = "Sample Anime",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList()
    )

    private fun metaWithTwoEpisodes(): Meta = Meta(
        id = SERIES_ID,
        type = ContentType.SERIES,
        name = "Sample Series",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        runtime = null,
        director = emptyList(),
        cast = emptyList(),
        videos = listOf(
            Video(id = "e1", title = "Episode 1", released = null, thumbnail = null, season = 1, episode = 1, overview = null),
            Video(id = "e2", title = "Episode 2", released = null, thumbnail = null, season = 1, episode = 2, overview = null)
        ),
        links = emptyList(),
        country = null,
        awards = null,
        language = null
    )

    private companion object {
        const val MOVIE_ID = "tt1234567"
        const val SERIES_ID = "tt7654321"
        const val OTHER_SERIES_ID = "tt7650000"
        const val ANIME_ID = "tt5550001"
        const val LANDSCAPE_URL = "https://img.example/backdrop.jpg"
        const val PORTRAIT_URL = "https://img.example/portrait.jpg"
    }
}
