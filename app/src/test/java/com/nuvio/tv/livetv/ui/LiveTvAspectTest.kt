package com.nuvio.tv.livetv.ui

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.VideoSize
import androidx.media3.ui.R as Media3R
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.SubtitleBox
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 225 D5 (stages E1, E2): the picture takes its channel's shape in full screen and no other. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class LiveTvAspectTest {

    @get:Rule
    val screen = ScreenHarness()

    private val fake = FakePicturePlayer(screen)

    private var channel by mutableStateOf<String?>("news")
    private var aspects by mutableStateOf(mapOf("news" to AspectMode.FULL_SCREEN, "kids" to AspectMode.STRETCH))
    private var fullScreen by mutableStateOf(true)
    private var showing by mutableStateOf(true)

    @Before
    fun show() {
        screen.show {
            if (showing) LiveTvPlayerView(
                player = fake.player,
                keepScreenOn = true,
                subtitleStyle = SubtitleStyleSettings(),
                subtitleBox = SubtitleBox(),
                subtitlesAside = 0.dp,
                channelKey = channel,
                aspects = if (fullScreen) aspects else emptyMap(),
                modifier = if (fullScreen) Modifier.fillMaxSize() else Modifier.size(320.dp, 180.dp)
            )
        }
    }

    /** The picture goes first: what it tells the player on its way out would stay in the mock, view and all. */
    @After
    fun clear() {
        showing = false
        screen.settle()
        fake.clear()
    }

    private fun sized(width: Int, height: Int) = fake.sized(VideoSize(width, height))

    private val frame: View get() = fake.frame

    private fun assertScale(x: Float, y: Float) {
        assertEquals("x", x, frame.scaleX, 0.01f)
        assertEquals("y", y, frame.scaleY, 0.01f)
    }

    /** What the picture covers of the 960x540 screen, scale included. */
    private fun assertCovers(width: Float, height: Float) {
        assertEquals("width", width, frame.width * frame.scaleX, 3f)
        assertEquals("height", height, frame.height * frame.scaleY, 3f)
    }

    @Test
    fun `a 4 by 3 channel set to Crop fills the screen without distortion, and Fit is whole again`() {
        sized(720, 540)
        fake.firstFrame()
        assertCovers(960f, 720f)
        aspects = emptyMap()
        screen.settle()
        assertCovers(720f, 540f)
        aspects = mapOf("news" to AspectMode.STRETCH)
        screen.settle()
        assertCovers(960f, 540f)
    }

    @Test
    fun `the small picture stays whole, back in full screen the shape returns`() {
        sized(720, 540)
        fake.firstFrame()
        fullScreen = false
        screen.settle()
        assertScale(1f, 1f)
        fullScreen = true
        screen.settle()
        assertCovers(960f, 720f)
    }

    @Test
    fun `a zap's last frame keeps its shape until the next channel's first frame`() {
        sized(720, 540)
        fake.firstFrame()
        channel = "kids"
        screen.settle()
        assertCovers(960f, 720f)
        fake.sized(VideoSize.UNKNOWN) // the stop between two streams
        assertCovers(960f, 720f)
        sized(720, 540)
        fake.firstFrame()
        assertCovers(960f, 540f)
        channel = "art" // no shape of its own
        sized(720, 540)
        fake.firstFrame()
        assertCovers(720f, 540f)
    }

    @Test
    fun `a stream that changes its size is fitted again`() {
        sized(720, 540)
        fake.firstFrame()
        sized(1920, 1080)
        assertCovers(960f, 540f)
        fake.sized(VideoSize(720, 576, 16f / 11f)) // flagged wide, not square pixels: about 1.82
        assertTrue(frame.width * frame.scaleX > 960f && frame.height * frame.scaleY >= 537f)
    }

    @Test
    fun `subtitles are outside the scaled picture`() {
        val subtitles = WindowInspector.getGlobalWindowViews().firstNotNullOf { it.findViewById<View>(Media3R.id.exo_subtitles) }
        assertTrue(generateSequence(subtitles.parent) { it.parent }.none { it === frame as ViewGroup })
    }
}
