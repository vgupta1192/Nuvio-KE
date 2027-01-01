package com.nuvio.tv.core.player.thumbnail

import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 215 L2-05: the seek previews open the stream with its own headers. */
class RetrieverHeadersTest {

    @Test
    fun `stream headers are sent, a Range is not`() {
        assertEquals(
            mapOf("Referer" to "https://site/", "User-Agent" to "UA"),
            retrieverHeaders(mapOf("Referer" to "https://site/", "User-Agent" to "UA", "range" to "bytes=0-"))
        )
        assertEquals(emptyMap<String, String>(), retrieverHeaders(emptyMap()))
    }

    @Test
    fun `a credential refuses redirects to another host`() {
        assertEquals(
            mapOf("authorization" to "Bearer t", "android-allow-cross-domain-redirect" to "0"),
            retrieverHeaders(mapOf("authorization" to "Bearer t"))
        )
    }
}
