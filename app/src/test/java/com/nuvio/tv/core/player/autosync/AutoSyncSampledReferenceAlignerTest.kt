package com.nuvio.tv.core.player.autosync

import com.nuvio.tv.core.player.SubtitleSyncCue
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 216 L5-01: cues seen while playing decide a shift only when they can tell one offset from another. */
class AutoSyncSampledReferenceAlignerTest {

    private fun film(seed: Long, cues: Int = 900): List<SubtitleSyncCue> {
        val random = Random(seed)
        var startMs = 0L
        return List(cues) {
            startMs += 1_500L + random.nextInt(7_500)
            SubtitleSyncCue(startMs, startMs + 1_200L, "line $it")
        }
    }

    private fun cuesEvery(gapMs: Long, count: Int) =
        List(count) { SubtitleSyncCue(it * gapMs, it * gapMs + 900L, "line $it") }

    private fun List<SubtitleSyncCue>.shifted(ms: Long) =
        map { it.copy(startTimeMs = it.startTimeMs + ms, endTimeMs = it.endTimeMs + ms) }

    @Test
    fun `a late subtitle is moved by its delay`() {
        val film = film(seed = 1)
        val result = AutoSyncSampledReferenceAligner.findDelay(film.subList(100, 210), film.shifted(2_000L))
        assertNotNull(result)
        assertEquals(-2_000.0, result!!.offsetMs, 0.0)
    }

    @Test
    fun `a minute of cues decides nothing, even for a subtitle in time`() {
        val film = film(seed = 1)
        assertNull(AutoSyncSampledReferenceAligner.findDelay(film.subList(100, 112), film))
        assertFalse(AutoSyncSampledReferenceAligner.isUsableReference(cuesEvery(10_000L, count = 39)))
        assertFalse(AutoSyncSampledReferenceAligner.isUsableReference(cuesEvery(2_000L, count = 60)))
        assertTrue(AutoSyncSampledReferenceAligner.isUsableReference(cuesEvery(10_000L, count = 40)))
    }

    @Test
    fun `another film's subtitle is never moved into place`() {
        val accepted = (0L until 100L).filter { seed ->
            val reference = film(seed).subList(100, 160)
            AutoSyncSampledReferenceAligner.findDelay(reference, film(seed + 1_000L)) != null
        }
        assertEquals(emptyList<Long>(), accepted)
    }
}
