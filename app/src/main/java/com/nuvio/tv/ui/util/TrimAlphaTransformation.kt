package com.nuvio.tv.ui.util

import android.graphics.Bitmap
import coil3.size.Size
import coil3.transform.Transformation

/**
 * A Coil [Transformation] that crops transparent margins (and faint baked shadows below
 * [alphaThreshold]) from a bitmap so logos align flush with adjacent text and fill their height
 * box instead of shrinking to accommodate invisible padding.
 *
 * @param alphaThreshold Minimum alpha (0..255) counted as visible. Defaults to 64 (~25% opacity).
 */
class TrimAlphaTransformation(
    private val alphaThreshold: Int = DEFAULT_ALPHA_TRIM_THRESHOLD
) : Transformation() {

    override val cacheKey: String = "trim_alpha_$alphaThreshold"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        if (w <= 0 || h <= 0) return input

        val pixels = IntArray(w * h)
        input.getPixels(pixels, 0, w, 0, 0, w, h)

        val bounds = alphaBounds(pixels, w, h, alphaThreshold) ?: return input
        if (bounds.left == 0 && bounds.top == 0 && bounds.right == w && bounds.bottom == h) {
            return input
        }
        return Bitmap.createBitmap(input, bounds.left, bounds.top, bounds.width, bounds.height)
    }
}
