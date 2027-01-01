package com.nuvio.tv.core.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Spec 204 L2-02: a teardown mid-download leaves no connection held by a call nobody can close. */
class ParallelRangeTeardownTest {

    private val total = 32 * 1024 * 1024
    private val server = MockWebServer()
    private val pool = ConnectionPool()

    private fun uriOf(url: String): Uri = mockk(relaxed = true) {
        every { this@mockk.toString() } returns url
        every { host } returns "127.0.0.1"
        every { path } returns "/file"
        every { getQueryParameter(any()) } returns null
    }

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers { uriOf(firstArg()) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val from = parts[0].toInt()
                val to = minOf(parts.getOrNull(1)?.toIntOrNull() ?: (total - 1), total - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $from-$to/$total")
                    .setBody(Buffer().write(ByteArray(to - from + 1)))
                    // Slow enough that the chunk is still downloading at the teardown.
                    .throttleBody(64L * 1024L, 20L, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        ParallelRangeDataSource.releaseRetainedSession()
        server.shutdown()
        unmockkStatic(Uri::class)
    }

    @Test
    fun `teardown while a chunk downloads frees every connection`() {
        val source = ParallelRangeDataSource(
            OkHttpDataSource.Factory(OkHttpClient.Builder().connectionPool(pool).build()),
            parallelConnections = 2,
            chunkSize = 8L * 1024L * 1024L,
        )
        source.open(DataSpec.Builder().setUri(uriOf(server.url("/file").toString())).build())
        val buffer = ByteArray(16 * 1024)
        // Past the bootstrap window, so a chunk worker is the one downloading.
        var read = 0
        while (read < 512 * 1024) read += source.read(buffer, 0, buffer.size)
        source.close()
        assertTrue("nothing was downloading at the teardown", inUse() > 0)

        ParallelRangeDataSource.releaseRetainedSession()

        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (inUse() > 0 && System.nanoTime() < deadlineNs) Thread.sleep(20)
        assertEquals("connections still held after the teardown", 0, inUse())
    }

    private fun inUse() = pool.connectionCount() - pool.idleConnectionCount()
}
