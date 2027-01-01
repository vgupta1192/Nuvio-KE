package com.nuvio.tv.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LruCacheMapTest {

    @Test
    fun `holds at most maxSize entries, dropping the oldest`() {
        val map = lruCacheMap<String, Int>(3)
        (1..5).forEach { map["k$it"] = it }

        assertEquals(3, map.size)
        assertNull(map["k1"])
        assertNull(map["k2"])
        assertEquals(listOf("k3", "k4", "k5"), map.keys.toList())
    }

    @Test
    fun `a read keeps an entry from being the next one dropped`() {
        val map = lruCacheMap<String, Int>(2)
        map["a"] = 1
        map["b"] = 2
        map["a"]
        map["c"] = 3

        assertEquals(1, map["a"])
        assertNull(map["b"])
    }

    @Test
    fun `overwriting a key does not grow the map`() {
        val map = lruCacheMap<String, Int>(2)
        map["a"] = 1
        map["a"] = 2

        assertEquals(1, map.size)
        assertEquals(2, map["a"])
    }

    @Test
    fun `concurrent writers never push it past maxSize`() {
        val map = lruCacheMap<Int, Int>(50)
        val pool = Executors.newFixedThreadPool(8)
        val workers = List(8) { t ->
            pool.submit { repeat(2_000) { i -> map[t * 10_000 + i] = i; map[i % 100] } }
        }
        pool.shutdown()
        // get() rethrows a worker's exception (e.g. a ConcurrentModificationException).
        workers.forEach { it.get(10, TimeUnit.SECONDS) }
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))

        assertEquals(50, map.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a non-positive size is rejected`() {
        lruCacheMap<String, Int>(0)
    }
}
