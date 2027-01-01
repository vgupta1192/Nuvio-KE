package com.nuvio.tv.data.local

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 172 S2: presets write six fields in one edit and read back as picked while those match. */
class SubtitleStylePresetTest {

    private val profile = TestPreferencesDataStore()
    private val settings = playerSettingsOver(profile)

    private fun style() = runBlocking { settings.playerSettings.first().subtitleStyle }

    @Test
    fun `Standard is the defaults`() {
        assertEquals(SubtitleStylePreset.STANDARD, SubtitleStylePreset.matching(SubtitleStyleSettings()))
        assertEquals(SubtitleStylePreset.STANDARD, SubtitleStylePreset.matching(style()))
    }

    @Test
    fun `each preset reads back as picked and keeps font, offset, corners, outline width and HDR`() {
        runBlocking {
            settings.setSubtitleFont("builtin-inter", "Inter")
            settings.setSubtitleVerticalOffset(12)
            settings.setSubtitleBoxCorners(SubtitleBoxCorners.ROUND)
            settings.setSubtitleOutlineWidth(4)
            settings.setSubtitleHdrTextColor(0xFF999999.toInt())
        }
        SubtitleStylePreset.entries.forEach { preset ->
            runBlocking { settings.setSubtitlePreset(preset) }
            val style = style()
            assertEquals(preset, SubtitleStylePreset.matching(style))
            assertEquals(preset.edgeStyle, style.edgeStyle)
            assertEquals("builtin-inter", style.fontId)
            assertEquals(12, style.verticalOffset)
            assertEquals(SubtitleBoxCorners.ROUND, style.boxCorners)
            assertEquals(4, style.outlineWidth)
            assertEquals(0xFF999999.toInt(), style.hdrTextColor)
        }
    }

    @Test
    fun `a changed row leaves no preset picked, outline colour counts only under Outline`() {
        runBlocking { settings.setSubtitlePreset(SubtitleStylePreset.LARGE) }
        runBlocking { settings.setSubtitleSize(160) }
        assertNull(SubtitleStylePreset.matching(style()))

        runBlocking { settings.setSubtitlePreset(SubtitleStylePreset.LARGE) }
        runBlocking { settings.setSubtitleOutlineColor(0xFFFFFFFF.toInt()) }
        assertNull(SubtitleStylePreset.matching(style()))

        runBlocking { settings.setSubtitlePreset(SubtitleStylePreset.HIGH_CONTRAST) }
        runBlocking { settings.setSubtitleOutlineColor(0xFFFFFFFF.toInt()) }
        assertEquals(SubtitleStylePreset.HIGH_CONTRAST, SubtitleStylePreset.matching(style()))
    }
}
