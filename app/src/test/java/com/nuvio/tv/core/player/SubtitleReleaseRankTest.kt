package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.screens.player.panelAddonSubtitleOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 161 S1: addon subtitles matching the playing file's release rank first, in auto-pick and the panel. */
class SubtitleReleaseRankTest {

    private val file = "Tears.of.Steel.2012.2160p.UHD.BluRay.REMUX.HDR.HEVC.Atmos-FraMeSToR.mkv"

    private fun sub(id: String, lang: String = "eng", addon: String = "A", release: String? = null, group: String? = null) =
        Subtitle(
            id = id, url = "https://s/$id", lang = lang, addonName = addon, addonLogo = null,
            releaseName = release, releaseGroup = group
        )

    @Test
    fun `auto-pick takes the file-matching subtitle in the target language over an earlier one`() {
        val subs = listOf(
            sub("web", release = "Tears.of.Steel.2012.1080p.WEB-DL-NTb"),
            sub("fr", lang = "fre", release = "Tears.of.Steel.2012.2160p.UHD.BluRay.REMUX.HDR.HEVC.Atmos-FraMeSToR"),
            sub("remux", group = "FraMeSToR")
        )
        assertEquals("remux", pickAddonSubtitleForLanguage(subs, "en", file) { true }?.id)
        assertEquals("fr", pickAddonSubtitleForLanguage(subs, "fr", file) { true }?.id)
        // A blank file name gives no evidence: list order.
        assertEquals("web", pickAddonSubtitleForLanguage(subs, "en", " ") { true }?.id)
    }

    @Test
    fun `auto-pick keeps list order without a match, without a file name, and honours the filter`() {
        val subs = listOf(sub("a", release = "Other.Film.2010"), sub("b"), sub("c", group = "FraMeSToR"))
        assertEquals("a", pickAddonSubtitleForLanguage(subs.take(2), "en", file) { true }?.id)
        assertEquals("a", pickAddonSubtitleForLanguage(subs, "en", null) { true }?.id)
        assertEquals("a", pickAddonSubtitleForLanguage(subs, "en", file) { it.id != "c" }?.id)
        assertNull(pickAddonSubtitleForLanguage(subs, "de", file) { true })
    }

    @Test
    fun `panel puts file matches first, then installed addon order, then list order`() {
        val subs = listOf(
            sub("b1", addon = "B"),
            sub("a1", addon = "A"),
            sub("b2", addon = "B", group = "FraMeSToR"),
            sub("a2", addon = "A")
        )
        val order = panelAddonSubtitleOrder(subs, listOf("A", "B"), file)
        assertEquals(listOf("b2", "a1", "a2", "b1"), order.map { it.first.id })
        assertEquals(listOf(true, false, false, false), order.map { it.second })
        assertEquals(listOf("a1", "a2", "b1", "b2"), panelAddonSubtitleOrder(subs, listOf("A", "B"), null).map { it.first.id })
    }
}
