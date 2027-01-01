package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.assertFailsSuspend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W1a: identity on every call, pacing, and which failures are retried. */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrClientTest {

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val get = WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/last_activities")
    private val post = WeTrakrRequest(WeTrakrHttpMethod.POST, "/sync/tracking", jsonBody = """{"movies":[]}""")

    @Test
    fun `every call carries the app key and version, only a user call a token, only a write a key`() = runTest {
        engine.reply(200)
        engine.reply(200)
        client.execute(WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/tracking/watched/movies", mapOf("compact" to "true")), null)
        client.execute(post, "wt_access")

        val (read, write) = engine.calls
        assertEquals("https://api.wetrakr.com/sync/tracking/watched/movies?compact=true", read.url)
        assertEquals("wt-client-key", read.headers["wetrakr-api-key"])
        assertEquals("1", read.headers["wetrakr-api-version"])
        assertEquals("NuvioKE/1.3.0-ke100", read.headers["User-Agent"])
        assertNull(read.headers["Authorization"])
        assertNull(read.headers["Idempotency-Key"])
        assertNull(read.headers["Content-Type"])
        assertEquals("Bearer wt_access", write.headers["Authorization"])
        assertEquals(post.idempotencyKey, write.headers["Idempotency-Key"])
        assertEquals("application/json", write.headers["Content-Type"])
        assertEquals("""{"movies":[]}""", write.body)
    }

    @Test
    fun `with no app key on this TV nothing is sent`() = runTest {
        val unset = weTrakrClient(engine, clock, WETRAKR_TEST_CONFIG.copy(clientId = { null }))
        assertFailsSuspend<WeTrakrSignedOutException> { unset.execute(get, "t") }
        assertFailsSuspend<WeTrakrSignedOutException> { client.execute(get, "t", clientId = " ") }
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `reads are spaced under 200 a minute and writes under 60`() = runTest {
        repeat(4) { engine.reply(200) }
        client.execute(post, "t")
        client.execute(post, "t")
        client.execute(get, "t")
        client.execute(get, "t")
        assertEquals(listOf(1_000L, 300L), clock.sleeps)
    }

    @Test
    fun `a dropped write is resent with the same idempotency key`() = runTest {
        engine.fail()
        engine.reply(200)
        client.execute(post, "t")
        assertEquals(2, engine.calls.size)
        val keys = engine.calls.map { it.headers["Idempotency-Key"] }
        assertNotNull(keys.first())
        assertEquals(keys.first(), keys.last())
        // Two writes are two keys.
        assertTrue(WeTrakrRequest(WeTrakrHttpMethod.POST, "/sync/tracking").idempotencyKey != post.idempotencyKey)
    }

    @Test
    fun `server errors are retried with backoff and give up after two retries`() = runTest {
        engine.reply(503)
        engine.reply(522)
        engine.reply(200, """{"ok":true}""")
        assertEquals("""{"ok":true}""", client.execute(get, "t").body)
        assertEquals(listOf(2_000L, 4_000L), clock.sleeps.filter { it >= 1_000L })

        repeat(3) { engine.reply(500) }
        assertEquals(500, assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.status)
        assertEquals("one send and two retries", 6, engine.calls.size)

        repeat(3) { engine.fail() }
        assertFailsSuspend<WeTrakrException> { client.execute(post, "t") }
        assertEquals(9, engine.calls.size)
    }

    @Test
    fun `a server Retry-After over 30 s is not waited out`() = runTest {
        engine.reply(503, headers = mapOf("Retry-After" to "120"))
        assertEquals(503, assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.status)
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `a write still running is sent again with its key`() = runTest {
        engine.reply(409, """{"error":"IDEMPOTENCY_IN_PROGRESS"}""")
        engine.reply(201)
        assertEquals(201, client.execute(post, "t").status)
        assertEquals(listOf(post.idempotencyKey, post.idempotencyKey), engine.calls.map { it.headers["Idempotency-Key"] })
        assertTrue(2_000L in clock.sleeps)
    }

    @Test
    fun `a concurrency refusal waits its Retry-After, or a second without one, never the minute's window`() = runTest {
        engine.reply(429, """{"error":"CONCURRENCY_LIMIT"}""", mapOf("Retry-After" to "3", "RateLimit-Reset" to "40"))
        engine.reply(429, """{"error":"CONCURRENCY_LIMIT"}""", mapOf("RateLimit-Reset" to "40"))
        engine.reply(200)
        assertEquals(200, client.execute(get, "t").status)
        assertEquals(3, engine.calls.size)
        // Each retry also waits out the 300 ms read spacing, already spent inside the longer wait: no pacing sleep.
        assertEquals(listOf(3_000L, 1_000L), clock.sleeps)
    }

    @Test
    fun `a server Retry-After within 30 s is waited out, and a huge one is not read as short`() = runTest {
        engine.reply(503, headers = mapOf("Retry-After" to "20"))
        engine.reply(200)
        client.execute(get, "t")
        assertEquals(listOf(20_000L), clock.sleeps)

        engine.reply(429, """{"message":"slow down"}""", mapOf("Retry-After" to "9300000000000000"))
        engine.reply(503, headers = mapOf("Retry-After" to "9300000000000000"))
        engine.reply(200)
        assertEquals(429, assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.status)
        // An unreadable Retry-After on a 5xx falls back to the backoff.
        client.execute(get, "t")
        assertTrue(2_000L in clock.sleeps)
    }

    @Test
    fun `only one call is in flight at a time`() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(200)
        engine.reply(200)
        val first = launch { client.execute(get, "t") }
        val second = launch { client.execute(post, "t") }
        assertEquals(1, engine.calls.size)
        gate.complete(Unit)
        first.join()
        second.join()
        assertEquals(2, engine.calls.size)
        assertEquals(1, engine.maxInFlight)
    }

    @Test
    fun `a refusal before sending sends nothing`() = runTest {
        assertFailsSuspend<WeTrakrPausedException> {
            client.execute(get, "t", beforeSend = { throw WeTrakrPausedException(WeTrakrPause.USER_QUOTA, 1L) })
        }
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `a per-minute window is waited out only when it ends within 5 s`() = runTest {
        engine.reply(429, """{"message":"Too many requests. Please slow down."}""", mapOf("RateLimit-Reset" to "3"))
        engine.reply(200)
        client.execute(get, "t")
        assertTrue(3_000L in clock.sleeps)

        engine.reply(429, """{"message":"Too many requests. Please slow down."}""", mapOf("Retry-After" to "0"))
        engine.reply(200)
        client.execute(get, "t")
        assertTrue("Retry-After 0 still waits a second", 1_000L in clock.sleeps)

        engine.reply(429, """{"message":"Too many requests. Please slow down."}""", mapOf("RateLimit-Reset" to "40"))
        val refused = assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }
        assertEquals(429, refused.status)
        assertNull(refused.error)
    }

    @Test
    fun `daily limits, a suspended key, plan limits and request errors are not retried`() = runTest {
        engine.reply(429, """{"error":"QUOTA_EXCEEDED","message":"..."}""", mapOf("Retry-After" to "1"))
        engine.reply(429, """{"error":"APP_QUOTA_EXCEEDED"}""")
        engine.reply(423, """{"message":"locked"}""")
        engine.reply(420, """{"error":"PLAN_LIMIT_REACHED"}""")
        engine.reply(401, """{"success":false,"error":{"code":"TOKEN_REVOKED","message":"x"}}""")
        engine.reply(302, "", mapOf("Location" to "https://elsewhere.example/"))

        val daily = assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }
        assertTrue(daily.isDailyLimit)
        assertEquals("APP_QUOTA_EXCEEDED", assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.error)
        assertTrue(assertFailsSuspend<WeTrakrApiException> { client.execute(post, "t") }.isKeySuspended)
        assertEquals("PLAN_LIMIT_REACHED", assertFailsSuspend<WeTrakrApiException> { client.execute(post, "t") }.error)
        assertEquals("TOKEN_REVOKED", assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.error)
        assertEquals(302, assertFailsSuspend<WeTrakrApiException> { client.execute(get, "t") }.status)
        assertEquals(6, engine.calls.size)
    }

    @Test
    fun `a reply too large is not downloaded again`() = runTest {
        engine.fail(WeTrakrReplyTooLargeException())
        assertFailsSuspend<WeTrakrReplyTooLargeException> { client.execute(get, "t") }
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `the hooks see the answer or the refusal`() = runTest {
        val seen = mutableListOf<String>()
        engine.reply(200, headers = mapOf("X-Quota-Remaining" to "9"))
        engine.reply(423)
        client.execute(get, "t", beforeSend = { seen += "before" }, onAnswer = { r, f -> seen += "${r?.headers?.get("x-quota-remaining")}/${f?.status}" })
        assertFailsSuspend<WeTrakrApiException> {
            client.execute(get, "t", onAnswer = { r, f -> seen += "${r?.status}/${f?.status}" })
        }
        assertEquals(listOf("before", "9/null", "null/423"), seen)
    }

    @Test
    fun `error codes are read from either shape and nothing else is kept`() {
        assertEquals("QUOTA_EXCEEDED", weTrakrErrorCode("""{"error":"QUOTA_EXCEEDED","message":"m"}"""))
        assertEquals("INVALID_MEDIA_ID", weTrakrErrorCode("""{"success":false,"error":{"code":"INVALID_MEDIA_ID"}}"""))
        assertNull(weTrakrErrorCode("""{"message":"Too many requests."}"""))
        assertNull(weTrakrErrorCode("""{"error":"has spaces; and <html>"}"""))
        assertNull(weTrakrErrorCode("<html>502</html>"))
        assertNull(weTrakrErrorCode(""))
    }

    @Test
    fun `an unsafe path or a plain-http base is refused before anything is built`() {
        assertThrows(IllegalArgumentException::class.java) { WeTrakrRequest(WeTrakrHttpMethod.GET, "/movies/../account") }
        assertThrows(IllegalArgumentException::class.java) { WeTrakrRequest(WeTrakrHttpMethod.GET, "/search?q=x") }
        assertThrows(IllegalArgumentException::class.java) { WeTrakrRequest(WeTrakrHttpMethod.GET, "//evil.example/x") }
        assertThrows(IllegalArgumentException::class.java) {
            WeTrakrApiConfiguration(clientId = { "k" }, appVersion = "1", baseUrl = "http://api.wetrakr.com")
        }
    }

    @Test
    fun `request and answer text leave tokens out`() {
        val request = WeTrakrRequest(WeTrakrHttpMethod.POST, "/oauth/logout", jsonBody = """{"refresh_token":"secret"}""")
        assertEquals("WeTrakrRequest(POST /oauth/logout)", request.toString())
        assertEquals("WeTrakrResponse(status=200)", WeTrakrResponse(200, """{"access_token":"secret"}""", emptyMap()).toString())
    }
}
