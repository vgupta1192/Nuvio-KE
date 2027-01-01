package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.NextEpisodeInfo
import com.nuvio.tv.core.player.PlayerExitReason
import com.nuvio.tv.core.player.PlayerUiState
import com.nuvio.tv.core.player.PostPlayMode
import com.nuvio.tv.data.local.StreamAutoPlayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerBackNavigationTest {

    private fun route(
        episodeChangedInPlace: Boolean,
        autoPlayEnabled: Boolean,
        playbackCompleted: Boolean = false,
        hasContentId: Boolean = true
    ) = playerBackRoute(episodeChangedInPlace, autoPlayEnabled, playbackCompleted, hasContentId)

    @Test
    fun `manual with binge group reuse counts as auto, so Back skips the next episode's streams`() {
        val autoPlay = playerBackTreatsSwitchAsAutoPlay(
            StreamAutoPlayMode.MANUAL,
            preferBingeGroupForNextEpisode = true,
            autoPlayNextEpisodeEnabled = false
        )
        assertTrue(autoPlay)
        assertEquals(PlayerBackRoute.DETAIL_OR_POP, route(episodeChangedInPlace = true, autoPlayEnabled = autoPlay))
    }

    @Test
    fun `strict manual switch still opens the current episode's streams`() {
        val autoPlay = playerBackTreatsSwitchAsAutoPlay(
            StreamAutoPlayMode.MANUAL,
            preferBingeGroupForNextEpisode = false,
            autoPlayNextEpisodeEnabled = false
        )
        assertFalse(autoPlay)
        assertEquals(PlayerBackRoute.CURRENT_EPISODE_STREAMS, route(episodeChangedInPlace = true, autoPlayEnabled = autoPlay))
    }

    @Test
    fun `first stream mode counts as auto`() {
        assertTrue(
            playerBackTreatsSwitchAsAutoPlay(
                StreamAutoPlayMode.FIRST_STREAM,
                preferBingeGroupForNextEpisode = false,
                autoPlayNextEpisodeEnabled = false
            )
        )
    }

    @Test
    fun `manual with auto-play next episode counts as auto, so Back skips the next episode's streams (T30)`() {
        val autoPlay = playerBackTreatsSwitchAsAutoPlay(
            StreamAutoPlayMode.MANUAL,
            preferBingeGroupForNextEpisode = false,
            autoPlayNextEpisodeEnabled = true
        )
        assertTrue(autoPlay)
        assertEquals(PlayerBackRoute.DETAIL_OR_POP, route(episodeChangedInPlace = true, autoPlayEnabled = autoPlay))
    }

    @Test
    fun `same episode Back returns to the previous screen`() {
        assertEquals(PlayerBackRoute.PREVIOUS_SCREEN, route(episodeChangedInPlace = false, autoPlayEnabled = false))
        // auto-play mode alone (no switch happened) is not an auto switch
        assertEquals(PlayerBackRoute.PREVIOUS_SCREEN, route(episodeChangedInPlace = false, autoPlayEnabled = true))
    }

    @Test
    fun `a finished episode goes to Details before any episode-switch branch`() {
        assertEquals(
            PlayerBackRoute.DETAIL,
            route(episodeChangedInPlace = true, autoPlayEnabled = false, playbackCompleted = true)
        )
        assertEquals(
            PlayerBackRoute.DETAIL,
            route(episodeChangedInPlace = true, autoPlayEnabled = true, playbackCompleted = true)
        )
        assertEquals(
            PlayerBackRoute.DETAIL,
            route(episodeChangedInPlace = false, autoPlayEnabled = false, playbackCompleted = true)
        )
    }

    @Test
    fun `a finished title without a content id falls through to the switch branches`() {
        assertEquals(
            PlayerBackRoute.CURRENT_EPISODE_STREAMS,
            route(episodeChangedInPlace = true, autoPlayEnabled = false, playbackCompleted = true, hasContentId = false)
        )
        assertEquals(
            PlayerBackRoute.PREVIOUS_SCREEN,
            route(episodeChangedInPlace = false, autoPlayEnabled = false, playbackCompleted = true, hasContentId = false)
        )
    }

    @Test
    fun `a player launched before this process started was restored after a kill and does not start`() {
        // Shield window 12b: launched ~22:40, process restarted ~23:40 (elapsedRealtime ms).
        assertTrue(playerRestoredAfterProcessDeath(launchStartedAtMs = 1_000_000L, processStartElapsedMs = 4_600_000L))
    }

    @Test
    fun `a player launched in this process, or with no launch time, plays as before`() {
        assertFalse(playerRestoredAfterProcessDeath(launchStartedAtMs = 4_600_500L, processStartElapsedMs = 4_600_000L))
        assertFalse(playerRestoredAfterProcessDeath(launchStartedAtMs = 4_600_000L, processStartElapsedMs = 4_600_000L))
        assertFalse(playerRestoredAfterProcessDeath(launchStartedAtMs = null, processStartElapsedMs = 4_600_000L))
        // 0 is no launch time (a route fixture), never a launch before the process.
        assertFalse(playerRestoredAfterProcessDeath(launchStartedAtMs = 0L, processStartElapsedMs = 4_600_000L))
    }

    private val next = NextEpisodeInfo("e2", 1, 2, "Two", null, null, null, hasAired = true, unairedMessage = null)
    private val ended = PlayerUiState(
        playbackEnded = true,
        nextEpisode = next,
        streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
        streamAutoPlayNextEpisodeEnabled = false
    )

    /** Spec 232 F52. */
    @Test
    fun `an ended episode asks to continue when the viewer pressed nothing`() {
        assertEquals(next, ended.endPromptShown)
        assertEquals("the resting card is no press", next, ended.copy(postPlayMode = PostPlayMode.AutoPlay(next)).endPromptShown)
        assertEquals("a panel he opened himself", next, ended.copy(showEpisodesPanel = true).endPromptShown)
        assertNull(ended.copy(playbackEnded = false).endPromptShown)
        assertNull(ended.copy(streamAutoPlayNextEpisodeEnabled = true).endPromptShown)
        assertNull(ended.copy(nextEpisode = next.copy(hasAired = false)).endPromptShown)
        assertNull(ended.copy(pendingExitReason = PlayerExitReason.SleepTimer).endPromptShown)
        assertNull(ended.copy(previousEpisodeSearch = next).endPromptShown)
        assertNull(ended.copy(error = io.mockk.mockk()).endPromptShown)
    }

    /** Spec 232 F51: with auto-play On nothing but the hold keeps the next episode from opening over the panel. */
    @Test
    fun `an ended title moves on by itself unless something is found, asked, picked or already leaving`() {
        val autoPlay = ended.copy(streamAutoPlayNextEpisodeEnabled = true)
        assertTrue(autoPlay.leavesAtEnd(heldForPick = false))
        assertFalse(autoPlay.leavesAtEnd(heldForPick = true))
        assertFalse(autoPlay.copy(playbackEnded = false).leavesAtEnd(heldForPick = false))
        assertFalse(autoPlay.copy(postPlayMode = PostPlayMode.AutoPlay(next, searching = true)).leavesAtEnd(heldForPick = false))
        assertFalse(autoPlay.copy(previousEpisodeSearch = next).leavesAtEnd(heldForPick = false))
        assertFalse(autoPlay.copy(pendingExitReason = PlayerExitReason.SleepTimer).leavesAtEnd(heldForPick = false))
        assertFalse("it asks", ended.leavesAtEnd(heldForPick = false))
    }

    @Test
    fun `it waits for the viewer's own Next, and still comes when that is left without a pick`() {
        val searching = ended.copy(postPlayMode = PostPlayMode.AutoPlay(next, searching = true))
        val panel = ended.copy(showEpisodesPanel = true, showEpisodeStreams = true, episodePickerByViewerSwitch = true)
        for (state in listOf(searching, panel, panel.copy(showEpisodeStreams = false))) {
            assertNull(state.endPromptShown)
            assertEquals("the end stays held", next, state.endPromptDue)
        }
        assertEquals(next, searching.copy(postPlayMode = null).endPromptShown)
        assertEquals(next, panel.copy(showEpisodesPanel = false).endPromptShown)
    }
}
