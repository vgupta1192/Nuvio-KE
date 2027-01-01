package com.nuvio.tv.livetv.source

import com.nuvio.tv.core.util.RealUiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 192 T1c.2: stored reason keys parse back to their reason and show the same English. */
class SourceReasonTest {

    private fun stored(reason: SourceReason) = if ("%s" in reason.key) reason.key("IOException") else reason.key

    @Test
    fun `every key parses back to its reason and argument`() {
        SourceReason.entries.forEach { reason ->
            val arg = if ("%s" in reason.key) "IOException" else null
            assertEquals(reason.name, reason to arg, SourceReason.parse(stored(reason)))
        }
    }

    @Test
    fun `English on screen equals the stored key`() {
        SourceReason.entries.forEach { reason ->
            assertEquals(reason.name, stored(reason), shownSourceReason(stored(reason), RealUiStrings))
        }
    }

    @Test
    fun `the size reason takes its number and the fixed one stays fixed`() {
        assertEquals(SourceReason.LARGER_THAN_MIB to "512", SourceReason.parse("Larger than 512 MiB"))
        assertEquals(SourceReason.LARGER_THAN_EXPECTED to null, SourceReason.parse("Larger than expected"))
    }

    @Test
    fun `other text is not a reason and shows as is`() {
        listOf("HTTP 404", "Network error ()", "Something an older build stored").forEach { text ->
            assertNull(text, SourceReason.parse(text))
            assertEquals(text, shownSourceReason(text, RealUiStrings))
        }
    }

    @Test
    fun `keys are unique`() {
        assertEquals(SourceReason.entries.size, SourceReason.entries.map { it.key }.toSet().size)
    }
}
