package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.local.BuiltInSubtitleFont
import com.nuvio.tv.data.local.UserSubtitleFont
import java.io.File
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 172 S3: the player Font row steps Default, the built-ins, then the user's fonts, each with its mpv family. */
class SubtitleFontStepsTest {

    private fun userFont(id: String, family: String) =
        UserSubtitleFont(id, family, "$family.ttf", 1L, Instant.fromEpochMilliseconds(0), File("$id-$family.ttf"))

    @Test
    fun `Default first, then the built-ins, then the user's fonts in store order`() {
        val steps = subtitleFontSteps(listOf(userFont("font-1", "Comic"), userFont("font-2", "Atkinson")))
        assertEquals(
            listOf(null) + BuiltInSubtitleFont.entries.map { it.id } + listOf("font-1", "font-2"),
            steps.map { it.id }
        )
        assertEquals(SubtitleFontStep(null, null, null), steps.first())
        // DM Sans: its label and its libass family differ, so a swap would show here.
        assertEquals(SubtitleFontStep("builtin-dm-sans", "DM Sans", "DM Sans 9pt"), steps[2])
        assertEquals(SubtitleFontStep("font-2", "Atkinson", "Atkinson"), steps.last())
    }

    @Test
    fun `fonts not read yet leave Default and the built-ins`() {
        assertEquals(1 + BuiltInSubtitleFont.entries.size, subtitleFontSteps(null).size)
    }
}
