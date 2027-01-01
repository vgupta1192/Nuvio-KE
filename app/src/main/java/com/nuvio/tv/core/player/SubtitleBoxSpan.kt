package com.nuvio.tv.core.player

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.LineBackgroundSpan
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStyleSettings

/**
 * A rounded background box (Spec 213). [underOutline]: the Outline edge draws the text twice, outline first, and the
 * box goes under the first.
 */
internal data class RoundedSubtitleBox(val color: Int, val corners: SubtitleBoxCorners, val underOutline: Boolean)

/** The box ExoPlayer draws rounded, or null when Media3 draws it (Sharp) or there is none. */
internal fun SubtitleStyleSettings.exoRoundedBox(): RoundedSubtitleBox? =
    if (boxCorners == SubtitleBoxCorners.SHARP || Color.alpha(backgroundColor) == 0) {
        null
    } else {
        RoundedSubtitleBox(backgroundColor, boxCorners, underOutline = edgeStyle == SubtitleEdgeStyle.OUTLINE)
    }

/**
 * The box one SubtitleView's cues draw now, one per view owner. Every cue's [SubtitleBoxSpan] reads it as it draws, so
 * a new look ([applySubtitleLook]) reaches the line already on screen. Main thread only.
 */
internal class SubtitleBox {
    var rounded: RoundedSubtitleBox? = null
}

/**
 * Spec 213: one rounded box round the whole cue; Media3 has no corner radius. Android hands this span each line's top
 * and bottom before it draws the text, so the box is drawn at the last line, round all of them. The layout's own
 * width is no guide: Media3 1.8.0 `SubtitlePainter` pads it, counts the line break in and gives a sized (WebVTT) cue
 * its full size. Which pass gets the box
 * follows the painter too: run `SubtitleBoxSpanTest` on a Media3 bump.
 */
internal class SubtitleBoxSpan(
    private val box: SubtitleBox,
    private val textAlignment: Layout.Alignment?
) : LineBackgroundSpan {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val visible = Rect()
    private val bounds = RectF()
    private var midCue = false
    private var firstLineTop = 0
    private var firstLineHeight = 0
    private var textLeft = 0f
    private var textRight = 0f

    override fun drawBackground(
        canvas: Canvas,
        paint: Paint,
        left: Int,
        right: Int,
        top: Int,
        baseline: Int,
        bottom: Int,
        text: CharSequence,
        start: Int,
        end: Int,
        lineNumber: Int
    ) {
        val rounded = box.rounded ?: return
        if (rounded.underOutline != (paint.style == Paint.Style.FILL_AND_STROKE)) return
        // The first line drawn: line 0, or a later one when the top is off the screen.
        if (lineNumber == 0 || !midCue) {
            firstLineTop = top
            firstLineHeight = bottom - top
            textLeft = right.toFloat()
            textRight = left.toFloat()
        }
        // As Android aligns a line: without the spaces it ends in, unless it is the layout's last.
        var visibleEnd = end
        if (end < text.length || text.endsWith('\n')) {
            while (visibleEnd > start && text[visibleEnd - 1].isWhitespace()) visibleEnd--
        }
        val lineWidth = Layout.getDesiredWidth(text, start, visibleEnd, paint as TextPaint)
        val lineLeft = left + (right - left - lineWidth) * leftShare(text, start)
        textLeft = minOf(textLeft, lineLeft)
        textRight = maxOf(textRight, lineLeft + lineWidth)
        midCue = end < text.length
        if (midCue) return

        val em = paint.textSize
        val padding = em * if (rounded.corners == SubtitleBoxCorners.ROUND) ROUND_PADDING_EM else SLIGHT_PADDING_EM
        val radius = if (rounded.corners == SubtitleBoxCorners.ROUND) firstLineHeight / 2f else em * SLIGHT_RADIUS_EM
        bounds.set(textLeft - padding, firstLineTop.toFloat(), textRight + padding, bottom.toFloat())
        // A line as wide as the screen keeps its corners on it.
        if (canvas.getClipBounds(visible)) {
            bounds.left = maxOf(bounds.left, visible.left.toFloat())
            bounds.right = minOf(bounds.right, visible.right.toFloat())
        }
        this.paint.color = rounded.color
        canvas.drawRoundRect(bounds, radius, radius, this.paint)
    }

    /** How much of the line's spare width is on its left: half when centred, else none or all, by its paragraph's direction. */
    private fun leftShare(text: CharSequence, lineStart: Int): Float {
        if (textAlignment != Layout.Alignment.ALIGN_NORMAL && textAlignment != Layout.Alignment.ALIGN_OPPOSITE) return 0.5f
        val paragraphStart = text.lastIndexOf('\n', lineStart - 1) + 1
        val paragraphEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        val rtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, paragraphStart, paragraphEnd - paragraphStart)
        return if (rtl == (textAlignment == Layout.Alignment.ALIGN_NORMAL)) 1f else 0f
    }

    private companion object {
        // The approved mockup (Spec 213 M1), as shares of the text size.
        const val SLIGHT_RADIUS_EM = 0.25f
        const val SLIGHT_PADDING_EM = 0.35f
        const val ROUND_PADDING_EM = 0.55f
    }
}
