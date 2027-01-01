package com.nuvio.tv.ui.screens.calendar

import androidx.compose.runtime.Composable
import com.nuvio.tv.ui.runComposition
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 181 P109: rapid focus moves on the Calendar give one settled art write after the settle,
 * and the screen reading it recomposes once for it, not once per press.
 */
class CalendarArtSettleTest {

    private class Probe {
        var compositions = 0
        var settledArt: String? = null
        lateinit var art: SettledValue<String?>
    }

    @Composable
    private fun Agenda(probe: Probe) {
        probe.compositions++
        probe.art = rememberSettledValue<String?>("entry.jpg", CALENDAR_ART_SETTLE_MS)
        probe.settledArt = probe.art.settled.value
    }

    @Test
    fun `rapid focus moves settle once, on the last card`() {
        val probe = Probe()
        runComposition({ Agenda(probe) }) {
            settle()
            val base = probe.compositions
            for (url in listOf("a.jpg", "b.jpg", "c.jpg", "d.jpg")) {
                probe.art.offer(url)
                settle()
                delay(20)
            }
            assertEquals(base, probe.compositions)
            assertEquals("entry.jpg", probe.settledArt)

            delay(CALENDAR_ART_SETTLE_MS * 3)
            settle()
            assertEquals(base + 1, probe.compositions)
            assertEquals("d.jpg", probe.settledArt)
        }
    }
}
