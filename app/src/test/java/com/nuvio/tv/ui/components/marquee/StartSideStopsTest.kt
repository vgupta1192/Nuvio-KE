package com.nuvio.tv.ui.components.marquee

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

/** Scrim stops from the start edge: unchanged in LTR, mirrored and re-sorted in RTL (Spec 192 D13). */
class StartSideStopsTest {

    private val stops = listOf(0f to Color.Black, 0.45f to Color.Gray, 1f to Color.Transparent)

    @Test
    fun ltrKeepsTheStops() {
        assertEquals(stops, startSideStops(false, stops).toList())
    }

    @Test
    fun rtlMirrorsAndSorts() {
        val out = startSideStops(true, stops).toList()
        assertEquals(listOf(0f, 0.55f, 1f), out.map { it.first }.map { Math.round(it * 100) / 100f })
        assertEquals(listOf(Color.Transparent, Color.Gray, Color.Black), out.map { it.second })
    }
}
