package com.nuvio.tv.core.player

import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Spec 204 L3-05: a prewarm asks for the tail by position only when the suffix request gave none. */
class PrewarmTailFallbackTest {

    private val head = "bytes=0-262143"
    private val window = PrefetchWindowStore.TAIL_WINDOW_BYTES
    private val total = window * 2
    private val suffix = "bytes=-$window"
    private val explicitTail = "bytes=${total - window}-${total - 1}"

    private val server = MockWebServer()
    private val ranges = CopyOnWriteArrayList<String>()
    private val uris = ConcurrentHashMap<String, Uri>()

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers { uris.getOrPut(firstArg()) { mockk(relaxed = true) } }
    }

    @After
    fun tearDown() {
        server.shutdown()
        unmockkStatic(Uri::class)
    }

    private fun partial(from: Long, to: Long) = MockResponse().setResponseCode(206)
        .setHeader("Content-Range", "bytes $from-$to/$total")
        .setBody(Buffer().write(ByteArray((to - from + 1).toInt())))

    /** Runs one prewarm against [answerSuffix] and returns the ranges asked for once things are quiet. */
    private fun prewarm(path: String, headDelayMs: Long = 0L, answerSuffix: () -> MockResponse): List<String> {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!
                ranges += range
                return when (range) {
                    head -> partial(0, 262_143).setHeadersDelay(headDelayMs, TimeUnit.MILLISECONDS)
                    suffix -> answerSuffix()
                    else -> partial(total - window, total - 1)
                }
            }
        }
        server.start()
        PlayerPlaybackNetworking.prewarmPlaybackConnection(server.url(path).toString(), null)
        Thread.sleep(1_500)
        return ranges.toList()
    }

    @Test
    fun `a slow suffix tail is not fetched again`() {
        val asked = prewarm("/slow-suffix") { partial(total - window, total - 1).setHeadersDelay(700, TimeUnit.MILLISECONDS) }
        assertEquals(setOf(head, suffix), asked.toSet())
        assertEquals(2, asked.size)
    }

    @Test
    fun `a suffix rejected before the head lands falls back`() {
        val asked = prewarm("/early-reject", headDelayMs = 400) { MockResponse().setResponseCode(416) }
        assertEquals(1, asked.count { it == explicitTail })
    }

    @Test
    fun `a suffix rejected after the head landed falls back`() {
        val asked = prewarm("/late-reject") { MockResponse().setResponseCode(416).setHeadersDelay(400, TimeUnit.MILLISECONDS) }
        assertEquals(1, asked.count { it == explicitTail })
    }

    @Test
    fun `a suffix that fails falls back`() {
        val asked = prewarm("/dropped") { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(1, asked.count { it == explicitTail })
    }
}
