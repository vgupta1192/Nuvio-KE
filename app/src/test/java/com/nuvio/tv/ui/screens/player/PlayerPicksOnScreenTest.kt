package com.nuvio.tv.ui.screens.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallbackInterceptor
import com.nuvio.tv.core.player.PlaybackFailure
import com.nuvio.tv.core.player.PlaybackTimelineState
import com.nuvio.tv.core.player.PlayerUiState
import com.nuvio.tv.core.stream.FailureCause
import com.nuvio.tv.data.local.OsdControlsLayout
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.artwork.pictureLoader
import com.nuvio.tv.ui.components.marquee.MarqueeLoadingScreen
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 224 S1: the viewer's backdrop and logo on the loading, error and pause screens and in the controls. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PlayerPicksOnScreenTest {

    val screen = ScreenHarness()
    private val player = mockk<PlayerViewModel>(relaxed = true) {
        every { playbackTimeline } returns MutableStateFlow(PlaybackTimelineState(3_600_000L, 7_200_000L))
    }

    /** The mocked player is cleared only after its screen is gone. */
    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun after() = clearMocks(player)
    }).around(screen)

    private val asked = mutableListOf<String>()
    private var pickLoads = true
    private var ownLoads = true
    private var backdrop by mutableStateOf<String?>(PICKED_BACKDROP)
    private var logo by mutableStateOf<String?>(PICKED_LOGO)

    @Before
    fun setUp() = SingletonImageLoader.setUnsafe(
        pictureLoader(InstrumentationRegistry.getInstrumentation().targetContext, ArtworkPickFallbackInterceptor(ArtworkPickFailureMemory())) { url ->
            asked += url
            val picked = "image.tmdb.org" in url
            if (if (picked) !pickLoads else !ownLoads) throw IOException()
            if (picked) android.graphics.Color.RED else android.graphics.Color.BLUE
        }
    )

    @After
    fun tearDown() = SingletonImageLoader.reset()

    private fun show(content: @Composable () -> Unit) = screen.show { Box(Modifier.fillMaxSize()) { content() } }

    private fun background() = screen.pixel(480, 120).let {
        if (android.graphics.Color.red(it) > android.graphics.Color.blue(it)) "pick" else "own"
    }

    @Test
    fun `the loading screen draws the picks, and the title's own when they go`() {
        show {
            MarqueeLoadingScreen(
                visible = true, backdropUrl = BACKDROP, title = "Sintel", logo = LOGO, contentType = "movie", season = null,
                episode = null, episodeName = null, year = null, accent = { Color.Red }, pickedBackdrop = backdrop, pickedLogo = logo
            )
        }
        assertEquals("pick", background())
        assertEquals(listOf(PICKED_BACKDROP, PICKED_LOGO), asked.sorted())
        backdrop = null
        logo = null
        screen.settle()
        assertEquals("own", background())
        assertTrue(LOGO in asked)
    }

    @Test
    fun `the error screen draws the picked backdrop, for a title with none of its own too`() {
        var own by mutableStateOf<String?>(BACKDROP)
        show {
            PlaybackFailureBox(
                failure = PlaybackFailure(FailureCause.NO_DATA, "none"), options = FailureBoxOptions(nextSource = false, engineTarget = null),
                onAction = {}, onGoBack = {}, backdropUrl = own, pickedBackdrop = backdrop
            )
        }
        assertEquals("pick", background())
        own = null
        screen.settle()
        assertEquals("pick", background())
        own = BACKDROP
        backdrop = null
        screen.settle()
        assertEquals("own", background())
    }

    @Test
    fun `the pause screen draws the picked logo`() {
        show {
            PauseOverlay(
                visible = true, title = "Sintel", logo = LOGO, episodeTitle = null, season = null, episode = null, year = null,
                runtimeMinutes = null, genres = null, imdb = null, tmdb = null, description = null, cast = emptyList(), castDetailIndex = null,
                castFocusRequest = null, accent = { Color.Red }, onCastFocusChanged = { _, _ -> }, onCastFocusRequestHandled = {},
                onCastClick = {}, networkChipText = null, networkChipFocusRequester = FocusRequester(), onNetworkChipFocusChanged = {},
                onNetworkChipClick = {}, pickedLogo = logo
            ) {}
        }
        assertEquals(listOf(PICKED_LOGO), asked)
        logo = null
        screen.settle()
        assertEquals(listOf(PICKED_LOGO, LOGO), asked)
    }

    private fun showControls(layout: OsdControlsLayout, titleLogo: Boolean = true) = show {
        PlayerOsd(
            visible = true, uiState = PlayerUiState(title = "Sintel", logo = LOGO, osdControlsLayout = layout, osdTitleLogo = titleLogo),
            viewModel = player, accent = { Color.Red }, playPauseFocusRequester = FocusRequester(), seekBarFocusRequester = FocusRequester(),
            moreFocusRequester = FocusRequester(), episodesButtonFocusRequester = FocusRequester(), sourcesButtonFocusRequester = FocusRequester(),
            previousFocusRequester = FocusRequester(), nextFocusRequester = FocusRequester(), rowEntryFocusRequester = FocusRequester(),
            seekBarUpFocusRequester = null, trayOpenOn = null, onPlayPause = {}, onSeekBack = {}, onSeekForward = {}, onShowSubtitles = {},
            onHoldSubtitles = {}, onSubtitleHoldNoticeShown = {}, hideSourceNames = false, onShowAudio = {}, onShowEpisodes = {},
            onShowSources = {}, onToggleTray = {}, onCloseTray = {}, onStartOver = {}, onShowSpeed = {}, onShowSleepTimer = {},
            onShowChapters = {}, onToggleAspect = {}, onToggleStats = {}, onOpenExternalPlayer = {}, onSwitchEngine = {},
            onPlayNextEpisode = {}, onPlayPreviousEpisode = {}, onInteraction = {}, onHideControls = {}, onTopBandHeight = {}, pickedLogo = logo
        )
    }

    private fun logosAsked() = asked.filter { it == LOGO || it == PICKED_LOGO }

    @Test
    fun `both control layouts draw the picked logo, and the title's own when it goes`() {
        showControls(OsdControlsLayout.CENTRED)
        assertEquals(listOf(PICKED_LOGO), logosAsked())
        logo = null
        screen.settle()
        assertEquals(listOf(PICKED_LOGO, LOGO), logosAsked())
    }

    @Test
    fun `the minimal controls draw it too`() {
        showControls(OsdControlsLayout.MINIMAL)
        assertEquals(listOf(PICKED_LOGO), logosAsked())
        assertFalse(screen.shows("Sintel"))
    }

    @Test
    fun `a picked logo that does not load gives way to the title's own, then to its name`() {
        pickLoads = false
        ownLoads = false
        showControls(OsdControlsLayout.CENTRED)
        assertEquals(listOf(PICKED_LOGO, LOGO), logosAsked())
        assertTrue(screen.shows("Sintel"))
    }

    @Test
    fun `with the title as text a picked logo is not drawn`() {
        showControls(OsdControlsLayout.CENTRED, titleLogo = false)
        assertEquals(emptyList<String>(), logosAsked())
        assertTrue(screen.shows("Sintel"))
    }

    private companion object {
        const val BACKDROP = "https://addon.example/b.jpg"
        const val LOGO = "https://addon.example/l.png"
        const val PICKED_BACKDROP = "https://image.tmdb.org/t/p/w1280/backdrop1.jpg"
        const val PICKED_LOGO = "https://image.tmdb.org/t/p/w500/logopick1.jpg"
    }
}
