package com.nuvio.tv.core.player

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingDeque
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 184 D1/D2: libmpv calls leave the caller's thread, in order; seek bursts coalesce; a release drops the rest. */
class MpvCallQueueTest {

    /** The worker, run by hand: tasks wait until the test runs them. Thread-safe, for the release tests. */
    private class ManualExecutor : Executor {
        val tasks = LinkedBlockingDeque<Runnable>()
        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }
        fun runAll() {
            while (true) (tasks.pollFirst() ?: return).run()
        }
    }

    private val worker = ManualExecutor()
    private val queue = MpvCallQueue(worker)

    /** Releases on a helper thread (its drain waits for the worker), runs the worker, and joins. */
    private fun releaseWhileQueued() {
        val queuedBefore = worker.tasks.size
        val releasing = Thread { queue.invalidateAndDrain() }
        releasing.start()
        while (worker.tasks.size == queuedBefore) Thread.yield() // the drain's marker is queued
        worker.runAll()
        releasing.join()
    }

    @Test
    fun `a call runs on the worker, not in the caller`() {
        val ran = mutableListOf<String>()
        queue.enqueue { ran += "set" }
        assertTrue(ran.isEmpty())
        worker.runAll()
        assertEquals(listOf("set"), ran)
    }

    @Test
    fun `calls keep their post order`() {
        val ran = mutableListOf<Int>()
        repeat(5) { i -> queue.enqueue { ran += i } }
        worker.runAll()
        assertEquals(listOf(0, 1, 2, 3, 4), ran)
    }

    @Test
    fun `a burst of seeks sends one seek with the latest target`() {
        val sent = mutableListOf<MpvSeek>()
        // The F32 shape: D-pad Right repeats while the core is busy and the worker has not run yet.
        listOf(10_000L, 20_000L, 30_000L, 40_000L).forEach { target ->
            queue.seek(MpvSeek(target, subtitleDelayMs = 0, audioDelayMs = 0)) { sent += it }
        }
        assertTrue(queue.seekPending)
        assertEquals(1, worker.tasks.size)
        worker.runAll()
        assertEquals(listOf(MpvSeek(40_000L, 0, 0)), sent)
        assertFalse(queue.seekPending)
    }

    @Test
    fun `a seek after the queued one ran is sent on its own`() {
        val sent = mutableListOf<Long>()
        queue.seek(MpvSeek(10_000L, 0, 0)) { sent += it.positionMs }
        worker.runAll()
        queue.seek(MpvSeek(20_000L, 0, 0)) { sent += it.positionMs }
        worker.runAll()
        assertEquals(listOf(10_000L, 20_000L), sent)
    }

    @Test
    fun `the latest seek carries the latest delays`() {
        val sent = mutableListOf<MpvSeek>()
        queue.seek(MpvSeek(10_000L, subtitleDelayMs = 0, audioDelayMs = 0)) { sent += it }
        queue.seek(MpvSeek(20_000L, subtitleDelayMs = 250, audioDelayMs = -100)) { sent += it }
        worker.runAll()
        assertEquals(listOf(MpvSeek(20_000L, 250, -100)), sent)
    }

    @Test
    fun `a seek keeps the place of the first in the burst`() {
        val ran = mutableListOf<String>()
        queue.enqueue { ran += "pause" }
        queue.seek(MpvSeek(10_000L, 0, 0)) { ran += "seek ${it.positionMs}" }
        queue.enqueue { ran += "speed" }
        queue.seek(MpvSeek(20_000L, 0, 0)) { ran += "seek ${it.positionMs}" }
        worker.runAll()
        assertEquals(listOf("pause", "seek 20000", "speed"), ran)
    }

    @Test
    fun `a release drops the calls the core left queued`() {
        val ran = mutableListOf<String>()
        queue.enqueue { ran += "old core" }
        queue.seek(MpvSeek(10_000L, 0, 0)) { ran += "old seek" }
        releaseWhileQueued()
        assertTrue(ran.isEmpty())
        assertFalse(queue.seekPending)
        queue.enqueue { ran += "new core" }
        worker.runAll()
        assertEquals(listOf("new core"), ran)
    }

    @Test
    fun `a seek after a release is sent`() {
        val sent = mutableListOf<Long>()
        queue.seek(MpvSeek(10_000L, 0, 0)) { sent += it.positionMs }
        releaseWhileQueued()
        queue.seek(MpvSeek(20_000L, 0, 0)) { sent += it.positionMs }
        worker.runAll()
        assertEquals(listOf(20_000L), sent)
    }

    @Test
    fun `a failing call does not stop the next`() {
        val ran = mutableListOf<String>()
        queue.enqueue { error("libmpv said no") }
        queue.enqueue { ran += "next" }
        worker.runAll()
        assertEquals(listOf("next"), ran)
    }

    @Test
    fun `a read suspends the caller until the worker ran it`() = runTest {
        val reading = async { queue.read { 42 } }
        yield()
        assertFalse(reading.isCompleted)
        worker.runAll()
        assertEquals(42, reading.await())
    }

    @Test
    fun `a read queued before a release returns nothing`() = runTest {
        val reading = async { queue.read { "old core" } }
        yield()
        releaseWhileQueued()
        assertNull(reading.await())
    }

    @Test
    fun `drain waits for posted calls to run without dropping them`() {
        val ran = mutableListOf<String>()
        queue.enqueue { ran += "first" }
        queue.enqueue { ran += "second" }
        val queuedBefore = worker.tasks.size
        val draining = Thread { queue.drain() }.also { it.start() }
        while (worker.tasks.size == queuedBefore) Thread.yield()
        assertTrue(draining.isAlive)
        assertTrue(ran.isEmpty())
        worker.runAll()
        draining.join()
        assertEquals(listOf("first", "second"), ran)
    }

    @Test
    fun `a read the core was released during returns nothing`() = runTest {
        var releasing: Thread? = null
        val reading = async {
            queue.read { isStale ->
                val queuedBefore = worker.tasks.size
                releasing = Thread { queue.invalidateAndDrain() }.also { it.start() }
                while (!isStale() || worker.tasks.size == queuedBefore) Thread.yield()
                "old core"
            }
        }
        yield()
        worker.runAll() // the read, then the release's drain marker
        releasing!!.join()
        assertNull(reading.await())
    }

    @Test
    fun `a long read sees a seek queued during it`() = runTest {
        // The track snapshot's shouldStop: it steps aside for the seek and reads again behind it.
        val reading = async {
            queue.read { isStale ->
                queue.seek(MpvSeek(10_000L, 0, 0)) {}
                if (isStale() || queue.seekPending) null else "snapshot"
            }
        }
        yield()
        worker.runAll()
        assertNull(reading.await())
    }

    @Test
    fun `a read keeps the position of a seek posted after it`() {
        val cached = MpvPlaybackState(positionMs = 40_000L, paused = false)
        val read = MpvPlaybackState(positionMs = 12_000L, durationMs = 6_512_224L, paused = false, coreIdle = true)
        val merged = mergePlaybackState(cached, read, seekPostedSinceRead = true, pausePostedSinceRead = false)
        assertEquals(40_000L, merged.positionMs)
        assertEquals(6_512_224L, merged.durationMs)
        assertTrue(merged.coreIdle)
    }

    @Test
    fun `a read keeps the pause of a pause posted after it`() {
        val cached = MpvPlaybackState(positionMs = 1_000L, paused = true)
        val read = MpvPlaybackState(positionMs = 1_500L, paused = false)
        val merged = mergePlaybackState(cached, read, seekPostedSinceRead = false, pausePostedSinceRead = true)
        assertEquals(true, merged.paused)
        assertEquals(1_500L, merged.positionMs)
    }

    @Test
    fun `a read with no later writes replaces the cache`() {
        val cached = MpvPlaybackState(positionMs = 40_000L, paused = true)
        val read = MpvPlaybackState(positionMs = 41_000L, paused = false, outputIsHdr = true)
        assertEquals(read, mergePlaybackState(cached, read, seekPostedSinceRead = false, pausePostedSinceRead = false))
    }

    private fun track(id: Int, type: String, isSelected: Boolean, isExternal: Boolean = false) = MpvTrack(
        id = id,
        type = type,
        name = "$type-$id",
        language = "eng",
        codec = null,
        channelCount = null,
        isSelected = isSelected,
        isForced = false,
        isExternal = isExternal
    )

    @Test
    fun `selectMpvTrackInList selects the matching track and clears the rest`() {
        val tracks = listOf(
            track(id = 1, type = "audio", isSelected = true),
            track(id = 2, type = "audio", isSelected = false),
            track(id = 3, type = "audio", isSelected = false)
        )
        val updated = selectMpvTrackInList(tracks, selectedId = 2)
        assertEquals(listOf(false, true, false), updated.map { it.isSelected })
        assertEquals(tracks.map { it.id }, updated.map { it.id })
    }

    @Test
    fun `selectMpvTrackInList with null id clears every track selection`() {
        val tracks = listOf(
            track(id = 1, type = "sub", isSelected = false),
            track(id = 2, type = "sub", isSelected = true, isExternal = true)
        )
        val updated = selectMpvTrackInList(tracks, selectedId = null)
        assertEquals(listOf(false, false), updated.map { it.isSelected })
    }

    @Test
    fun `selectMpvTrackInList handles empty list and unmatched id`() {
        assertEquals(emptyList<MpvTrack>(), selectMpvTrackInList(emptyList(), selectedId = 1))
        val tracks = listOf(track(id = 1, type = "sub", isSelected = true))
        assertEquals(listOf(false), selectMpvTrackInList(tracks, selectedId = 99).map { it.isSelected })
    }
}
