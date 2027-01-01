package com.nuvio.tv.data.mapper

import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.dto.SubtitleItemDto
import com.nuvio.tv.data.remote.dto.SubtitleResponseDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the subtitles-resource mapping (L8-26/52/10): the same untrusted-url rule as
 * stream.subtitles (http(s) only), sanitized headers, the `language` fallback, and a cap.
 */
class AddonSubtitlesMapperTest {

    @Test
    fun `keeps only http and https urls`() {
        val mapped = listOf(
            SubtitleItemDto(id = "a", url = "https://subs.example/a.srt", lang = "eng"),
            SubtitleItemDto(id = "b", url = "file:///sdcard/b.srt", lang = "eng"),
            SubtitleItemDto(id = "c", url = "content://evil/c.srt", lang = "eng"),
            SubtitleItemDto(id = "d", url = "data:text/plain,x", lang = "eng"),
            SubtitleItemDto(id = "e", url = null, lang = "eng")
        ).toAddonSubtitles(addonName = "OpenSubtitles", addonLogo = null)

        assertEquals(listOf("a"), mapped.map { it.id })
        assertEquals("OpenSubtitles", mapped.single().addonName)
    }

    // Spec 162 S10 (A8 N3-16): the Stremio subtitle label is kept as one-line display text.
    @Test
    fun `label is kept one line and blank labels drop`() {
        val mapped = listOf(
            SubtitleItemDto(id = "a", url = "https://subs.example/a.srt", lang = "eng", label = JsonPrimitive("  SDH\n· Netflix ")),
            SubtitleItemDto(id = "b", url = "https://subs.example/b.srt", lang = "eng", label = JsonPrimitive("   ")),
            SubtitleItemDto(id = "c", url = "https://subs.example/c.srt", lang = "eng")
        ).toAddonSubtitles(addonName = "Addon", addonLogo = null)

        assertEquals(listOf("SDH · Netflix", null, null), mapped.map { it.label })
    }

    @Test
    fun `a non-string label is dropped alone and never fails the response`() {
        val body = NetworkModule.provideWireJson().decodeFromString(
            SubtitleResponseDto.serializer(),
            """{"subtitles":[
              {"id":"a","url":"https://subs.example/a.srt","lang":"eng","label":5},
              {"id":"b","url":"https://subs.example/b.srt","lang":"eng","label":{"x":1}},
              {"id":"c","url":"https://subs.example/c.srt","lang":"eng","label":["x"]},
              {"id":"d","url":"https://subs.example/d.srt","lang":"eng","label":"Forced"}
            ]}"""
        )

        val mapped = body.subtitles.toAddonSubtitles(addonName = "Addon", addonLogo = null)

        assertEquals(listOf("a", "b", "c", "d"), mapped.map { it.id })
        assertEquals(listOf(null, null, null, "Forced"), mapped.map { it.label })
    }

    @Test
    fun `language is the fallback when lang is blank`() {
        val mapped = listOf(
            SubtitleItemDto(id = "a", url = "https://subs.example/a.srt", lang = " ", language = "fre"),
            SubtitleItemDto(id = "b", url = "https://subs.example/b.srt", lang = "eng", language = "fre"),
            SubtitleItemDto(id = "c", url = "https://subs.example/c.srt")
        ).toAddonSubtitles(addonName = "Addon", addonLogo = null)

        assertEquals(listOf("fre", "eng", "und"), mapped.map { it.lang })
    }

    @Test
    fun `headers are sanitized`() {
        val subtitle = listOf(
            SubtitleItemDto(
                id = "a",
                url = "https://subs.example/a.srt",
                lang = "eng",
                headers = mapOf("User-Agent" to "ua", "X-Bad" to "line\r\nbreak", "Range" to "bytes=0-")
            )
        ).toAddonSubtitles(addonName = "Addon", addonLogo = null).single()

        assertEquals(mapOf("User-Agent" to "ua"), subtitle.headers)
        assertNull(
            listOf(SubtitleItemDto(id = "b", url = "https://subs.example/b.srt", headers = emptyMap()))
                .toAddonSubtitles("Addon", null).single().headers
        )
    }

    @Test
    fun `null list maps to empty and entries are capped`() {
        assertTrue((null as List<SubtitleItemDto>?).toAddonSubtitles("Addon", null).isEmpty())

        val many = (0 until 600).map { SubtitleItemDto(id = "$it", url = "https://subs.example/$it.srt") }
        assertEquals(500, many.toAddonSubtitles("Addon", null).size)
    }
}
