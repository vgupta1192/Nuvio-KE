package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.data.simkl.assertFailsSuspend
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 166 W1a: the real OkHttp transport over the `@WeTrakr` client shape. */
class OkHttpWeTrakrEngineTest {

    private val server = MockWebServer()
    private val engine = OkHttpWeTrakrEngine(WeTrakrModule.provideWeTrakrOkHttpClient(OkHttpClient()))

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test(timeout = 10_000)
    fun `a reply of any status comes back with lower-case headers and the request as sent`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("X-Quota-Remaining", "0").setBody("""{"error":"QUOTA_EXCEEDED"}"""))
        val raw = engine.execute(
            WeTrakrHttpMethod.DELETE, server.url("/scrobble/playing").toString(), mapOf("Idempotency-Key" to "k1"), """{"movies":[]}"""
        )

        assertEquals(429, raw.status)
        assertEquals("""{"error":"QUOTA_EXCEEDED"}""", raw.body)
        assertEquals("0", raw.headers["x-quota-remaining"])
        val sent = server.takeRequest()
        assertEquals("DELETE", sent.method)
        assertEquals("k1", sent.getHeader("Idempotency-Key"))
        assertEquals("""{"movies":[]}""", sent.body.readUtf8())
    }

    @Test(timeout = 10_000)
    fun `a redirect is the answer, never followed`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere").toString()))
        val raw = engine.execute(WeTrakrHttpMethod.POST, server.url("/sync/tracking").toString(), emptyMap(), "{}")
        assertEquals(302, raw.status)
        assertEquals(1, server.requestCount)
    }

    @Test(timeout = 10_000)
    fun `a declared length over the cap is refused`() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Length", WETRAKR_MAX_BODY_BYTES + 1).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        assertFailsSuspend<WeTrakrReplyTooLargeException> {
            engine.execute(WeTrakrHttpMethod.GET, server.url("/sync/tracking/watched/movies").toString(), emptyMap(), null)
        }
        Unit
    }

    @Test
    fun `a reply with no declared length is cut off past the cap`() {
        assertEquals("abcd", readWeTrakrBody(Buffer().writeUtf8("abcd"), -1L, maxBytes = 4))
        assertThrowsTooLarge { readWeTrakrBody(Buffer().writeUtf8("abcde"), -1L, maxBytes = 4) }
    }

    @Test
    fun `a raw reply's text leaves its body out`() {
        assertEquals("WeTrakrRawResponse(status=200)", WeTrakrRawResponse(200, """{"access_token":"secret"}""", emptyMap()).toString())
        assertEquals("WeTrakr HTTP 401 TOKEN_REVOKED", WeTrakrApiException(401, "TOKEN_REVOKED", mapOf("set-cookie" to "s")).message)
    }

    private fun assertThrowsTooLarge(block: () -> Unit) {
        org.junit.Assert.assertThrows(WeTrakrReplyTooLargeException::class.java) { block() }
    }
}
