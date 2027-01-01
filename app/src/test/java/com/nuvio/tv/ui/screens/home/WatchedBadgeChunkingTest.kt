package com.nuvio.tv.ui.screens.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WatchedBadgeChunkingTest {

    @Test
    fun `resolves more than 24 shows in ordered chunks of 24 and respects concurrency`() = runTest {
        val ids = (1..55).map { "tt$it" }
        val publishedChunks = mutableListOf<Map<String, Set<Pair<Int, Int>>>>()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        resolveBadgeIdsInChunks(
            ids = ids,
            concurrency = 2,
            chunkSize = 24,
            resolve = { id ->
                val current = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(current, ::maxOf)
                delay(1)
                inFlight.decrementAndGet()
                setOf(1 to 1)
            },
            publish = { chunk ->
                publishedChunks.add(chunk)
            }
        )

        assertEquals(listOf(24, 24, 7), publishedChunks.map { it.size })
        assertEquals(ids.subList(0, 24).toSet(), publishedChunks[0].keys)
        assertEquals(ids.subList(24, 48).toSet(), publishedChunks[1].keys)
        assertEquals(ids.subList(48, 55).toSet(), publishedChunks[2].keys)
        // Exactly 2, not at most 2: a sequential loop or a never-called resolve would also pass `<= 2`.
        assertEquals(2, maxInFlight.get())
    }

    @Test
    fun `concurrency 1 runs the revalidation pass one show at a time`() = runTest {
        val ids = (1..30).map { "tt$it" }
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        resolveBadgeIdsInChunks(
            ids = ids,
            concurrency = 1,
            chunkSize = 24,
            resolve = {
                val current = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(current, ::maxOf)
                delay(1)
                inFlight.decrementAndGet()
                setOf(1 to 1)
            },
            publish = { }
        )

        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun `a pass cut short keeps every finished chunk`() = runTest {
        val ids = (1..60).map { "tt$it" }
        val publishedChunks = mutableListOf<Map<String, Set<Pair<Int, Int>>>>()

        var cancelled = false
        try {
            resolveBadgeIdsInChunks(
                ids = ids,
                concurrency = 2,
                chunkSize = 24,
                resolve = { id ->
                    if (id == "tt30") throw CancellationException("cycle restarted")
                    setOf(1 to 1)
                },
                publish = { chunk ->
                    publishedChunks.add(chunk)
                }
            )
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertEquals(1, publishedChunks.size)
        assertEquals(ids.subList(0, 24).toSet(), publishedChunks[0].keys)
    }

    @Test
    fun `empty input or chunk with all failed resolves skips publish`() = runTest {
        val publishedChunks = mutableListOf<Map<String, Set<Pair<Int, Int>>>>()

        resolveBadgeIdsInChunks(
            ids = emptyList(),
            concurrency = 2,
            chunkSize = 24,
            resolve = { setOf(1 to 1) },
            publish = { publishedChunks.add(it) }
        )
        assertTrue(publishedChunks.isEmpty())

        val ids = (1..26).map { "tt$it" }
        resolveBadgeIdsInChunks(
            ids = ids,
            concurrency = 2,
            chunkSize = 24,
            resolve = { id -> if (id == "tt25" || id == "tt26") setOf(1 to 1) else null },
            publish = { publishedChunks.add(it) }
        )
        assertEquals(1, publishedChunks.size)
        assertEquals(setOf("tt25", "tt26"), publishedChunks[0].keys)
    }
}
