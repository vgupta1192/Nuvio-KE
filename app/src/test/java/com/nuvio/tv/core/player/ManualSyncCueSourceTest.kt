package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 133 D5: Manual sync reads its timeline lines through AutoSync's parser. */
class ManualSyncCueSourceTest {
    private val assBody = """
        [Script Info]
        ScriptType: v4.00+

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Arial,48,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:12.50,0:00:15.00,Default,,0,0,0,,{\i1}Where are{\i0} we going?
        Dialogue: 0,0:00:03.00,0:00:05.25,Default,,0,0,0,,First line\Nsecond row
        Dialogue: 0,0:01:02.10,0:01:04.00,Default,,0,0,0,,{\an8}
        Dialogue: 0,0:01:05.00,0:01:07.00,Default,,0,0,0,,Home.
    """.trimIndent()

    @Test
    fun assDialogueBecomesTimelineLines() {
        val cues = manualSyncCuesFrom(assBody, "https://subs.example/episode.ass")

        assertEquals(listOf(3_000L, 12_500L, 65_000L), cues.map { it.startTimeMs })
        assertEquals(listOf(5_250L, 15_000L, 67_000L), cues.map { it.endTimeMs })
        assertEquals(listOf("First line\nsecond row", "Where are we going?", "Home."), cues.map { it.text })
    }

    @Test
    fun assWithoutAnExtensionIsFoundByItsEventsSection() {
        val cues = manualSyncCuesFrom(assBody, "https://addon.example/subtitles/download?id=42")

        assertEquals(3, cues.size)
        assertEquals("Where are we going?", cues[1].text)
    }

    @Test
    fun vttStillParses() {
        val vtt = """
            WEBVTT

            NOTE a comment block

            00:00:01.000 --> 00:00:02.500 align:start
            <c.yellow>Hello</c>

            cue-2
            00:01:04.000 --> 00:01:06.000
            Goodbye
        """.trimIndent()

        val cues = manualSyncCuesFrom(vtt, "https://subs.example/movie.vtt?token=1")

        assertEquals(listOf(1_000L, 64_000L), cues.map { it.startTimeMs })
        assertEquals(listOf("Hello", "Goodbye"), cues.map { it.text })
    }

    @Test
    fun mojibakeIsCleanedAsTheOldParserDid() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nIt\u00e2\u20ac\u2122s fine\n"

        val cues = manualSyncCuesFrom(srt, "https://subs.example/movie.srt")

        assertEquals(listOf("It\u2019s fine"), cues.map { it.text })
    }

    @Test
    fun srtStillParses() {
        val srt = """
            1
            00:00:01,000 --> 00:00:02,500
            Hello

            2
            00:00:04,000 --> 00:00:06,000
            <i>Goodbye</i>
        """.trimIndent()

        val cues = manualSyncCuesFrom(srt, "https://subs.example/movie.srt")

        assertEquals(listOf(1_000L, 4_000L), cues.map { it.startTimeMs })
        assertEquals(listOf("Hello", "Goodbye"), cues.map { it.text })
    }
}
