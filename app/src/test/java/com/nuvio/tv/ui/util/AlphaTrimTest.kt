package com.nuvio.tv.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlphaTrimTest {

    private fun argb(alpha: Int, r: Int = 255, g: Int = 255, b: Int = 255): Int =
        ((alpha and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun `opaque block inside transparent frame returns exact box`() {
        val width = 10
        val height = 8
        val pixels = IntArray(width * height)
        for (y in 2 until 6) {
            for (x in 3 until 8) {
                pixels[y * width + x] = argb(255)
            }
        }

        assertEquals(
            AlphaBounds(left = 3, top = 2, right = 8, bottom = 6),
            alphaBounds(pixels, width, height)
        )
    }

    @Test
    fun `fully transparent array returns null`() {
        val pixels = IntArray(6 * 4) { argb(0) }

        assertNull(alphaBounds(pixels, 6, 4))
    }

    @Test
    fun `faint shadow pixels are ignored while visible pixels are kept`() {
        val width = 8
        val height = 6
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = argb(30)
            }
        }
        for (y in 2..3) {
            for (x in 3..5) {
                pixels[y * width + x] = argb(200)
            }
        }

        assertEquals(
            AlphaBounds(left = 3, top = 2, right = 6, bottom = 4),
            alphaBounds(pixels, width, height)
        )
    }

    @Test
    fun `single opaque pixel returns 1x1 box`() {
        val width = 5
        val height = 5
        val pixels = IntArray(width * height)
        pixels[3 * width + 2] = argb(255)

        val bounds = alphaBounds(pixels, width, height)
        assertEquals(AlphaBounds(left = 2, top = 3, right = 3, bottom = 4), bounds)
        assertEquals(1, bounds?.width)
        assertEquals(1, bounds?.height)
    }

    @Test
    fun `threshold boundary is inclusive`() {
        val width = 4
        val height = 1
        val pixels = intArrayOf(argb(0), argb(63), argb(64), argb(0))

        assertEquals(
            AlphaBounds(left = 2, top = 0, right = 3, bottom = 1),
            alphaBounds(pixels, width, height)
        )
    }

    @Test
    fun `invalid dimensions or undersized array return null`() {
        assertNull(alphaBounds(IntArray(0), 0, 0))
        assertNull(alphaBounds(IntArray(4) { argb(255) }, 3, 2))
    }
}
