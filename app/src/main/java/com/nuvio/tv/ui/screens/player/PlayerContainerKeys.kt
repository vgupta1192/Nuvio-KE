package com.nuvio.tv.ui.screens.player

import android.view.KeyEvent
import com.nuvio.tv.core.player.PlayerUiState
import com.nuvio.tv.ui.util.isSelectKey

/** A panel that keeps the D-pad to itself while it is open; Skip Intro must not take focus from it. */
internal val PlayerUiState.panelOpen: Boolean
    get() = showEpisodesPanel || showSourcesPanel || showAudioOverlay || showSubtitleOverlay ||
        showSpeedPanel || showSleepPanel || showChaptersPanel

/**
 * Whether the loading screen eats this press: the keys that would otherwise act on the controls and
 * the film it covers (Spec 215 L6-02). Back, volume, captions and the rest keep their own meaning.
 */
internal fun loadingScreenEatsPress(keyCode: Int): Boolean = isSelectKey(keyCode) || when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP,
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    KeyEvent.KEYCODE_MEDIA_REWIND -> true
    else -> false
}

/** What an Up or Down press does on the player surface itself (no control took it). */
internal enum class VerticalKeyAction { SHOW_CONTROLS, FOCUS_CONTROLS, CONSUME, PASS }

/**
 * Hidden controls: a fresh press shows them; a repeat is eaten, so holding Down to hide the controls
 * does not bring them back (Spec 215 L6-05). Shown controls: Up goes to them, Down is focus search's.
 */
internal fun verticalKeyAction(isUp: Boolean, repeatCount: Int, controlsVisible: Boolean): VerticalKeyAction = when {
    !controlsVisible -> if (repeatCount == 0) VerticalKeyAction.SHOW_CONTROLS else VerticalKeyAction.CONSUME
    isUp -> VerticalKeyAction.FOCUS_CONTROLS
    else -> VerticalKeyAction.PASS
}
