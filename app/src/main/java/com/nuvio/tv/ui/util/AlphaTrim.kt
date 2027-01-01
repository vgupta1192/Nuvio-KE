package com.nuvio.tv.ui.util

/**
 * Pixel bounding box of visible content inside an image, with exclusive [right] and [bottom].
 */
internal data class AlphaBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal const val DEFAULT_ALPHA_TRIM_THRESHOLD = 64

/**
 * Returns the smallest [AlphaBounds] enclosing every pixel in [pixels] (row-major ARGB ints as
 * returned by `Bitmap.getPixels`) whose alpha channel is at least [alphaThreshold], or `null` when
 * no pixel reaches it.
 *
 * The default threshold (64, ~25% opacity) ignores soft baked drop shadows and outer glows so
 * cropping aligns on the visible letters rather than faint halo pixels.
 */
internal fun alphaBounds(
    pixels: IntArray,
    width: Int,
    height: Int,
    alphaThreshold: Int = DEFAULT_ALPHA_TRIM_THRESHOLD
): AlphaBounds? {
    if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > pixels.size.toLong()) {
        return null
    }

    var minX = width
    var minY = height
    var maxX = -1
    var maxY = -1

    for (y in 0 until height) {
        val rowOffset = y * width
        for (x in 0 until width) {
            val alpha = pixels[rowOffset + x] ushr 24
            if (alpha >= alphaThreshold) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }

    if (maxX < minX) return null
    return AlphaBounds(
        left = minX,
        top = minY,
        right = maxX + 1,
        bottom = maxY + 1
    )
}
