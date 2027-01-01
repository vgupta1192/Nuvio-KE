package com.nuvio.tv.ui.screens.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.media3.common.text.Cue
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.core.player.PlayerRuntimeController
import com.nuvio.tv.core.player.SidecarSubtitle
import com.nuvio.tv.core.player.TrackInfo
import com.nuvio.tv.core.player.asTopBlock
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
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

/** Spec 222 X3-11: the second subtitle's button and page in the Subtitles panel, and where its line draws. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class SecondSubtitleOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val builtIn = TrackInfo(index = 0, name = "English", language = "eng", trackId = "1")
    private val dutch = Subtitle(id = "nl", url = "https://subs.example/nl.srt", lang = "nl", addonName = "Subs", addonLogo = null)
    private val urdu = Subtitle(id = "ur", url = "https://subs.example/ur.srt", lang = "ur", addonName = "Subs", addonLogo = null)
    private var second by mutableStateOf<Subtitle?>(null)
    private val note = "Shown smaller, at the top. Subtitles built into the video can't be second."

    private var main by mutableIntStateOf(0)

    private fun showPanel(mpv: Boolean = false) = screen.show {
        Box(Modifier.fillMaxSize()) {
            SubtitleSelectionOverlay(
                visible = true, internalTracks = listOf(builtIn), selectedInternalIndex = main,
                addonSubtitles = listOf(dutch, urdu), selectedAddonSubtitle = null, subtitleStyle = SubtitleStyleSettings(),
                isEditingHdrStyle = false, subtitleDelayMs = 0, installedSubtitleAddonOrder = emptyList(),
                isLoadingAddons = false, useLibass = false, isUsingMpv = mpv, playingFileName = null, accent = { Color.Red },
                onInternalTrackSelected = {}, onAddonSubtitleSelected = {}, onDisableSubtitles = {},
                onEvent = { if (it is PlayerEvent.OnSelectSecondSubtitle) second = it.subtitle },
                secondSubtitle = second, canBeSecondSubtitle = { it != dutch }
            )
        }
    }

    @Test
    fun `its page offers Off and what can be second, a pick shows at once and the button names it`() {
        showPanel()
        assertNotNull(screen.boundsOf("Off"))
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 3) // from English over None and Send from your phone
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(screen.boundsOf(note))
        assertNotNull(screen.boundsOf("Back to tracks"))
        assertNotNull(screen.boundsOf("Urdu"))
        assertNull("the main one, or a kind that cannot", screen.boundsOf("Dutch"))
        assertNull("built in", screen.boundsOf("English"))

        // The focus is on Off, the choice now.
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(urdu, second)
        assertNotNull("the page stays", screen.boundsOf(note))
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull("Off undoes it", second)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)

        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull(screen.boundsOf(note))
        val name = screen.boundsOf("Second subtitle")!!
        assertTrue("on the button", screen.boundsOf("Subtitle Style")!!.bottom < name.top)
        assertNotNull(screen.boundsOf("Urdu"))
    }

    @Test
    fun `with no main one, and on Libmpv, the button says why and does nothing`() {
        main = -1
        showPanel()
        assertNotNull(screen.boundsOf("Pick a main subtitle first"))
        assertNull(screen.boundsOf("Off"))
        screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 2) // from None over Send from your phone
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull(screen.boundsOf(note))

        // The automatic pick lands with the panel open (red team r2, minor).
        main = 0
        screen.settle()
        assertNull(screen.boundsOf("Pick a main subtitle first"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull(screen.boundsOf(note))
    }

    @Test
    fun `on Libmpv the engine is the reason`() {
        showPanel(mpv = true)
        assertNotNull(screen.boundsOf("Not with the Libmpv engine"))
    }

    @Test
    fun `its line sits 30 dp from the top, and clear of the controls' top band while they show`() {
        val sidecar = SidecarSubtitle()
        val controller = mockk<PlayerRuntimeController>(relaxed = true) {
            every { secondSidecar } returns sidecar
        }
        var band by mutableIntStateOf(0)
        screen.show {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                SecondSubtitleView(controller, SubtitleStyleSettings(), band, Modifier.fillMaxSize())
            }
        }
        val view = sidecar.viewRef!!.get()!!
        view.setCues(listOf(Cue.Builder().setText("IIIIIIIIIIIIIIII").build()).asTopBlock())
        screen.settle()
        fun top() = IntArray(2).also(view::getLocationInWindow)[1]
        assertEquals(30, top())
        assertTrue("${firstLitRow(view)}", firstLitRow(view) in 1..10)
        band = 70
        screen.settle()
        assertEquals("18 dp under it", 88, top())
        band = 0
        screen.settle()
        assertEquals(30, top())
        clearMocks(controller)
    }

    /** The first row of [view] with something bright in it. One drawing for the whole view: a bitmap a pixel eats gigabytes. */
    private fun firstLitRow(view: View): Int {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val row = IntArray(view.width)
        val first = (0 until view.height).firstOrNull { y ->
            bitmap.getPixels(row, 0, view.width, 0, y, view.width, 1)
            row.any { it and 0xFF > 0x80 }
        }
        bitmap.recycle()
        return first ?: -1
    }
}
