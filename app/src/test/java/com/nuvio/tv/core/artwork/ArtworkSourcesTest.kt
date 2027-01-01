package com.nuvio.tv.core.artwork

import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.tmdb.TEST_TMDB_KEY
import com.nuvio.tv.core.tmdb.TmdbApiKeySource
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.ArtworkType.BACKDROP
import com.nuvio.tv.domain.artwork.ArtworkType.LANDSCAPE
import com.nuvio.tv.domain.artwork.ArtworkType.LOGO
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import java.io.IOException
import java.net.SocketTimeoutException

class ArtworkSourcesTest {

    private val asked = mutableListOf<String>()
    private var answers: Map<String, () -> Pair<Int, String>> = emptyMap()
    private var checks: (String) -> PictureCheck = { PictureCheck.LOADED }
    private var key = TEST_TMDB_KEY

    /** The real Retrofit service over a canned network, so paths, queries and streaming are the shipped ones. */
    private val api: TmdbApi = Retrofit.Builder()
        .baseUrl("https://api.themoviedb.org/3/")
        .client(OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val url = chain.request().url
            asked += url.encodedPath.removePrefix("/3/") + "?" + url.queryParameterNames.sorted().joinToString(",")
            val (code, body) = answers.getValue(url.encodedPath.removePrefix("/3/"))()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build())
        .addConverterFactory(NetworkModule.provideWireConverterFactory(NetworkModule.provideWireJson()))
        .build().create(TmdbApi::class.java)

    private val sources = ArtworkSources(
        api, TmdbApiKeySource { key }, NetworkModule.provideWireJson(), { address -> asked += address; checks(address) }, Dispatchers.Unconfined
    )

    private fun request(
        kind: TitleKind? = TitleKind.MOVIE,
        imdbId: String? = null,
        tmdbId: Int? = 5,
        automatic: Map<ArtworkType, String> = emptyMap(),
        own: Map<ArtworkType, String> = emptyMap()
    ) = ArtworkRequest(kind, imdbId, tmdbId, automatic, own, "en-US")

    private fun image(name: String, language: String? = null, votes: Int = 1, average: Double = 5.0, width: Int = 1000) =
        """{"file_path":"$name","iso_639_1":${language?.let { "\"$it\"" }},"width":$width,"height":500,"vote_average":$average,"vote_count":$votes,"new_field":[{}]}"""

    private fun pictures(vararg kinds: Pair<String, List<String>>): () -> Pair<Int, String> =
        { 200 to kinds.joinToString(",", "{", "}") { (kind, images) -> "\"$kind\":[${images.joinToString(",")}]" } }

    private fun ArtworkAnswer.paths(type: ArtworkType) = images[type].orEmpty().map { (it.pick as ArtworkPick.Tmdb).path }
    private suspend fun askTmdb(request: ArtworkRequest = request()) = sources.ask(ArtworkSource.TMDB, request)

    @Test
    fun `TMDB is asked for every language and its backdrops with a title are the landscape pictures`() = runTest {
        answers = mapOf(
            "movie/5/images" to pictures(
                "backdrops" to listOf(image("/backdrop1.jpg"), image("/backdrop2.jpg", "de"), image("/backdrop3.jpg", "xx")),
                "posters" to listOf(image("/posterone.jpg", "fr"), image("/postertwo.jpg", "en")),
                "logos" to listOf(image("/logonumber.png", "en"), image("/logovector.svg", "en"))
            )
        )
        val answer = askTmdb()
        assertEquals(listOf("movie/5/images?api_key"), asked)
        assertEquals(listOf("/backdrop1.jpg", "/backdrop3.jpg", "/backdrop2.jpg"), answer.paths(BACKDROP))
        assertEquals(listOf("/backdrop2.jpg"), answer.paths(LANDSCAPE))
        assertEquals(listOf("/postertwo.jpg", "/posterone.jpg"), answer.paths(POSTER))
        assertEquals(listOf("/logonumber.png"), answer.paths(LOGO))
        assertEquals(emptySet<ArtworkType>(), answer.unanswered)
    }

    @Test
    fun `a bad entry is dropped alone`() = runTest {
        answers = mapOf(
            "movie/5/images" to pictures(
                "posters" to listOf(
                    image("/../../../evil.jpg"), image("/toowide123.jpg", width = 20_001), image("/nowidth123.jpg", width = 0),
                    image("/badlang123.jpg", "english"), """{"file_path":null}""", "{}", image("/goodone123.jpg"), image("/goodone123.jpg")
                )
            )
        )
        assertEquals(listOf("/goodone123.jpg"), askTmdb().paths(POSTER))
    }

    @Test
    fun `the cut at 300 drops the least wanted, and one 10 does not beat many good votes`() = runTest {
        val plain = List(400) { image("/german${100 + it}.jpg", "de", votes = 0) }
        val wanted = listOf(image("/onetenvote.jpg", "en", votes = 1, average = 10.0), image("/manyvotes1.jpg", "en", votes = 38, average = 6.9))
        answers = mapOf("movie/5/images" to pictures("posters" to plain + wanted))
        val posters = askTmdb().paths(POSTER)
        assertEquals(300, posters.size)
        assertEquals(listOf("/manyvotes1.jpg", "/onetenvote.jpg"), posters.take(2))
    }

    @Test
    fun `a title known by its IMDb id is looked up, under the other kind too`() = runTest {
        answers = mapOf(
            "find/tt3521164" to { 200 to """{"movie_results":[{"id":7}],"tv_results":[]}""" },
            "movie/7/images" to pictures("posters" to listOf(image("/posterone.jpg")))
        )
        for (kind in listOf(TitleKind.MOVIE, TitleKind.TV, null)) {
            assertEquals(listOf("/posterone.jpg"), askTmdb(request(kind, "tt3521164", tmdbId = null)).paths(POSTER))
        }
        // The number of a title whose kind is unknown could be a film's or a show's: the IMDb id decides.
        assertEquals(listOf("/posterone.jpg"), askTmdb(request(null, "tt3521164", tmdbId = 99)).paths(POSTER))
    }

    @Test
    fun `an unknown title has no pictures, while a failure at either call is no answer`() = runTest {
        val byImdb = request(imdbId = "tt3521164", tmdbId = null)
        answers = mapOf("find/tt3521164" to { 200 to "{}" }, "movie/5/images" to { 404 to "{}" })
        for (request in listOf(byImdb, request())) assertEquals(ArtworkAnswer(emptyMap()), askTmdb(request))

        val none = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
        val failures = listOf<() -> Pair<Int, String>>(
            { 401 to "{}" }, { 503 to "" }, { throw SocketTimeoutException() }, { 200 to "<html>" }
        )
        for (failure in failures) {
            answers = mapOf("find/tt3521164" to failure, "movie/5/images" to failure)
            for (request in listOf(byImdb, request())) assertEquals(none, askTmdb(request))
        }
    }

    @Test
    fun `an answer over 4 MiB is no answer`() = runTest {
        answers = mapOf("movie/5/images" to { 200 to "{\"posters\":[]" + " ".repeat(4 * 1024 * 1024) + "}" })
        assertEquals(ArtworkType.entries.toSet(), askTmdb().unanswered)
        answers = mapOf("movie/5/images" to { 200 to "{\"posters\":[]" + " ".repeat(4 * 1024 * 1024 - 14) + "}" })
        assertEquals(emptySet<ArtworkType>(), askTmdb().unanswered)
    }

    @Test
    fun `leaving the page is not an answer`() = runTest {
        val leaving = mockk<TmdbApi> { coEvery { getMovieArtwork(any(), any()) } throws CancellationException() }
        val sources = ArtworkSources(
            leaving, { key }, NetworkModule.provideWireJson(), { throw CancellationException() }, Dispatchers.Unconfined
        )
        for (source in listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB)) {
            val answer = try {
                sources.ask(source, request(imdbId = "tt3521164"))
            } catch (_: CancellationException) {
                null
            }
            assertEquals("$source swallowed the cancellation", null, answer)
        }
    }

    @Test
    fun `MetaHub offers the pictures it has and names the types it did not answer for`() = runTest {
        checks = { address ->
            when {
                "/poster/" in address -> PictureCheck.LOADED
                "/logo/" in address -> PictureCheck.MISSING
                else -> PictureCheck.NO_ANSWER
            }
        }
        val answer = sources.ask(ArtworkSource.METAHUB, request(imdbId = "tt3521164"))
        assertEquals(listOf(ArtworkPick.metaHub("tt3521164")), answer.images[POSTER]?.map { it.pick })
        assertEquals(setOf(POSTER), answer.images.keys)
        assertEquals(setOf(BACKDROP), answer.unanswered)
    }

    @Test
    fun `a picture already on show is not offered again`() = runTest {
        answers = mapOf(
            "movie/5/images" to pictures(
                "backdrops" to listOf(image("/backdrop1.jpg", "en")), "posters" to listOf(image("/posterone.jpg"), image("/postertwo.jpg"))
            )
        )
        val shown = request(
            imdbId = "tt3521164",
            automatic = mapOf(
                BACKDROP to "https://image.tmdb.org/t/p/original/backdrop1.jpg",
                POSTER to "https://ratings.example/key/poster.jpg",
                LOGO to "https://live.metahub.space/logo/medium/tt3521164/img"
            ),
            own = mapOf(POSTER to "https://image.tmdb.org/t/p/w500/posterone.jpg")
        )
        val tmdb = askTmdb(shown)
        assertEquals(emptyList<String>(), tmdb.paths(BACKDROP))
        // Another type's Automatic does not hide it.
        assertEquals(listOf("/backdrop1.jpg"), tmdb.paths(LANDSCAPE))
        assertEquals(listOf("/postertwo.jpg"), tmdb.paths(POSTER))
        assertEquals(setOf(BACKDROP, POSTER), sources.ask(ArtworkSource.METAHUB, shown).images.keys)
    }

    @Test
    fun `the addon's image is offered only where the app draws another`() = runTest {
        val request = request(
            automatic = mapOf(BACKDROP to "https://a.example/b.jpg", POSTER to "https://ratings.example/p.jpg"),
            own = mapOf(BACKDROP to "https://a.example/b.jpg", POSTER to "https://a.example/p.jpg", LOGO to " ")
        )
        val answer = sources.ask(ArtworkSource.OWN, request)
        assertEquals(setOf(POSTER), answer.images.keys)
        assertEquals("https://a.example/p.jpg", answer.images.getValue(POSTER).single().ownAddress)

        val sameInAnotherSize = request(
            automatic = mapOf(BACKDROP to "https://image.tmdb.org/t/p/w1280/backdrop1.jpg"),
            own = mapOf(BACKDROP to "https://image.tmdb.org/t/p/original/backdrop1.jpg")
        )
        assertEquals(emptySet<ArtworkType>(), sources.ask(ArtworkSource.OWN, sameInAnotherSize).images.keys)
    }

    @Test
    fun `only sources that can answer are named`() = runTest {
        val all = listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB, ArtworkSource.OWN)
        val request = request(imdbId = "tt3521164", own = mapOf(LANDSCAPE to "https://a.example/l.jpg"))
        assertEquals(ArtworkSourceList(all, needsTmdbKey = false), sources.sourcesFor(request))
        assertEquals(listOf(ArtworkSource.TMDB), sources.sourcesFor(request()).sources)
        // Neither an IMDb id nor a kind to go with the number: no key would help.
        assertEquals(ArtworkSourceList(emptyList(), needsTmdbKey = false), sources.sourcesFor(request(kind = null)))
        // An addon may send anything as an IMDb id.
        for (id in listOf("", "..", "nm0000001", "https://a.example")) {
            assertEquals(ArtworkSourceList(emptyList(), needsTmdbKey = false), sources.sourcesFor(request(imdbId = id, tmdbId = null)))
        }
        key = ""
        assertEquals(ArtworkSourceList(all - ArtworkSource.TMDB, needsTmdbKey = true), sources.sourcesFor(request))
        assertFalse(sources.sourcesFor(request(kind = null)).needsTmdbKey)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `no such picture is an answer, a failed load is none`() {
        fun failed(error: Throwable) = pictureCheckOf(ErrorResult(null, mockk<ImageRequest>(), error))
        assertEquals(PictureCheck.LOADED, pictureCheckOf(mockk<SuccessResult>()))
        assertEquals(PictureCheck.MISSING, failed(HttpException(NetworkResponse(code = 404))))
        assertEquals(PictureCheck.MISSING, failed(IllegalStateException("not a picture")))
        for (error in listOf(IOException(), HttpException(NetworkResponse(code = 503)))) assertEquals(PictureCheck.NO_ANSWER, failed(error))
    }
}
