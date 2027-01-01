package com.nuvio.tv.ui.screens.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 217 L7-02, L7-08: Home's first stored values and first rows are not held by a timer. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeFlowTimingTest {

    private suspend fun <T> TestScope.timed(source: Flow<T>): List<Pair<Long, T>> =
        buildList { source.collect { add(currentTime to it) } }

    private fun every(stepMs: Long, count: Int): Flow<Int> = flow {
        repeat(count) {
            emit(it)
            delay(stepMs)
        }
    }

    @Test
    fun `debounceAfterFirst passes the first value at once and debounces the edits after it`() = runTest {
        val source = flow {
            emit("stored")
            delay(1_000)
            emit("edit 1")
            delay(100)
            emit("edit 2")
            delay(1_000)
        }
        assertEquals(listOf(0L to "stored", 1_400L to "edit 2"), timed(source.debounceAfterFirst(300)))
    }

    @Test
    fun `coalesce keeps drawing during a steady stream and ends on the newest value`() = runTest {
        // A 300 ms debounce would emit only the last value, at 2250 ms.
        val drawn = timed(every(stepMs = 200, count = 10).coalesce { 300 })
        assertEquals(0L to 0, drawn.first())
        assertEquals(9, drawn.last().second)
        assertEquals(true, drawn.zipWithNext().all { (a, b) -> b.first - a.first in 300..400 })
    }

    @Test
    fun `coalesce passes a value at once after an idle window`() = runTest {
        val drawn = timed(every(stepMs = 500, count = 3).coalesce { 80 })
        assertEquals(listOf(0L to 0, 500L to 1, 1_000L to 2), drawn)
    }
}
