package com.nuvio.tv.core.player

import com.nuvio.tv.ui.screens.detail.MetaDetailsUiState
import com.nuvio.tv.ui.screens.detail.trailerHoldsDimOff
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerDimHoldTest {
    private val timeoutMs = 300_000L

    @Test
    fun `setTrailerWatched true wakes an active overlay and blocks engage past timeout`() {
        val pool = mockk<TrailerPlayerPool>(relaxed = true)
        var nowMs = 1_000L
        val controller = ScreensaverController(pool, now = { nowMs })

        // Engage the overlay first so we prove setTrailerWatched(true) wakes it.
        nowMs += timeoutMs
        controller.maybeEngage(timeoutMs)
        assertTrue(controller.overlayVisible.value)

        controller.setTrailerWatched(true)
        assertFalse(controller.overlayVisible.value)
        verify(exactly = 1) { pool.setScreensaverSuppressed(false) }

        // Even well past the idle timeout, engagement stays blocked while the trailer is watched.
        nowMs += timeoutMs * 2
        controller.maybeEngage(timeoutMs)
        assertFalse(controller.overlayVisible.value)
    }

    @Test
    fun `setTrailerWatched false restarts idle clock so engage waits a full timeout`() {
        val pool = mockk<TrailerPlayerPool>(relaxed = true)
        var nowMs = 1_000L
        val controller = ScreensaverController(pool, now = { nowMs })

        controller.setTrailerWatched(true)
        nowMs += timeoutMs * 2
        controller.maybeEngage(timeoutMs)
        assertFalse(controller.overlayVisible.value)

        // Releasing the hold restarts the idle clock from nowMs.
        controller.setTrailerWatched(false)
        nowMs += timeoutMs - 1L
        controller.maybeEngage(timeoutMs)
        assertFalse(controller.overlayVisible.value)

        nowMs += 1L
        controller.maybeEngage(timeoutMs)
        assertTrue(controller.overlayVisible.value)
        verify(exactly = 1) { pool.setScreensaverSuppressed(true) }
        verify(exactly = 1) { pool.stop() }
    }

    @Test
    fun `releasing a hold that was never set does not restart the idle clock`() {
        val pool = mockk<TrailerPlayerPool>(relaxed = true)
        var nowMs = 1_000L
        val controller = ScreensaverController(pool, now = { nowMs })

        // Stopping an auto-preview calls setTrailerWatched(false) with no hold active. It must not
        // count as an interaction, or the dim would wait a whole timeout again for nothing.
        nowMs += timeoutMs - 1L
        controller.setTrailerWatched(false)
        nowMs += 1L
        controller.maybeEngage(timeoutMs)
        assertTrue(controller.overlayVisible.value)
    }

    @Test
    fun `pause releases and resume re-acquires trailer hold only for button-opened trailers`() {
        val buttonTrailer = MetaDetailsUiState(isTrailerPlaying = true, showTrailerControls = true)
        val autoPreview = MetaDetailsUiState(isTrailerPlaying = true, showTrailerControls = false)
        val idle = MetaDetailsUiState(isTrailerPlaying = false, showTrailerControls = false)

        assertTrue(trailerHoldsDimOff(buttonTrailer))
        assertFalse(trailerHoldsDimOff(autoPreview))
        assertFalse(trailerHoldsDimOff(idle))

        // End-to-end controller check: pausing lets dim engage on another screen; resuming wakes and holds.
        val pool = mockk<TrailerPlayerPool>(relaxed = true)
        var nowMs = 1_000L
        val controller = ScreensaverController(pool, now = { nowMs })

        controller.setTrailerWatched(true)
        if (trailerHoldsDimOff(buttonTrailer)) controller.setTrailerWatched(false)
        nowMs += timeoutMs
        controller.maybeEngage(timeoutMs)
        assertTrue(controller.overlayVisible.value)

        if (trailerHoldsDimOff(buttonTrailer)) controller.setTrailerWatched(true)
        assertFalse(controller.overlayVisible.value)
        nowMs += timeoutMs * 2
        controller.maybeEngage(timeoutMs)
        assertFalse(controller.overlayVisible.value)
    }

    @Test
    fun `screensaverMayEngage still respects overlay window focus and playback guards`() {
        assertFalse(
            screensaverMayEngage(
                overlayVisible = true,
                windowFocused = true,
                playbackActive = false,
                trailerWatched = false,
                idleMs = timeoutMs,
                timeoutMs = timeoutMs
            )
        )
        assertFalse(
            screensaverMayEngage(
                overlayVisible = false,
                windowFocused = false,
                playbackActive = false,
                trailerWatched = false,
                idleMs = timeoutMs,
                timeoutMs = timeoutMs
            )
        )
        assertFalse(
            screensaverMayEngage(
                overlayVisible = false,
                windowFocused = true,
                playbackActive = true,
                trailerWatched = false,
                idleMs = timeoutMs,
                timeoutMs = timeoutMs
            )
        )
    }
}
