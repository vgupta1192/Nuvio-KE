package com.nuvio.tv.livetv.ui

import android.app.Application
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.marquee.FACT_SEPARATOR
import com.nuvio.tv.ui.util.bidiIsolate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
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

/** Spec 225 D2 (stages B1, B2): a favorite is picked up in the options and carried with the remote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class FavoriteMoveTest {

    @get:Rule
    val screen = ScreenHarness()

    @get:Rule
    val tmp = TemporaryFolder()

    private val live by lazy { LiveTvContentFixture(screen, tmp.root) }

    @After
    fun clearPlayer() = live.clear()

    private fun name(n: Int) = live.name(n)

    private fun open(count: Int, filter: LiveTvFilter = LiveTvFilter.Favorites) = live.open(count, filter)

    /** The channels in view, top to bottom. */
    private fun listed(count: Int): List<Int> =
        (1..count).mapNotNull { n -> screen.boundsOf(name(n))?.let { n to it.top } }.sortedBy { it.second }.map { it.first }

    private fun saved() = runBlocking { live.userStore.state.first() }.let { if (it.favoritesOrdered) it.favorites else null }

    private fun pickUp() {
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(screen.shows("Move"))
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertFalse(screen.shows("Change its place in Favorites"))
        assertTrue(carrying())
    }

    private fun carrying() = screen.shows("▲\n▼")

    /** Which channel the options open on: the row that holds focus. */
    private fun assertFocusOn(n: Int) {
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue("focus on ${name(n)}", screen.shows(bidiIsolate(name(n).uppercase()) + FACT_SEPARATOR + "CH $n"))
        screen.press(KeyEvent.KEYCODE_BACK)
    }

    @Test
    fun `Up and Down carry the row, OK drops and saves it, and the row keeps focus`() {
        open(count = 4)
        assertEquals(listOf(1, 2, 3, 4), listed(4))
        pickUp()
        assertTrue(screen.shows("Done") && screen.shows("Cancel"))
        screen.press(KeyEvent.KEYCODE_DPAD_UP) // already first
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = 2)
        assertEquals(listOf(2, 3, 1, 4), listed(4))
        assertNull(saved()) // nothing is written before OK
        // Keys that would act on the row or leave the list do nothing.
        listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MENU)
            .forEach { screen.press(it) }
        assertTrue(carrying())
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertFalse(carrying())
        assertEquals(listOf(2, 3, 1, 4), listed(4))
        assertEquals(listOf("k2", "k3", "k1", "k4"), saved())
        assertFocusOn(1)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertFocusOn(4)
    }

    @Test
    fun `keys queued within a frame each count`() {
        open(count = 4)
        pickUp()
        screen.pressWithinAFrame(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("k2", "k3", "k1", "k4"), saved())
        assertEquals(listOf(2, 3, 1, 4), listed(4))
    }

    @Test
    fun `Back puts the row back where it was, in view and focused, and saves nothing`() {
        open(count = 30)
        pickUp()
        screen.hold(KeyEvent.KEYCODE_DPAD_DOWN, repeats = 60)
        assertNull("the start of the list is out of view", screen.boundsOf(name(2)))
        screen.press(KeyEvent.KEYCODE_BACK)
        assertFalse(carrying())
        assertEquals(listOf(1, 2, 3), listed(30).take(3))
        assertNull(saved())
        assertFocusOn(1)
    }

    @Test
    fun `the screen stopping mid-move puts the row back where it was, in view`() {
        open(count = 30)
        pickUp()
        screen.hold(KeyEvent.KEYCODE_DPAD_DOWN, repeats = 60)
        live.lifecycle.currentState = Lifecycle.State.CREATED
        screen.settle()
        live.lifecycle.currentState = Lifecycle.State.RESUMED
        screen.settle()
        assertFalse(carrying())
        assertEquals(listOf(1, 2, 3), listed(30).take(3))
        assertNull(saved())
        assertFocusOn(1)
    }

    @Test
    fun `no second move starts before the first one is saved`() {
        open(count = 3)
        pickUp()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        every { live.factory.get(any(), any()) } returns mockk { coEvery { updateData(any()) } coAnswers { awaitCancellation() } }
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2, 1, 3), listed(3))
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(screen.shows("Remove from Favorites"))
        assertFalse(screen.shows("Change its place in Favorites"))
    }

    @Test
    fun `a held key carries at the list's repeat pace and the row stays in view`() {
        open(count = 30)
        pickUp()
        val heldMs = screen.hold(KeyEvent.KEYCODE_DPAD_DOWN, repeats = 40)
        assertNotNull(screen.boundsOf(name(1)))
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        val place = saved()!!.indexOf("k1")
        assertTrue("$place steps in $heldMs ms", place in 10..(heldMs / 112 + 1).toInt())
        assertFocusOn(1)
        // And up again, over the list's own scroll anchor.
        pickUp()
        screen.hold(KeyEvent.KEYCODE_DPAD_UP, repeats = 80)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("k1", saved()!!.first())
        assertEquals(1, listed(30).first())
    }

    @Test
    fun `the carried channel leaving the list ends the move on its neighbour`() {
        open(count = 4)
        pickUp()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        runBlocking { live.hidden.setHidden("k1", true) }
        screen.settle()
        assertFalse(carrying())
        assertEquals(listOf(2, 3, 4), listed(4))
        assertNull(saved())
        assertFocusOn(3)
    }

    @Test
    fun `an order that cannot be saved goes back`() {
        open(count = 3)
        pickUp()
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        every { live.factory.get(any(), any()) } returns mockk { coEvery { updateData(any()) } throws IOException("disk full") }
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(1, 2, 3), listed(3))
        assertFocusOn(1)
    }

    @Test
    fun `Move is not offered in another list`() {
        open(count = 3, filter = LiveTvFilter.ALL)
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(screen.shows("Remove from Favorites"))
        assertFalse(screen.shows("Change its place in Favorites"))
    }

    @Test
    fun `a single favorite has no Move`() {
        open(count = 1)
        screen.press(KeyEvent.KEYCODE_MENU)
        assertTrue(screen.shows("Remove from Favorites"))
        assertFalse(screen.shows("Change its place in Favorites"))
    }
}
