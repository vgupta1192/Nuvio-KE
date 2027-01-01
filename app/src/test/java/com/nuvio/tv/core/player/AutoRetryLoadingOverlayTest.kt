package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** Spec 204 L3-07: the in-place retry of a start keeps the loading screen; a mid-play one keeps the picture. */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoRetryLoadingOverlayTest {

    private val player = mockk<ExoPlayer>(relaxed = true)
    private val state = MutableStateFlow(PlayerUiState(loadingOverlayEnabled = true, showLoadingOverlay = true))

    @Before
    fun setUp() = mockkStatic(Log::class)

    @After
    fun tearDown() = unmockkStatic(Log::class)

    private fun TestScope.retry(firstFrameRendered: Boolean) {
        val testScope = this
        val controller = mockk<PlayerRuntimeController>(relaxed = true) {
            every { scope } returns testScope
            every { _uiState } returns state
            every { _exoPlayer } returns player
            every { errorRetryCount } returns 0
            every { videoNeedsWarmDecoder } returns false
            every { hasRenderedFirstFrame } returns firstFrameRendered
        }
        val error = PlaybackException("net", IOException("net"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertTrue(controller.attemptAutoRetry(error, "net"))
        runCurrent()
    }

    @Test
    fun `before the first frame the loading screen stays`() = runTest {
        retry(firstFrameRendered = false)

        assertTrue(state.value.showLoadingOverlay)
        advanceUntilIdle()
        verify(exactly = 1) { player.prepare() }
    }

    @Test
    fun `after the first frame the picture stays`() = runTest {
        state.value = state.value.copy(showLoadingOverlay = false)

        retry(firstFrameRendered = true)

        assertFalse(state.value.showLoadingOverlay)
    }
}
