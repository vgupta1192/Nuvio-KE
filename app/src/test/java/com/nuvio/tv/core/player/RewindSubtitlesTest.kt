package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.RewindSubtitles.Change.END
import com.nuvio.tv.core.player.RewindSubtitles.Change.NONE
import com.nuvio.tv.core.player.RewindSubtitles.Change.SHOW
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 222 X3-06: when a rewind shows subtitles, and when they go again. */
class RewindSubtitlesTest {

    private val rewind = RewindSubtitles()
    private val origin = 100_000L
    private var now = 1_000_000L

    private fun seek(from: Long, to: Long, mayStart: Boolean = true) = rewind.seek(from, to, now, mayStart)

    @Test
    fun `one rewind shows them until playback is back where it was, a pause in between changes nothing`() {
        assertEquals(SHOW, seek(origin, 90_000L))
        assertEquals(NONE, rewind.position(90_000L))
        repeat(20) { assertEquals(NONE, rewind.position(95_000L)) }
        assertEquals(NONE, rewind.position(99_999L))
        assertEquals(END, rewind.position(origin))
        assertFalse(rewind.showing)
        assertEquals(NONE, rewind.position(origin + 500L))
    }

    @Test
    fun `mpv still reporting the position from before the seek does not end it`() {
        assertEquals(SHOW, seek(origin, 90_000L))
        assertEquals(NONE, rewind.position(origin))
        assertEquals(NONE, rewind.position(origin + 100L))
        assertEquals(NONE, rewind.position(90_000L))
        assertEquals(END, rewind.position(origin + 100L))
    }

    @Test
    fun `a rewind that never got behind the origin ends well past it`() {
        assertEquals(SHOW, seek(origin, 98_000L))
        assertEquals(NONE, rewind.position(origin + 9_999L))
        assertEquals(END, rewind.position(origin + 10_000L))
    }

    @Test
    fun `later rewinds keep the first starting point, up to 30 seconds in all`() {
        assertEquals(SHOW, seek(origin, 90_000L))
        rewind.position(92_000L)
        assertEquals(NONE, seek(92_000L, 82_000L))
        assertEquals(NONE, seek(82_000L, 70_000L))
        assertTrue(rewind.showing)
        assertEquals("not at the second rewind's start", NONE, rewind.position(93_000L))
        assertEquals(END, rewind.position(origin))
    }

    @Test
    fun `over 30 seconds they go, and the next press of the same search does not bring them back`() {
        assertEquals(SHOW, seek(origin, 70_000L))
        assertEquals(END, seek(70_000L, 60_000L))
        now += 5_000L
        assertEquals(NONE, seek(65_000L, 55_000L))
        now += 5_000L
        assertEquals("each press keeps the search going", NONE, seek(60_000L, 50_000L))
        now += 5_001L
        assertEquals("a missed line in the scene found", SHOW, seek(55_000L, 45_000L))
        assertEquals(END, rewind.run { position(50_000L); position(55_000L) })
    }

    @Test
    fun `one long hold of Left shows nothing`() {
        assertEquals(NONE, seek(origin, 69_999L))
        assertFalse(rewind.showing)
        assertEquals(NONE, seek(69_999L, 60_000L))
    }

    @Test
    fun `a seek past the starting point ends them, a shorter one forward does not`() {
        assertEquals(SHOW, seek(origin, 75_000L))
        assertEquals(NONE, seek(75_000L, 85_000L, mayStart = false))
        assertEquals(END, seek(85_000L, origin, mayStart = false))
        assertEquals("over, so a new rewind counts from its own start", SHOW, seek(origin, 80_000L))
    }

    @Test
    fun `a search left forward past its start is over`() {
        assertEquals(NONE, seek(origin, 50_000L))
        assertEquals(NONE, seek(50_000L, 120_000L))
        assertEquals(SHOW, seek(120_000L, 110_000L))
    }

    @Test
    fun `a forward seek, or a rewind that may not start them, shows nothing`() {
        assertEquals(NONE, seek(origin, 110_000L))
        assertEquals(NONE, seek(origin, origin))
        assertEquals(NONE, seek(origin, 90_000L, mayStart = false))
        assertFalse(rewind.showing)
    }

    @Test
    fun `another choice, a new start and a new stream forget it`() {
        val off = PlayerRuntimeController.RememberedSubtitleSelection.Disabled
        listOf<TrackSelectionState.() -> Unit>(
            { explicitSubtitlePicked(off, "https://cdn.example/title.mkv", "tt1") },
            { playerStarting("https://cdn.example/title.mkv", "tt1") },
            { newStream() }
        ).forEach { change ->
            val state = TrackSelectionState()
            state.rewindSubtitles.seek(origin, 90_000L, now, mayStart = true)
            state.rewindSubtitles.shownKey = "0"
            state.change()
            assertFalse(state.rewindSubtitles.showing)
            assertEquals(null, state.rewindSubtitles.shownKey)
        }
    }
}
