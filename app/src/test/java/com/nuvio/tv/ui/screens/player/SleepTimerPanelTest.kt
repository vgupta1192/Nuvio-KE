package com.nuvio.tv.ui.screens.player

import android.app.Application
import android.view.KeyEvent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.nuvio.tv.core.player.PlaybackTimelineState
import com.nuvio.tv.core.player.SleepChoice
import com.nuvio.tv.core.player.SleepPlay
import com.nuvio.tv.core.player.SleepTarget
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-01, stage sleep-choose. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class SleepTimerPanelTest {

    @get:Rule
    val screen = ScreenHarness()

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val timer = SleepTimer(scope) { scheduler.currentTime }
    private val picked = mutableListOf<SleepChoice>()
    private var visible by mutableStateOf(true)

    @After
    fun tearDown() = scope.cancel()

    private fun show(episode: Boolean) = screen.show {
        SleepTimerPanel(
            visible = visible, timer = timer, episode = episode,
            timeline = MutableStateFlow(PlaybackTimelineState(3_600_000L, 7_200_000L)), playbackSpeed = 1f,
            onPick = { picked += it }, modifier = Modifier.fillMaxSize()
        )
    }

    private fun reopen() {
        visible = false
        screen.settle()
        visible = true
        screen.settle()
    }

    @Test
    fun `it opens on the current choice, each time it opens`() {
        show(episode = true)
        assertTrue(screen.shows("SLEEP TIMER") && screen.shows("15 minutes") && screen.shows("End of this episode"))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        timer.setMinutes(60)
        reopen()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        timer.setEndOfTitle(object : SleepTarget {
            override fun sleepPlay() = SleepPlay.MustStop
            override fun sleepStop() = Unit
        })
        reopen()
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(SleepChoice.Off, SleepChoice.Minutes(60), SleepChoice.EndOfEpisode), picked)
    }

    @Test
    fun `a film has no end of this episode`() {
        show(episode = false)
        assertTrue(screen.shows("90 minutes"))
        assertFalse(screen.shows("End of this episode"))
    }

    @Test
    fun `the end on the clock follows the speed, and is unknown without a length`() {
        val timeline = PlaybackTimelineState(currentPosition = 60_000L, duration = 180_000L)
        assertEquals(1_120_000L, endsAtMs(timeline, 1f, 1_000_000L))
        assertEquals(1_060_000L, endsAtMs(timeline, 2f, 1_000_000L))
        assertNull(endsAtMs(PlaybackTimelineState(), 1f, 1_000_000L))
    }
}
