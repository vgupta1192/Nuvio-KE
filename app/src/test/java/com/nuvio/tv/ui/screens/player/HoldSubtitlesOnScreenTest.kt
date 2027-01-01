package com.nuvio.tv.ui.screens.player

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import com.nuvio.tv.core.player.PlaybackTimelineState
import com.nuvio.tv.core.player.PlayerUiState
import com.nuvio.tv.core.player.SubtitleHoldNotice
import com.nuvio.tv.core.player.TrackInfo
import com.nuvio.tv.data.local.OsdControlsLayout
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-08: the hold on the real controls, its message, and the None row's hint. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class HoldSubtitlesOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val viewModel = mockk<PlayerViewModel>(relaxed = true) {
        every { playbackTimeline } returns MutableStateFlow(PlaybackTimelineState(3_600_000L, 7_200_000L))
    }
    private val english = TrackInfo(index = 0, name = "English", language = "eng", trackId = "1")
    private var state by mutableStateOf(
        PlayerUiState(title = "Film", subtitleTracks = listOf(english), selectedSubtitleTrackIndex = 0)
    )
    private val play = FocusRequester()
    private val rowEntry = FocusRequester()
    private var opened = 0
    private var held = 0
    private var picked: Subtitle? = null

    @After
    fun tearDown() = clearMocks(viewModel)

    private fun showOsd(layout: OsdControlsLayout) {
        state = state.copy(osdControlsLayout = layout)
        screen.show {
            Box(Modifier.fillMaxSize()) {
                PlayerOsd(
                    visible = true, uiState = state, viewModel = viewModel, accent = { Color.Red },
                    playPauseFocusRequester = play, seekBarFocusRequester = FocusRequester(),
                    moreFocusRequester = FocusRequester(), episodesButtonFocusRequester = FocusRequester(),
                    sourcesButtonFocusRequester = FocusRequester(), previousFocusRequester = FocusRequester(),
                    nextFocusRequester = FocusRequester(), rowEntryFocusRequester = rowEntry,
                    seekBarUpFocusRequester = null, trayOpenOn = null, onPlayPause = {}, onSeekBack = {},
                    onSeekForward = {}, onShowSubtitles = { opened++ },
                    onHoldSubtitles = {
                        held++
                        val on = state.selectedSubtitleTrackIndex >= 0
                        state = state.copy(
                            selectedSubtitleTrackIndex = if (on) -1 else 0,
                            subtitleHoldNotice = if (on) SubtitleHoldNotice.Off else SubtitleHoldNotice.On(track = english)
                        )
                    },
                    onSubtitleHoldNoticeShown = { state = state.copy(subtitleHoldNotice = null) },
                    hideSourceNames = false, onShowAudio = {}, onShowEpisodes = {}, onShowSources = {},
                    onToggleTray = {}, onCloseTray = {}, onStartOver = {}, onShowSpeed = {}, onShowSleepTimer = {}, onShowChapters = {},
                    onToggleAspect = {}, onToggleStats = {}, onOpenExternalPlayer = {}, onSwitchEngine = {},
                    onPlayNextEpisode = {}, onPlayPreviousEpisode = {}, onInteraction = {}, onHideControls = {}, onTopBandHeight = {}
                )
            }
        }
        if (layout == OsdControlsLayout.MINIMAL) {
            rowEntry.requestFocus()
        } else {
            play.requestFocus()
            // Subtitles is the first of the centre row; no audio tracks here.
            screen.press(KeyEvent.KEYCODE_DPAD_LEFT, times = 2)
        }
        screen.settle()
    }

    @Test
    fun `Centred, a hold switches once and says so above the bar, a press opens the panel`() {
        showOsd(OsdControlsLayout.CENTRED)
        screen.hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 12)
        assertEquals(1, held)
        assertEquals("the release does not open the panel", 0, opened)
        val title = screen.boundsOf("Subtitles off")
        assertNotNull(title)
        assertNotNull(screen.boundsOf("Hold again to bring them back"))
        // As drawn: the 42 dp pill ends 30 dp above the times' line.
        val times = screen.boundsOf("1:00:00")!!
        assertEquals(51f, times.top - title!!.center.y, 1f)

        screen.settle()
        assertNull("gone by itself", screen.boundsOf("Subtitles off"))
        screen.hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 12)
        assertNotNull(screen.boundsOf("Subtitles on"))
        assertNotNull(screen.boundsOf("English · Built in"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(2, held)
        assertEquals(1, opened)
    }

    @Test
    fun `Minimal, the message sits above the title line`() {
        showOsd(OsdControlsLayout.MINIMAL)
        screen.hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 12)
        assertEquals(1, held)
        assertEquals(0, opened)
        assertTrue(screen.boundsOf("Subtitles off")!!.bottom < screen.boundsOf("Film")!!.top)
    }

    private fun showPanel(tracks: List<TrackInfo>, selected: Subtitle? = null) = screen.show {
        Box(Modifier.fillMaxSize()) {
            SubtitleSelectionOverlay(
                visible = true, internalTracks = tracks, selectedInternalIndex = -1, addonSubtitles = emptyList(),
                selectedAddonSubtitle = selected, subtitleStyle = SubtitleStyleSettings(), isEditingHdrStyle = false,
                subtitleDelayMs = 0, installedSubtitleAddonOrder = emptyList(), isLoadingAddons = false,
                useLibass = false, isUsingMpv = false, playingFileName = null, accent = { Color.Red },
                onInternalTrackSelected = {}, onAddonSubtitleSelected = { picked = it }, onDisableSubtitles = {}, onEvent = {}
            )
        }
    }

    @Test
    fun `the None row says how to do it quicker`() {
        showPanel(listOf(english))
        assertNotNull(screen.boundsOf("Quicker: hold the Subtitles button"))
    }

    /** Red team r2: brought back by a hold on a source whose list lacks it. */
    @Test
    fun `a selected subtitle outside the addon list has its row, with the focus on it`() {
        val arabic = Subtitle(id = "ar", url = "https://subs.example/ar.srt", lang = "ar", addonName = "Subs", addonLogo = null)
        showPanel(listOf(english), selected = arabic)
        assertNotNull(screen.boundsOf("Arabic"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(arabic, picked)
    }

    @Test
    fun `with no subtitles there is nothing to switch, so no hint`() {
        showPanel(emptyList())
        assertNotNull(screen.boundsOf("None"))
        assertNull(screen.boundsOf("Quicker: hold the Subtitles button"))
    }
}
