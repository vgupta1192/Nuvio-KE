package com.nuvio.tv.ui.util

import android.graphics.Bitmap
import coil3.size.Size
import coil3.transform.Transformation
import kotlin.math.min

/**
 * A Coil [Transformation] that applies a smooth frosted-glass blur using a stack blur algorithm.
 * Works on all API levels without RenderScript.
 *
 * Downscales the input 4x before blurring (with radius scaled 1/4, at least 1) and returns the
 * downscaled bitmap: every caller renders with `ContentScale.Crop`, so Compose/GPU bilinear-scales
 * it on draw while cutting blur work, scratch arrays, and memory-cache footprint by ~16x
 * (Spec 181 P107).
 *
 * @param radius Blur radius in pixels (at input scale). Higher = more blur. Clamped to 1..250.
 */
class BlurTransformation(
    private val radius: Int = 25
) : Transformation() {

    override val cacheKey: String = "stack_blur_${BLUR_DOWNSCALE_FACTOR}x_$radius"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val plan = blurPlan(input.width, input.height, radius)

        val bitmap = if (input.width == plan.width && input.height == plan.height) {
            input.copy(Bitmap.Config.ARGB_8888, true) ?: return input
        } else {
            // Hardware bitmaps cannot be drawn onto a software Canvas (used by createScaledBitmap).
            // Avoid a full-size copy when input is already software ARGB_8888.
            val software = if (input.config == Bitmap.Config.ARGB_8888) {
                input
            } else {
                input.copy(Bitmap.Config.ARGB_8888, false) ?: return input
            }

            val downscaled = try {
                Bitmap.createScaledBitmap(software, plan.width, plan.height, true)
            } finally {
                if (software !== input) software.recycle()
            }

            if (downscaled.isMutable && downscaled.config == Bitmap.Config.ARGB_8888) {
                downscaled
            } else {
                val mutable = downscaled.copy(Bitmap.Config.ARGB_8888, true)
                if (downscaled !== input) downscaled.recycle()
                mutable ?: return input
            }
        }

        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        stackBlur(pixels, w, h, plan.radius)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }
}

internal const val BLUR_DOWNSCALE_FACTOR = 4
private const val MIN_BLUR_RADIUS = 1
private const val MAX_BLUR_RADIUS = 250

internal data class BlurPlan(
    val width: Int,
    val height: Int,
    val radius: Int
)

internal fun blurPlan(width: Int, height: Int, configuredRadius: Int): BlurPlan {
    val clampedRadius = configuredRadius.coerceIn(MIN_BLUR_RADIUS, MAX_BLUR_RADIUS)
    return BlurPlan(
        width = (width / BLUR_DOWNSCALE_FACTOR).coerceAtLeast(1),
        height = (height / BLUR_DOWNSCALE_FACTOR).coerceAtLeast(1),
        radius = (clampedRadius / BLUR_DOWNSCALE_FACTOR).coerceAtLeast(MIN_BLUR_RADIUS)
    )
}

/**
 * In-place stack blur of ARGB [pixels] ([w] x [h]) — produces smooth Gaussian-like results; the
 * output is opaque. Based on the algorithm by Mario Klingemann.
 *
 * The weighted channel sums are divided directly (Spec 181 P107): the old per-call lookup table of
 * `256 * divSumSq` quotients (~692 KB at radius 25) gave the same values.
 */
internal fun stackBlur(pixels: IntArray, w: Int, h: Int, radius: Int) {
    val div = radius + radius + 1
    val divSum = (div + 1) shr 1
    val divSumSq = divSum * divSum
    // The old table's last index; the sums never exceed 255 * divSumSq, so the clamp is a guard.
    val maxSum = 256 * divSumSq - 1

    val vMin = IntArray(maxOf(w, h))
    val stack = IntArray(div)

    val r = IntArray(w * h)
    val g = IntArray(w * h)
    val b = IntArray(w * h)

    var rSum: Int
    var gSum: Int
    var bSum: Int
    var rInSum: Int
    var gInSum: Int
    var bInSum: Int
    var rOutSum: Int
    var gOutSum: Int
    var bOutSum: Int

    var stackPointer: Int
    var stackStart: Int
    var p: Int
    var rbs: Int

    // Horizontal pass
    for (y in 0 until h) {
        rSum = 0; gSum = 0; bSum = 0
        rInSum = 0; gInSum = 0; bInSum = 0
        rOutSum = 0; gOutSum = 0; bOutSum = 0

        val yOffset = y * w
        val srcPx = pixels[yOffset]
        val sr = (srcPx ushr 16) and 0xff
        val sg = (srcPx ushr 8) and 0xff
        val sb = srcPx and 0xff

        for (i in 0..radius) {
            stack[i] = srcPx
            rbs = radius + 1 - i
            rSum += sr * rbs
            gSum += sg * rbs
            bSum += sb * rbs
            rOutSum += sr
            gOutSum += sg
            bOutSum += sb
        }

        for (i in 1..radius) {
            val px = pixels[yOffset + min(i, w - 1)]
            stack[i + radius] = px
            val cr = (px ushr 16) and 0xff
            val cg = (px ushr 8) and 0xff
            val cb = px and 0xff
            rbs = radius + 1 - i
            rSum += cr * rbs
            gSum += cg * rbs
            bSum += cb * rbs
            rInSum += cr
            gInSum += cg
            bInSum += cb
        }

        stackPointer = radius

        for (x in 0 until w) {
            r[yOffset + x] = rSum.coerceIn(0, maxSum) / divSumSq
            g[yOffset + x] = gSum.coerceIn(0, maxSum) / divSumSq
            b[yOffset + x] = bSum.coerceIn(0, maxSum) / divSumSq

            rSum -= rOutSum
            gSum -= gOutSum
            bSum -= bOutSum

            stackStart = stackPointer - radius + div
            val si = stackStart % div

            val outPx = stack[si]
            rOutSum -= (outPx ushr 16) and 0xff
            gOutSum -= (outPx ushr 8) and 0xff
            bOutSum -= outPx and 0xff

            if (y == 0) {
                vMin[x] = min(x + radius + 1, w - 1)
            }
            p = pixels[yOffset + vMin[x]]
            stack[si] = p

            val pr = (p ushr 16) and 0xff
            val pg = (p ushr 8) and 0xff
            val pb = p and 0xff

            rInSum += pr
            gInSum += pg
            bInSum += pb

            rSum += rInSum
            gSum += gInSum
            bSum += bInSum

            stackPointer = (stackPointer + 1) % div

            val stk = stack[stackPointer]
            val str = (stk ushr 16) and 0xff
            val stg = (stk ushr 8) and 0xff
            val stb = stk and 0xff

            rOutSum += str
            gOutSum += stg
            bOutSum += stb

            rInSum -= str
            gInSum -= stg
            bInSum -= stb
        }
    }

    // Vertical pass
    for (x in 0 until w) {
        rSum = 0; gSum = 0; bSum = 0
        rInSum = 0; gInSum = 0; bInSum = 0
        rOutSum = 0; gOutSum = 0; bOutSum = 0

        val sr = r[x]
        val sg = g[x]
        val sb = b[x]

        for (i in 0..radius) {
            stack[i] = (sr shl 16) or (sg shl 8) or sb
            rbs = radius + 1 - i
            rSum += sr * rbs
            gSum += sg * rbs
            bSum += sb * rbs
            rOutSum += sr
            gOutSum += sg
            bOutSum += sb
        }

        for (i in 1..radius) {
            val idx = x + min(i, h - 1) * w
            val cr = r[idx]
            val cg = g[idx]
            val cb = b[idx]
            stack[i + radius] = (cr shl 16) or (cg shl 8) or cb
            rbs = radius + 1 - i
            rSum += cr * rbs
            gSum += cg * rbs
            bSum += cb * rbs
            rInSum += cr
            gInSum += cg
            bInSum += cb
        }

        stackPointer = radius

        for (y in 0 until h) {
            val outR = rSum.coerceIn(0, maxSum) / divSumSq
            val outG = gSum.coerceIn(0, maxSum) / divSumSq
            val outB = bSum.coerceIn(0, maxSum) / divSumSq
            pixels[y * w + x] = (0xff shl 24) or (outR shl 16) or (outG shl 8) or outB

            rSum -= rOutSum
            gSum -= gOutSum
            bSum -= bOutSum

            stackStart = stackPointer - radius + div
            val si = stackStart % div
            val outPx = stack[si]
            rOutSum -= (outPx ushr 16) and 0xff
            gOutSum -= (outPx ushr 8) and 0xff
            bOutSum -= outPx and 0xff

            if (x == 0) {
                vMin[y] = min(y + radius + 1, h - 1) * w
            }
            val idx = x + vMin[y]
            val pr = r[idx]
            val pg = g[idx]
            val pb = b[idx]
            stack[si] = (pr shl 16) or (pg shl 8) or pb

            rInSum += pr
            gInSum += pg
            bInSum += pb

            rSum += rInSum
            gSum += gInSum
            bSum += bInSum

            stackPointer = (stackPointer + 1) % div

            val stk = stack[stackPointer]
            val str = (stk ushr 16) and 0xff
            val stg = (stk ushr 8) and 0xff
            val stb = stk and 0xff

            rOutSum += str
            gOutSum += stg
            bOutSum += stb

            rInSum -= str
            gInSum -= stg
            bInSum -= stb
        }
    }
}
