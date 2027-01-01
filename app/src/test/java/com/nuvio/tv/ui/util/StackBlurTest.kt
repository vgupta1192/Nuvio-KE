package com.nuvio.tv.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 181 P107: the stack blur's output on fixed inputs, pinned before the lookup table was
 * replaced by direct division. The hashes come from the pre-change algorithm
 * (`Arrays.hashCode` of the blurred pixels).
 */
class StackBlurTest {

    private fun fixture(w: Int, h: Int) = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        (0xff shl 24) or (((x * 7 + y * 3) and 0xff) shl 16) or
            (((x * x + y * 5) and 0xff) shl 8) or ((x * y * 11 + 13) and 0xff)
    }

    private fun blurredHash(w: Int, h: Int, radius: Int): Int =
        fixture(w, h).also { stackBlur(it, w, h, radius) }.contentHashCode()

    @Test
    fun `blur output matches the table-based algorithm`() {
        assertEquals(777824669, blurredHash(48, 27, 25))
        assertEquals(653306557, blurredHash(64, 36, 6))
        // Radius larger than the image, and a single pixel.
        assertEquals(583251553, blurredHash(5, 3, 4))
        assertEquals(-16777172, blurredHash(1, 1, 1))
    }
}
