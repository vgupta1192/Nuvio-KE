package com.nuvio.tv.core.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Spec 204 L3-02: a single-connection start reads the prewarmed windows and opens the network only past them. */
class PrewarmedWindowDataSourceTest {

    private val file = ByteArray(TOTAL) { (it % 251).toByte() }
    private val uri = mockk<Uri>(relaxed = true)
    private val resolved = mockk<Uri>(relaxed = true)
    private val upstream = FakeUpstream(file)
    private val source = PrewarmedWindowDataSource(upstream)

    private class FakeUpstream(private val file: ByteArray) : DataSource {
        val opens = mutableListOf<DataSpec>()
        var closes = 0
        var failNextOpen = false
        private var at = 0
        private var end = 0

        override fun open(dataSpec: DataSpec): Long {
            opens += dataSpec
            if (failNextOpen) {
                failNextOpen = false
                throw IOException("refused")
            }
            at = dataSpec.position.toInt()
            end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) file.size else at + dataSpec.length.toInt()
            return (end - at).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at >= end) return C.RESULT_END_OF_INPUT
            val count = minOf(length, end - at)
            file.copyInto(buffer, offset, at, at + count)
            at += count
            return count
        }

        override fun getUri(): Uri? = opens.lastOrNull()?.uri
        override fun close() {
            closes++
        }

        override fun addTransferListener(transferListener: TransferListener) = Unit
    }

    private fun entry(from: Int, to: Int) = ParallelRangeDataSource.BootstrapCacheEntry(
        requestUri = uri,
        startPosition = from.toLong(),
        resolvedUri = resolved,
        openLength = TOTAL.toLong(),
        totalFileLength = TOTAL.toLong(),
        bootstrapData = file.copyOfRange(from, to),
        bootstrapSize = to - from,
        createdAtUptimeMs = 0L
    )

    private fun spec(position: Int, length: Long = C.LENGTH_UNSET.toLong()) =
        DataSpec.Builder().setUri(uri).setPosition(position.toLong()).setLength(length).build()

    private fun readAll(count: Int = Int.MAX_VALUE): ByteArray {
        val out = mutableListOf<Byte>()
        val buffer = ByteArray(300)
        while (out.size < count) {
            val read = source.read(buffer, 0, minOf(buffer.size, count - out.size))
            if (read == C.RESULT_END_OF_INPUT) break
            repeat(read) { out += buffer[it] }
        }
        return out.toByteArray()
    }

    @Test
    fun `a start reads the head from memory and the rest from one ranged open`() {
        PrefetchWindowStore.putHead(entry(0, HEAD))

        assertEquals(TOTAL.toLong(), source.open(spec(0)))
        assertEquals(resolved, source.uri)
        assertArrayEquals(file.copyOf(HEAD), readAll(HEAD))
        assertEquals(0, upstream.opens.size)

        assertArrayEquals(file.copyOfRange(HEAD, TOTAL), readAll())
        assertEquals(listOf(HEAD.toLong()), upstream.opens.map { it.position })
        assertEquals(C.LENGTH_UNSET.toLong(), upstream.opens.single().length)
        assertEquals(uri, source.uri)
    }

    @Test
    fun `a read inside the stored tail opens nothing, up to the end of the file`() {
        PrefetchWindowStore.putTail(entry(TAIL, TOTAL))

        assertEquals((TOTAL - TAIL - 100).toLong(), source.open(spec(TAIL + 100)))
        assertArrayEquals(file.copyOfRange(TAIL + 100, TOTAL), readAll())
        source.close()

        assertEquals(0, upstream.opens.size)
        assertEquals(0, upstream.closes)
    }

    @Test
    fun `one source serves the head, then the Cues, then the film`() {
        PrefetchWindowStore.putHead(entry(0, HEAD))
        PrefetchWindowStore.putTail(entry(TAIL, TOTAL))

        source.open(spec(0))
        readAll(50)
        source.close()
        source.open(spec(TAIL))
        assertArrayEquals(file.copyOfRange(TAIL, TAIL + 50), readAll(50))
        source.close()
        source.open(spec(60))
        assertArrayEquals(file.copyOfRange(60, 500), readAll(440))
        source.close()

        assertEquals(listOf(60L), upstream.opens.map { it.position })
        assertEquals(1, upstream.closes)
    }

    @Test
    fun `nothing stored, or a position outside the windows, reads the network`() {
        source.open(spec(0))
        source.close()
        PrefetchWindowStore.putTail(entry(TAIL, TOTAL))
        assertEquals((TOTAL - TAIL + 1).toLong(), source.open(spec(TAIL - 1)))
        assertArrayEquals(file.copyOfRange(TAIL - 1, TOTAL), readAll())

        assertEquals(listOf(0L, (TAIL - 1).toLong()), upstream.opens.map { it.position })
    }

    @Test
    fun `windows past 300 s, or cleared for a refreshed link, are not served`() {
        PrefetchWindowStore.putHead(entry(0, HEAD))
        PrefetchWindowStore.putTail(entry(TAIL, TOTAL))
        PrefetchWindowStore.clear()
        source.open(spec(0))
        source.close()
        source.open(spec(TAIL))
        source.close()
        assertEquals(listOf(0L, TAIL.toLong()), upstream.opens.map { it.position })

        PrefetchWindowStore.putHead(entry(0, HEAD))
        PrefetchWindowStore.putTail(entry(TAIL, TOTAL))
        mockkStatic(SystemClock::class)
        try {
            every { SystemClock.uptimeMillis() } returns 300_001L
            source.open(spec(0))
            source.close()
            source.open(spec(TAIL))
            source.close()
        } finally {
            unmockkStatic(SystemClock::class)
        }
        assertEquals(4, upstream.opens.size)
    }

    @Test
    fun `a bounded read keeps its length on the network`() {
        PrefetchWindowStore.putHead(entry(0, HEAD))

        assertEquals(10L, source.open(spec(0, length = 10L)))
        assertArrayEquals(file.copyOf(10), readAll())
        assertEquals(1, upstream.opens.size)
    }

    @Test
    fun `a refused open past the window is retried where the read stopped`() {
        PrefetchWindowStore.putHead(entry(0, HEAD))
        source.open(spec(0))
        readAll(HEAD)
        upstream.failNextOpen = true

        assertThrows(IOException::class.java) { readAll(1) }
        source.close()
        assertEquals(1, upstream.closes)
        // The loader reopens at the position it had reached.
        source.open(spec(HEAD))
        assertArrayEquals(file.copyOfRange(HEAD, TOTAL), readAll())
    }

    private companion object {
        const val TOTAL = 10_000
        const val HEAD = 1_000
        const val TAIL = 8_000
    }
}
