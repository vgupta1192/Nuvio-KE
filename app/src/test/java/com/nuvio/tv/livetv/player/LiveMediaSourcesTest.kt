package com.nuvio.tv.livetv.player

import androidx.media3.common.MimeTypes
import com.nuvio.tv.livetv.model.LiveStream
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Spec 34 D7: mime from the URL, else one GET for extension-less URLs (not Xtream live, Spec 78 D3); headers normalized. */
class LiveMediaSourcesTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder()
        .connectTimeout(LiveMediaSources.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(LiveMediaSources.READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    @Before
    fun setUp() {
        LiveMediaSources.clearSniffCache()
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        LiveMediaSources.clearSniffCache()
        server.shutdown()
    }

    private fun request(path: String, headers: Map<String, String> = emptyMap()) =
        LiveMediaSources.normalize(LiveStream(server.url(path).toString(), headers))

    @Test
    fun `rtsp keeps its URL and needs no request, other non-http schemes are named (Spec 90 L4)`() = runTest {
        // A .ts path would type as MPEG-TS without the rtsp guard.
        val rtsp = LiveMediaSources.normalize(LiveStream("rtsp://user:pw@cam.example:554/ch1.ts", mapOf("Referer" to "x")))
        assertEquals("rtsp://user:pw@cam.example:554/ch1.ts", rtsp.url)
        assertEquals(emptyMap<String, String>(), rtsp.headers)
        assertNull(LiveMediaSources.resolveMimeType(rtsp, client))

        assertNull(LiveMediaSources.unsupportedScheme("http://x/a.ts"))
        assertNull(LiveMediaSources.unsupportedScheme(" HTTPS://x/a.m3u8"))
        assertNull(LiveMediaSources.unsupportedScheme("rtsp://x/live"))
        assertNull(LiveMediaSources.unsupportedScheme("not a url"))
        assertEquals("rtmp", LiveMediaSources.unsupportedScheme("rtmp://x/live/stream"))
        assertEquals("udp", LiveMediaSources.unsupportedScheme("UDP://@239.0.0.1:1234"))
        assertEquals("srt", LiveMediaSources.unsupportedScheme("srt://x:9000"))
        assertNull(LiveMediaSources.unsupportedScheme("host.example/u/p/live?ref=http://x"))
    }

    @Test
    fun `an extension decides without a request`() = runTest {
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/live/index.m3u8"), client))
        assertEquals(MimeTypes.APPLICATION_MPD, LiveMediaSources.resolveMimeType(request("/live/manifest.mpd"), client))
        assertEquals(MimeTypes.VIDEO_MP2T, LiveMediaSources.resolveMimeType(request("/live/1234.ts"), client))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `an extension-less playlist is sniffed from its first bytes`() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("#EXTM3U\n#EXT-X-VERSION:3\n"))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/play/42"), client))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a TS body is progressive whatever its content type says (Spec 90 L2)`() = runTest {
        val ts = ByteArray(400).also { it[0] = 0x47; it[188] = 0x47 }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(okio.Buffer().write(ts)))
        assertNull(LiveMediaSources.resolveMimeType(request("/play/44"), client))
    }

    @Test
    fun `an HLS content type decides before the playlist text`() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody("x"))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/play/43"), client))
    }

    @Test
    fun `an extension-less Xtream live url plays as progressive without a request`() = runTest {
        // Answers a regressed sniff at once (as HLS), so it fails fast instead of on the read timeout.
        repeat(2) { server.enqueue(MockResponse().setBody("#EXTM3U")) }
        assertNull(LiveMediaSources.resolveMimeType(request("/user1/pass1/1003"), client))
        assertNull(LiveMediaSources.resolveMimeType(request("/live/user1/pass1/1004"), client))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `path tokens still type an Xtream-shaped url before the shortcut`() = runTest {
        // Non-Xtream HLS of the same shape keeps its old inference (Spec 78 D3 red-team r1).
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/hls/chan/1005"), client))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a near-Xtream url with a query is still sniffed`() = runTest {
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/user1/pass1/1003?token=x"), client))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `raw transport stream bytes and failures read as progressive`() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "video/mp2t").setBody("G\u0040\u0000\u0010 payload"))
        assertNull(LiveMediaSources.resolveMimeType(request("/stream/7"), client))
        server.enqueue(MockResponse().setResponseCode(404).setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/stream/8"), client))
    }

    @Test
    fun `stream headers go out on the sniff with the default user agent unless set`() = runTest {
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        LiveMediaSources.resolveMimeType(request("/a", mapOf("Referer" to "https://example.org/")), client)
        val first = server.takeRequest()
        assertEquals("https://example.org/", first.getHeader("Referer"))
        assertTrue(first.getHeader("User-Agent").orEmpty().startsWith("Mozilla/5.0"))

        server.enqueue(MockResponse().setBody("#EXTM3U"))
        LiveMediaSources.resolveMimeType(request("/b", mapOf("User-Agent" to "VLC/3.0")), client)
        assertEquals(listOf("VLC/3.0"), server.takeRequest().headers.values("User-Agent"))
    }

    @Test
    fun `the live client keeps the D7 timeouts and no call timeout`() {
        val live = LiveMediaSources.client(emptyMap())
        assertEquals(4_000, live.connectTimeoutMillis)
        assertEquals(8_000, live.readTimeoutMillis)
        assertEquals(0, live.callTimeoutMillis)
    }

    @Test
    fun `a redirect to an m3u8 path decides when the body does not`() = runTest {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/cdn/live/index.m3u8"))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/octet-stream").setBody("\n\n"))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/go/1"), client))
    }

    @Test
    fun `user info becomes basic auth and leaves the url`() {
        val normalized = LiveMediaSources.normalize(LiveStream("http://me:pw@host.example/live/1.ts"))
        assertEquals("http://host.example/live/1.ts", normalized.url)
        assertEquals("Basic bWU6cHc=", normalized.headers["Authorization"])
    }

    @Test
    fun `sniff cache hit skips the network for adaptive and progressive outcomes`() = runTest {
        val clock = { 10_000L }
        server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-VERSION:3\n"))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/hls"), client, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/hls"), client, clock))
        assertEquals(1, server.requestCount)

        val ts = ByteArray(400).also { it[0] = 0x47; it[188] = 0x47 }
        server.enqueue(MockResponse().setHeader("Content-Type", "video/mp2t").setBody(okio.Buffer().write(ts)))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/ts"), client, clock))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/ts"), client, clock))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `sniff cache does not cache http or network failures`() = runTest {
        val clock = { 10_000L }
        server.enqueue(MockResponse().setResponseCode(503).setBody("#EXTM3U"))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/http-fail"), client, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/http-fail"), client, clock))
        assertEquals(2, server.requestCount)

        // DISCONNECT_AFTER_REQUEST triggers on pooled sockets too (DISCONNECT_AT_START only fires on new accepts);
        // disable retries so the first call surfaces IOException to Callback.onFailure instead of consuming the next response.
        val noRetryClient = client.newBuilder().retryOnConnectionFailure(false).build()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/net-fail"), noRetryClient, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/net-fail"), noRetryClient, clock))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `sniff cache re-sniffs after TTL expires`() = runTest {
        var now = 10_000L
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/dash+xml").setBody("<MPD/>"))

        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/ttl"), client) { now })
        assertEquals(1, server.requestCount)

        now += LiveMediaSources.SNIFF_CACHE_TTL_MS - 1
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/ttl"), client) { now })
        assertEquals(1, server.requestCount)

        now += 1
        assertEquals(MimeTypes.APPLICATION_MPD, LiveMediaSources.resolveMimeType(request("/cache/ttl"), client) { now })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `sniff cache evicts least recently used entry past the bound`() = runTest {
        val clock = { 10_000L }
        val max = LiveMediaSources.SNIFF_CACHE_MAX_ENTRIES
        repeat(max + 2) { server.enqueue(MockResponse().setBody("#EXTM3U")) }

        for (i in 0..<max) {
            assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/lru/$i"), client, clock))
        }
        assertEquals(max, server.requestCount)

        // Touch /lru/0 so /lru/1 becomes the least recently used entry.
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/lru/0"), client, clock))
        assertEquals(max, server.requestCount)

        // Adding one more entry evicts /lru/1 while keeping /lru/0.
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/lru/$max"), client, clock))
        assertEquals(max + 1, server.requestCount)

        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/lru/0"), client, clock))
        assertEquals(max + 1, server.requestCount)

        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/lru/1"), client, clock))
        assertEquals(max + 2, server.requestCount)
    }

    @Test
    fun `sniff cache does not cache inconclusive 2xx responses`() = runTest {
        val clock = { 10_000L }

        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/empty-200"), client, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/empty-200"), client, clock))

        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/no-content"), client, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/no-content"), client, clock))

        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("<html><body>error</body></html>"))
        server.enqueue(MockResponse().setBody("#EXTM3U"))
        assertNull(LiveMediaSources.resolveMimeType(request("/cache/html-200"), client, clock))
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(request("/cache/html-200"), client, clock))

        assertEquals(6, server.requestCount)
    }

    @Test
    fun `sniff cache separates entries with different authorization headers on the same url`() = runTest {
        val clock = { 10_000L }
        val userA = request("/cache/auth", mapOf("Authorization" to "Basic YWxpY2U6MQ==", "Referer" to "https://a.example/"))
        val userB = request("/cache/auth", mapOf("Authorization" to "Basic Ym9iOjI=", "Referer" to "https://a.example/"))
        val userACaseAndOrder = request("/cache/auth", mapOf("referer" to "https://a.example/", "authorization" to "Basic YWxpY2U6MQ=="))

        server.enqueue(MockResponse().setBody("#EXTM3U"))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/dash+xml").setBody("<MPD/>"))

        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(userA, client, clock))
        assertEquals(MimeTypes.APPLICATION_MPD, LiveMediaSources.resolveMimeType(userB, client, clock))
        assertEquals(2, server.requestCount)

        // Same URL and headers (different casing and order) hits the existing entry.
        assertEquals(MimeTypes.APPLICATION_M3U8, LiveMediaSources.resolveMimeType(userACaseAndOrder, client, clock))
        assertEquals(2, server.requestCount)
    }
}
