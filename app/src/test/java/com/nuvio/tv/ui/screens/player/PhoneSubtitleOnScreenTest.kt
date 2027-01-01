package com.nuvio.tv.ui.screens.player

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.core.player.SubtitleHoldNotice
import com.nuvio.tv.core.player.TrackInfo
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-09: Send from your phone in the Subtitles panel (stages phone-start, phone-scan, phone-done). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PhoneSubtitleOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private val address = "http://192.0.2.119:8220/s/7c02f4e19ab85d63c1e7409b2f8da356/"
    private val sent = Subtitle(
        id = "phone", url = "phone-subtitle:/a-1.srt", lang = "", addonName = "", addonLogo = null,
        releaseName = "Tears.of.Steel.ur.srt", localFile = "/a"
    )
    private fun addon(n: Int) =
        Subtitle(id = "ur-$n", url = "https://subs.example/ur-$n.srt", lang = "ur", addonName = "Subs", addonLogo = null)

    private var addons by mutableStateOf(emptyList<Subtitle>())
    private var loading by mutableStateOf(false)
    private var phone by mutableStateOf<Subtitle?>(null)
    private var selected by mutableStateOf<Subtitle?>(null)
    private var second by mutableStateOf<Subtitle?>(null)
    private var open by mutableStateOf(false)
    private var arrivals by mutableIntStateOf(0)
    private var tracks by mutableStateOf(emptyList<TrackInfo>())
    private var tracksListed by mutableStateOf(true)
    private var url by mutableStateOf<String?>(address)

    private fun showPanel() = screen.show {
        Box(Modifier.fillMaxSize()) {
            SubtitleSelectionOverlay(
                visible = true, internalTracks = tracks, selectedInternalIndex = -1,
                addonSubtitles = addons, selectedAddonSubtitle = selected, subtitleStyle = SubtitleStyleSettings(),
                isEditingHdrStyle = false, subtitleDelayMs = 0, installedSubtitleAddonOrder = emptyList(),
                isLoadingAddons = loading, useLibass = false, isUsingMpv = false, playingFileName = null, accent = { Color.Red },
                onInternalTrackSelected = {}, onAddonSubtitleSelected = { selected = it }, onDisableSubtitles = { selected = null },
                onEvent = { if (it is PlayerEvent.OnSelectSecondSubtitle) second = it.subtitle },
                secondSubtitle = second, canBeSecondSubtitle = { it != selected },
                phoneSubtitle = phone, phoneSubtitleArrivals = arrivals, phonePageOpen = open, phonePageUrl = url, onPhonePage = { open = it }, tracksListed = tracksListed
            )
        }
    }

    private fun up(times: Int = 1) = screen.press(KeyEvent.KEYCODE_DPAD_UP, times)
    private fun ok() = screen.press(KeyEvent.KEYCODE_DPAD_CENTER)

    @Test
    fun `with nothing found the panel says so once the list is whole, and the button opens the page`() {
        loading = true
        showPanel()
        assertNull(screen.boundsOf("No subtitles found for this one."))
        loading = false
        screen.settle()
        assertNotNull(screen.boundsOf("No subtitles found for this one."))
        assertNull(screen.boundsOf("Quicker: hold the Subtitles button"))

        up() // from None
        ok()
        assertTrue(open)
        assertNotNull(screen.boundsOf("Scan, then pick a subtitle file"))
        assertNotNull(screen.boundsOf(address))
        assertNull(screen.boundsOf("None"))
        val back = screen.boundsOf("Back to tracks")!!
        assertEquals("its ring shows", 0xFFFFFFFF.toInt(), screen.pixel(750, back.top.toInt() - 8))
        ok() // the focus is on Back to tracks
        assertFalse(open)
        assertNotNull(screen.boundsOf("None"))
        up()
        ok()
        assertTrue("the focus went back to the list", open)
    }

    @Test
    fun `opened before the player has listed its tracks, it takes them in when they come and claims nothing before`() {
        tracksListed = false
        showPanel()
        assertNull(screen.boundsOf("No subtitles found for this one."))
        tracks = listOf(TrackInfo(index = 0, name = "English", language = "eng", trackId = "1"))
        tracksListed = true
        screen.settle()
        assertNotNull(screen.boundsOf("English"))
        assertNull(screen.boundsOf("No subtitles found for this one."))
        up()
        ok()
        assertTrue("the focus is on None", open)
    }

    @Test
    fun `a file the start only finds is not ticked, and a rebuild leaves the tick where it is`() {
        addons = listOf(addon(1))
        selected = addons.first()
        tracks = listOf(TrackInfo(index = 0, name = "English", language = "eng", trackId = "1"))
        showPanel()
        val picked = selected
        phone = sent
        // The start empties what the player showed; the addon one comes back later.
        tracks = emptyList()
        selected = null
        screen.settle()
        assertNotNull(screen.boundsOf("English"))
        tracks = listOf(TrackInfo(index = 0, name = "English", language = "eng", trackId = "1"))
        screen.settle()
        ok()
        assertEquals("still on its row", picked, selected)
    }

    @Test
    fun `Back from the page finds the picked row, however far down it is`() {
        addons = List(20, ::addon)
        selected = addons[14]
        showPanel()
        up(times = 16) // over the rows, None, to Send from your phone
        ok()
        assertTrue(open)
        ok()
        assertFalse(open)
        val before = selected
        selected = null
        ok() // on the row that was picked, not on another
        assertEquals(before, selected)
    }

    @Test
    fun `with no network the page has only the Wi-Fi line and Back`() {
        url = null
        open = true
        showPanel()
        assertNotNull(screen.boundsOf("Your phone must be on the same Wi-Fi as this TV."))
        assertNull(screen.boundsOf("Scan, then pick a subtitle file"))
        ok()
        assertFalse(open)
    }

    @Test
    fun `a file that arrives is the first row, ticked and focused, however far the list was scrolled`() = arrives(backFirst = false)

    @Test
    fun `also when Back closed the page while the TV was checking it`() = arrives(backFirst = true)

    private fun arrives(backFirst: Boolean) {
        addons = List(20, ::addon)
        selected = addons.last()
        showPanel()
        open = true
        screen.settle()
        if (backFirst) {
            open = false
            screen.settle()
        }
        // As the player does it: the file, the pick (on Libmpv only once it has loaded), the page closed.
        phone = sent
        arrivals++
        open = false
        screen.settle()
        val row = screen.boundsOf("From your phone")!!
        assertNotNull(screen.boundsOf("Tears.of.Steel.ur.srt"))
        assertTrue(screen.boundsOf("None")!!.bottom < row.top)
        assertTrue(row.bottom < screen.boundsOf("Subs")!!.top)

        // The focus is on it: Up is None, Down again and OK picks it.
        up()
        ok()
        assertNull(selected)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        ok()
        assertEquals(sent, selected)
    }

    @Test
    fun `it can be the second subtitle, and the button names it`() {
        phone = sent
        addons = listOf(addon(1))
        selected = addons.first()
        showPanel()
        assertNotNull("one row for it", screen.boundsOf("From your phone"))
        up(4) // Urdu, From your phone, None, Send, Second
        ok()
        assertNotNull(screen.boundsOf("From your phone"))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN) // from Off
        ok()
        assertEquals(sent, second)
        up(2)
        ok()
        val button = screen.boundsOf("Second subtitle")!!
        assertTrue("the button's value", screen.boundsOf("From your phone")!!.top < button.bottom)
    }

    @Test
    fun `the hold's message names it`() {
        var detail = ""
        screen.show { detail = subtitleHoldDetail(SubtitleHoldNotice.On(addon = sent), hideSourceNames = false) }
        assertEquals("From your phone", detail)
    }
}
