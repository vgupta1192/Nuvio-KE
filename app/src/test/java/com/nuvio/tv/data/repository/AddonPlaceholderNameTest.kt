package com.nuvio.tv.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class AddonPlaceholderNameTest {
    @Test
    fun `extracts host only and drops config path and query`() {
        assertEquals(
            "torrentio.strem.fun",
            addonPlaceholderName("https://torrentio.strem.fun/providers=yts|realdebrid=SECRET_TOKEN/manifest.json")
        )
        assertEquals(
            "torrentio.strem.fun",
            addonPlaceholderName("stremio://torrentio.strem.fun/providers=yts|realdebrid=SECRET_TOKEN/manifest.json")
        )
        assertEquals(
            "aiostreams.example.com",
            addonPlaceholderName("https://aiostreams.example.com/stremio/eyJlbmNyeXB0ZWQiOnRydWV9/manifest.json?key=secret")
        )
    }

    @Test
    fun `strips port userinfo fragment backslash path and query without slash`() {
        assertEquals(
            "aiostreams.example.com",
            addonPlaceholderName("https://aiostreams.example.com:8443/config/manifest.json")
        )
        assertEquals(
            "192.168.1.50",
            addonPlaceholderName("http://user:pass@192.168.1.50:7000/manifest.json")
        )
        assertEquals(
            "example.com",
            addonPlaceholderName("https://example.com?token=secret#frag")
        )
        assertEquals(
            "example.com",
            addonPlaceholderName("https://example.com\\realdebrid=SECRET/manifest.json")
        )
    }

    @Test
    fun `extracts IPv6 host without port and rejects unclosed bracket`() {
        assertEquals(
            "::1",
            addonPlaceholderName("http://[::1]:8080/manifest.json")
        )
        assertEquals(
            "Add-on",
            addonPlaceholderName("http://[bad/manifest.json")
        )
    }

    @Test
    fun `falls back to generic label for scheme-less blank or malformed input`() {
        assertEquals("Add-on", addonPlaceholderName("realdebrid=SECRET_TOKEN"))
        assertEquals("Add-on", addonPlaceholderName(""))
        assertEquals("Add-on", addonPlaceholderName("https://"))
        assertEquals("Add-on", addonPlaceholderName("/only/a/path"))
    }
}
