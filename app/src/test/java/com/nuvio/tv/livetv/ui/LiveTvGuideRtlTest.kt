package com.nuvio.tv.livetv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Guide text pieces that depend on the layout direction (Spec 192 D13, sheet frames 3 and LT2). */
class LiveTvGuideRtlTest {

    @Test
    fun cutStartTitleLeadsWithTheLayoutMarkAndIsolatesTheTitle() {
        assertEquals("\u200E\u2039 \u2068News (2021)\u2069", cutStartTitle("News (2021)", rtl = false))
        assertEquals("\u200F\u2039 \u2068News (2021)\u2069", cutStartTitle("News (2021)", rtl = true))
        assertEquals("\u200F\u2039 \u2068الأخبار\u2069", cutStartTitle("الأخبار", rtl = true))
    }

    @Test
    fun offStripNowMarkerPointsBackToNow() {
        assertEquals("\u25C4 20:14", offStripNowLabel("20:14", rtl = false))
        assertEquals("\u25BA ٢٠:١٤", offStripNowLabel("٢٠:١٤", rtl = true))
    }
}
