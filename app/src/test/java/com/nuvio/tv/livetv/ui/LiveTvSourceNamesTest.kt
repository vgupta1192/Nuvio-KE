package com.nuvio.tv.livetv.ui

import com.nuvio.tv.core.util.RealUiStrings
import com.nuvio.tv.livetv.source.ChannelPack
import com.nuvio.tv.livetv.source.LiveSourceManager
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 192 T1c.3: preset source names show in the app language; English stays the stored name. */
class LiveTvSourceNamesTest {

    private fun <T> inLocale(locale: Locale, block: () -> T): T {
        val saved = Locale.getDefault()
        Locale.setDefault(locale)
        return try {
            block()
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun `in English every preset shows its stored name`() = inLocale(Locale.ENGLISH) {
        val presets = listOf(
            LiveSourceManager.PRESET_ID to LiveSourceManager.PRESET_NAME,
            ChannelPack.SOURCE_ID to ChannelPack.NAME
        ) + LiveSourceManager.PRESET_COUNTRY_GUIDES.values.map { it.id to it.name }
        presets.forEach { (id, name) -> assertEquals(id, name, shownSourceName(id, name, RealUiStrings)) }
    }

    @Test
    fun `a country preset guide name is its one-word provider and its English country`() = inLocale(Locale.ENGLISH) {
        LiveSourceManager.PRESET_COUNTRY_GUIDES.values.forEach { guide ->
            val provider = guide.name.substringBefore(' ')
            assertEquals(guide.id, "$provider ${LiveTvModel.countryName(guide.country!!)}", guide.name)
        }
    }

    @Test
    fun `a country preset guide names its country in the app language`() = inLocale(Locale.GERMAN) {
        val india = LiveSourceManager.INDIA_GUIDES.single()
        assertEquals("free-epg.de Indien", shownSourceName(india.id, india.name, RealUiStrings))
    }

    @Test
    fun `a renamed preset or any other source shows as stored`() {
        assertEquals("My channels", shownSourceName(LiveSourceManager.PRESET_ID, "My channels", RealUiStrings))
        assertEquals("Broadcasters", shownSourceName("src-1", "Broadcasters", RealUiStrings))
    }
}
