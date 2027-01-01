package com.nuvio.tv.core.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Looper
import android.text.Layout
import android.view.View
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStyleSettings
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Spec 213: the rounded subtitle box as Media3's own SubtitleView draws it, pixel by pixel. It relies on how
 * `SubtitlePainter` lays a cue out and in which passes it draws, so this is also the check for a Media3 bump.
 * mdpi: size 100 is a 24 px text.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-mdpi")
class SubtitleBoxSpanTest {

    private val box = SubtitleBox()
    private val view = SubtitleView(RuntimeEnvironment.getApplication())

    @Test
    fun `Sharp draws pixel for pixel as Media3 alone, on every edge`() {
        SubtitleEdgeStyle.entries.forEach { edge ->
            listOf(ONE_LINE, TWO_LINES).forEach { text ->
                val style = style(SubtitleBoxCorners.SHARP, edge)
                val media3Alone = render(style, cue(text), attached = null)
                assertArrayEquals("$edge $text", media3Alone.pixels, render(style, cue(text)).pixels)
            }
        }
    }

    @Test
    fun `one box holds both lines, solid beside the shorter one and cut only at its corners`() {
        listOf(ONE_LINE to TWO_LINES, HEBREW to HEBREW_TWO, ARABIC to ARABIC_TWO).forEach { (one, two) ->
            ROUNDED.forEach { corners ->
                SubtitleEdgeStyle.entries.forEach { edge ->
                    val name = "$corners $edge $two"
                    val drawn = render(style(corners, edge), cue(two))
                    val bounds = drawn.boxBounds
                    val oneLine = render(style(corners, edge), cue(one)).boxBounds
                    // Two lines are a little under twice one: the font's top and bottom room counts once.
                    assertTrue("$name $bounds", bounds.height() in oneLine.height() * 3 / 2..oneLine.height() * 2)
                    // The short second line leaves both of the box's lower sides empty of text.
                    val besideShort = bounds.bottom - oneLine.height() / 2
                    // From past the soft edge of Round's curve.
                    (3 until 40).forEach { x ->
                        assertEquals("$name left $x", BOX, drawn[bounds.left + x, besideShort])
                        assertEquals("$name right $x", BOX, drawn[bounds.right - 1 - x, besideShort])
                    }
                    assertEquals(name, BOX, drawn[bounds.left + 1, bounds.centerY()])
                    cornersOf(bounds).forEach { (x, y) -> assertEquals("$name $x,$y", PICTURE, drawn[x, y]) }
                }
            }
        }
    }

    @Test
    fun `Slight cuts a quarter of the text size, Round half a line`() {
        val slight = render(style(SubtitleBoxCorners.SLIGHT), cue(TWO_LINES))
        assertEquals(6f, slight.cornerRadius(), 0.5f)
        val round = render(style(SubtitleBoxCorners.ROUND), cue(TWO_LINES))
        // The first of the two lines: a one-line box is a few pixels taller, a half of both would be 30.
        assertEquals(15f, round.cornerRadius(), 1.5f)
    }

    @Test
    fun `the box reaches 0,35 or 0,55 of the text size past the text, wherever the text is aligned`() {
        val alignments = listOf(null, Layout.Alignment.ALIGN_CENTER, Layout.Alignment.ALIGN_NORMAL, Layout.Alignment.ALIGN_OPPOSITE)
        val texts = listOf(TWO_LINES, "$ONE_LINE     ", HEBREW, HEBREW_TWO, ARABIC, ARABIC_TWO)
        alignments.flatMap { alignment -> texts.map { alignment to it } }.forEach { (alignment, words) ->
            val cue = Cue.Builder().setText(words).setTextAlignment(alignment).build()
            // Media3's own box ends where the text's advance does; whole pixels round each edge by up to 2.
            val text = render(style(SubtitleBoxCorners.SHARP), cue).boxBounds
            mapOf(SubtitleBoxCorners.SLIGHT to 8.4f, SubtitleBoxCorners.ROUND to 13.2f).forEach { (corners, padding) ->
                val bounds = render(style(corners), cue).boxBounds
                assertEquals("$alignment $corners $words left", padding, (text.left - bounds.left).toFloat(), 2f)
                assertEquals("$alignment $corners $words right", padding, (bounds.right - text.right).toFloat(), 2f)
            }
        }
    }

    @Test
    fun `a see-through box is painted once and casts no shadow`() {
        SubtitleEdgeStyle.entries.forEach { edge ->
            val drawn = render(style(SubtitleBoxCorners.SLIGHT, edge, background = 0x80FF0000.toInt()), cue(ONE_LINE))
            // Half red over the blue picture, once; twice would leave a quarter of the blue.
            val bounds = drawn.boxBounds
            val inside = drawn[bounds.left + 2, bounds.centerY()]
            assertEquals("$edge", 128f, Color.red(inside).toFloat(), 2f)
            assertEquals("$edge", 127f, Color.blue(inside).toFloat(), 2f)
            // A shadow would darken the picture under the box.
            assertEquals("$edge", PICTURE, drawn[bounds.centerX(), bounds.bottom + 1])
        }
    }

    @Test
    fun `the outline is drawn over the box, not under it`() {
        val outlined = render(style(SubtitleBoxCorners.ROUND, SubtitleEdgeStyle.OUTLINE), cue(ONE_LINE))
        val plain = render(style(SubtitleBoxCorners.ROUND, SubtitleEdgeStyle.NONE), cue(ONE_LINE))
        val sharp = render(style(SubtitleBoxCorners.SHARP, SubtitleEdgeStyle.OUTLINE), cue(ONE_LINE))
        assertTrue(sharp.pixels.any { it == OUTLINE })
        assertEquals(sharp.pixels.count { it == OUTLINE }, outlined.pixels.count { it == OUTLINE })
        assertEquals(sharp.pixels.count { it == Color.WHITE }, outlined.pixels.count { it == Color.WHITE })
        assertEquals(0, plain.pixels.count { it == OUTLINE })
    }

    @Test
    fun `a new look reaches the line already on screen`() {
        val line = cue(ONE_LINE)
        val sharp = render(style(SubtitleBoxCorners.SHARP), line)
        val slight = redraw(style(SubtitleBoxCorners.SLIGHT))
        val round = redraw(style(SubtitleBoxCorners.ROUND))
        assertArrayEquals(render(style(SubtitleBoxCorners.SLIGHT), cue(ONE_LINE)).pixels, slight.pixels)
        assertNotEquals(slight.boxBounds, round.boxBounds)
        assertArrayEquals(sharp.pixels, redraw(style(SubtitleBoxCorners.SHARP)).pixels)
    }

    @Test
    fun `an SSA track in its own style gets no box`() {
        val drawn = render(style(SubtitleBoxCorners.ROUND), cue(ONE_LINE), ownSsaStyle = true)
        assertEquals(0, drawn.pixels.count { it == BOX })
    }

    @Test
    fun `no background, no box`() {
        val drawn = render(style(SubtitleBoxCorners.ROUND, background = Color.TRANSPARENT), cue(ONE_LINE))
        assertArrayEquals(render(style(SubtitleBoxCorners.SHARP, background = Color.TRANSPARENT), cue(ONE_LINE)).pixels, drawn.pixels)
    }

    @Test
    fun `a line as wide as the screen keeps its corners on it`() {
        val drawn = render(style(SubtitleBoxCorners.ROUND), cue("Wide subtitle words ".repeat(12).trim()))
        val bounds = drawn.boxBounds
        assertTrue("$bounds", bounds.left <= 40 && bounds.right >= WIDTH - 40)
        cornersOf(bounds).forEach { (x, y) -> assertEquals("$x,$y", PICTURE, drawn[x, y]) }
    }

    @Test
    fun `the box holds all the ink of Hebrew and Arabic, descenders too`() {
        listOf("\u05E9", "\u062D").forEach { assertTrue("no glyph, nothing tested", Paint().hasGlyph(it)) }
        listOf(HEBREW, HEBREW_TWO, ARABIC, ARABIC_TWO).forEach { text ->
            val ink = render(style(SubtitleBoxCorners.SHARP, background = Color.TRANSPARENT), cue(text)).boxBounds
            ROUNDED.forEach { corners ->
                val bounds = render(style(corners), cue(text)).boxBounds
                val solid = render(style(corners), cue(text.replace(Regex("[^\n]"), "\u00A0"))).boxBounds
                assertTrue("$corners $text: ink $ink, box $bounds", bounds.contains(ink))
                // Ink past the box would have stretched its bounds: a box of blanks has the true height.
                assertEquals("$corners $text", solid.top to solid.bottom, bounds.top to bounds.bottom)
            }
        }
    }

    @Test
    fun `the direction marks of the right-to-left repair add nothing to the box`() {
        val repaired = BuiltInRtlCueRepair().fix(cue("?\u05E9\u05DC\u05D5\u05DD, \u05DE\u05D4 \u05E9\u05DC\u05D5\u05DE\u05DA"), trackKey = "track")
        assertTrue(repaired.text!!.length > HEBREW.length)
        ROUNDED.forEach { corners ->
            assertEquals("$corners", render(style(corners), cue(HEBREW)).boxBounds, render(style(corners), repaired).boxBounds)
        }
    }

    @Test
    fun `rounding a sized cue does not wrap it anew`() {
        val sized = Cue.Builder().setText("A long line that needs more than one row at this size").setSize(0.4f).build()
        val sharp = render(style(SubtitleBoxCorners.SHARP), sized).boxBounds
        ROUNDED.forEach { corners ->
            val bounds = render(style(corners), sized).boxBounds
            assertEquals("$corners", sharp.top to sharp.bottom, bounds.top to bounds.bottom)
        }
    }

    @Test
    fun `lines at opposite edges are both in the box`() {
        val mixed = Cue.Builder().setText("$ONE_LINE\n$HEBREW").setSize(1f).setTextAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        val ink = render(style(SubtitleBoxCorners.SHARP, background = Color.TRANSPARENT), mixed).boxBounds
        assertTrue("$ink", ink.width() > WIDTH * 3 / 4)
        val drawn = render(style(SubtitleBoxCorners.SLIGHT), mixed)
        assertTrue(drawn.boxBounds.contains(ink))
        assertEquals(BOX, drawn[WIDTH / 2, drawn.boxBounds.centerY() - 10])
    }

    @Test
    fun `a WebVTT cue's box hugs its text, and an empty last line adds no box`() {
        val plain = render(style(SubtitleBoxCorners.SLIGHT), cue(ONE_LINE)).boxBounds
        val webVtt = Cue.Builder().setText(ONE_LINE).setSize(1f).build()
        val sized = render(style(SubtitleBoxCorners.SLIGHT), webVtt).boxBounds
        assertEquals(plain.left.toFloat(), sized.left.toFloat(), 1f)
        assertEquals(plain.right.toFloat(), sized.right.toFloat(), 1f)
        val emptyLast = render(style(SubtitleBoxCorners.SLIGHT), cue("$ONE_LINE\n")).boxBounds
        assertEquals(plain.width(), emptyLast.width())
        assertEquals(plain.height().toFloat(), emptyLast.height().toFloat(), 2f)
    }

    @Test
    fun `two cues at once each get their own box`() {
        val top = Cue.Builder().setText(TWO_LINES).setLine(0.1f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).build()
        val both = render(style(SubtitleBoxCorners.SLIGHT), top, cue(ONE_LINE))
        val alone = render(style(SubtitleBoxCorners.SLIGHT), top).pixels.count { it == BOX } +
            render(style(SubtitleBoxCorners.SLIGHT), cue(ONE_LINE)).pixels.count { it == BOX }
        assertEquals(alone, both.pixels.count { it == BOX })
    }

    private fun style(
        corners: SubtitleBoxCorners,
        edge: SubtitleEdgeStyle = SubtitleEdgeStyle.NONE,
        background: Int = BOX
    ) = SubtitleStyleSettings(backgroundColor = background, edgeStyle = edge, outlineColor = OUTLINE, boxCorners = corners)

    private fun cue(text: String): Cue = Cue.Builder().setText(text).build()

    /** The cues styled as both player routes do; [attached] null leaves the box span out. */
    private fun render(
        style: SubtitleStyleSettings,
        vararg cues: Cue,
        ownSsaStyle: Boolean = false,
        attached: SubtitleBox? = box
    ): Drawn {
        view.setCues(cues.map { it.withExoCueStyle(style.exoCueStyle(attached)) })
        return redraw(style, ownSsaStyle)
    }

    private fun redraw(style: SubtitleStyleSettings, ownSsaStyle: Boolean = false): Drawn {
        view.applySubtitleLook(style, ownSsaStyle, box)
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, WIDTH, HEIGHT)
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(PICTURE)
        view.draw(Canvas(bitmap))
        val pixels = IntArray(WIDTH * HEIGHT)
        bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
        bitmap.recycle()
        return Drawn(pixels)
    }

    private fun cornersOf(bounds: Rect) = listOf(
        bounds.left to bounds.top,
        bounds.right - 1 to bounds.top,
        bounds.left to bounds.bottom - 1,
        bounds.right - 1 to bounds.bottom - 1
    )

    private class Drawn(val pixels: IntArray) {
        operator fun get(x: Int, y: Int): Int = pixels[y * WIDTH + x]

        /** Round every pixel that is no longer the picture. */
        val boxBounds: Rect by lazy {
            val found = Rect(WIDTH, HEIGHT, 0, 0)
            for (i in pixels.indices) {
                if (pixels[i] == PICTURE) continue
                val x = i % WIDTH
                val y = i / WIDTH
                found.set(minOf(found.left, x), minOf(found.top, y), maxOf(found.right, x + 1), maxOf(found.bottom, y + 1))
            }
            found
        }

        /** From the area the upper left corner lacks, (1 - pi/4) r^2. White text is as red as the box. */
        fun cornerRadius(): Float {
            val bounds = boxBounds
            val half = bounds.height() / 2
            val lacking = (bounds.left until bounds.left + half).sumOf { x ->
                val straight = Color.red(this[x, bounds.top + half])
                (bounds.top until bounds.top + half).sumOf { y -> (straight - Color.red(this[x, y])).coerceAtLeast(0) }
            }
            return sqrt(lacking / 255f / 0.2146f)
        }
    }

    private companion object {
        const val WIDTH = 960
        const val HEIGHT = 540
        const val PICTURE = Color.BLUE
        const val BOX = Color.RED
        const val OUTLINE = Color.GREEN
        const val ONE_LINE = "Hello there, Bingo!"
        const val TWO_LINES = "Hello there, my dear Bingo!\nHi"

        // Final kaf and ha', ya', 'ayn: letters that go below the line.
        const val HEBREW = "\u05E9\u05DC\u05D5\u05DD, \u05DE\u05D4 \u05E9\u05DC\u05D5\u05DE\u05DA?"
        const val HEBREW_TWO = "$HEBREW\n\u05DA"
        const val ARABIC = "\u0645\u0631\u062D\u0628\u0627 \u064A\u0627 \u0635\u062F\u064A\u0642\u064A \u0641\u064A \u0627\u0644\u0634\u0627\u0631\u0639"
        const val ARABIC_TWO = "$ARABIC\n\u062D\u064A"
        val ROUNDED = listOf(SubtitleBoxCorners.SLIGHT, SubtitleBoxCorners.ROUND)
    }
}
