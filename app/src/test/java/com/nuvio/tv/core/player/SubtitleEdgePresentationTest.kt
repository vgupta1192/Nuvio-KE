package com.nuvio.tv.core.player

import android.graphics.Bitmap
import android.graphics.Color
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.ui.CaptionStyleCompat
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStyleSettings
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleEdgePresentationTest {

    private val yellow = 0xFFFFD700.toInt()
    private val cyan = 0xFF00E5FF.toInt()
    private val box = 0x80000000.toInt()

    @Test
    fun exoEdgeTypeAndColourPerStyle() {
        val base = SubtitleStyleSettings(outlineColor = cyan)
        val none = exoSubtitleLook(base.copy(edgeStyle = SubtitleEdgeStyle.NONE), ownSsaStyle = false)
        val outline = exoSubtitleLook(base.copy(edgeStyle = SubtitleEdgeStyle.OUTLINE), ownSsaStyle = false)
        val shadow = exoSubtitleLook(base.copy(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW), ownSsaStyle = false)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_NONE, none.edgeType)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_OUTLINE, outline.edgeType)
        assertEquals(cyan, outline.edgeColor)
        assertEquals(CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, shadow.edgeType)
        assertEquals(SUBTITLE_SHADOW_COLOR, shadow.edgeColor)
    }

    @Test
    fun plainTrackUsesTheUserLook() {
        val look = exoSubtitleLook(
            SubtitleStyleSettings(textColor = yellow, backgroundColor = box, size = 150),
            ownSsaStyle = false
        )
        assertEquals(yellow, look.foregroundColor)
        assertEquals(box, look.backgroundColor)
        assertEquals(36f, look.fixedTextSizeSp!!, 0f)
    }

    @Test
    fun ssaWithoutLibassKeepsFileSizesAndColoursButUserEdge() {
        val style = SubtitleStyleSettings(
            textColor = yellow,
            backgroundColor = box,
            edgeStyle = SubtitleEdgeStyle.OUTLINE,
            outlineColor = cyan
        )
        val look = exoSubtitleLook(style, ownSsaStyle = true)
        assertNull(look.fixedTextSizeSp)
        assertEquals(Color.WHITE, look.foregroundColor)
        assertEquals(Color.TRANSPARENT, look.backgroundColor)
        // Deviation from upstream (EDGE_TYPE_NONE): Media3's Cue carries no edge, so the user's stays.
        assertEquals(CaptionStyleCompat.EDGE_TYPE_OUTLINE, look.edgeType)
        assertEquals(cyan, look.edgeColor)
    }

    // Spec 162 S10 (A8 Y3-20): under Drop shadow the box is the caption window, so it casts no shadow.
    @Test
    fun exoDropShadowDrawsTheBoxAsTheWindow() {
        val shadow = exoSubtitleLook(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW, backgroundColor = box),
            ownSsaStyle = false
        )
        assertEquals(Color.TRANSPARENT, shadow.backgroundColor)
        assertEquals(box, shadow.windowColor)
        assertEquals(SUBTITLE_SHADOW_COLOR, shadow.edgeColor)

        val noBox = exoSubtitleLook(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW), ownSsaStyle = false)
        assertEquals(Color.TRANSPARENT, noBox.windowColor)

        val outline = exoSubtitleLook(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE, backgroundColor = box),
            ownSsaStyle = false
        )
        assertEquals(box, outline.backgroundColor)
        assertEquals(Color.TRANSPARENT, outline.windowColor)

        val ownSsa = exoSubtitleLook(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW, backgroundColor = box),
            ownSsaStyle = true
        )
        assertEquals(Color.TRANSPARENT, ownSsa.backgroundColor)
        assertEquals(Color.TRANSPARENT, ownSsa.windowColor)
    }

    // Arshad, Spec 162 M1 Q1 (e4b6f696): mpv keeps the shadow and leaves the box out (not upstream's box-wins).
    @Test
    fun mpvShadowIgnoresOutlineAndBox() {
        val edges = mpvSubtitleEdges(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW, backgroundColor = box, outlineWidth = 5)
        )
        assertEquals(0.0, edges.outlineSize, 0.0)
        assertEquals(1.5, edges.shadowOffset, 0.0)
        assertEquals("outline-and-shadow", edges.borderStyle)
        assertEquals(SUBTITLE_SHADOW_COLOR, edges.backColor)
    }

    @Test
    fun mpvOutlineAndNoneKeepTheExistingMapping() {
        val outline = mpvSubtitleEdges(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE))
        assertEquals(1.0, outline.outlineSize, 0.0)
        assertEquals(0.0, outline.shadowOffset, 0.0)
        assertEquals("outline-and-shadow", outline.borderStyle)
        val noneBoxed = mpvSubtitleEdges(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.NONE, backgroundColor = box, outlineWidth = 4)
        )
        assertEquals(0.0, noneBoxed.outlineSize, 0.0)
        assertEquals(5.0, noneBoxed.shadowOffset, 0.0)
        assertEquals("background-box", noneBoxed.borderStyle)
        assertEquals(box, noneBoxed.backColor)
    }

    // Spec 172 S4 (D6): level x 0.5 on mpv, so the default 2 is the old fixed 1.0; out-of-range stored values clamp.
    @Test
    fun mpvOutlineSizeFollowsTheWidthLevel() {
        fun size(level: Int) = mpvSubtitleEdges(
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE, outlineWidth = level)
        ).outlineSize
        assertEquals(0.5, size(1), 0.0)
        assertEquals(2.5, size(5), 0.0)
        assertEquals(2.5, size(9), 0.0)
        assertEquals(0.5, size(0), 0.0)
    }

    @Test
    fun exoOutlineLevelOnlyUnderOutline() {
        assertEquals(4, SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE, outlineWidth = 4).exoOutlineWidthLevel())
        assertEquals(2, SubtitleStyleSettings().exoOutlineWidthLevel())
        assertNull(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.NONE, outlineWidth = 4).exoOutlineWidthLevel())
        assertNull(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW).exoOutlineWidthLevel())
    }

    // Spec 199 S1 (12/F37): the box hugs the text only matters where it is the caption window.
    @Test
    fun cueStyleHugsTheBoxOnlyWhenItIsTheWindow() {
        assertEquals(
            ExoCueStyle(outlineLevel = null, hugBox = true),
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW, backgroundColor = box).exoCueStyle(null)
        )
        assertTrue(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.DROP_SHADOW).exoCueStyle(null).isNeutral)
        assertEquals(
            ExoCueStyle(outlineLevel = 2, hugBox = false),
            SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.OUTLINE, backgroundColor = box).exoCueStyle(null)
        )
        assertTrue(SubtitleStyleSettings(edgeStyle = SubtitleEdgeStyle.NONE, backgroundColor = box).exoCueStyle(null).isNeutral)
    }

    // Media3's WebvttCueParser gives every cue size 1.0, which SubtitlePainter turns into a full-width window.
    @Test
    fun sizedTextCueLosesItsSizeSoTheWindowHugsTheText() {
        val webVtt = Cue.Builder().setText("Hello, Bingo!").setSize(1f).setPosition(0.5f).build()
        val hugged = webVtt.withBoxHuggingText()
        assertEquals(Cue.DIMEN_UNSET, hugged.size, 0f)
        assertEquals(0.5f, hugged.position, 0f)
        assertEquals("Hello, Bingo!", hugged.text.toString())

        val srt = Cue.Builder().setText("Hello").build()
        assertSame(srt, srt.withBoxHuggingText())
        val empty = Cue.Builder().setText("").setSize(1f).build()
        assertSame(empty, empty.withBoxHuggingText())
        val ownWindow = Cue.Builder().setText("CEA-708").setSize(1f).setWindowColor(Color.BLUE).build()
        assertSame(ownWindow, ownWindow.withBoxHuggingText())
        val pgs = Cue.Builder().setBitmap(mockk<Bitmap>()).setSize(0.4f).build()
        assertSame(pgs, pgs.withBoxHuggingText())
    }

    @Test
    fun textOutputHugsUnderTheWindowBoxAndPassesANeutralGroupAsItIs() {
        val received = mutableListOf<CueGroup>()
        val sink = object : TextOutput {
            override fun onCues(cueGroup: CueGroup) { received += cueGroup }
        }
        var style = ExoCueStyle(outlineLevel = null, hugBox = true)
        val output = ExoCueStyleTextOutput(sink) { style }
        val group = CueGroup(listOf(Cue.Builder().setText("Hi").setSize(1f).build()), 7L)

        output.onCues(group)
        assertEquals(Cue.DIMEN_UNSET, received.last().cues.single().size, 0f)
        assertEquals(7L, received.last().presentationTimeUs)

        style = ExoCueStyle(outlineLevel = null, hugBox = false)
        output.onCues(group)
        assertSame(group, received.last())
    }

    // TextRenderer still calls the deprecated list overload too; it must style the same way.
    @Suppress("DEPRECATION")
    @Test
    fun listOverloadHugsAndPassesANeutralListAsItIs() {
        val received = mutableListOf<List<Cue>>()
        val sink = object : TextOutput {
            override fun onCues(cueGroup: CueGroup) = Unit

            @Deprecated("Uses the deprecated Media3 callback for text outputs.")
            override fun onCues(cues: List<Cue>) { received += cues }
        }
        var style = ExoCueStyle(outlineLevel = null, hugBox = true)
        val output = ExoCueStyleTextOutput(sink) { style }
        val cues = listOf(Cue.Builder().setText("Hi").setSize(1f).build())

        output.onCues(cues)
        assertEquals(Cue.DIMEN_UNSET, received.last().single().size, 0f)

        style = ExoCueStyle(outlineLevel = null, hugBox = false)
        output.onCues(cues)
        assertSame(cues, received.last())
    }
}
