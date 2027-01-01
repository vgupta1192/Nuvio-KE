package com.nuvio.tv.livetv.ui

import android.app.Application
import android.view.KeyEvent
import com.nuvio.tv.core.player.SleepTimerState
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import io.mockk.every
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-01, stages sleep-live-*: the timer in the channel options, its card, and Live TV after it stopped. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class LiveTvSleepTimerTest {

    @get:Rule
    val screen = ScreenHarness()

    @get:Rule
    val tmp = TemporaryFolder()

    private val live by lazy { LiveTvContentFixture(screen, tmp.root) }
    private var tunes = mutableListOf<String>()

    @After
    fun clearPlayer() = live.clear()

    private fun open(view: LiveTvView = LiveTvView.LIST) {
        val player = live.player
        every { player.tune(any()) } answers {
            live.tune.value = LiveTuneState.Playing(firstArg())
            tunes += live.tune.value.channel!!.key
        }
        every { player.stop() } answers { live.tune.value = LiveTuneState.Idle }
        live.open(count = 3, filter = LiveTvFilter.Favorites, view = view)
        live.vm.resumePreview()
        screen.settle()
    }

    private fun key(code: Int, times: Int = 1) = screen.press(code, times)

    private fun runOut() {
        assertTrue(live.sleepTimer.state.value is SleepTimerState.At)
        live.advance(Duration.ofMinutes(15))
        screen.settle()
    }

    /** The channel list is gone (its panel over the picture lists none of the others by itself). */
    private val fullScreen get() = screen.boundsOf(live.name(3)) == null
    private val box get() = screen.shows("Stopped by the sleep timer")

    @Test
    fun `hold OK sets a time over full screen, and at the end the list waits on Play`() {
        open()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(fullScreen)
        screen.hold(KeyEvent.KEYCODE_DPAD_CENTER, repeats = 12)
        assertTrue(screen.shows("Sleep timer") && screen.shows("Off"))
        // Hide channel is last; the sleep timer sits just above it.
        key(KeyEvent.KEYCODE_DPAD_DOWN, times = 8)
        key(KeyEvent.KEYCODE_DPAD_UP)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(screen.shows("SLEEP TIMER") && screen.shows("90 minutes"))
        // Back changes nothing; the page opens on Off.
        key(KeyEvent.KEYCODE_BACK)
        assertEquals(SleepTimerState.Off, live.sleepTimer.state.value)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(15, (live.sleepTimer.state.value as SleepTimerState.At).minutes)
        assertFalse("back on the row", screen.shows("90 minutes"))
        val before = tunes.size

        live.advance(Duration.ofMinutes(14))
        screen.settle()
        assertTrue("the card", screen.shows("Turn off timer"))
        assertFalse("the panel closed for it", screen.shows("Hide channel"))
        live.advance(Duration.ofMinutes(1))
        screen.settle()
        assertFalse(screen.shows("Turn off timer") || fullScreen)
        assertTrue(box)
        // Leaving and coming back starts nothing, nor does moving in the list.
        live.vm.stopPreview()
        live.vm.resumePreview()
        screen.settle()
        assertEquals(before, tunes.size)
        assertTrue(box)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("Play brings the channel back", before + 1, tunes.size)
        assertFalse(box)
        assertFalse(fullScreen)
        // Its focus is back in the list, which previews again.
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("k2", tunes.last())
    }

    @Test
    fun `moving in the list after the stop tunes nothing until a channel is pressed`() {
        open()
        live.sleepTimer.setMinutes(15)
        runOut()
        assertTrue(box)
        val before = tunes.size
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(before, tunes.size)
        assertTrue(box)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("k2", tunes.last())
        assertTrue(fullScreen)
        assertFalse(box)
    }

    @Test
    fun `in the guide the channel's row has the focus and OK plays it`() {
        open(view = LiveTvView.GUIDE)
        live.sleepTimer.setMinutes(15)
        runOut()
        assertFalse(box)
        val before = tunes.size
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(before + 1, tunes.size)
        assertTrue(fullScreen)
    }

    @Test
    fun `Up on the card gives time and does not change the channel`() {
        open()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        live.sleepTimer.setMinutes(15)
        live.advance(Duration.ofMinutes(14))
        screen.settle()
        val before = tunes.size
        key(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(before, tunes.size)
        assertFalse(screen.shows("Turn off timer"))
        assertTrue(fullScreen)
        assertTrue(live.sleepTimer.state.value is SleepTimerState.At)
    }
}
