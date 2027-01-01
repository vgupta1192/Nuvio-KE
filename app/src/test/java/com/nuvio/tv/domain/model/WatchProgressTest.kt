package com.nuvio.tv.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchProgressTest {

    @Test
    fun `canResume returns true for sub-2 percent position (0m53s of 1h48m32s)`() {
        val wp = watchProgress(
            position = 53_000L,
            duration = 6_512_000L
        )
        assertFalse(wp.isInProgress())
        assertTrue(wp.canResume())
    }

    @Test
    fun `canResume returns true for positive position with zero duration`() {
        val wp = watchProgress(
            position = 53_000L,
            duration = 0L
        )
        assertTrue(wp.canResume())
    }

    @Test
    fun `canResume returns true for sub-2 percent explicit progressPercent with zero position`() {
        val wp = watchProgress(
            position = 0L,
            duration = 0L,
            progressPercent = 0.8f
        )
        assertTrue(wp.canResume())
    }

    @Test
    fun `canResume returns true when progress is at or above 2 percent threshold`() {
        val atThreshold = watchProgress(
            position = 2_000L,
            duration = 100_000L
        )
        val midWatch = watchProgress(
            position = 50_000L,
            duration = 100_000L
        )
        assertTrue(atThreshold.canResume())
        assertTrue(midWatch.canResume())
    }

    @Test
    fun `canResume returns false when position is zero and no percent is set`() {
        val wp = watchProgress(
            position = 0L,
            duration = 6_512_000L
        )
        assertFalse(wp.canResume())
    }

    @Test
    fun `canResume returns false when position is zero and progressPercent is zero`() {
        val wp = watchProgress(
            position = 0L,
            duration = 6_512_000L,
            progressPercent = 0f
        )
        assertFalse(wp.canResume())
    }

    @Test
    fun `canResume returns false when completed`() {
        val completedLocal = watchProgress(
            position = 90_000L,
            duration = 100_000L
        )
        val completedSimkl = watchProgress(
            position = 80_000L,
            duration = 100_000L,
            source = WatchProgress.SOURCE_SIMKL_PLAYBACK
        )
        assertFalse(completedLocal.canResume())
        assertFalse(completedSimkl.canResume())
    }

    @Test
    fun `resolveResumePosition returns position when duration and position are both valid`() {
        val wp = watchProgress(
            position = 60000,
            duration = 180000
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        assertEquals(60000, result)
    }

    @Test
    fun `resolveResumePosition starts from the beginning when the position is past the end`() {
        val wp = watchProgress(
            position = 300000,
            duration = 180000
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        assertEquals(0, result)
    }

    @Test
    fun `resolveResumePosition falls through to the percent when the position is past the end`() {
        val wp = watchProgress(
            position = 300000,
            duration = 180000,
            progressPercent = 25f
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        assertEquals(50000, result)
    }

    @Test
    fun `resolveResumePosition returns position when duration is zero`() {
        // Regression test for #2580: resume-after-pause bug
        // When saved duration is 0 but position is valid, position must be honored.
        val wp = watchProgress(
            position = 60000,
            duration = 0
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        assertEquals(60000, result)
    }

    @Test
    fun `resolveResumePosition returns position when duration is zero and progressPercent is set`() {
        // Regression test for #2580: exact bug scenario
        // When exiting while paused, getEffectiveDuration returns 0,
        // saveWatchProgressInternal sets fallbackPercent = 5f.
        // Position must take priority over progressPercent.
        val wp = watchProgress(
            position = 60000,
            duration = 0,
            progressPercent = 5f
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        // Should use position (60000), not 5% of 200000 (= 10000)
        assertEquals(60000, result)
    }

    @Test
    fun `resolveResumePosition uses progressPercent when position is zero`() {
        val wp = watchProgress(
            position = 0,
            duration = 0,
            progressPercent = 50f
        )
        val result = wp.resolveResumePosition(actualDuration = 200000)
        assertEquals(100000, result) // 50% of 200000
    }

    @Test
    fun `resolveResumePosition returns position when actualDuration is zero`() {
        val wp = watchProgress(
            position = 60000,
            duration = 0
        )
        val result = wp.resolveResumePosition(actualDuration = 0)
        assertEquals(60000, result)
    }

    @Test
    fun `resolveResumePosition returns zero when everything is zero`() {
        val wp = watchProgress(
            position = 0,
            duration = 0
        )
        val result = wp.resolveResumePosition(actualDuration = 0)
        assertEquals(0, result)
    }

    private fun watchProgress(
        position: Long,
        duration: Long,
        progressPercent: Float? = null,
        source: String = WatchProgress.SOURCE_LOCAL
    ): WatchProgress {
        return WatchProgress(
            contentId = "tt1234567",
            contentType = "movie",
            name = "Test",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "tt1234567",
            season = null,
            episode = null,
            episodeTitle = null,
            position = position,
            duration = duration,
            lastWatched = 1000L,
            progressPercent = progressPercent,
            source = source
        )
    }
}
