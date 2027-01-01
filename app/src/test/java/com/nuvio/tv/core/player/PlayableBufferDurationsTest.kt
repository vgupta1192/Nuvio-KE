package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.BufferSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Spec 204 L10-02: stored buffer seconds Media3 rejects are raised where the load control is built. */
class PlayableBufferDurationsTest {

    private fun build(s: BufferSettings) = BitrateAwareLoadControl(
        minBufferMs = s.minBufferMs,
        maxBufferMs = s.maxBufferMs,
        bufferForPlaybackMs = s.bufferForPlaybackMs,
        bufferForPlaybackAfterRebufferMs = s.bufferForPlaybackAfterRebufferMs,
        prioritizeTimeOverSizeThresholds = true,
        backBufferDurationMs = 0,
        retainBackBufferFromKeyframe = false,
        budgetBytes = 1L
    )

    @Test
    fun `a rebuffer threshold over the minimum raises the minimum, and the maximum with it`() {
        val stored = BufferSettings(minBufferMs = 15_000, maxBufferMs = 45_000, bufferForPlaybackAfterRebufferMs = 60_000)
        assertThrows(IllegalArgumentException::class.java) { build(stored) }

        val playable = stored.withPlayableDurations()

        assertEquals(stored.copy(minBufferMs = 60_000, maxBufferMs = 60_000), playable)
        build(playable)
    }

    @Test
    fun `valid settings are unchanged`() {
        assertEquals(BufferSettings(), BufferSettings().withPlayableDurations())
    }

    @Test
    fun `every corner the steppers offer builds`() {
        for (min in listOf(5_000, 15_000, 120_000)) for (max in listOf(min, 120_000)) {
            for (initial in listOf(1_000, 30_000)) for (rebuffer in listOf(1_000, 60_000)) {
                build(
                    BufferSettings(
                        minBufferMs = min,
                        maxBufferMs = max,
                        bufferForPlaybackMs = initial,
                        bufferForPlaybackAfterRebufferMs = rebuffer
                    ).withPlayableDurations()
                )
            }
        }
    }
}
