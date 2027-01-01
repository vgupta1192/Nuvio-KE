package com.nuvio.tv.livetv.ui

import android.app.Application
import android.graphics.Color
import android.view.KeyEvent
import androidx.media3.common.VideoSize
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.RoundedSubtitleBox
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.livetv.data.LiveChannelChoice
import com.nuvio.tv.livetv.player.FailureKind
import com.nuvio.tv.livetv.player.LiveFailure
import com.nuvio.tv.livetv.player.LiveTrackId
import com.nuvio.tv.livetv.player.LiveTracks
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.marquee.FACT_SEPARATOR
import com.nuvio.tv.ui.util.bidiIsolate
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 225 D3 (stages C1-C3): holding OK in full screen opens the options, with the playing channel's subtitles and sound tracks. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class FullScreenOptionsTest {

    @get:Rule
    val screen = ScreenHarness()

    @get:Rule
    val tmp = TemporaryFolder()

    private val live by lazy { LiveTvContentFixture(screen, tmp.root) }

    @After
    fun clearPlayer() = live.clear()

    private val english = LiveTrackId("English", "en")
    private val french = LiveTrackId(null, "fr")

    private fun openFullScreen(tracks: LiveTracks = LiveTracks.NONE) {
        val player = live.player // made here: the fixture's own mocks cannot be recorded inside every { }
        every { player.tune(any()) } answers { live.tune.value = LiveTuneState.Playing(firstArg()) }
        every { player.pickSubtitle(any()) } answers { live.tracks.update { it.copy(subtitle = firstArg()) } }
        every { player.pickAudio(any()) } answers { live.tracks.update { it.copy(audio = firstArg()) } }
        live.tracks.value = tracks
        live.open(count = 3, filter = LiveTvFilter.Favorites)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(screen.shows("HOLD OK") && screen.shows("Options"))
    }

    private fun hold() = screen.hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 12)

    private fun optionsOf(n: Int) = screen.shows(bidiIsolate(live.name(n).uppercase()) + FACT_SEPARATOR + "CH $n")

    private fun page(title: String, n: Int) = screen.shows(title + FACT_SEPARATOR + bidiIsolate(live.name(n).uppercase()))

    private fun listOpen() = screen.shows("Hides after 8 s")

    @Test
    fun `holding OK opens the options and nothing else, a press still opens the list`() {
        openFullScreen()
        hold()
        assertTrue(optionsOf(1))
        assertFalse(listOpen())
        assertTrue(screen.shows("Remove from Favorites")) // the hold's release pressed nothing
        screen.press(KeyEvent.KEYCODE_BACK)
        assertFalse(optionsOf(1))
        assertFalse(listOpen())
        // Focus is back on the picture: the next press and the next hold both answer.
        hold()
        assertTrue(optionsOf(1))
        screen.press(KeyEvent.KEYCODE_BACK)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(listOpen())
    }

    @Test
    fun `subtitles show from one track, audio from two`() {
        openFullScreen()
        hold()
        assertFalse(screen.shows("Subtitles") || screen.shows("Audio"))
        live.tracks.value = LiveTracks(audios = listOf(english), audio = english)
        screen.settle()
        assertFalse(screen.shows("Subtitles") || screen.shows("Audio"))
        live.tracks.value = LiveTracks(subtitles = listOf(french), audios = listOf(english, french), audio = english)
        screen.settle()
        assertTrue(screen.shows("Subtitles") && screen.shows("Off"))
        assertTrue(screen.shows("Audio") && screen.shows("English"))
    }

    @Test
    fun `the options opened from the list have neither`() {
        openFullScreen(LiveTracks(subtitles = listOf(english), audios = listOf(english, french), audio = english))
        screen.press(KeyEvent.KEYCODE_BACK)
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(optionsOf(1))
        assertFalse(screen.shows("Subtitles") || screen.shows("Audio"))
    }

    @Test
    fun `OK switches at once and the page stays, Back returns to its row`() {
        openFullScreen(LiveTracks(subtitles = listOf(english, french), audios = listOf(english, french), audio = english))
        hold()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(page("SUBTITLES", 1))
        assertTrue(screen.shows("Until you change channel."))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(french, live.tracks.value.subtitle)
        assertTrue(page("SUBTITLES", 1))
        screen.press(KeyEvent.KEYCODE_BACK)
        assertTrue(optionsOf(1) && screen.shows("French"))
        // On the Subtitles row again, whose page now opens on the pick: two up is Off.
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull(live.tracks.value.subtitle)
        screen.press(KeyEvent.KEYCODE_BACK)
        // The sound tracks have no Off.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(page("AUDIO", 1))
        assertFalse(screen.shows("Off"))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(french, live.tracks.value.audio)
    }

    /** The Audio page over [tracks], each with its sound format where known. */
    private fun openAudioPage(vararg tracks: Pair<LiveTrackId, String?>) {
        val formats = tracks.mapNotNull { (id, format) -> format?.let { id to it } }.toMap()
        openFullScreen(LiveTracks(audios = tracks.map { it.first }, audio = tracks.first().first, audioFormats = formats))
        hold()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(page("AUDIO", 1))
    }

    @Test
    fun `sound tracks named alike say their format, one of unknown format its name alone`() {
        // Alike as shown: one by its label, one by its language.
        openAudioPage(
            english to "AAC Stereo", LiveTrackId(null, "en") to "AC-3 5.1", LiveTrackId("English", "en", 1) to null, french to "AAC Stereo"
        )
        assertTrue(screen.shows(bidiIsolate("English") + FACT_SEPARATOR + "AAC Stereo"))
        assertTrue(screen.shows(bidiIsolate("English") + FACT_SEPARATOR + "AC-3 5.1"))
        assertTrue(screen.shows("English"))
        assertTrue(screen.shows("French"))
    }

    @Test
    fun `sound tracks with different names keep them bare`() {
        openAudioPage(english to "AAC Stereo", french to "AC-3 5.1")
        assertTrue(screen.shows("English") && screen.shows("French"))
    }

    @Test
    fun `a stream without the choice closes its page, which stays closed`() {
        val tracks = LiveTracks(subtitles = listOf(english))
        openFullScreen(tracks)
        hold()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        live.tracks.value = LiveTracks.NONE
        screen.settle()
        assertTrue(optionsOf(1))
        live.tracks.value = tracks
        screen.settle()
        assertTrue(optionsOf(1))
        // Focus is on the first row, so Subtitles is one down; it leaves under focus and the first row takes it.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        live.tracks.value = LiveTracks.NONE
        screen.settle()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(screen.shows("Add to Favorites"))
    }

    @Test
    fun `a next stream with fewer tracks keeps the page and its focus`() {
        openFullScreen(LiveTracks(subtitles = listOf(english, french, LiveTrackId("Arabic", "ar"))))
        hold()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 3)
        live.tracks.value = LiveTracks(subtitles = listOf(english))
        screen.settle()
        assertTrue(page("SUBTITLES", 1))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(english, live.tracks.value.subtitle)
    }

    @Test
    fun `a hold with no options to open presses nothing`() {
        openFullScreen()
        runBlocking { live.hidden.setHidden("k1", true) } // the playing channel leaves the lineup
        screen.settle()
        hold()
        assertFalse(optionsOf(1) || listOpen())
        live.tune.value = unavailable()
        screen.settle()
        hold()
        verify(exactly = 0) { live.player.retry() }
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        verify(exactly = 1) { live.player.retry() }
    }

    private fun unavailable() = LiveTuneState.Unavailable(
        live.tune.value.channel!!, tried = 1, streams = 1, failure = LiveFailure(FailureKind.NETWORK), atMs = 0L
    )

    @Test
    fun `Aspect ratio applies at once and the page stays, the channel alone remembers it`() {
        openFullScreen()
        hold()
        assertTrue(screen.shows("Aspect ratio") && screen.shows("Fit (Original)"))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(page("ASPECT RATIO", 1))
        assertTrue(screen.shows(bidiIsolate(live.name(1)) + " remembers this."))
        val names = listOf("Fit (Original)", "Crop", "Stretch", "Slight Zoom", "Cinema Zoom", "Fit Height", "Fit Width")
        assertTrue(names.all(screen::shows))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(mapOf("k1" to AspectMode.FULL_SCREEN), live.aspects.modes.value)
        assertTrue(page("ASPECT RATIO", 1))
        // Back on its row, which says the new shape; the page opens on it: one up is Fit.
        screen.press(KeyEvent.KEYCODE_BACK)
        assertTrue(optionsOf(1) && screen.shows("Crop"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(live.aspects.modes.value.isEmpty())
    }

    @Test
    fun `the picture takes its channel's shape in full screen and is whole in the preview`() {
        val fake = FakePicturePlayer(screen)
        live.picture.value = fake.player
        runBlocking { live.aspects.set("k1", AspectMode.STRETCH) }
        openFullScreen()
        fake.sized(VideoSize(720, 540))
        fake.firstFrame()
        assertEquals(4f / 3f, fake.frame.scaleX, 0.01f)
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(1f, fake.frame.scaleX, 0.001f)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(4f / 3f, fake.frame.scaleX, 0.01f)
        // The next channel has no shape of its own.
        screen.press(KeyEvent.KEYCODE_CHANNEL_UP)
        fake.firstFrame()
        assertEquals("k2", live.tune.value.channel?.key)
        assertEquals(1f, fake.frame.scaleX, 0.001f)
        live.picture.value = null
        screen.settle()
        fake.clear()
    }

    @Test
    fun `subtitles draw the viewer's background corners, in full screen, the preview and after a change`() {
        val fake = FakePicturePlayer(screen)
        live.picture.value = fake.player
        fun look(corners: SubtitleBoxCorners) = SubtitleStyleSettings(backgroundColor = Color.RED, boxCorners = corners)
        live.subtitleStyle.value = look(SubtitleBoxCorners.ROUND)
        openFullScreen()
        assertEquals(RoundedSubtitleBox(Color.RED, SubtitleBoxCorners.ROUND, underOutline = true), live.subtitleBox.rounded)
        live.subtitleStyle.value = look(SubtitleBoxCorners.SHARP)
        screen.settle()
        assertNull(live.subtitleBox.rounded) // Media3 draws a Sharp box itself
        screen.press(KeyEvent.KEYCODE_BACK)
        live.subtitleStyle.value = look(SubtitleBoxCorners.SLIGHT)
        screen.settle()
        assertEquals(SubtitleBoxCorners.SLIGHT, live.subtitleBox.rounded?.corners)
        live.picture.value = null
        screen.settle()
        fake.clear()
    }

    @Test
    fun `Aspect ratio is for full screen only`() {
        openFullScreen()
        screen.press(KeyEvent.KEYCODE_BACK)
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(optionsOf(1))
        assertFalse(screen.shows("Aspect ratio"))
    }

    @Test
    fun `a profile with chosen channels does not change the picture for everyone`() {
        live.profile.value = 2
        runBlocking { live.limits.write(2, LiveChannelChoice(limited = true, channels = setOf("k1"))) }
        openFullScreen()
        hold()
        assertTrue(optionsOf(1))
        assertFalse(screen.shows("Aspect ratio") || screen.shows("Hide channel"))
    }

    @Test
    fun `hiding the channel returns to the list on the next row`() {
        openFullScreen()
        hold()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 5)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull(screen.boundsOf(live.name(1)))
        assertNotNull(screen.boundsOf(live.name(3))) // the list, not full screen
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(optionsOf(2))
    }

    @Test
    fun `holding OK on Retry opens the options and does not retry`() {
        openFullScreen()
        live.tune.value = unavailable()
        screen.settle()
        hold()
        assertTrue(optionsOf(1))
        screen.press(KeyEvent.KEYCODE_BACK)
        verify(exactly = 0) { live.player.retry() }
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        verify(exactly = 1) { live.player.retry() }
    }
}
