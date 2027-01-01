package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.SleepTimerState.At
import com.nuvio.tv.core.player.SleepTimerState.EndOfTitle
import com.nuvio.tv.core.player.SleepTimerState.Off
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 222 X3-01: the sleep timer on a fake clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {

    private class FakeTarget(var play: SleepPlay) : SleepTarget {
        val calls = mutableListOf<String>()
        override fun sleepPlay() = play
        override fun onSleepCard(shown: Boolean) {
            calls += if (shown) "card" else "gone"
        }

        override fun sleepStop() {
            calls += "stop"
        }
    }

    /** Time the TV slept through: the clock runs on, the waits do not. */
    private var slept = 0L

    private fun test(block: suspend TestScope.(SleepTimer) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val timer = SleepTimer(backgroundScope) { currentTime + slept }
        block(timer)
    }

    private fun TestScope.pass(seconds: Long) {
        testScheduler.advanceTimeBy(seconds * 1_000)
        testScheduler.runCurrent()
    }

    private val minute = 60L

    @Test
    fun `the last minute counts down on the card, then it stops once`() = test { timer ->
        val film = FakeTarget(SleepPlay.MustStop)
        timer.attach(film)
        timer.setMinutes(15)
        assertEquals(At(15 * 60_000L, 15), timer.state.value)
        assertEquals(1_000_000L + 15 * 60_000L, timer.stopsAtMs(1_000_000L))
        pass(14 * minute - 1)
        assertNull(timer.card.value)
        assertFalse(timer.endsWithThisTitle(film))
        pass(1)
        assertEquals(SleepCard(film, 60), timer.card.value)
        assertTrue(timer.endsWithThisTitle(film))
        pass(12)
        assertEquals(48, timer.card.value?.secondsLeft)
        pass(47)
        assertEquals(1, timer.card.value?.secondsLeft)
        assertEquals(listOf("card"), film.calls)
        pass(1)
        assertNull(timer.card.value)
        assertEquals(Off, timer.state.value)
        pass(60 * minute)
        assertEquals(listOf("card", "stop"), film.calls)
    }

    @Test
    fun `another time replaces the first, 15 more counts from the press, off ends it`() = test { timer ->
        val film = FakeTarget(SleepPlay.MustStop)
        timer.attach(film)
        timer.setMinutes(90)
        pass(minute)
        timer.setMinutes(30)
        pass(29 * minute + 20)
        assertEquals(40, timer.card.value?.secondsLeft)
        timer.setMinutes(SleepTimer.MORE_MINUTES)
        assertNull(timer.card.value)
        assertEquals(At((1 + 29 + 15) * 60_000L + 20_000L, 15), timer.state.value)
        pass(14 * minute)
        assertEquals(60, timer.card.value?.secondsLeft)
        timer.turnOff()
        pass(60 * minute)
        assertEquals(Off, timer.state.value)
        assertEquals(listOf("card", "gone", "card", "gone"), film.calls)
    }

    @Test
    fun `with nothing playing it just ends`() = test { timer ->
        timer.setMinutes(15)
        pass(15 * minute)
        assertEquals(Off, timer.state.value)
        val failed = FakeTarget(SleepPlay.Nothing)
        timer.attach(failed)
        timer.setMinutes(15)
        pass(15 * minute)
        assertEquals(Off, timer.state.value)
        assertEquals(emptyList<String>(), failed.calls)
    }

    @Test
    fun `ten minutes left or less plays to its end without a card`() = test { timer ->
        val film = FakeTarget(SleepPlay.EndsIn(11 * 60_000L))
        timer.attach(film)
        timer.setMinutes(15)
        pass(14 * minute)
        assertNull(timer.card.value)
        assertTrue("nothing follows it", timer.endsWithThisTitle(film))
        film.play = SleepPlay.EndsIn(10 * 60_000L)
        pass(minute)
        assertEquals(EndOfTitle(film), timer.state.value)
        assertEquals(emptyList<String>(), film.calls)
        assertTrue(timer.endsWithThisTitle(film))
        assertFalse(timer.endsWithThisTitle(FakeTarget(SleepPlay.MustStop)))
    }

    @Test
    fun `a moment more than ten minutes left gets the card`() = test { timer ->
        val film = FakeTarget(SleepPlay.EndsIn(11 * 60_000L + 1))
        timer.attach(film)
        timer.setMinutes(15)
        pass(14 * minute)
        assertEquals(60, timer.card.value?.secondsLeft)
    }

    @Test
    fun `a card due late still gets its whole minute`() = test { timer ->
        val film = FakeTarget(SleepPlay.EndsIn(5 * 60_000L))
        timer.attach(film)
        timer.setMinutes(15)
        pass(14 * minute + 40)
        film.play = SleepPlay.MustStop // paused
        pass(1)
        assertEquals(60, timer.card.value?.secondsLeft)
        pass(59)
        assertEquals(listOf("card"), film.calls)
        pass(1)
        assertEquals(listOf("card", "stop"), film.calls)
    }

    @Test
    fun `the card leaves with its screen, and the next screen gets its own`() = test { timer ->
        val film = FakeTarget(SleepPlay.MustStop)
        val live = FakeTarget(SleepPlay.MustStop)
        timer.attach(film)
        timer.setMinutes(15)
        pass(14 * minute + 30)
        // The new screen starts before the old one has gone.
        timer.attach(live)
        timer.detach(film)
        pass(1)
        assertEquals(SleepCard(live, 60), timer.card.value)
        assertEquals(listOf("card", "gone"), film.calls)
        timer.detach(live)
        assertNull(timer.card.value)
        pass(2 * minute)
        assertEquals(Off, timer.state.value)
        assertEquals(listOf("card", "gone"), live.calls)
    }

    @Test
    fun `a TV that slept past the time wakes without a card`() = test { timer ->
        val film = FakeTarget(SleepPlay.MustStop)
        timer.attach(film)
        timer.setMinutes(30)
        pass(minute)
        slept = 3 * 60 * 60_000L
        pass(30)
        assertEquals(Off, timer.state.value)
        assertEquals(emptyList<String>(), film.calls)
    }

    @Test
    fun `the end of this episode is its player's own`() = test { timer ->
        val film = FakeTarget(SleepPlay.MustStop)
        timer.attach(film)
        timer.setMinutes(15)
        timer.setEndOfTitle(film)
        pass(60 * minute)
        assertEquals(EndOfTitle(film), timer.state.value)
        assertEquals(emptyList<String>(), film.calls)
        timer.detach(film) // the app was left, not the player
        assertEquals(EndOfTitle(film), timer.state.value)
        timer.leave(FakeTarget(SleepPlay.Nothing))
        assertEquals(EndOfTitle(film), timer.state.value)
        timer.leave(film)
        assertEquals(Off, timer.state.value)
        // A time carries on into whatever plays next.
        timer.setMinutes(30)
        timer.leave(film)
        assertEquals(30, (timer.state.value as At).minutes)
    }
}
