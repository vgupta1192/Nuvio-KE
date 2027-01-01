package com.nuvio.tv.core.player

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A8 Y2-2: stream headers ride every redirect hop; credentials only to the origin host and port. */
class PlaybackRedirectHeadersTest {

    private lateinit var first: MockWebServer
    private lateinit var second: MockWebServer

    private val streamHeaders = mapOf(
        "Authorization" to "Bearer t",
        "Cookie" to "session=1",
        "X-Plex-Token" to "plex",
        "Referer" to "https://addon.example/",
        "X-Custom" to "kept",
    )

    @Before
    fun setUp() {
        first = MockWebServer().apply { start() }
        second = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        first.shutdown()
        second.shutdown()
    }

    private fun fetchVia(
        server: MockWebServer,
        redirectTarget: String,
        jarHost: String? = null,
    ) {
        first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", redirectTarget))
        server.enqueue(MockResponse().setBody("ok"))
        val jar = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                if (url.host == jarHost) listOf(Cookie.Builder().name("cdn").value("jar").hostOnlyDomain(url.host).build())
                else emptyList()
        }
        val built = OkHttpClient.Builder()
            .cookieJar(jar)
            .addNetworkInterceptor(PlayerPlaybackNetworking.redirectHeaderInterceptor(streamHeaders))
            .build()
        val request = Request.Builder().url(first.url("/a.mkv")).apply { streamHeaders.forEach { (k, v) -> header(k, v) } }.build()
        built.newCall(request).execute().use { assertEquals(200, it.code) }
    }

    private fun offSiteHost() = if (first.hostName == "localhost") "127.0.0.1" else "localhost"

    @Test
    fun sameOrigin_everyHopCarriesCredentials() {
        fetchVia(first, first.url("/b.mkv").toString())
        assertEquals("Bearer t", first.takeRequest().getHeader("Authorization"))
        val hop = first.takeRequest()
        assertEquals("Bearer t", hop.getHeader("Authorization"))
        assertEquals("session=1", hop.getHeader("Cookie"))
        assertEquals("plex", hop.getHeader("X-Plex-Token"))
    }

    @Test
    fun otherHost_dropsCredentials_keepsOtherHeaders() {
        val offSite = second.url("/b.mkv").newBuilder().host(offSiteHost()).build()
        fetchVia(second, offSite.toString())
        assertEquals("Bearer t", first.takeRequest().getHeader("Authorization"))
        val hop = second.takeRequest()
        assertNull(hop.getHeader("Authorization"))
        assertNull(hop.getHeader("Cookie"))
        assertNull(hop.getHeader("X-Plex-Token"))
        assertEquals("https://addon.example/", hop.getHeader("Referer"))
        assertEquals("kept", hop.getHeader("X-Custom"))
    }

    @Test
    fun sameHostOtherPort_dropsCredentials() {
        val otherPort = second.url("/b.mkv").newBuilder().host(first.hostName).build()
        fetchVia(second, otherPort.toString())
        first.takeRequest()
        val hop = second.takeRequest()
        assertNull(hop.getHeader("Authorization"))
        assertEquals("kept", hop.getHeader("X-Custom"))
    }

    @Test
    fun otherHost_jarCookieStays_streamCookieDropped() {
        val offSite = second.url("/b.mkv").newBuilder().host(offSiteHost()).build()
        fetchVia(second, offSite.toString(), jarHost = offSite.host)
        first.takeRequest()
        assertEquals("cdn=jar", second.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun sameOrigin_jarCookieNotOverwritten() {
        fetchVia(first, first.url("/b.mkv").toString(), jarHost = first.hostName)
        assertEquals("cdn=jar", first.takeRequest().getHeader("Cookie"))
        val hop = first.takeRequest()
        assertEquals("cdn=jar", hop.getHeader("Cookie"))
        assertEquals("Bearer t", hop.getHeader("Authorization"))
    }

    @Test
    fun credentialRule() {
        fun allowed(origin: String, target: String) =
            PlayerPlaybackNetworking.redirectCredentialsAllowed(origin.toHttpUrl(), target.toHttpUrl())
        assertTrue(allowed("https://dav.example/a", "https://DAV.example/b"))
        assertTrue(allowed("http://dav.example/a", "https://dav.example/b"))
        assertFalse(allowed("https://dav.example/a", "http://dav.example/b"))
        assertFalse(allowed("https://dav.example/a", "https://dav.example:8443/b"))
        assertFalse(allowed("https://dav.example/a", "https://cdn.example/b"))
    }
}
