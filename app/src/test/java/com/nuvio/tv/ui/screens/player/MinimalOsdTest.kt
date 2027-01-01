package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.theme.NuvioMarquee
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 173 S2: Minimal's geometry against the approved sandbox (v2/v3, 960 x 540 dp). */
class MinimalOsdTest {

    private val osd = NuvioMarquee.tokens.osd
    private val height = 540
    private fun dp(value: androidx.compose.ui.unit.Dp) = value.value.toInt()

    // The times line: textStyles.osdTime, 14/20.
    private val timesLine = 20
    private val barTop = height - dp(osd.minimalBottomInset) - timesLine - dp(osd.barToTimes) - dp(osd.seekTouchHeight)
    private val rowTop = barTop - dp(osd.minimalRowToBar) - dp(osd.iconButtonSize)

    @Test
    fun barAndRowSitWhereTheMockupDrawsThem() {
        assertEquals(462, barTop)
        assertEquals(400, rowTop)
    }

    @Test
    fun liftsClearTheTitleLineAndRow() {
        // D9: the skip pill's top at y 320.
        assertEquals(320, height - dp(osd.minimalSkipBottomControls) - dp(osd.pillHeight))
        // D10: the post-play card's bottom at y 384, 16 dp clear of the row.
        assertEquals(384, height - dp(osd.minimalPostPlayBottomControls))
        assertEquals(16, rowTop - (height - dp(osd.minimalPostPlayBottomControls)))
        // D11: the preview keeps Centred's offset from the bar, moved down with it.
        val centredBarTop = height - dp(osd.bottomInset) - dp(osd.playPauseSize) - dp(osd.timesToRow) -
            timesLine - dp(osd.barToTimes) - dp(osd.seekTouchHeight)
        assertEquals(
            dp(osd.previewBottomControls) - (barTop - centredBarTop),
            dp(osd.minimalPreviewBottomControls)
        )
    }
}
