package com.nuvio.tv.core.artwork

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import coil3.ImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.size.Dimension
import coil3.size.Scale
import coil3.toBitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Draws a made poster (Spec 212 C7) at the size asked for, from its parts loaded through the same [loader]. A part that
 * fails fails the whole, so the title's next picture shows and never half a poster. Waiting for the parts holds none of
 * the loader's decoder places: Coil 3.3 takes one only while it decodes, and a finished picture is not decoded. The
 * result stays in the memory cache only (C10); the parts' files are in the disk cache.
 */
internal class MadePosterFetcher(
    private val drawing: MadePosterDrawing,
    private val options: Options,
    private val loader: ImageLoader
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val width = options.size.width.pixels()
        val height = options.size.height.pixels()
        val poster = drawing.made.poster
        // Cancelling the card, or one part failing, cancels both.
        val (image, logo) = coroutineScope {
            val image = async { drawing.imageUrl?.let { load(it, width.zoomed(poster.zoom), height.zoomed(poster.zoom), Scale.FILL) } }
            val logo = async { drawing.logoUrl?.let { load(it, (width * poster.titleSize / 100).coerceAtLeast(1), height, Scale.FIT) } }
            image.await() to logo.await()
        }
        val parts = MadePosterParts(
            image = image?.image?.toBitmap(),
            logo = logo?.image?.toBitmap(),
            text = drawing.text?.let { PosterText.of(it, PosterText.typeface(options.context)) }
        )
        val drawn = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(drawn).drawMadePoster(poster, parts, width, height)
        drawn.setHasAlpha(false)
        return ImageFetchResult(drawn.asRequested().asImage(), isSampled = true, dataSource = image?.dataSource ?: DataSource.DISK)
    }

    private suspend fun load(url: String, width: Int, height: Int, scale: Scale): SuccessResult {
        val request = ImageRequest.Builder(options.context)
            .data(url)
            .size(width, height)
            .scale(scale)
            // Drawn on a software canvas, which refuses a hardware bitmap.
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(options.diskCachePolicy)
            .networkCachePolicy(options.networkCachePolicy)
            .build()
        return when (val result = loader.execute(request)) {
            is SuccessResult -> result
            is ErrorResult -> throw result.throwable
        }
    }

    /** On the graphics card where the request allows it, as every other card's picture. */
    private fun Bitmap.asRequested(): Bitmap {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || options.bitmapConfig != Bitmap.Config.HARDWARE) return this
        return copy(Bitmap.Config.HARDWARE, false)?.also { recycle() } ?: this
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != MadePosterDrawing.SCHEME) return null
            // An IllegalStateException counts as final (`ratingPosterFailureOf`), and it does not print the address.
            val drawing = checkNotNull(MadePosterDrawing.parse(data.toString())) { "Not a made poster's address" }
            return MadePosterFetcher(drawing, options, imageLoader)
        }
    }
}

private fun Dimension.pixels(): Int = checkNotNull(this as? Dimension.Pixels) { "A made poster needs a size" }.px

/** Rounded up, so the picture is never softer than it is drawn. */
private fun Int.zoomed(percent: Int): Int = (this * percent + 99) / 100
