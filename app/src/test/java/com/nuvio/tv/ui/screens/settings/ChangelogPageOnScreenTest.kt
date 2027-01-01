package com.nuvio.tv.ui.screens.settings

import android.app.Application
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_LEFT
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.nuvio.tv.core.update.ChangelogRelease
import com.nuvio.tv.core.update.DownloadState
import com.nuvio.tv.core.update.ReleaseVideo
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 214: a release's whole notes can be reached with the D-pad, however long its What's new section is. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ChangelogPageOnScreenTest {

    @get:Rule
    val screen = ScreenHarness()

    private fun show(
        whatsNewLines: Int,
        noteLines: Int = 60,
        video: Boolean = true,
        direction: LayoutDirection = LayoutDirection.Ltr,
        updateCard: (@Composable () -> Unit)? = null
    ) {
        val release = ChangelogRelease(
            title = "Nuvio KE 1.5.0", versionName = "1.5.0", versionCode = 1554, publishedAt = null,
            whatsNew = (1..whatsNewLines).joinToString("\n") { "- **Point $it**: a line" },
            notes = (1..noteLines).joinToString("\n") { "- Note $it" },
            video = ReleaseVideo(url = "https://example.com/v.mp4", sizeBytes = 1L, posterUrl = null).takeIf { video }
        )
        screen.show {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                ChangelogReleasePage(
                    release = release, onPlayVideo = { _, _ -> }, onBack = {}, anchor = FocusRequester(),
                    updateCard = updateCard
                )
            }
        }
    }

    private fun focused(): Rect = checkNotNull(screen.focusedBounds()) { "nothing has the focus" }

    private fun assertOnVideo() = assertEquals("the video has the focus", VIDEO_HEIGHT_DP, focused().height, 10f)

    private fun assertOnNotes(minHeight: Float = 300f) =
        assertTrue("the notes have the focus and room: ${focused()}", focused().height > minHeight)

    /** Down to the last line and back up to the first, the focus staying in the box. */
    private fun assertScrollsThrough(minHeight: Float = 300f) {
        val (_, end) = screen.scrolled()
        assertTrue("there is more than fits", end > 0f)
        screen.press(KEYCODE_DPAD_DOWN, times = (end / STEP_PX).toInt() + 1)
        assertEquals("the last line", end, screen.scrolled().first, 0.5f)
        assertOnNotes(minHeight)
        screen.press(KEYCODE_DPAD_UP, times = (end / STEP_PX).toInt() + 1)
        assertEquals("the first line", 0f, screen.scrolled().first, 0.5f)
        assertOnNotes(minHeight)
    }

    private fun assertHintOnScreen() {
        val hint = screen.boundsOf("Up / Down scroll the notes \u00b7 Back: the list")
        assertNotNull("the key hint", hint)
        assertTrue("the key hint ends on screen: $hint", hint!!.bottom <= SCREEN_HEIGHT_DP)
    }

    // 1.5.0's What's new takes 14 lines beside the video, 1.3.0's 16.
    @Test
    fun `with 1_5_0's 14 lines, Right from the video reaches the notes and Down their last line`() {
        show(whatsNewLines = 14)
        assertOnVideo()
        assertHintOnScreen()
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnNotes()
        assertScrollsThrough()
        screen.press(KEYCODE_DPAD_LEFT)
        assertOnVideo()
    }

    @Test
    fun `a What's new longer than the screen leaves the notes just as reachable`() {
        show(whatsNewLines = 40)
        assertHintOnScreen()
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnNotes()
        assertScrollsThrough()
    }

    @Test
    fun `right to left, Left goes into the notes and Right back to the video`() {
        show(whatsNewLines = 16, direction = LayoutDirection.Rtl)
        assertOnVideo()
        screen.press(KEYCODE_DPAD_LEFT)
        assertOnNotes()
        assertScrollsThrough()
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnVideo()
    }

    @Test
    fun `without a video the notes have the first focus`() {
        show(whatsNewLines = 13, video = false)
        assertOnNotes()
        assertHintOnScreen()
        assertScrollsThrough()
    }

    @Test
    fun `a short entry has nothing to scroll and keeps the focus`() {
        show(whatsNewLines = 2, noteLines = 3)
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnNotes()
        assertEquals(0f, screen.scrolled().second, 0f)
        screen.press(KEYCODE_DPAD_DOWN)
        assertOnNotes()
        screen.press(KEYCODE_DPAD_LEFT)
        assertOnVideo()
    }

    @Test
    fun `Down from the video goes into the notes`() {
        show(whatsNewLines = 14)
        screen.press(KEYCODE_DPAD_DOWN)
        assertOnNotes()
    }

    @Test
    fun `with the download card, Down from the video is its button and Right the notes`() {
        show(whatsNewLines = 14, updateCard = { DownloadCard() })
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnNotes()
        screen.press(KEYCODE_DPAD_LEFT)
        screen.press(KEYCODE_DPAD_UP)
        assertOnVideo()
        screen.press(KEYCODE_DPAD_DOWN)
        assertTrue("the card's button: ${focused()}", focused().height < 60f)
    }

    @Test
    fun `with the download card and no video, Up from the notes is its button and Down the notes again`() {
        show(whatsNewLines = 14, video = false, updateCard = { DownloadCard() })
        assertOnNotes(minHeight = 150f)
        screen.press(KEYCODE_DPAD_UP)
        assertTrue("the card's button: ${focused()}", focused().height < 60f)
        screen.press(KEYCODE_DPAD_DOWN)
        assertScrollsThrough(minHeight = 150f)
    }

    @Test
    fun `a video without any text keeps the focus`() {
        show(whatsNewLines = 0, noteLines = 0)
        screen.press(KEYCODE_DPAD_DOWN)
        assertOnVideo()
        screen.press(KEYCODE_DPAD_RIGHT)
        assertOnVideo()
    }

    @Composable
    private fun DownloadCard() = UpdateDownloadCard(
        versionName = "1.5.0", releaseSize = 1L, download = DownloadState.Idle,
        onDownload = {}, onCancel = {}, onInstall = {}
    )

    private companion object {
        const val VIDEO_HEIGHT_DP = 191f
        const val SCREEN_HEIGHT_DP = 540f
        const val STEP_PX = 120f
    }
}
