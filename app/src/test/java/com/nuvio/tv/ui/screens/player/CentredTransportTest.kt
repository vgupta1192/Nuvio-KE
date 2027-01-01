package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.theme.NuvioLayout
import com.nuvio.tv.ui.theme.NuvioMarquee
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 173 D1: the Centred row keeps Play on the screen centre whatever buttons the title has. */
class CentredTransportTest {

    // The 960 dp canvas at 1x, from the real tokens.
    private val osd = NuvioMarquee.tokens.osd
    private val width = 960
    private val icon = osd.iconButtonSize.value.toInt()
    private val play = osd.playPauseSize.value.toInt()
    private val gap = osd.rowGap.value.toInt()
    private val safe = NuvioLayout.tokens.tvSafeHorizontal.value.toInt()
    private fun group(buttons: Int) = buttons * icon + (buttons - 1) * gap

    @Test
    fun `play sits on the centre with three or two buttons before it`() {
        // The right group's width never enters the placement: 3 or 4 after Play changes nothing.
        val centre = (width - play) / 2
        assertEquals(centre, centredTransportX(width, group(3), play, gap).play)
        assertEquals(centre, centredTransportX(width, group(2), play, gap).play)
    }

    @Test
    fun `groups sit a gap either side of play`() {
        val x = centredTransportX(width, group(3), play, gap)
        assertEquals(x.play - gap - group(3), x.left)
        assertEquals(x.play + play + gap, x.right)
    }

    @Test
    fun `the widest groups stay clear of the Previous and Next edge buttons`() {
        // Series: Subtitles, Audio, -10 | Play | +10, Episodes, Sources, More.
        val x = centredTransportX(width, group(3), play, gap)
        assertTrue(x.right + group(4) < width - safe - icon)
        assertTrue(x.left > safe + icon)
    }
}
