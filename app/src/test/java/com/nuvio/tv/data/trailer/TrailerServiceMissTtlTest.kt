package com.nuvio.tv.data.trailer

import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.local.TrailerSettings
import com.nuvio.tv.data.local.TrailerSettingsDataStore
import com.nuvio.tv.data.local.TrailerSource
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbVideoResult
import com.nuvio.tv.data.remote.api.TmdbVideosResponse
import com.nuvio.tv.domain.model.TmdbSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/** Spec 217 L6-08: a failed lookup is tried again after 5 minutes, a title TMDB lists no video for after 3 hours. */
class TrailerServiceMissTtlTest {
    private var now = Instant.parse("2026-12-23T12:00:00Z")
    private var requests = 0
    private var answer: () -> Response<TmdbVideosResponse> = { listing() }
    private val extractor = mockk<InAppYouTubeExtractor> { coEvery { extractPlaybackSource(any()) } returns null }
    private val imdb = mockk<ImdbTrailerResolver> {
        coEvery { resolve(any()) } returns null
        every { hasNoTrailer(any()) } returns false
    }
    private val trailerSettings = MutableStateFlow(TrailerSettings(source = TrailerSource.YOUTUBE))

    private val service = TrailerService(
        tmdbApi = mockk<TmdbApi> {
            coEvery { getMovieVideos(any(), any(), any()) } coAnswers {
                requests++
                answer()
            }
        },
        inAppYouTubeExtractor = extractor,
        tmdbSettingsDataStore = mockk<TmdbSettingsDataStore> {
            every { settings } returns MutableStateFlow(TmdbSettings(language = "en-US", useTrailers = true))
        },
        tmdbService = mockk<TmdbService> { coEvery { apiKey() } returns "tmdb-key" },
        imdbTrailerResolver = imdb,
        trailerSettingsDataStore = mockk<TrailerSettingsDataStore> { every { settings } returns trailerSettings },
        clock = mockk<Clock> {
            every { instant() } answers { now }
            every { zone } returns ZoneOffset.UTC
        }
    )

    private fun listing(vararg keys: String) = Response.success(
        TmdbVideosResponse(id = 1, results = keys.map { TmdbVideoResult(key = it, site = "YouTube", type = "Trailer") })
    )

    private suspend fun lookUp() = service.getTrailerPlaybackSource("Title", tmdbId = "1", type = "movie", imdbId = "tt0000001")

    /** Whether a second lookup [after] the first asks TMDB again. */
    private suspend fun askedAgain(after: Duration): Boolean {
        lookUp()
        val before = requests
        now = now.plus(after)
        lookUp()
        return requests > before
    }

    @Test
    fun `no video listed is remembered for hours`() = runTest {
        assertFalse(askedAgain(Duration.ofMinutes(170)))
        assertTrue(askedAgain(Duration.ofMinutes(181)))
    }

    @Test
    fun `a title TMDB does not know is remembered for hours`() = runTest {
        answer = { Response.error(404, "".toResponseBody()) }
        assertFalse(askedAgain(Duration.ofMinutes(170)))
    }

    @Test
    fun `a failed TMDB request is tried again after five minutes`() = runTest {
        answer = { throw IOException("offline") }
        assertFalse(askedAgain(Duration.ofMinutes(4)))
        assertTrue(askedAgain(Duration.ofMinutes(6)))
    }

    @Test
    fun `a listed video that did not extract is tried again after five minutes`() = runTest {
        answer = { listing("abcdefghijk") }
        assertTrue(askedAgain(Duration.ofMinutes(6)))
        coEvery { extractor.extractPlaybackSource("abcdefghijk") } returns TrailerPlaybackSource("https://v.example/1")
        now = now.plus(Duration.ofMinutes(6))
        assertEquals("https://v.example/1", lookUp()?.videoUrl)
    }

    @Test
    fun `an IMDb page that failed to load is not a no`() = runTest {
        trailerSettings.value = TrailerSettings(source = TrailerSource.IMDB)
        assertTrue(askedAgain(Duration.ofMinutes(6)))
        now = now.plus(Duration.ofMinutes(6))
        every { imdb.hasNoTrailer("tt0000001") } returns true
        assertFalse(askedAgain(Duration.ofMinutes(6)))
    }

    @Test
    fun `a page without title data is not a title page without a video`() {
        assertTrue(isTitlePageData("""{"props":{"pageProps":{"aboveTheFoldData":{"primaryVideos":{"edges":[]}}}}}"""))
        assertFalse(isTitlePageData("""{"props":{"pageProps":{}},"page":"/_error"}"""))
        assertFalse(isTitlePageData("{\"props\":"))
        assertFalse(isTitlePageData(null))
    }
}
