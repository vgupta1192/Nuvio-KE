package com.nuvio.tv.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Spec 181 P107: pins the 4x downscale size and scaled radius arithmetic (including bounds) and
 * ensures the cache key changed from the pre-downscale algorithm.
 */
class BlurTransformationTest {

    @Test
    fun `downscales standard dimensions and radius by 4x`() {
        assertEquals(BlurPlan(width = 480, height = 270, radius = 6), blurPlan(1920, 1080, 25))
        assertEquals(BlurPlan(width = 40, height = 60, radius = 4), blurPlan(160, 240, 16))
        assertEquals(BlurPlan(width = 100, height = 56, radius = 6), blurPlan(400, 225, 25))
    }

    @Test
    fun `clamps configured radius to 1 to 250 before scaling and keeps scaled radius at least 1`() {
        assertEquals(1, blurPlan(100, 100, -10).radius)
        assertEquals(1, blurPlan(100, 100, 0).radius)
        assertEquals(1, blurPlan(100, 100, 1).radius)
        assertEquals(1, blurPlan(100, 100, 3).radius)
        assertEquals(1, blurPlan(100, 100, 4).radius)
        assertEquals(62, blurPlan(100, 100, 250).radius)
        // Above 250 must clamp to 250 before dividing by 4.
        assertEquals(62, blurPlan(100, 100, 500).radius)
    }

    @Test
    fun `clamps tiny dimensions to at least 1x1`() {
        assertEquals(BlurPlan(width = 1, height = 1, radius = 6), blurPlan(1, 1, 25))
        assertEquals(BlurPlan(width = 1, height = 1, radius = 1), blurPlan(3, 2, 1))
        assertEquals(BlurPlan(width = 1, height = 1, radius = 6), blurPlan(4, 3, 25))
        assertEquals(BlurPlan(width = 25, height = 1, radius = 6), blurPlan(100, 2, 25))
        assertEquals(BlurPlan(width = 1, height = 1, radius = 6), blurPlan(0, 0, 25))
    }

    @Test
    fun `cacheKey invalidates pre-downscale entries and distinguishes radii`() {
        assertNotEquals("stack_blur_25", BlurTransformation(25).cacheKey)
        assertNotEquals(BlurTransformation(16).cacheKey, BlurTransformation(25).cacheKey)
    }
}
