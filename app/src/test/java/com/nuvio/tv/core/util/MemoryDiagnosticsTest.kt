package com.nuvio.tv.core.util

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryDiagnosticsTest {

    private val gate = MemoryDiagnostics.SnapshotGate(intervalMs = 2_000L)

    @Test
    fun `first snapshot of a reason passes, a repeat inside the interval does not`() {
        assertTrue(gate.tryPass("scrape_end", nowMs = 10_000L))
        assertFalse(gate.tryPass("scrape_end", nowMs = 11_999L))
        assertTrue(gate.tryPass("scrape_end", nowMs = 12_000L))
    }

    @Test
    fun `a blocked repeat does not push the window forward`() {
        assertTrue(gate.tryPass("trim_UI_HIDDEN", nowMs = 0L))
        assertFalse(gate.tryPass("trim_UI_HIDDEN", nowMs = 1_000L))
        assertFalse(gate.tryPass("trim_UI_HIDDEN", nowMs = 1_900L))
        // Measured from the last pass (0), not the last blocked call (1 900).
        assertTrue(gate.tryPass("trim_UI_HIDDEN", nowMs = 2_000L))
        assertFalse(gate.tryPass("trim_UI_HIDDEN", nowMs = 3_999L))
    }

    @Test
    fun `reasons are throttled independently so scrape end and play start both log`() {
        assertTrue(gate.tryPass("scrape_end", nowMs = 5_000L))
        assertTrue(gate.tryPass("play_start", nowMs = 5_400L))
        assertFalse(gate.tryPass("play_start", nowMs = 6_000L))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `trim levels map to their names`() {
        assertEquals("UI_HIDDEN", MemoryDiagnostics.trimName(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals("RUNNING_LOW", MemoryDiagnostics.trimName(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertEquals("COMPLETE", MemoryDiagnostics.trimName(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        assertEquals("OTHER", MemoryDiagnostics.trimName(7))
    }
}
