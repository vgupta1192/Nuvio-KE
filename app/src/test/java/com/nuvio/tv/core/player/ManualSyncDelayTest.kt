package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 133: the delay Manual sync applies (and the timeline's chip shows), protecting the D4 reaction allowance and
 * the direction (a line shown after the voice needs a negative delay, earlier; one shown before, a positive one);
 * and the D3 resume rule on close.
 */
class ManualSyncDelayTest {

    @Test
    fun lineShownAfterTheVoiceMovesEarlierByTheGapPlusTheAllowance() {
        // Paused at 1:02:13.000; the heard line starts at 1:02:15.400 in the file (2.4 s late).
        assertEquals(-2_700, manualSyncDelayMs(captureMs = 3_733_000L, cueStartTimeMs = 3_735_400L))
    }

    @Test
    fun lineShownBeforeTheVoiceMovesLater() {
        assertEquals(3_100, manualSyncDelayMs(captureMs = 3_733_000L, cueStartTimeMs = 3_729_600L))
    }

    @Test
    fun aLineStartingAtTheCaptureLandsTheAllowanceBeforeIt() {
        assertEquals(-300, manualSyncDelayMs(captureMs = 90_000L, cueStartTimeMs = 90_000L))
    }

    @Test
    fun closingResumesOnlyWhatTheToolPaused() {
        assertTrue(manualSyncResumesOnClose(resumeOnClose = true, playIntent = false))
        // Played inside the tool: already playing, nothing to resume.
        assertFalse(manualSyncResumesOnClose(resumeOnClose = true, playIntent = true))
        // Paused before entry: stays paused, even if the tool's own Play/Pause was never used.
        assertFalse(manualSyncResumesOnClose(resumeOnClose = false, playIntent = false))
        assertFalse(manualSyncResumesOnClose(resumeOnClose = false, playIntent = true))
    }

    @Test
    fun theDelayStaysInsideTheSliderRange() {
        assertEquals(SUBTITLE_DELAY_MAX_MS, manualSyncDelayMs(captureMs = 600_000L, cueStartTimeMs = 0L))
        assertEquals(SUBTITLE_DELAY_MIN_MS, manualSyncDelayMs(captureMs = 0L, cueStartTimeMs = 600_000L))
    }
}
