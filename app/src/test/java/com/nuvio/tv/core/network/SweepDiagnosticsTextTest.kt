package com.nuvio.tv.core.network

import com.nuvio.tv.R
import com.nuvio.tv.core.player.NuvioExoPlayerPerformanceHelper
import com.nuvio.tv.core.util.RealUiStrings
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 192 T1b.3: diagnostics text moved to resources keeps today's English. */
class SweepDiagnosticsTextTest {

    @Test
    fun `skipped-cell reasons read as before`() {
        assertEquals(
            "chunk outside the supported 1-64 MB range",
            RealUiStrings.get(R.string.stream_test_reject_chunk_range, 1, 64)
        )
        assertEquals(
            "estimated 400 MB over the 325 MB warning limit",
            RealUiStrings.get(R.string.stream_test_reject_warning, 400, 325)
        )
        assertEquals(
            "192 MB concurrent over the 128 MB cap",
            RealUiStrings.get(R.string.stream_test_reject_concurrent, 192, 128)
        )
        assertEquals(
            "cannot be bounded within the 250 MB budget",
            RealUiStrings.get(R.string.stream_test_reject_budget, 250)
        )
    }

    @Test
    fun `the unknown RAM sentinel is shown translated, real labels as they are`() {
        val unknown = RealUiStrings.get(R.string.device_ram_unknown)
        assertEquals("Unknown", NuvioExoPlayerPerformanceHelper.shownRamLabel(NuvioExoPlayerPerformanceHelper.UNKNOWN_RAM_LABEL, unknown))
        assertEquals("Unbekannt", NuvioExoPlayerPerformanceHelper.shownRamLabel(NuvioExoPlayerPerformanceHelper.UNKNOWN_RAM_LABEL, "Unbekannt"))
        assertEquals("8 GB", NuvioExoPlayerPerformanceHelper.shownRamLabel("8 GB", "Unbekannt"))
    }
}
