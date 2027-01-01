package com.nuvio.tv.data.repository

import com.nuvio.tv.data.remote.api.SeriesGraphApi
import com.nuvio.tv.data.remote.api.SeriesGraphEpisodeRatingDto
import com.nuvio.tv.data.remote.api.SeriesGraphSeasonRatingsDto
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException

class ImdbEpisodeRatingsRepositoryTest {

    private class FakeSeriesGraphApi(
        private val responder: (Int) -> Response<List<SeriesGraphSeasonRatingsDto>>
    ) : SeriesGraphApi {
        val requestedTmdbIds = mutableListOf<Int>()

        override suspend fun getSeasonRatings(tmdbId: Int): Response<List<SeriesGraphSeasonRatingsDto>> {
            requestedTmdbIds.add(tmdbId)
            return responder(tmdbId)
        }
    }

    @Test
    fun `fetches episode ratings straight from SeriesGraph and caches by tmdbId`() = runTest {
        val api = FakeSeriesGraphApi {
            Response.success(
                listOf(
                    SeriesGraphSeasonRatingsDto(
                        episodes = listOf(
                            SeriesGraphEpisodeRatingDto(seasonNumber = 1, episodeNumber = 1, voteAverage = 8.4),
                            SeriesGraphEpisodeRatingDto(seasonNumber = 1, episodeNumber = 2, voteAverage = 9.1),
                            SeriesGraphEpisodeRatingDto(seasonNumber = 1, episodeNumber = 3, voteAverage = null)
                        )
                    )
                )
            )
        }
        val repo = ImdbEpisodeRatingsRepository(api)

        val first = repo.getEpisodeRatings(tmdbId = 1396)
        val second = repo.getEpisodeRatings(tmdbId = 1396)

        assertEquals(mapOf((1 to 1) to 8.4, (1 to 2) to 9.1), first)
        assertEquals(first, second)
        assertEquals(listOf(1396), api.requestedTmdbIds)
    }

    @Test
    fun `missing or non-positive tmdbId skips network and does not poison cache`() = runTest {
        val api = FakeSeriesGraphApi {
            Response.success(
                listOf(
                    SeriesGraphSeasonRatingsDto(
                        episodes = listOf(
                            SeriesGraphEpisodeRatingDto(seasonNumber = 1, episodeNumber = 1, voteAverage = 8.0)
                        )
                    )
                )
            )
        }
        val repo = ImdbEpisodeRatingsRepository(api)

        assertTrue(repo.getEpisodeRatings(tmdbId = null).isEmpty())
        assertTrue(repo.getEpisodeRatings(tmdbId = 0).isEmpty())
        assertTrue(api.requestedTmdbIds.isEmpty())

        val resolved = repo.getEpisodeRatings(tmdbId = 1396)
        assertEquals(mapOf((1 to 1) to 8.0), resolved)
        assertEquals(listOf(1396), api.requestedTmdbIds)
    }

    @Test
    fun `a genuine empty result is cached`() = runTest {
        // Moved from the retired tapframe-first cache test: an empty answer is a real answer and
        // must not be re-requested on every Details open.
        val api = FakeSeriesGraphApi { Response.success(emptyList()) }
        val repo = ImdbEpisodeRatingsRepository(api)

        assertTrue(repo.getEpisodeRatings(tmdbId = 1396).isEmpty())
        assertTrue(repo.getEpisodeRatings(tmdbId = 1396).isEmpty())
        assertEquals(listOf(1396), api.requestedTmdbIds)
    }

    @Test
    fun `failed SeriesGraph responses are not cached`() = runTest {
        var attempt = 0
        val api = FakeSeriesGraphApi {
            when (++attempt) {
                1 -> Response.error(503, "unavailable".toResponseBody(null))
                2 -> throw IOException("timeout")
                else -> Response.success(
                    listOf(
                        SeriesGraphSeasonRatingsDto(
                            episodes = listOf(
                                SeriesGraphEpisodeRatingDto(seasonNumber = 2, episodeNumber = 1, voteAverage = 8.8)
                            )
                        )
                    )
                )
            }
        }
        val repo = ImdbEpisodeRatingsRepository(api)

        assertTrue(repo.getEpisodeRatings(tmdbId = 1396).isEmpty())
        assertTrue(repo.getEpisodeRatings(tmdbId = 1396).isEmpty())
        assertEquals(mapOf((2 to 1) to 8.8), repo.getEpisodeRatings(tmdbId = 1396))
        assertEquals(listOf(1396, 1396, 1396), api.requestedTmdbIds)
    }
}
