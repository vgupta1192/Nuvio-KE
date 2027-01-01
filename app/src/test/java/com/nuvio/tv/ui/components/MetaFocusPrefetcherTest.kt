package com.nuvio.tv.ui.components

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.MetaRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MetaFocusPrefetcherTest {

    private val tmdbService = mockk<TmdbService> {
        coEvery { tmdbToImdb(603, "movie") } returns "tt0133093"
        coEvery { tmdbToImdb(1, "movie") } returns null
    }

    @Test
    fun `a tmdb card is fetched and read back under the IMDb id Details uses`() = runTest {
        val requested = mutableListOf<String>()
        val repository = repository(requested)
        every { repository.getCachedMeta("movie", "tt0133093") } returns meta(background = BACKDROP)
        val prefetcher = MetaFocusPrefetcher(repository, tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("tmdb:603", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("tt0133093"), requested)
        assertEquals(BACKDROP, prefetcher.cachedBackdrop("tmdb:603", "movie"))
    }

    @Test
    fun `a tmdb card TMDB has no IMDb id for keeps its own id`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested), tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("tmdb:1", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("tmdb:1"), requested)
    }

    // backgroundScope work is not run by advanceUntilIdle, so the 150 ms debounce is
    // advanced explicitly with advanceTimeBy + runCurrent.

    /**
     * Records each requested id; [resultFor] maps the 1-based call number to the result,
     * null meaning the request never completes unless cancelled.
     */
    private fun repository(
        requested: MutableList<String>,
        resultFor: (call: Int) -> NetworkResult<Meta>? = { success() }
    ): MetaRepository {
        val repository = mockk<MetaRepository>()
        every { repository.getMetaFromAllAddons(any(), any(), any()) } answers {
            val id = secondArg<String>()
            flow {
                requested += id
                emit(resultFor(requested.size) ?: awaitCancellation())
            }
        }
        return repository
    }

    private fun success(): NetworkResult<Meta> = NetworkResult.Success(mockk<Meta>(relaxed = true))

    private fun hangFirst(call: Int): NetworkResult<Meta>? = if (call == 1) null else success()

    @Test
    fun `a fetch cancelled by the next focus is retried when the card regains focus`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested, ::hangFirst), tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()
        prefetcher.prefetchOnFocus("b", "movie")
        advanceTimeBy(200)
        runCurrent()
        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("a", "b", "a"), requested)
    }

    @Test
    fun `refocusing the card whose fetch is in flight keeps that fetch`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested, ::hangFirst), tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()
        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("a"), requested)
    }

    @Test
    fun `refocusing the card within its debounce keeps the original timer`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested), tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(100)
        runCurrent()
        prefetcher.prefetchOnFocus("a", "movie")
        // 160 ms after the first focus: a restarted timer would still be waiting.
        advanceTimeBy(60)
        runCurrent()

        assertEquals(listOf("a"), requested)
    }

    @Test
    fun `moving focus within the debounce fetches only the last card`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested), tmdbService)
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(50)
        runCurrent()
        prefetcher.prefetchOnFocus("b", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("b"), requested)
    }

    @Test
    fun `a finished fetch is asked again the next time the card gains focus`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(
            repository(requested) { call -> if (call == 1) NetworkResult.Error("offline") else success() },
            tmdbService
        )
        prefetcher.bind(backgroundScope)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()
        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(listOf("a", "a"), requested)
    }

    @Test
    fun `focus before bind fetches nothing`() = runTest {
        val requested = mutableListOf<String>()
        val prefetcher = MetaFocusPrefetcher(repository(requested), tmdbService)

        prefetcher.prefetchOnFocus("a", "movie")
        advanceTimeBy(200)
        runCurrent()

        assertEquals(emptyList<String>(), requested)
    }

    // Spec 170: the Library hero's lookups take real landscape art only, never the poster.

    private fun meta(background: String?) = Meta(
        id = "tt0111161", type = ContentType.MOVIE, name = "The Shawshank Redemption", poster = POSTER,
        posterShape = PosterShape.POSTER, background = background, logo = null, description = null,
        releaseInfo = null, imdbRating = null, genres = emptyList(), runtime = null, director = emptyList(),
        cast = emptyList(), videos = emptyList(), country = null, awards = null, language = null, links = emptyList()
    )

    private fun fetching(vararg results: NetworkResult<Meta>): MetaFocusPrefetcher {
        val repository = mockk<MetaRepository>()
        every { repository.getMetaFromAllAddons(any(), any(), any()) } returns flowOf(*results)
        return MetaFocusPrefetcher(repository, tmdbService)
    }

    @Test
    fun `the cached landscape backdrop is the meta background, never its poster`() {
        val repository = mockk<MetaRepository>()
        every { repository.getCachedMeta("movie", "a") } returns meta(background = BACKDROP)
        every { repository.getCachedMeta("movie", "b") } returns meta(background = null)
        every { repository.getCachedMeta("movie", "c") } returns null
        val prefetcher = MetaFocusPrefetcher(repository, tmdbService)

        assertEquals(BACKDROP, prefetcher.cachedLandscapeBackdrop("a", "movie"))
        assertNull(prefetcher.cachedLandscapeBackdrop("b", "movie"))
        assertNull(prefetcher.cachedLandscapeBackdrop("c", "movie"))
    }

    @Test
    fun `the fetched landscape backdrop skips Loading and takes the meta background`() = runTest {
        val prefetcher = fetching(NetworkResult.Loading, NetworkResult.Success(meta(background = BACKDROP)))
        assertEquals(BACKDROP, prefetcher.landscapeBackdrop("a", "movie"))
    }

    @Test
    fun `a fetched meta with only a poster gives no landscape backdrop`() = runTest {
        assertNull(fetching(NetworkResult.Success(meta(background = null))).landscapeBackdrop("a", "movie"))
    }

    @Test
    fun `a failed or empty fetch gives no landscape backdrop`() = runTest {
        assertNull(fetching(NetworkResult.Error("offline")).landscapeBackdrop("a", "movie"))
        assertNull(fetching(NetworkResult.Loading).landscapeBackdrop("a", "movie"))
    }

    private companion object {
        const val POSTER = "https://image.tmdb.org/t/p/w500/poster.jpg"
        const val BACKDROP = "https://image.tmdb.org/t/p/original/backdrop.jpg"
    }
}
