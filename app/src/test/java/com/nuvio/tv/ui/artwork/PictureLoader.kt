package com.nuvio.tv.ui.artwork

import android.content.Context
import coil3.ColorImage
import coil3.ImageLoader
import coil3.Uri
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.crossfade
import coil3.size.pxOrElse
import com.nuvio.tv.core.artwork.MadePosterFetcher
import kotlinx.coroutines.Dispatchers

/**
 * Coil with [interceptors] and its real engine and memory cache; an address "loads" as the plain colour [colorOf] gives,
 * or throws. [sizeOf]: the picture's own width and height, null = the size asked for.
 */
@OptIn(ExperimentalCoilApi::class)
fun pictureLoader(
    context: Context,
    vararg interceptors: Interceptor,
    sizeOf: (String) -> Pair<Int, Int>? = { null },
    colorOf: (String) -> Int
): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            interceptors.forEach { add(it) }
            // Before the one that takes any address, as in the app.
            add(MadePosterFetcher.Factory(), Uri::class)
            add(
                Fetcher.Factory<Uri> { data, options, _ ->
                    Fetcher {
                        // The size asked for, so the memory cache's copy counts as the same picture.
                        val (width, height) = sizeOf(data.toString()) ?: (options.size.width.pxOrElse { 16 } to options.size.height.pxOrElse { 9 })
                        val image = ColorImage(colorOf(data.toString()), width, height)
                        ImageFetchResult(image, isSampled = false, DataSource.NETWORK)
                    }
                },
                Uri::class
            )
        }
        .memoryCache { MemoryCache.Builder().maxSizeBytes(1L shl 20).build() }
        // On the caller's thread, so a frame of the test is a frame of the app.
        .fetcherCoroutineContext(Dispatchers.Unconfined)
        .decoderCoroutineContext(Dispatchers.Unconfined)
        .crossfade(false)
        .build()
