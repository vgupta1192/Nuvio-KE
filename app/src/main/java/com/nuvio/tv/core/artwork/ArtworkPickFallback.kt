package com.nuvio.tv.core.artwork

import coil3.Extras
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import com.nuvio.tv.core.posters.RatingPosterFailure
import com.nuvio.tv.core.posters.RatingPosterFallback
import com.nuvio.tv.core.posters.ratingPosterFailureOf
import com.nuvio.tv.ui.components.ExpiringUrlBlacklist
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Marks a request as a picked picture and says what to load when it fails (Spec 211 P4). Carried in [KEY], an extra
 * that is not part of the memory-cache key. [next] null = the title has no other picture.
 */
internal class ArtworkPickFallback(val next: Next?) {

    /** The next picture: another pick ([pick] set), a rating poster ([rating] set) or the addon's own. */
    class Next(
        val url: String,
        /** Null = the loader's own key. */
        val memoryCacheKey: String? = null,
        val pick: ArtworkPickFallback? = null,
        val rating: RatingPosterFallback? = null
    )

    // Addon and rating-poster addresses are private: none is printed.
    override fun toString(): String = "ArtworkPickFallback"

    companion object {
        val KEY = Extras.Key<ArtworkPickFallback?>(default = null)
    }
}

/**
 * Picked pictures not to ask for again (P4), by address: one that is gone or is no image until the app restarts, any
 * other failure for two minutes. The pick itself is kept. In memory for the process. Thread-safe.
 */
internal class ArtworkPickFailureMemory(nowMs: () -> Long = System::currentTimeMillis) {
    private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val transient = ExpiringUrlBlacklist(TRANSIENT_TTL_MS, MAX_URLS, nowMs)

    private val mutableVersion = MutableStateFlow(0)

    /** Changes with every failure recorded or forgotten, for a screen that shows them. */
    val version: StateFlow<Int> = mutableVersion.asStateFlow()

    operator fun contains(url: String): Boolean = url in dead || url in transient

    /** Gone, or no image: not merely failing right now. */
    fun isDead(url: String): Boolean = url in dead

    fun record(url: String, throwable: Throwable) {
        if (ratingPosterFailureOf(throwable) == RatingPosterFailure.TERMINAL) dead.add(url) else transient.add(url)
        mutableVersion.update { it + 1 }
    }

    /** The viewer asked for [url] again (OK on a pick that does not load). */
    fun forget(url: String) {
        dead.remove(url)
        transient.remove(url)
        mutableVersion.update { it + 1 }
    }

    companion object {
        val TRANSIENT_TTL_MS = TimeUnit.MINUTES.toMillis(2)
        private const val MAX_URLS = 512
    }
}

/** The process's one failure memory: what draws a pick reads it, [ArtworkPickFallbackInterceptor] writes it. */
internal val artworkPickFailures = ArtworkPickFailureMemory()

/**
 * A request carrying [ArtworkPickFallback.KEY] that fails, or whose address is already known bad, goes on with its
 * next picture. Runs before the rating poster's interceptor, which then serves a rating poster that is next. A result's
 * own request tells which picture was loaded. Cancellation propagates, never a fallback. Logs nothing (D15).
 */
internal class ArtworkPickFallbackInterceptor(
    private val failures: ArtworkPickFailureMemory = artworkPickFailures
) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        var request = chain.request
        while (true) {
            val fallback = request.extras[ArtworkPickFallback.KEY] ?: return chain.withRequest(request).proceed()
            val url = request.data as? String
            val next = fallback.next
            if (next == null || url == null || url !in failures) {
                val result = chain.withRequest(request).proceed()
                if (result !is ErrorResult) return result
                // A card that left the screen reports its cancelled call as an error: no verdict then.
                currentCoroutineContext().ensureActive()
                url?.let { failures.record(it, result.throwable) }
                if (next == null) return result
            }
            request = request.toNext(next)
        }
    }

    private fun ImageRequest.toNext(next: ArtworkPickFallback.Next): ImageRequest =
        newBuilder()
            .data(next.url)
            .memoryCacheKey(next.memoryCacheKey)
            .apply {
                extras[ArtworkPickFallback.KEY] = next.pick
                extras[RatingPosterFallback.KEY] = next.rating
            }
            .build()
}
