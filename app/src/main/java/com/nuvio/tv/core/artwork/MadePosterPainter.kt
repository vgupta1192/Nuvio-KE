package com.nuvio.tv.core.artwork

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.ui.theme.InterFamily
import java.text.BreakIterator
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** A colour a poster can be made on: from the upper left to the lower right. */
internal data class PosterColour(val from: Int, val to: Int)

/** By [PosterImage.Colour.index], which is saved: never reordered. Midnight, Ocean, Forest, Plum, Ember, Gold, Slate, Black. */
internal val POSTER_COLOURS: List<PosterColour> = listOf(
    PosterColour(0xFF27407A.toInt(), 0xFF0A1024.toInt()),
    PosterColour(0xFF1C7C8C.toInt(), 0xFF062029.toInt()),
    PosterColour(0xFF3B7A4B.toInt(), 0xFF0A1F14.toInt()),
    PosterColour(0xFF7A3B78.toInt(), 0xFF1D0B22.toInt()),
    PosterColour(0xFFC4552D.toInt(), 0xFF2A0B08.toInt()),
    PosterColour(0xFFB98A2F.toInt(), 0xFF2B1B06.toInt()),
    PosterColour(0xFF5A6672.toInt(), 0xFF14181D.toInt()),
    PosterColour(0xFF0B0B0B.toInt(), 0xFF0B0B0B.toInt())
)

/** The direction [PosterColour]s run in, as CSS counts it: clockwise from straight up. */
private val COLOUR_ANGLE = Math.toRadians(160.0)

/** Under a picture with see-through parts, as under every card's. */
private val BACKING = 0xFF1A1A1A.toInt()

/** The parts of a made poster, loaded. [image] null = its colour; [logo] and [text] both null = no title. */
internal class MadePosterParts(val image: Bitmap?, val logo: Bitmap?, val text: PosterText?) {
    val imageSize: Size? get() = image?.size

    /** How large the title is drawn on a [card]; null = none. */
    fun titleSize(poster: MadePoster, card: Size): Size? =
        logo?.let { poster.logoSize(card, it.size) } ?: text?.fitted(card, poster.titleSize)?.size
}

/** Draws [poster] over [width] x [height]: the one painter of the cards and of the maker's preview (Spec 212 C8). */
internal fun Canvas.drawMadePoster(poster: MadePoster, parts: MadePosterParts, width: Int, height: Int) {
    val card = Size(width.toFloat(), height.toFloat())
    val pictures = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    val image = poster.image
    if (image is PosterImage.Colour) {
        drawPosterColour(image, card)
    } else {
        drawColor(BACKING)
        parts.image?.let { drawBitmap(it, null, poster.imageBox(card, it.size).toRectF(), pictures) }
    }
    val box = poster.titleBox(card, parts.titleSize(poster, card) ?: return)
    shadeRamp(poster.shade, box.center.y / card.height)?.let { drawShade(it, card) }
    if (parts.logo != null) drawBitmap(parts.logo, null, box.toRectF(), pictures) else parts.text?.fitted(card, poster.titleSize)?.draw(this, box)
}

/** Over the whole [card]. */
internal fun Canvas.drawPosterColour(image: PosterImage.Colour, card: Size) {
    val colour = POSTER_COLOURS[image.index]
    // CSS's rule: the ends lie where the corners' perpendiculars meet the line through the middle.
    val x = sin(COLOUR_ANGLE).toFloat()
    val y = -cos(COLOUR_ANGLE).toFloat()
    val half = (abs(card.width * x) + abs(card.height * y)) / 2
    val middle = card.width / 2 to card.height / 2
    drawPaint(
        Paint(Paint.DITHER_FLAG).apply {
            shader = LinearGradient(
                middle.first - x * half, middle.second - y * half, middle.first + x * half, middle.second + y * half,
                colour.from, colour.to, Shader.TileMode.CLAMP
            )
        }
    )
}

private fun Canvas.drawShade(ramp: ShadeRamp, card: Size) {
    val length = ramp.dark - ramp.clear
    drawPaint(
        Paint(Paint.DITHER_FLAG).apply {
            shader = LinearGradient(
                0f, ramp.clear * card.height, 0f, ramp.dark * card.height,
                intArrayOf(0, black(ramp.halfAlpha), black(ramp.darkAlpha)),
                floatArrayOf(0f, (ramp.half - ramp.clear) / length, 1f),
                Shader.TileMode.CLAMP
            )
        }
    )
}

private fun black(alpha: Float): Int = (alpha * 255).toInt() shl 24

private val Bitmap.size: Size get() = Size(width.toFloat(), height.toFloat())

private fun Rect.toRectF(): RectF = RectF(left, top, right, bottom)

/**
 * A title as text: white, in the app's own typeface, on one to four lines. Laid out once at [LAYOUT_TEXT_SIZE] and
 * scaled when drawn, so the breaks and the shape are the same on a card and in the maker.
 */
internal class PosterText private constructor(private val layouts: List<StaticLayout>) {

    class Fitted(private val layout: StaticLayout, val scale: Float) {
        val size: Size get() = Size(layout.width * scale, layout.height * scale)

        fun draw(canvas: Canvas, box: Rect) {
            canvas.save()
            canvas.translate(box.left, box.top)
            canvas.scale(scale, scale)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    /**
     * On as many lines as make the letters largest, the longest line [percent] of the [card]'s width, but never taller
     * than two fifths of the card.
     */
    fun fitted(card: Size, percent: Int): Fitted = layouts
        .map { Fitted(it, minOf(card.width * percent / 100f / it.width, card.height * MAX_HEIGHT / it.height)) }
        .maxBy { it.scale }

    companion object {
        private const val LAYOUT_TEXT_SIZE = 100f
        private const val LETTER_SPACING = -0.02f
        private const val LINE_HEIGHT = 1.06f
        private const val MAX_LINES = 4
        private const val MAX_HEIGHT = 0.4f

        /** The typeface of Compose's text in [InterFamily] at 800: always Inter, so a saved poster never changes with the app's font. */
        fun typeface(context: Context): Typeface =
            createFontFamilyResolver(context).resolve(InterFamily, FontWeight.ExtraBold).value as Typeface

        fun of(text: String, typeface: Typeface): PosterText {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                this.typeface = typeface
                textSize = LAYOUT_TEXT_SIZE
                letterSpacing = LETTER_SPACING
                color = 0xFFFFFFFF.toInt()
            }
            val advances = FloatArray(text.length).also { paint.getTextWidths(text, it) }
            val breaks = BreakIterator.getLineInstance().run {
                setText(text)
                generateSequence(first()) { next().takeIf { it != BreakIterator.DONE } }.toList()
            }
            return PosterText((1..MAX_LINES).mapNotNull { count -> balancedLines(text, breaks, advances, count) }.map { layout(it, paint) })
        }

        private fun layout(lines: List<String>, paint: TextPaint): StaticLayout {
            // One more, so a rounded-down width never breaks a line again.
            val width = ceil(lines.maxOf { Layout.getDesiredWidth(it, paint) }).toInt() + 1
            val text = lines.joinToString("\n")
            val natural = paint.fontMetrics.run { descent - ascent }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                // Added, not multiplied: a script with taller letters keeps its own height.
                .setLineSpacing(LINE_HEIGHT * LAYOUT_TEXT_SIZE - natural, 1f)
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setUseLineSpacingFromFallbacks(true) }
                .build()
        }
    }
}
