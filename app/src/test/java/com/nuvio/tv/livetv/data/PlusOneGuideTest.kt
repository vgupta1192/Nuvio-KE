package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.model.LiveStream
import com.nuvio.tv.livetv.parse.EpgChannel
import com.nuvio.tv.livetv.parse.EpgSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 161 L3: "+1" channels find their main channel's guide and read it an hour later. */
class PlusOneGuideTest {

    private val hour = GuideShift.PLUS_ONE_MS

    private fun ch(name: String, tvgId: String? = null, altNames: List<String> = emptyList(), country: String? = "uk") =
        Channel(
            key = "k", sourceId = "s", name = name, tvgId = tvgId, country = country, altNames = altNames,
            streams = listOf(LiveStream("https://example.org/k.m3u8"))
        )

    private fun snapshot(vararg chans: Pair<String, List<String>>) = EpgSnapshot(
        channels = chans.associate { (id, names) -> id to EpgChannel(id, names, null) },
        programmes = emptyMap(),
        windowStartMs = 0,
        windowEndMs = 1,
        complete = true
    )

    @Test
    fun `a +1 name, alt name, tvg-id stem or Plus1 feed marks a +1 channel`() {
        for (name in listOf("Dave +1", "E4+1", "Channel 4 +1 HD", "Dave +1 (backup)", "UK: ITV2 + 1", "Dave (+1)")) {
            assertTrue(name, ChannelIdentity.isPlusOne(ch(name)))
        }
        // A brand '+' is passed over and a later real +1 still counts.
        assertTrue(ChannelIdentity.isPlusOne(ch("Canal+ +1")))
        assertTrue(ChannelIdentity.isPlusOne(ch("Dave", altNames = listOf("Dave+1"))))
        assertTrue(ChannelIdentity.isPlusOne(ch("Dave", tvgId = "Dave+1.uk")))
        assertTrue(ChannelIdentity.isPlusOne(ch("Dave", tvgId = "Dave.+1.uk@SD")))
        assertTrue(ChannelIdentity.isPlusOne(ch("Dave", tvgId = "Dave.uk@Plus1")))
    }

    @Test
    fun `numbers, spelled plus and words after the +1 are not +1 channels`() {
        for (name in listOf(
            "1+1", "1+1 International", "2+2", "Dave +10", "Dave +1.5", "Canal Plus 1", "Dave", "+1", "Canal+ 1 Sport",
            "Canal+ 1", "ESPN+ 1 HD"
        )) {
            assertFalse(name, ChannelIdentity.isPlusOne(ch(name)))
        }
        assertFalse(ChannelIdentity.isPlusOne(ch("Dave", tvgId = "Dave.uk@SD")))
    }

    @Test
    fun `base forms drop the +1`() {
        assertEquals("dave", ChannelIdentity.normalizeName(ChannelIdentity.withoutPlusOne("Dave +1 HD")))
        assertNull(ChannelIdentity.withoutPlusOne("Dave HD"))
        assertEquals("dave.uk", ChannelIdentity.plusOneBaseTvgId("Dave+1.uk"))
        assertEquals("dave.uk", ChannelIdentity.plusOneBaseTvgId("Dave.+1.uk@SD"))
        assertNull(ChannelIdentity.plusOneBaseTvgId("Dave.uk"))
        assertNull(ChannelIdentity.plusOneBaseTvgId("Dave+1"))
    }

    @Test
    fun `a +1 channel matches its own guide first, else its main channel's`() {
        val main = EpgSource("g", "uk", snapshot("Dave.uk" to listOf("Dave")))
        val both = EpgSource("g", "uk", snapshot("Dave.uk" to listOf("Dave"), "DavePlus1.uk" to listOf("Dave +1")))
        fun match(c: Channel, s: EpgSource) = EpgMatcher.match(listOf(c), listOf(s), emptyMap())["k"]

        assertEquals(EpgRef("g", "Dave.uk"), match(ch("Dave +1"), main))
        assertEquals(EpgRef("g", "Dave.uk"), match(ch("Dave", tvgId = "Dave+1.uk", country = null), main))
        assertEquals(EpgRef("g", "DavePlus1.uk"), match(ch("Dave +1"), both))
        // Own tvg-id key before the base one, whatever the guide order.
        val mainFirst = EpgSource("a", null, snapshot("Dave.uk" to listOf("Dave")))
        val ownLater = EpgSource("b", null, snapshot("Dave+1.uk" to listOf("Dave +1")))
        // Own name before base name, whatever the guide order (both guides of the channel's country).
        val mainNamed = EpgSource("a", "uk", snapshot("A1" to listOf("Dave")))
        val ownNamed = EpgSource("b", "uk", snapshot("B1" to listOf("Dave +1")))
        assertEquals(EpgRef("b", "B1"), EpgMatcher.match(listOf(ch("Dave +1")), listOf(mainNamed, ownNamed), emptyMap())["k"])
        val tvg = ch("Dave", tvgId = "Dave+1.uk", country = null)
        assertEquals(EpgRef("b", "Dave+1.uk"), EpgMatcher.match(listOf(tvg), listOf(mainFirst, ownLater), emptyMap())["k"])
        // Names stay country-gated: no country, no name match, main or own.
        assertNull(match(ch("Dave +1", country = null), main))
        // Not a +1 channel: no base fallback.
        assertNull(match(ch("1+1"), EpgSource("g", "uk", snapshot("1.uk" to listOf("1")))))
    }

    @Test
    fun `a +1 channel reads a main guide an hour later and its own guide as it is`() {
        val guide = snapshot("Dave.uk" to listOf("Dave"), "Dave.+1.uk" to listOf("Dave +1"), "DavePlus1.uk" to emptyList())
        val plusOne = ch("Dave +1").copy(guideShiftMs = 2 * hour)
        assertEquals(3 * hour, GuideShift.forGuide(plusOne, guide, "Dave.uk"))
        assertEquals(2 * hour, GuideShift.forGuide(plusOne, guide, "Dave.+1.uk"))
        assertEquals(2 * hour, GuideShift.forGuide(plusOne, guide, "DavePlus1.uk"))
        assertEquals(3 * hour, GuideShift.forGuide(plusOne, guide, "missing"))
        assertEquals(0L, GuideShift.forGuide(ch("Dave"), guide, "Dave.uk"))
        // The playlist's own non-zero tvg-shift already gave the hour; an explicit 0 is boilerplate.
        val shifted = ch("Dave +1").copy(attrs = mapOf("tvg-shift" to "1"), guideShiftMs = hour)
        assertEquals(hour, GuideShift.forGuide(shifted, guide, "Dave.uk"))
        val back = ch("Dave +1").copy(attrs = mapOf("tvg-shift" to "-2"), guideShiftMs = -2 * hour)
        assertEquals(-2 * hour, GuideShift.forGuide(back, guide, "Dave.uk"))
        val zero = ch("Dave +1").copy(attrs = mapOf("tvg-shift" to "0"))
        assertEquals(hour, GuideShift.forGuide(zero, guide, "Dave.uk"))
    }

    @Test
    fun `a +1 channel's guide parse looks an hour further back`() {
        assertEquals(hour, GuideShift.lookBackOf(ch("Dave +1"), 0L))
        assertEquals(3 * hour, GuideShift.lookBackOf(ch("Dave +1"), 2 * hour))
        assertEquals(2 * hour, GuideShift.lookBackOf(ch("Dave"), 2 * hour))
        assertEquals(hour, GuideShift.lookBackOf(ch("Dave +1").copy(attrs = mapOf("tvg-shift" to "1")), 0L))
    }
}
