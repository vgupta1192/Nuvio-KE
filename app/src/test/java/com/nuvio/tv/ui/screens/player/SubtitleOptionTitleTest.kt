package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.TrackInfo
import com.nuvio.tv.domain.model.Subtitle
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 162 S10 (A8 N7-14, N3-16; sandbox spec-162-m1-subtitle-fixes stage 4). */
class SubtitleOptionTitleTest {

    private fun track(name: String, language: String?) = TrackInfo(index = 0, name = name, language = language)

    @Test
    fun `built-in title is its label, else the language name, never the raw code`() {
        assertEquals("Commentary", internalSubtitleTitle(track("Commentary", "pol"), "pl", "Unknown"))
        assertEquals("Polish", internalSubtitleTitle(track("pol", "pol"), "pl", "Unknown"))
        assertEquals("Polish", internalSubtitleTitle(track("", "pol"), "pl", "Unknown"))
        assertEquals("Unknown", internalSubtitleTitle(track("und", "und"), "und", "Unknown"))
        assertEquals("Unknown", internalSubtitleTitle(track("", null), "__unknown__", "Unknown"))
    }

    private fun subtitle(label: String?) = Subtitle(
        id = "1", url = "https://subs.example/1.srt", lang = "eng", addonName = "Torrentio", addonLogo = null,
        label = label
    )

    @Test
    fun `addon title is the Stremio label, else the language name`() {
        assertEquals("SDH · Netflix", addonSubtitleTitle(subtitle("SDH · Netflix"), "Unknown"))
        assertEquals("English", addonSubtitleTitle(subtitle(null), "Unknown"))
        // A label that only repeats the language code adds nothing.
        assertEquals("English", addonSubtitleTitle(subtitle("eng"), "Unknown"))
        // An undetermined language takes the caller's (translated) label.
        assertEquals("Unbekannt", addonSubtitleTitle(subtitle(null).copy(lang = "und"), "Unbekannt"))
    }

    @Test
    fun `an undetermined language reads as one translated word in the flat row`() {
        val label = subtitleLanguageLabel("und", "Unbekannt")
        assertEquals("Unbekannt", label)
        assertEquals("Unbekannt", flatSubtitleTitle(label, "und", addonSubtitleTitle(subtitle(null).copy(lang = "und"), "Unbekannt")))
        val unk = subtitleLanguageLabel("unk", "Unbekannt")
        assertEquals("Unbekannt", flatSubtitleTitle(unk, "unk", internalSubtitleTitle(track("", "unk"), "unk", "Unbekannt")))
    }

    @Test
    fun `flat row title leads with the language and adds only new information`() {
        assertEquals("Polish", flatSubtitleTitle("Polish", "pl", internalSubtitleTitle(track("pol", "pol"), "pl", "Unknown")))
        assertEquals("English SDH · Netflix", flatSubtitleTitle("English", "en", addonSubtitleTitle(subtitle("SDH · Netflix"), "Unknown")))
        assertEquals("English", flatSubtitleTitle("English", "en", addonSubtitleTitle(subtitle("eng"), "Unknown")))
        assertEquals("Unknown", flatSubtitleTitle("Unknown", "__unknown__", "Unknown"))
        assertEquals("English Commentary", flatSubtitleTitle("English", "en", "Commentary"))
    }
}
