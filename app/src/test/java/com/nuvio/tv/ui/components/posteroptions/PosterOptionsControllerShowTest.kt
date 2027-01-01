package com.nuvio.tv.ui.components.posteroptions

import android.util.Log
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PosterOptionsControllerShowTest {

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
    fun `show with item already in library exposes isInLibrary = true on first state emit`() = runTest {
        val controller = newController(
            isInLibrary = true,
            isWatched = false
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(), addonBaseUrl = null)
        runCurrent()

        val state = controller.state.value
        assertEquals(true, state.isInLibrary)
        assertEquals(false, state.isWatched)
        // Sanity: target was set so the dialog will actually render.
        assertTrue("target should be non-null after show()", state.target != null)
        bindScope.cancel()
    }

    @Test
    fun `show with item not in library exposes isInLibrary = false`() = runTest {
        val controller = newController(
            isInLibrary = false,
            isWatched = false
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(), addonBaseUrl = null)
        runCurrent()

        val state = controller.state.value
        assertEquals(false, state.isInLibrary)
        assertEquals(false, state.isWatched)
        assertTrue("target should be non-null after show()", state.target != null)
        bindScope.cancel()
    }

    @Test
    fun `show with watched movie exposes isWatched = true`() = runTest {
        val controller = newController(
            isInLibrary = false,
            isWatched = true
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(), addonBaseUrl = null)
        runCurrent()

        val state = controller.state.value
        assertEquals(true, state.isWatched)
        bindScope.cancel()
    }

    @Test
    fun `successive show calls leave state with the latest item only`() = runTest {
        val libraryRepository = mockk<LibraryRepository>(relaxed = true) {
            every { isInLibrary(any(), any()) } returns flowOf(false)
        }
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
        }
        val tmdbService = mockk<TmdbService>(relaxed = true) {
            coEvery { tmdbToImdb(111, "movie") } coAnswers {
                kotlinx.coroutines.delay(50)
                "tt0000001"
            }
            coEvery { tmdbToImdb(222, "movie") } returns "tt0000002"
        }
        val metaRepository = mockk<MetaRepository>(relaxed = true)
        val watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder>(relaxed = true) {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        }
        val controller = PosterOptionsController(
            libraryRepository = libraryRepository,
            watchProgressRepository = watchProgressRepository,
            metaRepository = metaRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            tmdbService = tmdbService
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        controller.show(samplePreview(id = "tmdb:222"), addonBaseUrl = null)
        runCurrent()

        val state = controller.state.value
        assertEquals("tt0000002", state.target?.id)
        bindScope.cancel()
    }

    @Test
    fun `show with TMDB-rooted item resolves library state against canonical IMDB id`() = runTest {
        val tmdbId = "tmdb:12345"
        val imdbId = "tt0987654"
        val libraryRepository = mockk<LibraryRepository>(relaxed = true) {
            // The item is stored under the canonical IMDB id; a query under the
            // raw TMDB id would miss.
            every { isInLibrary(tmdbId, any()) } returns flowOf(false)
            every { isInLibrary(imdbId, any()) } returns flowOf(true)
        }
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(false)
        }
        val tmdbService = mockk<TmdbService>(relaxed = true) {
            coEvery { tmdbToImdb(12345, "movie") } returns imdbId
        }
        val metaRepository = mockk<MetaRepository>(relaxed = true)
        val watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder>(relaxed = true) {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        }
        val controller = PosterOptionsController(
            libraryRepository = libraryRepository,
            watchProgressRepository = watchProgressRepository,
            metaRepository = metaRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            tmdbService = tmdbService
        )
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(id = tmdbId), addonBaseUrl = null)
        runCurrent()

        val state = controller.state.value
        assertEquals(true, state.isInLibrary)
        assertEquals(imdbId, state.target?.id)
        bindScope.cancel()
    }

    // Spec 218 L11-04: a TMDB-numbered title waits for its IMDb id with the menu open.

    @Test
    fun `the menu opens before the id lookup ends, its toggles waiting`() = runTest {
        val lookup = CompletableDeferred<String?>()
        val controller = newController(isInLibrary = true, isWatched = true) { lookup.await() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        runCurrent()
        with(controller.state.value) {
            assertEquals("tmdb:111", target?.id)
            assertTrue(isResolving)
        }
        // Not known yet: a toggle now could undo what the title already is.
        controller.toggleLibrary()
        controller.toggleMovieWatched()
        runCurrent()
        assertFalse(controller.state.value.isLibraryPending)
        assertFalse(controller.state.value.isWatchedPending)

        lookup.complete("tt0000001")
        runCurrent()
        with(controller.state.value) {
            assertEquals("tt0000001", target?.id)
            assertEquals("tmdb:111", originalItemId)
            assertFalse(isResolving)
            assertTrue(isInLibrary)
            assertTrue(isWatched)
        }
        bindScope.cancel()
    }

    @Test
    fun `a menu left during the lookup does not open again`() = runTest {
        val lookup = CompletableDeferred<String?>()
        val controller = newController(isInLibrary = false, isWatched = false) { lookup.await() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        runCurrent()
        controller.dismiss()
        runCurrent()
        assertNull(controller.state.value.target)
        lookup.complete("tt0000001")
        runCurrent()
        assertNull(controller.state.value.target)
        assertFalse(controller.state.value.isResolving)
        bindScope.cancel()
    }

    @Test
    fun `a lookup that never answers frees the toggles after five seconds`() = runTest {
        val controller = newController(isInLibrary = false, isWatched = false) { awaitCancellation() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)

        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        advanceTimeBy(4_999)
        assertTrue(controller.state.value.isResolving)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(controller.state.value.isResolving)
        assertEquals("tmdb:111", controller.state.value.target?.id)
        bindScope.cancel()
    }

    @Test
    fun `Add pressed after a lookup that timed out never removes a saved title`() = runTest {
        val lookup = CompletableDeferred<String?>()
        val libraryRepository = mockk<LibraryRepository>(relaxed = true) {
            every { isInLibrary("tmdb:111", any()) } returns flowOf(false)
            every { isInLibrary("tt0000001", any()) } returns flowOf(true)
        }
        val controller = newController(isInLibrary = false, isWatched = false, libraryRepository) { lookup.await() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)
        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        advanceTimeBy(5_001)
        assertFalse("the menu offers Add", controller.state.value.isInLibrary)

        // The answer lands late; the press then finds the id the title is saved under.
        lookup.complete("tt0000001")
        controller.toggleLibrary()
        runCurrent()
        coVerify(exactly = 1) { libraryRepository.setInLibrary(match { it.itemId == "tt0000001" }, true) }
        coVerify(exactly = 0) { libraryRepository.toggleDefault(any()) }
        bindScope.cancel()
    }

    @Test
    fun `Remove pressed after a lookup that timed out removes the id the title was found under`() = runTest {
        val lookup = CompletableDeferred<String?>()
        val libraryRepository = mockk<LibraryRepository>(relaxed = true) {
            every { isInLibrary("tmdb:111", any()) } returns flowOf(true)
            every { isInLibrary("tt0000001", any()) } returns flowOf(false)
        }
        val controller = newController(isInLibrary = true, isWatched = false, libraryRepository) { lookup.await() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)
        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        advanceTimeBy(5_001)
        assertTrue("the menu offers Remove", controller.state.value.isInLibrary)

        lookup.complete("tt0000001")
        controller.toggleLibrary()
        runCurrent()
        coVerify(exactly = 1) { libraryRepository.setInLibrary(match { it.itemId == "tmdb:111" }, false) }
        bindScope.cancel()
    }

    @Test
    fun `Mark unwatched after a lookup that timed out clears the id the film was read under`() = runTest {
        val lookup = CompletableDeferred<String?>()
        val watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { isWatched("tmdb:111", any(), any()) } returns flowOf(true)
            every { isWatched("tt0000001", any(), any()) } returns flowOf(false)
        }
        val controller = newController(
            isInLibrary = false, isWatched = true, watchProgressRepository = watchProgressRepository
        ) { lookup.await() }
        val bindScope = CoroutineScope(coroutineContext + Job())
        controller.bind(bindScope)
        controller.show(samplePreview(id = "tmdb:111"), addonBaseUrl = null)
        advanceTimeBy(5_001)
        assertTrue("the menu offers Mark unwatched", controller.state.value.isWatched)

        lookup.complete("tt0000001")
        controller.toggleMovieWatched()
        runCurrent()
        coVerify(exactly = 1) { watchProgressRepository.removeFromHistory("tmdb:111", null, null, "movie") }
        bindScope.cancel()
    }

    private fun newController(
        isInLibrary: Boolean,
        isWatched: Boolean,
        libraryRepository: LibraryRepository = mockk(relaxed = true) {
            every { isInLibrary(any(), any()) } returns flowOf(isInLibrary)
        },
        watchProgressRepository: WatchProgressRepository = mockk(relaxed = true) {
            every { isWatched(any(), any(), any()) } returns flowOf(isWatched)
        },
        lookUp: (suspend () -> String?)? = null
    ): PosterOptionsController {
        val tmdbService = mockk<TmdbService>(relaxed = true) {
            if (lookUp != null) coEvery { tmdbToImdb(any(), any()) } coAnswers { lookUp() }
        }
        val metaRepository = mockk<MetaRepository>(relaxed = true)
        val watchedSeriesStateHolder = mockk<WatchedSeriesStateHolder>(relaxed = true) {
            every { fullyWatchedSeriesIds } returns MutableStateFlow(emptySet())
        }
        return PosterOptionsController(
            libraryRepository = libraryRepository,
            watchProgressRepository = watchProgressRepository,
            metaRepository = metaRepository,
            watchedSeriesStateHolder = watchedSeriesStateHolder,
            tmdbService = tmdbService
        )
    }

    private fun samplePreview(id: String = "tt1234567"): MetaPreview = MetaPreview(
        id = id,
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
}
