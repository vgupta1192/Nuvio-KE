package com.nuvio.tv.core.player

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * State machine for the OLED idle screensaver (dim overlay).
 *
 * Contract:
 * - [notifyInteraction] records user input; it never engages or wakes by itself.
 * - [notifyWake] hides the overlay, lifts trailer suppression and restarts the idle clock.
 * - [setPlaybackActive] mirrors the player's isPlaying||isBuffering. Engagement is blocked
 *   while active; a paused-to-playing transition auto-wakes (covers MediaSession resumes
 *   that never cross Activity.dispatchKeyEvent); a playing-to-paused transition restarts
 *   the idle clock so a long film does not dim the instant it is paused.
 * - [setTrailerWatched] blocks engagement while a trailer opened with the Trailer button fills the screen.
 * - [setWindowFocused] pauses eligibility while another window (e.g. a Compose Dialog,
 *   which is its own platform window whose keys the Activity never sees) has focus.
 * - [maybeEngage] is the only entry point that can show the overlay; it is a pure check
 *   of last-interaction age against the supplied timeout, called from a 1 Hz ticker.
 *
 * On engage the trailer pool is stopped and suppressed so a hero trailer cannot keep the
 * screen held on (TrailerPlayer sets keepScreenOn while playing) or keep playing audibly
 * under the overlay; hero-rotation restarts silently no-op because pool.acquire() returns
 * null while suppressed.
 */
@Singleton
class ScreensaverController internal constructor(
    private val trailerPlayerPool: TrailerPlayerPool,
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    @Inject
    constructor(trailerPlayerPool: TrailerPlayerPool) : this(
        trailerPlayerPool = trailerPlayerPool,
        now = SystemClock::elapsedRealtime
    )

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _playbackActive = MutableStateFlow(false)
    /** Spec 62 H3: playback (the player and Live TV feed it) also holds off the return to Who's watching. */
    val playbackActive: StateFlow<Boolean> = _playbackActive.asStateFlow()

    @Volatile
    private var lastInteractionMs: Long = now()

    @Volatile
    private var windowFocused: Boolean = true

    /** Record user input. Timer bookkeeping only; wake/consume decisions live with the caller. */
    fun notifyInteraction() {
        lastInteractionMs = now()
    }

    /** Hide the overlay (if shown), lift trailer suppression, restart the idle clock. */
    fun notifyWake() {
        lastInteractionMs = now()
        if (_overlayVisible.value) {
            _overlayVisible.value = false
            trailerPlayerPool.setScreensaverSuppressed(false)
        }
    }

    fun setWindowFocused(focused: Boolean) {
        windowFocused = focused
        if (focused) {
            lastInteractionMs = now()
        }
    }

    fun setPlaybackActive(active: Boolean) {
        val was = _playbackActive.value
        if (was == active) return
        _playbackActive.value = active
        if (active) {
            // Resume can arrive via MediaSession without a key ever reaching the Activity.
            notifyWake()
        } else {
            // Pausing starts a fresh idle count; without this a two-hour film would dim
            // the moment it is paused (the last key press was hours ago).
            lastInteractionMs = now()
        }
    }

    private val _trailerWatched = MutableStateFlow(false)

    /**
     * A full-screen trailer the viewer opened with the Trailer button is watched like a film: it holds the dim off,
     * and closing it starts a fresh idle count. Previews that start on their own do not call this.
     */
    fun setTrailerWatched(watched: Boolean) {
        if (_trailerWatched.value == watched) return
        _trailerWatched.value = watched
        if (watched) notifyWake() else notifyInteraction()
    }

    /** Called at ~1 Hz. Engages the overlay only when every condition holds. */
    fun maybeEngage(timeoutMs: Long) {
        if (!screensaverMayEngage(
                overlayVisible = _overlayVisible.value,
                windowFocused = windowFocused,
                playbackActive = _playbackActive.value,
                trailerWatched = _trailerWatched.value,
                idleMs = now() - lastInteractionMs,
                timeoutMs = timeoutMs
            )
        ) return
        _overlayVisible.value = true
        trailerPlayerPool.setScreensaverSuppressed(true)
        trailerPlayerPool.stop()
    }
}

internal fun screensaverMayEngage(
    overlayVisible: Boolean,
    windowFocused: Boolean,
    playbackActive: Boolean,
    trailerWatched: Boolean,
    idleMs: Long,
    timeoutMs: Long
): Boolean = !overlayVisible && windowFocused && !playbackActive && !trailerWatched && idleMs >= timeoutMs
