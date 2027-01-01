package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 174 S3 (A9 Y5-24): MPV subtitle decoder ids map to format names. */
class SubtitleFormatNameTest {

    @Test
    fun `maps known mpv decoder ids to format names`() {
        assertEquals("ASS", subtitleFormatName("ass"))
        assertEquals("ASS", subtitleFormatName("ssa"))
        assertEquals("PGS", subtitleFormatName("hdmv_pgs_subtitle"))
        assertEquals("PGS", subtitleFormatName("pgssub"))
        assertEquals("VobSub", subtitleFormatName("dvd_subtitle"))
        assertEquals("VobSub", subtitleFormatName("dvdsub"))
        assertEquals("DVB", subtitleFormatName("dvb_subtitle"))
        assertEquals("DVB", subtitleFormatName("dvbsub"))
    }

    @Test
    fun `matches case-insensitively and trims surrounding whitespace`() {
        assertEquals("ASS", subtitleFormatName("ASS"))
        assertEquals("ASS", subtitleFormatName("  Ssa  "))
        assertEquals("PGS", subtitleFormatName("HDMV_PGS_SUBTITLE"))
        assertEquals("VobSub", subtitleFormatName("DvdSub"))
        assertEquals("DVB", subtitleFormatName("DVB_Subtitle"))
    }

    @Test
    fun `returns null for null or blank codec`() {
        assertNull(subtitleFormatName(null))
        assertNull(subtitleFormatName(""))
        assertNull(subtitleFormatName("   \t\n "))
    }

    @Test
    fun `passes unknown codecs through trimmed`() {
        assertEquals("SRT", subtitleFormatName("SRT"))
        assertEquals("subrip", subtitleFormatName("  subrip  "))
        assertEquals("WebVTT", subtitleFormatName("WebVTT"))
    }
}
