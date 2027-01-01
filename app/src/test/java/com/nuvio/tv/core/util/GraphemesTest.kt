package com.nuvio.tv.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GraphemesTest {
    @Test
    fun `returns whole emoji without splitting surrogate pair`() {
        assertEquals("🎬", "🎬 Movie".firstGraphemeOrNull())
    }

    @Test
    fun `returns whole flag regional indicator sequence`() {
        assertEquals("🇯🇵", "🇯🇵 Japan".firstGraphemeOrNull())
    }

    @Test
    fun `keeps combining mark attached to its base letter`() {
        assertEquals("e\u0301", "e\u0301cole".firstGraphemeOrNull())
    }

    @Test
    fun `returns null for blank input and trims leading whitespace`() {
        assertNull("".firstGraphemeOrNull())
        assertNull("   \t\n ".firstGraphemeOrNull())
        assertEquals("A", "  alice".firstGraphemeOrNull()?.uppercase())
    }
}
