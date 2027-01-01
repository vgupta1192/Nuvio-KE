package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.SubtitleSyncCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 133 S2a: the Manual sync timeline's pure decisions: which line starts focused, which 20 s the lane shows,
 * and what the chip says OK will do (sign = direction).
 */
class ManualSyncTimelineTest {

    private fun cue(startMs: Long) = SubtitleSyncCue(startTimeMs = startMs, endTimeMs = startMs + 2_000L, text = "x")

    private val cues = listOf(cue(10_000L), cue(20_000L), cue(30_000L))

    @Test
    fun focusStartsOnTheLineWhoseStartIsNearestTheAnchor() {
        assertEquals(1, manualSyncNearestCueIndex(cues, 22_000L))
        assertEquals(2, manualSyncNearestCueIndex(cues, 26_000L))
        // Exact hit, before the first and after the last.
        assertEquals(1, manualSyncNearestCueIndex(cues, 20_000L))
        assertEquals(0, manualSyncNearestCueIndex(cues, 0L))
        assertEquals(2, manualSyncNearestCueIndex(cues, 99_000L))
        // A tie keeps the earlier line (as the list did).
        assertEquals(0, manualSyncNearestCueIndex(cues, 15_000L))
        assertEquals(-1, manualSyncNearestCueIndex(emptyList(), 15_000L))
    }

    @Test
    fun windowIsNowPlusMinusTenSecondsWhileTheFocusedLineIsInView() {
        assertEquals(90_000L, manualSyncWindowStartMs(nowMs = 100_000L, focusStartMs = 102_400L))
        assertEquals(90_000L, manualSyncWindowStartMs(nowMs = 100_000L, focusStartMs = null))
    }

    @Test
    fun windowScrollsToKeepAFocusedLineOutsideItInView() {
        // 30 s before now: the window starts 1 s before the line.
        assertEquals(69_000L, manualSyncWindowStartMs(nowMs = 100_000L, focusStartMs = 70_000L))
        // 30 s after now: the line sits 1 s inside the right edge.
        assertEquals(111_000L, manualSyncWindowStartMs(nowMs = 100_000L, focusStartMs = 130_000L))
    }

    @Test
    fun chipShiftIsTheDelayChangeOkMakes() {
        // Stage 3: paused at 1:02:13, the heard line starts at 1:02:15.4 with no delay: 2.7 s earlier.
        assertEquals(-2_700, manualSyncShiftMs(nowMs = 3_733_000L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = 0))
        // Stage 4: a line 3.4 s before now: 3.1 s later.
        assertEquals(3_100, manualSyncShiftMs(nowMs = 3_733_000L, cueStartTimeMs = 3_729_600L, subtitleDelayMs = 0))
        // Stage 5: after OK the same line is lined up (no further change).
        assertEquals(0, manualSyncShiftMs(nowMs = 3_733_000L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = -2_700))
    }

    @Test
    fun linedUpMeansTheLineStartsTheAllowanceBeforeNow() {
        assertTrue(manualSyncLinedUp(nowMs = 3_733_000L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = -2_700))
        assertTrue(manualSyncLinedUp(nowMs = 3_733_040L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = -2_700))
        assertFalse(manualSyncLinedUp(nowMs = 3_733_000L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = 0))
    }

    @Test
    fun atTheDelayClampTheShiftIsZeroButTheLineIsNotLinedUp() {
        // Delay already +60 s and the line needs 90 s more: OK can change nothing, and the chip must not say lined up.
        val now = 200_000L
        val start = 50_000L
        assertEquals(0, manualSyncShiftMs(nowMs = now, cueStartTimeMs = start, subtitleDelayMs = 60_000))
        assertFalse(manualSyncLinedUp(nowMs = now, cueStartTimeMs = start, subtitleDelayMs = 60_000))
    }

    @Test
    fun offsetSignGivesTheDirectionEvenAtTheClamp() {
        // Late line: positive (OK moves subtitles earlier); early line: negative (later).
        assertTrue(manualSyncOffsetMs(nowMs = 3_733_000L, cueStartTimeMs = 3_735_400L, subtitleDelayMs = 0) > 0)
        assertTrue(manualSyncOffsetMs(nowMs = 3_733_000L, cueStartTimeMs = 3_729_600L, subtitleDelayMs = 0) < 0)
        // Delay already -60 s and the line still 30 s late: shift clamps to 0, the offset still says earlier.
        assertEquals(0, manualSyncShiftMs(nowMs = 100_000L, cueStartTimeMs = 189_700L, subtitleDelayMs = -60_000))
        assertEquals(30_000L, manualSyncOffsetMs(nowMs = 100_000L, cueStartTimeMs = 189_700L, subtitleDelayMs = -60_000))
    }

    @Test
    fun barsAreDrawnOnlyWhereTheyMeetTheLane() {
        assertEquals(10f..60f, manualSyncVisibleSpan(10f, 60f, 800f))
        // An hour-long line (an ASS sign) across the window: only the lane's width, so its text constraint is bounded.
        assertEquals(0f..800f, manualSyncVisibleSpan(-290_000f, 290_000f, 800f))
        assertEquals(700f..800f, manualSyncVisibleSpan(700f, 950f, 800f))
        assertNull(manualSyncVisibleSpan(-50f, -10f, 800f))
        assertNull(manualSyncVisibleSpan(800f, 900f, 800f))
    }
}
