package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.data.ChannelMeta
import com.nuvio.tv.livetv.data.IptvMetadata
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 220 D10: what the profile editor offers and counts is what the profile's Live TV then shows. */
class LiveChannelCatalogTest {

    private fun ch(id: String, group: String? = null, tvgId: String? = null, lostAtMs: Long? = null) = Channel(
        key = "s#id:$id", sourceId = "s", name = "$id (720p)", tvgId = tvgId, groups = listOfNotNull(group), streams = emptyList(), lostAtMs = lostAtMs
    )

    private val all = listOf(
        ch("a", "Kids"), ch("b", "News"), ch("c", "Kids", lostAtMs = 5), ch("d", "Kids", tvgId = "Toon.us"), ch("e"), ch("hidden", "Kids")
    )
    private val meta = IptvMetadata(0, mapOf("toon.us" to ChannelMeta(name = "Toon", country = "us", categories = listOf("animation", "kids"))))

    private fun lineup(meta: IptvMetadata?, choice: LiveChannelChoice = LiveChannelChoice(false)) =
        LiveTvModel.lineup(all, listOf("s"), meta, hidden = setOf("s#id:hidden"), limit = LiveChannelLimit.Stored(choice))

    private fun catalog(meta: IptvMetadata?) = LiveChannelCatalog(lineup(meta), metaLoaded = meta != null)

    private fun keys(entries: List<LiveChannelCatalog.Entry>) = entries.map { it.channel.key.substringAfter(":") }

    @Test
    fun `categories list their channels, not lost or hidden ones, with the numbers Live TV shows`() {
        val catalog = catalog(meta)
        assertEquals(setOf("kids", "news", "animation", "other"), catalog.categories)
        assertEquals(listOf("a", "d"), keys(catalog.inCategory("kids")))
        assertEquals(listOf("e"), keys(catalog.inCategory("other")))
        assertEquals("4", catalog.inCategory("animation").single().number)
        assertEquals("Kids", catalog.categoryLabels["kids"])
        assertTrue(catalog.inCategory("gone").isEmpty())
    }

    @Test
    fun `the count is what the limited lineup lists, with and without iptv-org's data`() {
        val choices = listOf(
            LiveChannelChoice(false, setOf("kids")), LiveChannelChoice(true), LiveChannelChoice(true, setOf("kids")),
            LiveChannelChoice(true, setOf("kids", "animation"), setOf("s#id:a", "s#id:b", "s#id:c", "s#id:gone")),
            LiveChannelChoice(true, setOf("other"))
        )
        for (m in listOf(meta, null)) for (choice in choices) {
            assertEquals("$choice", lineup(m, choice).channels.size, catalog(m).count(choice))
        }
    }

    @Test
    fun `without iptv-org's data a channel it could change sits under Other and joins by its own tick only`() {
        val catalog = catalog(null)
        assertEquals(listOf("a"), keys(catalog.inCategory("kids")))
        assertEquals(listOf("d", "e"), keys(catalog.inCategory("other")))
        val (d, e) = catalog.inCategory("other")
        val other = LiveChannelChoice(true, setOf("other"))
        assertFalse(LiveChannelCatalog.admits(other, d))
        assertTrue(LiveChannelCatalog.admits(other, e))
        assertTrue(LiveChannelCatalog.admits(other.copy(channels = setOf("s#id:d")), d))
        // The picks show as picked while the limit is switched off.
        assertFalse(LiveChannelCatalog.admits(LiveChannelChoice(false), e))
    }

    @Test
    fun `single ticks list lost channels, then gone ones by their saved name`() {
        val singles = catalog(meta).singles(
            LiveChannelChoice(
                true, channels = setOf("s#id:zed", "s#uh:0f", "s#id:c", "s#id:b"),
                names = mapOf("s#id:zed" to "Toon Town", "s#id:b" to "an old name")
            )
        )
        assertEquals(listOf("b", "c", "0f", "Toon Town"), singles.map { it.name })
        assertNull(singles.last().entry)
        assertEquals("2", singles.first().entry!!.number)
    }
}
