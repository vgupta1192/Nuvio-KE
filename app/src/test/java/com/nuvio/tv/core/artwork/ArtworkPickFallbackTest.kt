package com.nuvio.tv.core.artwork

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.size.Size
import com.nuvio.tv.core.posters.RatingPosterFailureMemory
import com.nuvio.tv.core.posters.RatingPosterFallback
import com.nuvio.tv.core.posters.RatingPosterFallbackInterceptor
import com.nuvio.tv.ui.artwork.pictureLoader
import com.nuvio.tv.ui.artwork.pictureOr
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Spec 211 P4, through Coil's own chain and memory cache; only the network is made up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArtworkPickFallbackTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var now = 1_000_000L
    private val picks = ArtworkPickFailureMemory { now }
    private val ratings = RatingPosterFailureMemory { now }
    private val broken = mutableMapOf<String, Exception>()
    private val asked = mutableListOf<String>()
    private val loader: ImageLoader = pictureLoader(
        context, ArtworkPickFallbackInterceptor(picks), RatingPosterFallbackInterceptor(ratings) { "fp" }
    ) { url ->
        asked += url
        broken[url]?.let { throw it }
        0xFF00FF00.toInt()
    }

    private val rating = RatingPosterFallback(ADDON, "$ADDON#key", "fp")

    /** Pick, then a second pick, then the rating poster, then the addon's: the longest chain a card can have. */
    private fun request() = ImageRequest.Builder(context).data(PICK).memoryCacheKey("$PICK#key").size(10, 10).apply {
        extras[ArtworkPickFallback.KEY] = ArtworkPickFallback(
            ArtworkPickFallback.Next(
                PICK_2, "$PICK_2#key",
                pick = ArtworkPickFallback(ArtworkPickFallback.Next(RATING, "$RATING#key", rating = rating))
            )
        )
    }.build()

    private fun load(request: ImageRequest = request()): ImageResult = runBlocking { loader.execute(request) }
    private fun gone() = HttpException(NetworkResponse(code = 404))
    private fun cached(url: String) = loader.memoryCache?.get(MemoryCache.Key("$url#key")) != null

    @Test
    fun `a loaded pick comes back with the pick's own request, from the network and from memory`() {
        repeat(2) {
            val result = load() as SuccessResult
            assertEquals(PICK, result.request.data)
        }
        assertEquals(listOf(PICK), asked)
        assertTrue(cached(PICK))
    }

    @Test
    fun `each failure goes one picture on, and the result's request names the one that loaded`() {
        val chain = listOf(PICK, PICK_2, RATING, ADDON)
        for (failing in 1..3) {
            broken[chain[failing - 1]] = gone()
            asked.clear()
            loader.memoryCache?.clear()
            val result = load() as SuccessResult
            assertEquals(chain[failing], result.request.data)
            // Cached as the picture it is, never under the pick's key.
            assertTrue(cached(chain[failing]))
            assertFalse(cached(PICK))
        }
        // Known bad ones are not asked again.
        assertEquals(listOf(RATING, ADDON), asked)
        broken[ADDON] = gone()
        loader.memoryCache?.clear()
        assertEquals(ADDON, (load() as ErrorResult).request.data)
    }

    @Test
    fun `a pick that is gone stays out until the app restarts, a network failure for two minutes`() {
        broken[PICK] = gone()
        broken[PICK_2] = IOException("offline")
        load()
        assertTrue(PICK in picks && PICK_2 in picks)
        broken.clear()
        now += ArtworkPickFailureMemory.TRANSIENT_TTL_MS + 1
        assertTrue(PICK in picks)
        assertFalse(PICK_2 in picks)
        assertEquals(PICK_2, (load() as SuccessResult).request.data)
        now += 1000L * 60 * 60 * 24
        assertTrue(PICK in picks)
    }

    @Test
    fun `a load cancelled by its card says nothing about the pick and asks for nothing else`() = runBlocking {
        val asked = mutableListOf<Any>()
        val job = Job()
        // Coil reports the cancelled call as an IOException, not a cancellation.
        class Chain(override val request: ImageRequest) : Interceptor.Chain {
            override val size = Size(10, 10)
            override fun withRequest(request: ImageRequest) = Chain(request)
            override fun withSize(size: Size) = this
            override suspend fun proceed(): ImageResult {
                asked += request.data
                job.cancel()
                return ErrorResult(null, request, IOException("Canceled"))
            }
        }
        launch(job) { ArtworkPickFallbackInterceptor(picks).intercept(Chain(request())) }.join()
        assertEquals(listOf<Any>(PICK), asked)
        assertFalse(PICK in picks)
    }

    @Test
    fun `a pick with nothing after it is an error, and tried again when asked`() {
        broken[PICK] = gone()
        val alone = ImageRequest.Builder(context).pictureOr(url = null, pickedUrl = PICK).build()
        assertTrue(load(alone) is ErrorResult)
        assertTrue(PICK in picks)
        broken.clear()
        assertEquals(PICK, (load(alone) as SuccessResult).request.data)
    }

    @Test
    fun `without a pick a request is the plain one`() {
        val plain = ImageRequest.Builder(context).pictureOr(ADDON, pickedUrl = null).build()
        assertEquals(ImageRequest.Builder(context).data(ADDON).build().extras, plain.extras)
        assertEquals(ADDON, plain.data)
    }

    private companion object {
        const val PICK = "https://image.tmdb.org/t/p/w1280/pick.jpg"
        const val PICK_2 = "https://image.tmdb.org/t/p/w1280/second.jpg"
        const val RATING = "https://pp.example.com/poster?key=SECRET"
        const val ADDON = "https://addon.example/p.jpg"
    }
}
