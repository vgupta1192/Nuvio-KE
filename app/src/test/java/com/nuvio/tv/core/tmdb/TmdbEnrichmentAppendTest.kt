package com.nuvio.tv.core.tmdb

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.api.TmdbAggregateCastMember
import com.nuvio.tv.data.remote.api.TmdbAggregateCreditsResponse
import com.nuvio.tv.data.remote.api.TmdbAggregateCrewMember
import com.nuvio.tv.data.remote.api.TmdbAggregateJob
import com.nuvio.tv.data.remote.api.TmdbAggregateRole
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbAppendedVideos
import com.nuvio.tv.data.remote.api.TmdbCastMember
import com.nuvio.tv.data.remote.api.TmdbCreditsResponse
import com.nuvio.tv.data.remote.api.TmdbCrewMember
import com.nuvio.tv.data.remote.api.TmdbDetailsResponse
import com.nuvio.tv.data.remote.api.TmdbImage
import com.nuvio.tv.data.remote.api.TmdbImagesResponse
import com.nuvio.tv.data.remote.api.TmdbMovieReleaseDateCountry
import com.nuvio.tv.data.remote.api.TmdbMovieReleaseDateItem
import com.nuvio.tv.data.remote.api.TmdbMovieReleaseDatesResponse
import com.nuvio.tv.data.remote.api.TmdbTvContentRatingItem
import com.nuvio.tv.data.remote.api.TmdbTvContentRatingsResponse
import com.nuvio.tv.data.remote.api.TmdbVideoResult
import com.nuvio.tv.data.remote.api.TmdbVideosResponse
import com.nuvio.tv.domain.model.ContentType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Response

/**
 * Spec 181 P8: a TMDB enrichment is one details request with credits, images, ratings and
 * videos appended (plus the en-US trailer fallback when the language has none); the mapped
 * fields are the ones the five separate requests gave.
 */
class TmdbEnrichmentAppendTest {

    private fun trailer(key: String, lang: String) = TmdbVideoResult(
        iso6391 = lang, name = "Trailer $lang", key = key, site = "YouTube", type = "Trailer", official = true
    )

    private fun movieDetails(videos: List<TmdbVideoResult>) = TmdbDetailsResponse(
        id = 10,
        title = "Le Film",
        overview = "Synopsis",
        credits = TmdbCreditsResponse(
            cast = listOf(TmdbCastMember(id = 1, name = "Actrice", character = "Amélie", profilePath = "/a.jpg")),
            crew = listOf(
                TmdbCrewMember(id = 2, name = "Réalisateur", job = "Director"),
                TmdbCrewMember(id = 3, name = "Scénariste", job = "Screenplay")
            )
        ),
        images = TmdbImagesResponse(
            logos = listOf(TmdbImage(filePath = "/logo-en.png", iso6391 = "en"), TmdbImage(filePath = "/logo-fr.png", iso6391 = "fr"))
        ),
        releaseDates = TmdbMovieReleaseDatesResponse(
            results = listOf(
                TmdbMovieReleaseDateCountry(iso31661 = "US", releaseDates = listOf(TmdbMovieReleaseDateItem(certification = "R"))),
                TmdbMovieReleaseDateCountry(iso31661 = "FR", releaseDates = listOf(TmdbMovieReleaseDateItem(certification = "12")))
            )
        ),
        videos = TmdbAppendedVideos(videos)
    )

    @Test
    fun `a movie enrichment maps the appended sub-responses and falls back to en-US trailers`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery {
            api.getMovieDetails(10, any(), "fr", "credits,images,release_dates,videos", "fr,fr,en,null")
        } returns Response.success(movieDetails(videos = emptyList()))
        coEvery { api.getMovieVideos(10, any(), "en-US") } returns Response.success(
            TmdbVideosResponse(id = 10, results = listOf(trailer("dQw4w9WgXcQ", "en")))
        )

        val enrichment = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }.fetchEnrichment("10", ContentType.MOVIE, "fr")!!

        assertEquals(listOf("Actrice"), enrichment.castMembers.map { it.name })
        assertEquals("Amélie", enrichment.castMembers.single().character)
        assertEquals(listOf("Réalisateur"), enrichment.director)
        assertEquals(emptyList<String>(), enrichment.writer)
        assertEquals(true, enrichment.logo?.endsWith("/logo-fr.png"))
        assertEquals("12", enrichment.ageRating)
        assertEquals(listOf("dQw4w9WgXcQ"), enrichment.trailers.map { it.ytId })
        coVerify(exactly = 1) { api.getMovieDetails(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { api.getMovieVideos(any(), any(), any()) }
    }

    @Test
    fun `localized appended trailers skip the fallback request`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery { api.getMovieDetails(10, any(), "fr", any(), any()) } returns
            Response.success(movieDetails(videos = listOf(trailer("abcdefghijk", "fr"))))

        val enrichment = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }.fetchEnrichment("10", ContentType.MOVIE, "fr")!!

        assertEquals(listOf("abcdefghijk"), enrichment.trailers.map { it.ytId })
        coVerify(exactly = 0) { api.getMovieVideos(any(), any(), any()) }
    }

    @Test
    fun `a series enrichment reads aggregate credits and content ratings`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery {
            api.getTvDetails(20, any(), "en-US", "aggregate_credits,images,content_ratings,videos", "en,en-US,en,null")
        } returns Response.success(
            TmdbDetailsResponse(
                id = 20,
                name = "Show",
                aggregateCredits = TmdbAggregateCreditsResponse(
                    cast = listOf(
                        TmdbAggregateCastMember(id = 4, name = "Lead", roles = listOf(TmdbAggregateRole(character = "Hero")))
                    ),
                    crew = listOf(
                        TmdbAggregateCrewMember(
                            id = 5,
                            name = "Showrunner",
                            department = "Writing",
                            jobs = listOf(
                                TmdbAggregateJob(job = "Executive Producer"),
                                TmdbAggregateJob(job = "Writer")
                            )
                        )
                    )
                ),
                images = TmdbImagesResponse(
                    logos = listOf(
                        TmdbImage(filePath = "/tv-logo-null.png", iso6391 = null),
                        TmdbImage(filePath = "/tv-logo-en.png", iso6391 = "en"),
                        TmdbImage(filePath = "/tv-logo-en-us.png", iso6391 = "en", iso31661 = "US")
                    )
                ),
                contentRatings = TmdbTvContentRatingsResponse(
                    results = listOf(TmdbTvContentRatingItem(iso31661 = "US", rating = "TV-14"))
                ),
                videos = TmdbAppendedVideos(listOf(trailer("ABCDEFGHIJK", "en")))
            )
        )

        val enrichment = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }.fetchEnrichment("20", ContentType.SERIES, "en-US")!!

        assertEquals("Hero", enrichment.castMembers.single().character)
        assertEquals(emptyList<String>(), enrichment.director)
        assertEquals(listOf("Showrunner"), enrichment.writer)
        assertEquals(true, enrichment.logo?.endsWith("/tv-logo-en-us.png"))
        assertEquals("TV-14", enrichment.ageRating)
        assertEquals(listOf("ABCDEFGHIJK"), enrichment.trailers.map { it.ytId })
    }

    @Test
    fun `movie details HTTP error or null body returns null without trailer fallback or caching`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery { api.getMovieDetails(10, any(), "fr", any(), any()) } returnsMany listOf(
            Response.error<TmdbDetailsResponse>(500, "".toResponseBody(null)),
            Response.success<TmdbDetailsResponse>(null)
        )
        coEvery { api.getMovieVideos(10, any(), "en-US") } returns Response.success(
            TmdbVideosResponse(id = 10, results = listOf(trailer("dQw4w9WgXcQ", "en")))
        )
        val service = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }

        assertNull(service.fetchEnrichment("10", ContentType.MOVIE, "fr"))
        assertNull(service.fetchEnrichment("10", ContentType.MOVIE, "fr"))
        coVerify(exactly = 2) { api.getMovieDetails(10, any(), "fr", any(), any()) }
        coVerify(exactly = 0) { api.getMovieVideos(any(), any(), any()) }
    }

    @Test
    fun `tv details HTTP error or null body returns null without trailer fallback or caching`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery { api.getTvDetails(20, any(), "fr", any(), any()) } returnsMany listOf(
            Response.error<TmdbDetailsResponse>(503, "".toResponseBody(null)),
            Response.success<TmdbDetailsResponse>(null)
        )
        coEvery { api.getTvVideos(20, any(), "en-US") } returns Response.success(
            TmdbVideosResponse(id = 20, results = listOf(trailer("ABCDEFGHIJK", "en")))
        )
        val service = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }

        assertNull(service.fetchEnrichment("20", ContentType.SERIES, "fr"))
        assertNull(service.fetchEnrichment("20", ContentType.SERIES, "fr"))
        coVerify(exactly = 2) { api.getTvDetails(20, any(), "fr", any(), any()) }
        coVerify(exactly = 0) { api.getTvVideos(any(), any(), any()) }
    }

    @Test
    fun `partial movie append maps remaining fields and still runs en-US trailer fallback`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery { api.getMovieDetails(10, any(), "fr", any(), any()) } returns Response.success(
            TmdbDetailsResponse(id = 10, title = "Le Film", overview = "Synopsis", releaseDate = "2024-05-01")
        )
        coEvery { api.getMovieVideos(10, any(), "en-US") } returns Response.success(
            TmdbVideosResponse(id = 10, results = listOf(trailer("dQw4w9WgXcQ", "en")))
        )

        val enrichment = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }.fetchEnrichment("10", ContentType.MOVIE, "fr")!!

        assertEquals("Le Film", enrichment.localizedTitle)
        assertEquals("Synopsis", enrichment.description)
        assertEquals("2024", enrichment.releaseInfo)
        assertEquals(emptyList<Any>(), enrichment.castMembers)
        assertEquals(emptyList<String>(), enrichment.director)
        assertNull(enrichment.logo)
        assertNull(enrichment.ageRating)
        assertEquals(listOf("dQw4w9WgXcQ"), enrichment.trailers.map { it.ytId })
        coVerify(exactly = 1) { api.getMovieVideos(10, any(), "en-US") }
    }

    @Test
    fun `partial tv append maps remaining fields and still runs en-US trailer fallback`() = runTest {
        val api = mockk<TmdbApi>()
        coEvery { api.getTvDetails(20, any(), "fr", any(), any()) } returns Response.success(
            TmdbDetailsResponse(
                id = 20,
                name = "La Série",
                overview = "Résumé",
                firstAirDate = "2023-03-10",
                status = "Returning Series"
            )
        )
        coEvery { api.getTvVideos(20, any(), "en-US") } returns Response.success(
            TmdbVideosResponse(id = 20, results = listOf(trailer("ABCDEFGHIJK", "en")))
        )

        val enrichment = TmdbMetadataService(api, kotlinx.coroutines.Dispatchers.IO, TEST_TMDB_KEYS) { "Unknown" }.fetchEnrichment("20", ContentType.SERIES, "fr")!!

        assertEquals("La Série", enrichment.localizedTitle)
        assertEquals("Résumé", enrichment.description)
        assertEquals("2023-", enrichment.releaseInfo)
        assertEquals(emptyList<Any>(), enrichment.castMembers)
        assertEquals(emptyList<String>(), enrichment.director)
        assertNull(enrichment.logo)
        assertNull(enrichment.ageRating)
        assertEquals(listOf("ABCDEFGHIJK"), enrichment.trailers.map { it.ytId })
        coVerify(exactly = 1) { api.getTvVideos(20, any(), "en-US") }
    }

    @Test
    fun `wire json decodes movie and tv append_to_response payloads including null videos results`() {
        val wireJson = NetworkModule.provideWireJson()

        val moviePayload = """
            {
              "id": 550,
              "title": "Fight Club",
              "overview": "An insomniac office worker.",
              "adult": false,
              "credits": {
                "cast": [{"id": 819, "name": "Edward Norton", "character": "The Narrator", "profile_path": "/ed.jpg"}],
                "crew": [{"id": 7467, "name": "David Fincher", "job": "Director", "department": "Directing"}]
              },
              "images": {
                "logos": [{"file_path": "/fc-logo.png", "iso_639_1": "en"}],
                "backdrops": [{"file_path": "/fc-bg.jpg", "iso_639_1": null}]
              },
              "release_dates": {
                "results": [
                  {
                    "iso_3166_1": "US",
                    "release_dates": [
                      {"certification": "R", "descriptors": ["Violence"], "iso_639_1": "", "release_date": "1999-10-15T00:00:00.000Z", "type": 3}
                    ]
                  }
                ]
              },
              "videos": {
                "results": [
                  {
                    "iso_639_1": "en",
                    "iso_3166_1": "US",
                    "name": "Official Trailer",
                    "key": "SUXWAEX2jlg",
                    "site": "YouTube",
                    "size": 1080,
                    "type": "Trailer",
                    "official": true,
                    "published_at": "2014-01-01T00:00:00.000Z",
                    "id": "vid1"
                  }
                ]
              }
            }
        """.trimIndent()

        val movie = wireJson.decodeFromString<TmdbDetailsResponse>(moviePayload)
        assertEquals(550, movie.id)
        assertEquals("Edward Norton", movie.credits?.cast?.single()?.name)
        assertEquals("Director", movie.credits?.crew?.single()?.job)
        assertEquals("/fc-logo.png", movie.images?.logos?.single()?.filePath)
        assertEquals("US", movie.releaseDates?.results?.single()?.iso31661)
        assertEquals("R", movie.releaseDates?.results?.single()?.releaseDates?.single()?.certification)
        assertEquals("SUXWAEX2jlg", movie.videos?.results?.single()?.key)

        val tvPayload = """
            {
              "id": 1396,
              "name": "Breaking Bad",
              "overview": "A chemistry teacher.",
              "aggregate_credits": {
                "cast": [
                  {
                    "id": 17419,
                    "name": "Bryan Cranston",
                    "roles": [{"character": "Walter White", "episode_count": 62}],
                    "profile_path": "/bc.jpg",
                    "total_episode_count": 62
                  }
                ],
                "crew": [
                  {
                    "id": 66633,
                    "name": "Vince Gilligan",
                    "jobs": [{"job": "Executive Producer", "episode_count": 62}],
                    "department": "Production"
                  }
                ]
              },
              "images": {
                "logos": [{"file_path": "/bb-logo.png", "iso_639_1": "en"}]
              },
              "content_ratings": {
                "results": [{"iso_3166_1": "US", "rating": "TV-MA", "descriptors": ["L", "V"]}]
              },
              "videos": {
                "results": null
              }
            }
        """.trimIndent()

        val tv = wireJson.decodeFromString<TmdbDetailsResponse>(tvPayload)
        assertEquals(1396, tv.id)
        assertEquals("Walter White", tv.aggregateCredits?.cast?.single()?.roles?.single()?.character)
        assertEquals("Executive Producer", tv.aggregateCredits?.crew?.single()?.jobs?.single()?.job)
        assertEquals("/bb-logo.png", tv.images?.logos?.single()?.filePath)
        assertEquals("US", tv.contentRatings?.results?.single()?.iso31661)
        assertEquals("TV-MA", tv.contentRatings?.results?.single()?.rating)
        assertNull(tv.videos?.results)
    }
}
