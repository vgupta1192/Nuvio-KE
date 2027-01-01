package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A8 Y2-1 (ysosrs fc879c6da test port): ExoPlayer's audio focus handling stays off. Turned on (as a
 * lifecycle resume once did), focus-driven ducking drops passthrough to PCM after Home-and-back.
 */
class ExoAudioFocusPolicyTest {

    private val folder = File(
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory },
        "java/com/nuvio/tv/core/player"
    )

    @Test
    fun `the player is built with audio focus off and nothing else sets it`() {
        val calls = folder.listFiles { f -> f.extension == "kt" }!!
            .flatMap { file -> Regex("""setAudioAttributes\([^)]*\)""").findAll(file.readText()).map { it.value }.toList() }
        assertEquals(listOf("setAudioAttributes(movieAudioAttributes, false)"), calls)
        assertTrue(File(folder, "PlayerRuntimeControllerInitialization.kt").readText().contains(calls.single()))
    }
}
