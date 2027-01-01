package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 215 L6-02: what a player build leaves on screen. */
class LoadingForNewStreamStateTest {

    private val open = PlayerUiState(
        showLoadingOverlay = false,
        showControls = true,
        showMoreDialog = true,
        showEpisodesPanel = true,
        showEpisodeStreams = true,
        showSourcesPanel = true,
        showSubtitleOverlay = true
    )

    @Test
    fun `the loading screen closes what it covers and leaves what draws over it`() {
        val state = open.copy(loadingOverlayEnabled = true).withLoadingForNewStream("Preparing")

        assertTrue(state.showLoadingOverlay)
        assertEquals("Preparing", state.loadingMessage)
        assertFalse(state.showControls)
        assertFalse(state.showMoreDialog)
        assertFalse(state.showEpisodesPanel)
        // Else Episodes would reopen on the old episode's sources.
        assertFalse(state.showEpisodeStreams)
        assertFalse(state.showSourcesPanel)
        assertTrue(state.showSubtitleOverlay)
    }

    @Test
    fun `without a loading screen the side panels stay, the tray still closes with the controls`() {
        val state = open.copy(loadingOverlayEnabled = false).withLoadingForNewStream("Preparing")

        assertFalse(state.showLoadingOverlay)
        assertFalse(state.showMoreDialog)
        assertTrue(state.showEpisodesPanel)
        assertTrue(state.showEpisodeStreams)
        assertTrue(state.showSourcesPanel)
    }
}
