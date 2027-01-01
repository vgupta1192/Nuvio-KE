package com.nuvio.tv.core.builtinsources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Spec 163 U2: what a saved server or indexer must be. */
class UsenetModelTest {

    private val server = NewsServer("news.example.net", 563, username = "kamal.nntp", password = "nn7pPass")
    private val indexer = NewznabIndexer("Geek", "https://indexer.example.org", apiKey = "nzbKey123456")

    @Test
    fun `a server takes a bare host, sane numbers and a one-line login`() {
        server.validate()
        server.copy(username = null, password = null).validate()
        server.copy(host = "2001:db8::1").validate()
        server.copy(host = "[2001:db8::1]").validate()
        for (bad in listOf(
            server.copy(host = " "), server.copy(host = "nntps://news.example.net"), server.copy(host = "news.example.net:563"),
            server.copy(port = 0), server.copy(connections = 0), server.copy(connections = NewsServer.MAX_CONNECTIONS + 1),
            server.copy(priority = 6), server.copy(host = "[2001:db8::1]:563"), server.copy(host = "[2001:db8::1"), server.copy(username = "a:b"), server.copy(password = "pw\r\nQUIT"),
        )) {
            val e = assertThrows(IllegalArgumentException::class.java) { bad.validate() }
            assertFalse(e.message!!.contains("nn7pPass"))
        }
    }

    @Test
    fun `an indexer endpoint gets its API path once, keeps its query, and refuses logins or fragments`() {
        assertEquals("https://indexer.example.org/api", indexer.endpoint().toString())
        assertEquals("https://hydra.example.org/nzbhydra/api", indexer.copy(url = "https://hydra.example.org/nzbhydra/api").endpoint().toString())
        assertEquals("https://p.example.org/1/api?x=1", indexer.copy(url = "https://p.example.org/1/api?x=1").endpoint().toString())
        assertEquals("https://p.example.org/", indexer.copy(url = "https://p.example.org", apiPath = "").endpoint().toString())
        assertNull(indexer.copy(url = "ftp://indexer.example.org").endpoint())
        indexer.validate()
        for (bad in listOf(
            indexer.copy(name = ""), indexer.copy(url = "indexer"), indexer.copy(url = "https://u:p@indexer.example.org"),
            indexer.copy(url = "https://indexer.example.org/#x"), indexer.copy(apiPath = "/../api"), indexer.copy(apiPath = "/api?x"),
            indexer.copy(apiKey = "key with space"),
        )) {
            val e = assertThrows(IllegalArgumentException::class.java) { bad.validate() }
            assertFalse(e.message!!.contains("nzbKey123456"))
        }
    }
}
