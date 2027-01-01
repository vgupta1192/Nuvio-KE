package com.nuvio.tv.core.player

import com.nuvio.tv.core.stream.FailureCause
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 215 L3-04: a failed mpv start leaves where it was to begin for whatever starts next. */
class MpvStartFailureBoxTest {

    @Test
    fun `the handed-over resume position is pending again`() {
        assertEquals(2_400_000L, PlayerUiState().withMpvStartPending(2_400_000L).pendingSeekPosition)
    }

    @Test
    fun `a start from the beginning stays one`() {
        assertNull(PlayerUiState().withMpvStartPending(0L).pendingSeekPosition)
    }

    @Test
    fun `a pending position mpv never took is kept`() {
        val state = PlayerUiState(pendingSeekPosition = 90_000L).withMpvStartPending(0L)

        assertEquals(90_000L, state.pendingSeekPosition)
    }

    @Test
    fun `the next source carries it`() {
        val state = PlayerUiState().withMpvStartPending(2_400_000L)

        assertEquals(
            2_400_000L,
            failoverPendingSeek(placeholderRejected = false, livePositionMs = 0L, pendingSeekMs = state.pendingSeekPosition)
        )
    }

    @Test
    fun `it is pending before the source failover, which may answer later with its own box`() {
        val state = MutableStateFlow(PlayerUiState())
        val controller = mockk<PlayerRuntimeController>(relaxed = true) {
            every { _uiState } returns state
            every { mpvStartPositionMs } returns 2_400_000L
        }
        var pendingAtFailover: Long? = null
        mockkStatic(FAILOVER_FILE, ENGINE_FILE)
        try {
            every { controller.maybeAutoSwitchInternalPlayerOnStartupError(any(), any()) } returns false
            every { controller.attemptStartupExhaustedSourceFailover(any()) } answers {
                pendingAtFailover = state.value.pendingSeekPosition
                true
            }
            controller.handleMpvStartupFailure(PlaybackFailure(FailureCause.ENGINE, "mpv: loading failed"))
        } finally {
            unmockkStatic(FAILOVER_FILE, ENGINE_FILE)
        }
        assertEquals(2_400_000L, pendingAtFailover)
    }

    @Test
    fun `a new stream forgets the last one's start`() {
        val controller = mockk<PlayerRuntimeController>(relaxed = true)
        controller.forgetStreamEngineForNewStream()
        verify { controller.mpvStartPositionMs = 0L }
    }

    private companion object {
        const val FAILOVER_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerErrorRecoveryKt"
        const val ENGINE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerEngineFailoverKt"
    }
}
