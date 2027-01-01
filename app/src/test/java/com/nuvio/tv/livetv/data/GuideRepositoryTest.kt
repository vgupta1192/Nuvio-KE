package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.parse.EpgChannel
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class GuideRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun snapshot(tag: String) = EpgSnapshot(
        channels = mapOf("$tag.ch" to EpgChannel("$tag.ch", listOf("Channel $tag"), null)),
        programmes = mapOf("$tag.ch" to listOf(EpgProgramme(1_000L, 2_000L, "Show $tag"))),
        windowStartMs = 0L,
        windowEndMs = 2_000L,
        complete = true
    )

    @Test
    fun `load reads missing guides in order and skips unreadable, missing, unsafe and already-loaded ids`() = runTest {
        val io = UnconfinedTestDispatcher()
        val writer = GuideRepository(tmp.root, io)
        writer.put("g1", snapshot("1"))
        writer.put("g2", snapshot("2"))
        writer.put("g3", snapshot("3"))
        File(tmp.root, "epg-corrupt.json").writeText("{not valid json")

        val reads = mutableListOf<String>()
        val repo = GuideRepository(tmp.root, io) { file ->
            reads += file.name
            JsonFile(file, GuideCache.serializer()).read()
        }

        repo.load(listOf("g1", "missing", "corrupt", "../escape", "g2", "g1"))
        assertEquals(listOf("g1", "g2"), repo.guides.value.keys.toList())
        assertEquals("Show 1", repo.guides.value["g1"]!!.programmes["1.ch"]!!.single().title)
        assertEquals("Show 2", repo.guides.value["g2"]!!.programmes["2.ch"]!!.single().title)
        assertEquals(listOf("epg-g1.json", "epg-missing.json", "epg-corrupt.json", "epg-g2.json"), reads)

        reads.clear()
        repo.load(listOf("g2", "g3"))
        assertEquals(listOf("g1", "g2", "g3"), repo.guides.value.keys.toList())
        assertEquals(listOf("epg-g3.json"), reads)
    }

    @Test
    fun `load decodes missing guides concurrently with a bound of 2 and preserves order`() = runTest {
        val ids = (0 until 6).map { "g$it" }
        val writer = GuideRepository(tmp.root, UnconfinedTestDispatcher())
        for (id in ids) writer.put(id, snapshot(id))

        val executor = Executors.newFixedThreadPool(4)
        try {
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val reachedTwo = CountDownLatch(GuideRepository.LOAD_CONCURRENCY)
            val delaysMs = listOf(160L, 60L, 50L, 40L, 30L, 20L)
            val repo = GuideRepository(tmp.root, executor.asCoroutineDispatcher()) { file ->
                val index = file.name.removePrefix("epg-g").removeSuffix(".json").toInt()
                val active = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(active, ::maxOf)
                try {
                    reachedTwo.countDown()
                    assertTrue("Expected 2 decodes to overlap", reachedTwo.await(5, TimeUnit.SECONDS))
                    // Shorter delays for later ids force out-of-order completion while still holding long enough
                    // that an unbounded fan-out on the 4-thread pool would exceed 2.
                    Thread.sleep(delaysMs[index])
                    JsonFile(file, GuideCache.serializer()).read()
                } finally {
                    inFlight.decrementAndGet()
                }
            }

            repo.load(ids)

            assertEquals(GuideRepository.LOAD_CONCURRENCY, maxInFlight.get())
            assertEquals(ids, repo.guides.value.keys.toList())
            for (id in ids) {
                assertEquals("Show $id", repo.guides.value[id]!!.programmes["$id.ch"]!!.single().title)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
