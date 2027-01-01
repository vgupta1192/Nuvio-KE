package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 164 S5: whole-millisecond frame durations snap and the one 23.976 bias edge (A8 Y1-9); the track-AFR
 * hold and audio-quiesce decisions (A8 Y1-8). The standard snap bands live in FrameRateUtilsAfrTest.
 */
class AfrSnapTest {

    private val ntscFilm = 24000f / 1001f

    @Test
    fun `whole-ms frame durations snap to the 1000-1001 rate`() {
        assertEquals(ntscFilm, FrameRateUtils.snapToStandardRate(1000f / 42f), 0.0001f) // 23.810
        assertEquals(30000f / 1001f, FrameRateUtils.snapToStandardRate(1000f / 33f), 0.0001f) // 30.303
        assertEquals(60000f / 1001f, FrameRateUtils.snapToStandardRate(1000f / 17f), 0.0001f) // 58.824
    }

    @Test
    fun `rates just outside the whole-ms bands stay as they were`() {
        for (rate in listOf(23.79f, 23.83f, 30.28f, 30.33f, 58.80f, 58.85f)) {
            assertEquals(rate, FrameRateUtils.snapToStandardRate(rate), 0f)
        }
    }

    @Test
    fun `the 23_976 bias ends where the 24 snap starts`() {
        assertTrue(FrameRateUtils.prefers23976(23.976f))
        assertTrue(FrameRateUtils.prefers23976(23.95f))
        assertTrue(FrameRateUtils.prefers23976(23.987f))
        assertFalse(FrameRateUtils.prefers23976(23.99f)) // snaps to 24.000
        assertFalse(FrameRateUtils.prefers23976(24f))
        assertFalse(FrameRateUtils.prefers23976(1000f / 42f))
    }

    @Test
    fun `track AFR holds the start only for a switch ahead or an unreadable display`() {
        assertTrue(trackAfrHolds(true))
        assertFalse(trackAfrHolds(false))
        assertTrue(trackAfrHolds(null))
    }

    @Test
    fun `audio is quiesced only for a switch ahead on a live, untunneled audio track`() {
        assertTrue(trackAfrQuiescesAudio(needsSwitch = true, audioDisabled = false, tunneling = false))
        assertFalse(trackAfrQuiescesAudio(needsSwitch = false, audioDisabled = false, tunneling = false))
        assertFalse(trackAfrQuiescesAudio(needsSwitch = true, audioDisabled = true, tunneling = false))
        assertFalse(trackAfrQuiescesAudio(needsSwitch = true, audioDisabled = false, tunneling = true))
    }
}
