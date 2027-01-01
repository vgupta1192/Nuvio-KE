package com.nuvio.tv.core.player

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 216 L4-04: an addon's subtitle URL can serve anything, so the download stops at the cap. */
class SubtitleBodyCapTest {

    @Test
    fun `a subtitle is read whole`() {
        val bytes = "1\n00:00:01,000 --> 00:00:02,000\nHello\n".toByteArray()
        assertArrayEquals(bytes, cappedSubtitleBytes(bytes.toResponseBody()))
    }

    @Test
    fun `a body far past the cap stops just after it`() {
        val served = 10 * MAX_SUBTITLE_BYTES
        var read = 0L
        val huge = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (read >= served) return -1
                sink.write(ByteArray(byteCount.toInt()))
                read += byteCount
                return byteCount
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val body = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = -1L
            override fun source(): BufferedSource = huge
        }

        assertThrows(SubtitleTooLargeException::class.java) { cappedSubtitleBytes(body) }
        assertTrue(read < MAX_SUBTITLE_BYTES + 128 * 1024)
    }

    @Test
    fun `the player's download stops at the cap and does not ask again`() = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(MAX_SUBTITLE_BYTES.toInt() + 1))))
        server.enqueue(MockResponse().setBody("a retry"))
        val controller = mockk<PlayerRuntimeController>(relaxed = true) {
            every { currentStreamUrl } returns "https://cdn.example/title.mkv"
            every { currentHeaders } returns emptyMap()
        }

        assertThrows(SubtitleTooLargeException::class.java) {
            runBlocking { controller.downloadSubtitleBody(server.url("/a.srt").toString()) }
        }
        assertEquals(1, server.requestCount)
    }
}
