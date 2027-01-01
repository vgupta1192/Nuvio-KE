package com.nuvio.tv.ui.screens.profile

import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveChannelLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Spec 220 D4, D10, D15: the profile editor's changes to a channel limit. */
class LiveChannelEditingTest {

    private val off = LiveChannelChoice(limited = false)

    @Test
    fun `a pick turns the limit on, taking the last one away leaves it on`() {
        val kids = off.toggleCategory("kids")
        assertEquals(LiveChannelChoice(true, setOf("kids")), kids)
        assertEquals(LiveChannelChoice(true), kids.toggleCategory("kids"))
        val toon = off.toggleChannel("s#id:toon", "Toon Town")
        assertEquals(LiveChannelChoice(true, channels = setOf("s#id:toon"), names = mapOf("s#id:toon" to "Toon Town")), toon)
        assertEquals(LiveChannelChoice(true), toon.toggleChannel("s#id:toon", "Toon Town"))
        assertTrue(LiveChannelChoice(true).nothingPicked)
        assertFalse(toon.nothingPicked)
    }

    @Test
    fun `switching the limit off and on again keeps the picks`() {
        val kids = LiveChannelChoice(true, setOf("kids"), setOf("a"), mapOf("a" to "A"))
        assertEquals(kids.copy(limited = false), kids.toggleLimited())
        assertEquals(kids, kids.toggleLimited().toggleLimited())
    }

    @Test
    fun `an unreadable limit opens limited with nothing chosen`() {
        assertEquals(LiveChannelChoice(true), LiveChannelLimit.Unreadable.openingChoice())
        assertEquals(off, LiveChannelLimit.None.openingChoice())
    }

    @Test
    fun `an editable save always writes, other editors never do`() {
        assertEquals(off, liveChannelEditFor(RatingLimitAccess.EDIT, off))
        assertEquals(null, liveChannelEditFor(RatingLimitAccess.NOTE, off))
        assertEquals(null, liveChannelEditFor(RatingLimitAccess.NONE, off))
    }

    @Test
    fun `the children's categories lead, then A to Z by label, Other last`() {
        val labels = mapOf("sports" to "Sports", "auto" to "Zauto")
        assertEquals(
            listOf("kids", "education", "animation", "family", "movies", "sports", "auto", "other"),
            categoryOrder(listOf("other", "auto", "sports", "family", "movies", "animation", "kids", "education"), Locale.ENGLISH) { labels[it] ?: it }
        )
    }
}
