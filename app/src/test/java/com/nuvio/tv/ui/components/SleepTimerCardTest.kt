package com.nuvio.tv.ui.components

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.nuvio.tv.core.player.SleepPlay
import com.nuvio.tv.core.player.SleepTarget
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.player.SleepTimerState
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.SleepCardKeys.Answer
import com.nuvio.tv.ui.components.SleepCardKeys.Dpad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-01, stage sleep-warning: the card's keys, alone and on the real window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class SleepTimerCardTest {

    @get:Rule
    val screen = ScreenHarness()

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val timer = SleepTimer(scope) { scheduler.currentTime }
    private val film = object : SleepTarget {
        override fun sleepPlay() = SleepPlay.MustStop
        override fun sleepStop() = Unit
    }
    private var answered = 0

    @After
    fun tearDown() = scope.cancel()

    private fun lastMinute(secondsIn: Long = 0) {
        timer.attach(film)
        timer.setMinutes(30)
        scheduler.advanceTimeBy((29 * 60 + secondsIn) * 1_000)
        scheduler.runCurrent()
        screen.show {
            Box(Modifier.fillMaxSize().focusable()) {
                SleepTimerCardHost(timer, film, accent = { Color.Yellow }, onKeyAnswer = { answered++ })
            }
        }
    }

    private val minutes get() = (timer.state.value as? SleepTimerState.At)?.minutes

    @Test
    fun `it counts down, and OK gives 15 more minutes`() {
        lastMinute(secondsIn = 12)
        assertTrue(screen.shows("SLEEP TIMER") && screen.shows("Stopping in 48 seconds"))
        assertTrue(screen.shows("15 more minutes") && screen.shows("Turn off timer"))
        screen.press(KeyEvent.KEYCODE_VOLUME_UP)
        assertEquals(30, minutes)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(15, minutes)
        assertEquals(1, answered)
        assertFalse(screen.shows("Turn off timer"))
    }

    @Test
    fun `Right then OK turns it off`() {
        lastMinute()
        screen.press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(30, minutes)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(SleepTimerState.Off, timer.state.value)
    }

    @Test
    fun `Back gives more time, and so does any other key`() {
        for (key in listOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_REWIND
        )) {
            val keys = SleepCardKeys()
            val dpad = Dpad.START.takeIf { key == KeyEvent.KEYCODE_DPAD_LEFT }
            assertEquals(Answer.NONE, keys.handle(key, KeyEvent.ACTION_DOWN, 0, dpad))
            assertEquals(Answer.MORE, keys.handle(key, KeyEvent.ACTION_UP, 0, dpad))
        }
        lastMinute()
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(15, minutes)
        assertEquals(1, answered)
    }

    @Test
    fun `a key already held as the card comes up answers nothing`() {
        val keys = SleepCardKeys()
        val ok = KeyEvent.KEYCODE_DPAD_CENTER
        assertEquals(Answer.NONE, keys.handle(ok, KeyEvent.ACTION_DOWN, 3, null))
        assertEquals(Answer.NONE, keys.handle(ok, KeyEvent.ACTION_UP, 0, null))
        assertEquals(Answer.NONE, keys.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP, 0, null))
        keys.handle(ok, KeyEvent.ACTION_DOWN, 0, null)
        assertEquals(Answer.MORE, keys.handle(ok, KeyEvent.ACTION_UP, 0, null))
    }

    @Test
    fun `a move answers at once and its release nothing`() {
        val keys = SleepCardKeys()
        val right = KeyEvent.KEYCODE_DPAD_RIGHT
        val left = KeyEvent.KEYCODE_DPAD_LEFT
        assertEquals(Answer.FOCUS_OFF, keys.handle(right, KeyEvent.ACTION_DOWN, 0, Dpad.END))
        assertEquals(Answer.NONE, keys.handle(right, KeyEvent.ACTION_UP, 0, Dpad.END))
        assertEquals(Answer.FOCUS_MORE, keys.handle(left, KeyEvent.ACTION_DOWN, 0, Dpad.START))
        assertEquals(Answer.NONE, keys.handle(left, KeyEvent.ACTION_DOWN, 1, Dpad.START))
        assertEquals(Answer.NONE, keys.handle(left, KeyEvent.ACTION_UP, 0, Dpad.START))
    }
}
