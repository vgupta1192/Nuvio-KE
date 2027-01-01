package com.nuvio.tv.core.player

import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.data.local.PlayerSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 229: ExoPlayer's first start after a display switch waits the whole hold, not what is left since the switch. */
@OptIn(ExperimentalCoroutinesApi::class)
class AfrSettleStartTest {

    private val player = mockk<ExoPlayer>(relaxed = true)
    private var inFlight = false

    private fun TestScope.controller(): PlayerRuntimeController {
        val testScope = this
        return mockk(relaxed = true) {
            every { scope } returns testScope
            every { currentPlayerSettings } returns PlayerSettings(afrSettleHoldSeconds = 2)
            every { afrStartGateHeld } returns false
            every { afrTrackSwitchInFlight } returns false
            every { afrTrackGeneration } returns 1
            every { userPausedManually } returns false
            every { _exoPlayer } returns player
            every { afrSettleHoldInFlight = any() } answers { inFlight = firstArg() }
        }
    }

    @Test
    fun `an owed hold is waited in full before the first start`() = runTest {
        controller().startPlaybackThroughAfrGates(player, start = true, holdForAfrSettle = true)

        verify { player.playWhenReady = false }
        assertTrue(inFlight)
        advanceTimeBy(1_999L)
        runCurrent()
        verify(exactly = 0) { player.play() }
        advanceTimeBy(1L)
        runCurrent()
        verify(exactly = 1) { player.play() }
        assertFalse(inFlight)
    }

    @Test
    fun `no hold owed starts at once`() = runTest {
        controller().startPlaybackThroughAfrGates(player, start = true, holdForAfrSettle = false)

        verify(exactly = 1) { player.play() }
        verify(exactly = 0) { player.playWhenReady = false }
        assertFalse(inFlight)
    }
}
