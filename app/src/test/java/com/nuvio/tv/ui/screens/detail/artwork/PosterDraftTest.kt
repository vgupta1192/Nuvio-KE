package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.ui.geometry.Size
import com.nuvio.tv.core.artwork.imageBox
import com.nuvio.tv.core.artwork.titleBox
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 212 C11: the maker's steps, at their edges. */
class PosterDraftTest {

    private val portrait = Size(296f, 444f)
    private val landscape = Size(464f, 261f)
    private val wide = Size(1280f, 720f)
    private val backdrop = PosterImage.picture(ArtworkPick.tmdb("/citybackdrop.jpg", null)!!, ArtworkType.BACKDROP)!!
    private val poster = openingPoster(ArtworkType.POSTER, backdrop, PosterTitle.Text)

    /** [step] until it changes nothing, with how many times it did. */
    private fun MadePoster.toTheEnd(step: MadePoster.() -> MadePoster): Pair<MadePoster, Int> {
        var now = this
        repeat(2000) { times ->
            val next = now.step()
            if (next == now) return now to times
            now = next
        }
        error("no end")
    }

    @Test
    fun `it opens centred, with the title low, and at the left of a landscape one`() {
        assertEquals(MadePoster.of(backdrop, 100, 500, 500, PosterTitle.Text, 78, 500, 850, PosterShade.MEDIUM), poster)
        assertEquals(
            MadePoster.of(backdrop, 100, 500, 500, PosterTitle.None, 44, 270, 820, PosterShade.MEDIUM),
            openingPoster(ArtworkType.LANDSCAPE, backdrop, PosterTitle.None)
        )
    }

    @Test
    fun `zoom, size and darkening stop at their limits`() {
        assertEquals(poster, poster.zoomed(-1))
        assertEquals(110, poster.zoomed(1).zoom)
        assertEquals(200, poster.toTheEnd { zoomed(1) }.first.zoom)
        val drawn = Size(1f, 1f)
        assertEquals(92, poster.toTheEnd { resized(1, drawn, portrait) }.first.titleSize)
        assertEquals(PosterShade.OFF, poster.toTheEnd { shaded(-1) }.first.shade)
        assertEquals(PosterShade.STRONG, poster.toTheEnd { shaded(1) }.first.shade)
    }

    @Test
    fun `a size taller than the card allows shrinks from what is drawn, so the first press shows`() {
        val asDrawn = Size(portrait.width * 0.78f, 40f)
        assertEquals(76, poster.resized(-1, asDrawn, portrait).titleSize)
        val capped = Size(portrait.width * 0.40f, 444f)
        assertEquals(38, poster.resized(-1, capped, portrait).titleSize)
        assertEquals(20, poster.resized(-1, Size(3f, 444f), portrait).titleSize)
    }

    @Test
    fun `the picture goes the way the arrow points, 2 percent of the card a press, and always covers it`() {
        val right = poster.imageMoved(1, 0, wide, portrait)
        val before = poster.imageBox(portrait, wide)
        assertEquals(before.left + portrait.width * 0.02f, right.imageBox(portrait, wide).left, 1f)
        val (end, _) = poster.toTheEnd { imageMoved(1, 0, wide, portrait) }
        assertEquals(0f, end.imageBox(portrait, wide).left, 0.01f)
        val (other, _) = poster.toTheEnd { imageMoved(-1, 0, wide, portrait) }
        assertEquals(portrait.width, other.imageBox(portrait, wide).right, 0.01f)
    }

    @Test
    fun `an axis with nothing hidden does not move, until it is zoomed`() {
        assertEquals(poster, poster.imageMoved(0, 1, wide, portrait))
        val fits = openingPoster(ArtworkType.LANDSCAPE, backdrop, PosterTitle.Text)
        assertEquals(fits, fits.imageMoved(1, 1, wide, landscape))
        // The Home card's shape is a hair off 16:9: that is no place to go.
        assertEquals(fits, fits.imageMoved(0, 1, wide, Size(228f, 128f)))
        val zoomed = poster.zoomed(1).imageMoved(0, 1, wide, portrait)
        assertTrue(zoomed.imageY < 500)
    }

    @Test
    fun `the title starts from where it is drawn and stays whole`() {
        val title = Size(portrait.width * 0.78f, 100f)
        // Saved in the corner, drawn as far there as it fits: one press back moves it already.
        val corner = MadePoster.of(backdrop, 100, 500, 500, PosterTitle.Text, 78, 0, 1000, PosterShade.OFF)!!
        val drawn = corner.titleBox(portrait, title)
        val moved = corner.titleMoved(1, 0, title, portrait).titleBox(portrait, title)
        assertEquals(drawn.left + portrait.width * 0.02f, moved.left, 1f)
        assertEquals(drawn.top, moved.top, 0f)
        // Further into the corner nothing is seen to move, so nothing has changed.
        assertEquals(corner, corner.titleMoved(-1, 0, title, portrait))
        assertEquals(corner, corner.titleMoved(0, 1, title, portrait))
        val (end, _) = poster.toTheEnd { titleMoved(0, 1, title, portrait) }
        assertEquals(portrait.height, end.titleBox(portrait, title).bottom, 1f)
        val tooWide = Size(portrait.width * 1.2f, 10f)
        assertEquals(poster, poster.titleMoved(1, 0, tooWide, portrait))
    }

    @Test
    fun `the title stops once in the middle across, and only there`() {
        val title = Size(60f, 30f)
        val left = MadePoster.of(backdrop, 100, 500, 500, PosterTitle.Text, 20, 490, 490, PosterShade.OFF)!!
        val middle = left.titleMoved(1, 0, title, portrait)
        assertTrue(middle.isTitleCentred)
        assertFalse(left.isTitleCentred)
        assertEquals(520, middle.titleMoved(1, 0, title, portrait).titleX)
        assertEquals(480, middle.titleMoved(-1, 0, title, portrait).titleX)
        assertEquals(510, left.titleMoved(0, 1, title, portrait).titleY)
    }

    @Test
    fun `another picture starts whole, the same one keeps its crop, and the title keeps its place`() {
        val cropped = poster.zoomed(5).imageMoved(3, 3, wide, portrait).titleMoved(0, -3, Size(60f, 30f), portrait)
        val same = PosterImage.picture(ArtworkPick.tmdb("/citybackdrop.jpg", "en")!!, ArtworkType.BACKDROP)!!
        assertEquals(cropped, cropped.withImage(same))
        val other = cropped.withImage(PosterImage.colour(2)!!)
        assertEquals(listOf(100, 500, 500), listOf(other.zoom, other.imageX, other.imageY))
        assertEquals(cropped.titleY, other.titleY)
        assertEquals(cropped.titleSize, cropped.withTitle(PosterTitle.None).titleSize)
        // MetaHub's poster and backdrop have one id.
        val hub = ArtworkPick.metaHub("tt1234567")!!
        assertFalse(PosterImage.picture(hub, ArtworkType.POSTER)!!.isSameAs(PosterImage.picture(hub, ArtworkType.BACKDROP)!!))
    }
}
