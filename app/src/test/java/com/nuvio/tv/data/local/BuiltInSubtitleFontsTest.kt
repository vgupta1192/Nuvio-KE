package com.nuvio.tv.data.local

import com.nuvio.tv.ui.screens.settings.SubtitleFontChoice
import com.nuvio.tv.ui.screens.settings.subtitleFontChoice
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 172 S1: the built-in fonts' stored family is what libass reads from the shipped files. */
class BuiltInSubtitleFontsTest {

    private val files = mapOf(
        BuiltInSubtitleFont.INTER to "inter_variable.ttf",
        BuiltInSubtitleFont.DM_SANS to "dm_sans_variable.ttf",
        BuiltInSubtitleFont.OPEN_SANS to "opensans_variable.ttf"
    )

    @Test
    fun `each family is the shipped file's name ID 1`() {
        assertEquals(BuiltInSubtitleFont.entries.toSet(), files.keys)
        files.forEach { (font, name) ->
            val family = RandomAccessFile(File("src/main/res/font", name), "r").use { raf ->
                readSubtitleFontFamily(raf.length()) { offset, length ->
                    ByteArray(length).also { raf.seek(offset); raf.readFully(it) }
                }
            }
            assertEquals(font.label, font.family, family)
        }
    }

    @Test
    fun `built-in ids are never store ids and resolve to their choice`() {
        BuiltInSubtitleFont.entries.forEach { font ->
            // fileOf rejects a non-store id before it reads the folder.
            assertNull(UserSubtitleFontStore.fileOf(File("unused"), font.id))
            assertEquals(font, BuiltInSubtitleFont.byId(font.id))
            assertEquals(SubtitleFontChoice.BuiltIn(font), subtitleFontChoice(font.id, null))
            assertEquals(SubtitleFontChoice.BuiltIn(font), subtitleFontChoice(font.id, emptyList()))
        }
        assertNull(BuiltInSubtitleFont.byId(null))
        assertNull(BuiltInSubtitleFont.byId("builtin-roboto"))
    }
}
