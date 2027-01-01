package com.nuvio.tv.ui.screens.player

import android.view.KeyEvent
import com.nuvio.tv.core.player.PlayerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 215 S1: what the player surface does with keys no control took. */
class PlayerContainerKeysTest {

    @Test
    fun `the loading screen eats every press that would act on the hidden controls`() {
        listOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND
        ).forEach { assertTrue("$it", loadingScreenEatsPress(it)) }
    }

    @Test
    fun `the loading screen leaves Back, volume and captions alone`() {
        listOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_CAPTIONS
        ).forEach { assertFalse("$it", loadingScreenEatsPress(it)) }
    }

    @Test
    fun `hidden controls show on a fresh Up or Down and stay hidden through a hold`() {
        listOf(true, false).forEach { isUp ->
            assertEquals(VerticalKeyAction.SHOW_CONTROLS, verticalKeyAction(isUp, repeatCount = 0, controlsVisible = false))
            assertEquals(VerticalKeyAction.CONSUME, verticalKeyAction(isUp, repeatCount = 1, controlsVisible = false))
            assertEquals(VerticalKeyAction.CONSUME, verticalKeyAction(isUp, repeatCount = 40, controlsVisible = false))
        }
    }

    @Test
    fun `with the controls up, Up goes to them and Down is left to focus search`() {
        assertEquals(VerticalKeyAction.FOCUS_CONTROLS, verticalKeyAction(isUp = true, repeatCount = 0, controlsVisible = true))
        assertEquals(VerticalKeyAction.PASS, verticalKeyAction(isUp = false, repeatCount = 0, controlsVisible = true))
    }

    @Test
    fun `every panel keeps the D-pad, plain playback does not`() {
        assertFalse(PlayerUiState().panelOpen)
        listOf(
            PlayerUiState(showAudioOverlay = true), PlayerUiState(showEpisodesPanel = true),
            PlayerUiState(showSourcesPanel = true), PlayerUiState(showSubtitleOverlay = true),
            PlayerUiState(showSpeedPanel = true), PlayerUiState(showChaptersPanel = true)
        ).forEach { assertTrue(it.panelOpen) }
    }
}
