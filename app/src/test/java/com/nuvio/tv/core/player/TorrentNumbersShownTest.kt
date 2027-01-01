package com.nuvio.tv.core.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 215 L6-06: during playback the torrent numbers reach the screen state only while shown. */
@OptIn(ExperimentalCoroutinesApi::class)
class TorrentNumbersShownTest {

    @Test
    fun `waits until the stats panel opens`() = shownAfter { it.copy(showPlaybackStatsOverlay = true) }

    @Test
    fun `waits until the stream rebuffers`() = shownAfter { it.copy(isBuffering = true) }

    private fun shownAfter(change: (PlayerUiState) -> PlayerUiState) = runTest {
        val state = MutableStateFlow(PlayerUiState(isBuffering = false))
        val wait = launch { state.awaitTorrentNumbersShown() }
        runCurrent()
        assertFalse(wait.isCompleted)

        state.value = change(state.value)
        runCurrent()
        assertTrue(wait.isCompleted)
    }
}
