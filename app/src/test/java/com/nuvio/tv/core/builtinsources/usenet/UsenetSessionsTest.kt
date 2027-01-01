package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.player.UsenetSessionException
import com.nuvio.tv.core.player.UsenetSessionException.Reason
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Spec 163 U3b: engine sessions against MockWebServer as the engine; Z7 (no network while off). */
class UsenetSessionsTest {

    private val engineServer = MockWebServer()

    @After
    fun tearDown() = engineServer.shutdown()

    private val indexer = NewznabIndexer("Geek", "https://indexer.example.org", apiKey = "nzbKey123456")
    private val server = NewsServer("news.example.net", 563, username = "kamal nntp", password = "p:w/@%", connections = 20, priority = 2)
    private val nzbUrl = "https://indexer.example.org/getnzb/abc?apikey=nzbKey123456"

    private inner class Rig(
        var enabled: Boolean = true,
        var accounts: UsenetAccounts = UsenetAccounts(listOf(server), listOf(indexer)),
        val dns: MutableMap<String, List<String>> = mutableMapOf(
            "indexer.example.org" to listOf("93.184.216.34"),
            "news.example.net" to listOf("93.184.216.35"),
        ),
    ) {
        var reads = 0
        val host = FakeEngineHost { FakeEngineProcess(ready = "{\"protocol\":1,\"port\":${engineServer.port}}\n") }
        val engine = UsenetEngine({ enabled }, host, Dispatchers.IO, readyTimeoutMs = 2_000, exitGraceMs = 100)
        val releases = UsenetReleases()
        val sessions = UsenetSessions(
            accounts = { reads++; if (enabled) AccountRead.Ready(accounts) else null },
            releases = releases,
            engine = engine,
            httpClient = ::loopbackHttpClient,
            resolve = { name ->
                dns[name]?.map { InetAddress.getByName(it) }?.toTypedArray()
                    ?: if (name.first().isDigit() || ':' in name) arrayOf(InetAddress.getByName(name)) else throw UnknownHostException(name)
            },
        )

        fun handle(profileId: Int = 1, link: String = nzbUrl, by: NewznabIndexer = indexer) =
            releases.register(ListedRelease(profileId, NewznabIndexerStates.keyOf(by), link, "Big.Buck.Bunny.2008.2160p", 1L))
    }

    private fun opened(id: String, path: String = "/stream/$id/Big Buck Bunny.mkv") = MockResponse().setBody(
        """{"id":"$id","path":"$path","filename":"Big Buck Bunny.mkv","size":123456789,"subtitles":[],"startup":{}}""",
    )

    private val id1 = "a".repeat(48)
    private val id2 = "b".repeat(48)

    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body.readUtf8()).jsonObject

    private suspend fun assertRefused(reason: Reason, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (e: UsenetSessionException) {
            assertEquals(reason, e.reason)
        }
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!check()) {
            if (System.currentTimeMillis() > deadline) fail(what)
            Thread.sleep(10)
        }
    }

    @Test
    fun `an open sends the engine request and answers the player's URL`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1))

        val session = rig.sessions.open(1, rig.handle(), season = 1, episode = 2)

        assertEquals("http://127.0.0.1:${engineServer.port}/stream/$id1/Big%20Buck%20Bunny.mkv", session.url)
        assertEquals("Big Buck Bunny.mkv", session.filename)
        assertEquals(123456789L, session.size)
        assertFalse(session.toString().contains(id1))
        val request = engineServer.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/sessions", request.path)
        val token = Json.parseToJsonElement(rig.host.spawned.single().bootstrap).jsonObject["token"]!!.jsonPrimitive.content
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        val body = request.json()
        assertEquals("", body["keepSessionId"]!!.jsonPrimitive.content)
        assertEquals("unscoped", body["cacheScope"]!!.jsonPrimitive.content)
        assertEquals(nzbUrl, body["nzbUrl"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("nntps://kamal%20nntp:p%3Aw%2F%40%25@news.example.net:563/20?priority=2"),
            body["servers"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(1, body["season"]!!.jsonPrimitive.int)
        assertEquals(2, body["episode"]!!.jsonPrimitive.int)
        assertTrue(body["headers"]!!.jsonObject["User-Agent"]!!.jsonPrimitive.content.startsWith("Nuvio/"))
        val config = body["config"]!!.jsonObject
        assertEquals("low-memory", config["profile"]!!.jsonPrimitive.content)
        assertFalse(config["allowPrivateNetwork"]!!.jsonPrimitive.boolean)
        assertTrue(config["cacheNzb"]!!.jsonPrimitive.boolean)
        assertTrue(rig.engine.isRunning())
    }

    @Test
    fun `Z7 with Usenet off nothing starts and nothing is asked`() = runBlocking {
        val rig = Rig(enabled = false)
        val handle = rig.handle()
        assertRefused(Reason.DISABLED) { rig.sessions.open(1, handle, null, null) }
        assertTrue(rig.host.spawned.isEmpty())
        assertEquals(0, engineServer.requestCount)
    }

    @Test
    fun `a forgotten handle, another profile's or one whose indexer is gone opens nothing`() = runBlocking {
        val rig = Rig()
        assertRefused(Reason.NOT_FOUND) { rig.sessions.open(1, "f".repeat(32), null, null) }
        val handle = rig.handle(profileId = 2)
        assertRefused(Reason.NOT_FOUND) { rig.sessions.open(1, handle, null, null) }
        val gone = rig.handle(by = indexer.copy(apiKey = "rotatedKey99"))
        assertRefused(Reason.NOT_FOUND) { rig.sessions.open(1, gone, null, null) }
        rig.accounts = UsenetAccounts(emptyList(), listOf(indexer))
        assertRefused(Reason.SETUP) { rig.sessions.open(1, rig.handle(), null, null) }
        assertTrue(rig.host.spawned.isEmpty())
        assertEquals(0, engineServer.requestCount)
    }

    @Test
    fun `a switch keeps the playing session until the new one opens, then ends it`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1))
        val first = rig.sessions.open(1, rig.handle(), null, null)
        engineServer.takeRequest()
        engineServer.enqueue(opened(id2))
        engineServer.enqueue(MockResponse().setResponseCode(204))

        val second = rig.sessions.open(1, rig.handle(link = "$nzbUrl&2"), null, null)

        assertEquals(id1, engineServer.takeRequest().json()["keepSessionId"]!!.jsonPrimitive.content)
        val delete = engineServer.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("DELETE", delete.method)
        assertEquals("/sessions/$id1", delete.path)
        assertEquals(1, rig.host.spawned.size)
        // The older player leaving ends nothing; the newer one's release stops the engine.
        rig.sessions.release(first.url)
        Thread.sleep(200)
        assertTrue(rig.engine.isRunning())
        rig.sessions.release(second.url)
        eventually("stopped with the last session") { !rig.engine.isRunning() }
    }

    @Test
    fun `a failed open with nothing playing stops the engine, beside a playing one it keeps it`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(MockResponse().setResponseCode(422).setBody("missing articles"))
        assertRefused(Reason.UNPLAYABLE) { rig.sessions.open(1, rig.handle(), null, null) }
        assertFalse(rig.engine.isRunning())

        engineServer.enqueue(opened(id1))
        val playing = rig.sessions.open(1, rig.handle(), null, null)
        engineServer.enqueue(MockResponse().setResponseCode(422).setHeader("X-Usenet-Failure", "missing-article"))
        assertRefused(Reason.UNPLAYABLE) { rig.sessions.open(1, rig.handle(link = "$nzbUrl&2"), null, null) }
        assertTrue("the playing source goes on", rig.engine.isRunning())
        rig.sessions.release(playing.url)
        eventually("stopped") { !rig.engine.isRunning() }
    }

    @Test
    fun `engine failures map to categories, never to its text`() {
        assertEquals(Reason.BUSY, UsenetSessions.failureOf(409, null))
        assertEquals(Reason.UNPLAYABLE, UsenetSessions.failureOf(422, "invalid-article"))
        assertEquals(Reason.PROVIDER, UsenetSessions.failureOf(422, "provider"))
        assertEquals(Reason.PROVIDER, UsenetSessions.failureOf(422, "provider-quota"))
        assertEquals(Reason.PROVIDER, UsenetSessions.failureOf(400, "provider"))
        assertEquals(Reason.ENGINE_FAILED, UsenetSessions.failureOf(400, "configuration"))
        assertEquals(Reason.ENGINE_FAILED, UsenetSessions.failureOf(401, null))
        assertEquals(Reason.ENGINE_FAILED, UsenetSessions.failureOf(502, null))
    }

    @Test
    fun `a malformed answer replaces nothing`() = runBlocking {
        val endpoint = UsenetEngineEndpoint(1, "t")
        listOf(
            """{"id":"${"A".repeat(48)}","path":"/stream/${"A".repeat(48)}/x.mkv","filename":"x","size":1}""",
            """{"id":"$id1","path":"/stream/$id2/x.mkv","filename":"x","size":1}""",
            """{"id":"$id1","path":"/stream/$id1/","filename":"x","size":1}""",
            """{"id":"$id1","path":"/stream/$id1/x.mkv","filename":"x"}""",
            """{"id":"$id1","path":"/stream/$id1/x.mkv","filename":"x","size":-1}""",
            "not json",
        ).forEach { assertNull(it, UsenetSessions.parseOpen(it, endpoint)) }
        val disc = UsenetSessions.parseOpen("""{"id":"$id1","path":"/stream/$id1/BDMV/STREAM/00001.m2ts","filename":"x","size":1}""", endpoint)
        assertEquals("http://127.0.0.1:1/stream/$id1/BDMV/STREAM/00001.m2ts", disc!!.session.url)

        val rig = Rig()
        engineServer.enqueue(MockResponse().setBody("""{"id":"$id1","path":"/elsewhere"}"""))
        assertRefused(Reason.ENGINE_FAILED) { rig.sessions.open(1, rig.handle(), null, null) }
        assertFalse(rig.engine.isRunning())
    }

    @Test
    fun `the release's subtitle files come with the session, malformed entries left out`() {
        val endpoint = UsenetEngineEndpoint(7, "t")
        val open = UsenetSessions.parseOpen(
            """{"id":"$id1","path":"/stream/$id1/a.mkv","filename":"a.mkv","size":1,"subtitles":[""" +
                """{"id":"0","filename":"a.en.srt","lang":"en","path":"/subtitle/$id1/0/a.en.srt"},""" +
                """{"id":"1","filename":"a b.srt","lang":"x1y"},""" +
                """{"id":"-1","filename":"c.srt","lang":"en"},""" +
                """{"id":"2","filename":"d/e.srt","lang":"en"},""" +
                """{"filename":"f.srt"}]}""",
            endpoint,
        )!!
        val subtitles = open.session.subtitles
        assertEquals(listOf("a.en.srt", "a b.srt"), subtitles.map { it.filename })
        assertEquals("http://127.0.0.1:7/subtitle/$id1/0/a.en.srt", subtitles[0].url)
        assertEquals("http://127.0.0.1:7/subtitle/$id1/1/a%20b.srt", subtitles[1].url)
        assertEquals(listOf("en", "und"), subtitles.map { it.lang })
        // No subtitles key, or not a list: none, and the open still stands.
        assertTrue(UsenetSessions.parseOpen("""{"id":"$id1","path":"/stream/$id1/a.mkv","filename":"a","size":1}""", endpoint)!!.session.subtitles.isEmpty())
        assertTrue(UsenetSessions.parseOpen("""{"id":"$id1","path":"/stream/$id1/a.mkv","filename":"a","size":1,"subtitles":{}}""", endpoint)!!.session.subtitles.isEmpty())
    }

    @Test
    fun `a session is live while it is the open one on a running engine`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1))
        val session = rig.sessions.open(1, rig.handle(), null, null)
        assertTrue(rig.sessions.isLive(session.url))
        assertFalse(rig.sessions.isLive(session.url + "x"))
        // Leaving the app stops the engine with the session open (F5): the player must open it again.
        rig.engine.stop()
        assertFalse(rig.sessions.isLive(session.url))

        engineServer.enqueue(opened(id2))
        val again = rig.sessions.open(1, rig.handle(), null, null)
        assertTrue(rig.sessions.isLive(again.url))
        rig.sessions.release(again.url)
        assertFalse(rig.sessions.isLive(again.url))
    }

    @Test
    fun `a cancelled open cancels the engine request and stops the engine`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1).setHeadersDelay(10, TimeUnit.SECONDS))
        val open = async(Dispatchers.IO) { rig.sessions.open(1, rig.handle(), null, null) }
        assertTrue(engineServer.takeRequest(3, TimeUnit.SECONDS) != null)
        delay(100)
        open.cancel()
        open.join()
        eventually("stopped") { !rig.engine.isRunning() }
    }

    @Test
    fun `a LAN indexer allows private dials for its own downloads, with public news servers only`() = runBlocking {
        val hydra = NewznabIndexer("Hydra", "http://hydra.lan:5076", apiKey = "hydraKey1")
        val rig = Rig(accounts = UsenetAccounts(listOf(server), listOf(hydra)))
        rig.dns["hydra.lan"] = listOf("192.168.1.20")
        engineServer.enqueue(opened(id1))
        rig.sessions.open(1, rig.handle(link = "http://hydra.lan:5076/getnzb/abc", by = hydra), null, null)
        assertTrue(engineServer.takeRequest().json()["config"]!!.jsonObject["allowPrivateNetwork"]!!.jsonPrimitive.boolean)

        // A link on another private host is not the indexer's own download: refused as from a public indexer.
        assertRefused(Reason.PRIVATE_NETWORK) { rig.sessions.open(1, rig.handle(link = "http://192.168.1.1/x", by = hydra), null, null) }
        rig.dns["news.example.net"] = listOf("93.184.216.35", "10.0.0.9")
        assertRefused(Reason.PRIVATE_NETWORK) { rig.sessions.open(1, rig.handle(link = "http://hydra.lan:5076/2", by = hydra), null, null) }
        rig.dns.remove("news.example.net")
        assertRefused(Reason.PRIVATE_NETWORK) { rig.sessions.open(1, rig.handle(link = "http://hydra.lan:5076/3", by = hydra), null, null) }
        assertEquals(1, engineServer.requestCount)
    }

    @Test
    fun `a news server only on this network is refused beside a public indexer`() = runBlocking {
        val rig = Rig()
        rig.dns["news.example.net"] = listOf("192.168.1.30")
        assertRefused(Reason.PRIVATE_NETWORK) { rig.sessions.open(1, rig.handle(), null, null) }
        assertTrue(rig.host.spawned.isEmpty())
    }

    @Test
    fun `an engine that died while playing is not kept running by a failed open`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1))
        rig.sessions.open(1, rig.handle(), null, null)
        rig.host.spawned.single().exitCode = 9
        engineServer.enqueue(MockResponse().setResponseCode(422))
        assertRefused(Reason.UNPLAYABLE) { rig.sessions.open(1, rig.handle(link = "$nzbUrl&2"), null, null) }
        engineServer.takeRequest()
        assertEquals("", engineServer.takeRequest().json()["keepSessionId"]!!.jsonPrimitive.content)
        assertEquals(2, rig.host.spawned.size)
        assertFalse(rig.engine.isRunning())
    }

    @Test
    fun `a release while an open runs keeps the engine for it, or stops it when the open fails`() = runBlocking {
        val rig = Rig()
        engineServer.enqueue(opened(id1))
        val first = rig.sessions.open(1, rig.handle(), null, null)
        engineServer.takeRequest()
        engineServer.enqueue(opened(id2).setHeadersDelay(500, TimeUnit.MILLISECONDS))
        engineServer.enqueue(MockResponse().setResponseCode(204))
        val second = async(Dispatchers.IO) { rig.sessions.open(1, rig.handle(link = "$nzbUrl&2"), null, null) }
        engineServer.takeRequest(3, TimeUnit.SECONDS)
        rig.sessions.release(first.url)
        Thread.sleep(200)
        assertTrue("the open in flight keeps the engine", rig.engine.isRunning())
        val playing = second.await()
        assertTrue(rig.engine.isRunning())
        assertEquals("DELETE", engineServer.takeRequest(2, TimeUnit.SECONDS)!!.method)

        engineServer.enqueue(MockResponse().setResponseCode(422).setHeadersDelay(500, TimeUnit.MILLISECONDS))
        val third = async(Dispatchers.IO) { runCatching { rig.sessions.open(1, rig.handle(link = "$nzbUrl&3"), null, null) } }
        Thread.sleep(200)
        rig.sessions.release(playing.url)
        assertEquals(Reason.UNPLAYABLE, (third.await().exceptionOrNull() as UsenetSessionException).reason)
        eventually("stopped once the open failed with nothing playing") { !rig.engine.isRunning() }

        // A release followed at once by an open, the engine still up, is not refused as a switch-off.
        engineServer.enqueue(opened(id1))
        val again = rig.sessions.open(1, rig.handle(), null, null)
        engineServer.enqueue(opened(id2))
        rig.sessions.release(again.url)
        rig.sessions.open(1, rig.handle(link = "$nzbUrl&4"), null, null)
        Thread.sleep(200)
        assertTrue(rig.engine.isRunning())
    }

    @Test
    fun `a public indexer's download link on this network is refused before the engine starts`() = runBlocking {
        val rig = Rig()
        listOf("http://10.0.0.2/get", "http://127.0.0.1:8080/get", "http://[::1]/get", "http://169.254.169.254/latest").forEach { link ->
            assertRefused(Reason.PRIVATE_NETWORK) { rig.sessions.open(1, rig.handle(link = link), null, null) }
        }
        assertTrue(rig.host.spawned.isEmpty())

        // A name that does not resolve here is left to the engine's own dial check.
        engineServer.enqueue(opened(id1))
        rig.sessions.open(1, rig.handle(link = "https://dl.unknown.example/get"), null, null)
        assertFalse(engineServer.takeRequest().json()["config"]!!.jsonObject["allowPrivateNetwork"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `server URLs carry the login encoded, IPv6 bracketed and the plain scheme without TLS`() {
        assertEquals(
            "nntp://[2001:db8::1]:119/8?priority=1",
            UsenetSessions.serverUrl(NewsServer("2001:db8::1", 119, tls = false)),
        )
        assertEquals("nntps://[2001:db8::1]:563/8?priority=1", UsenetSessions.serverUrl(NewsServer("[2001:db8::1]", 563)))
        assertEquals("nntps://u%C3%A9@news.example.net:563/8?priority=5", UsenetSessions.serverUrl(NewsServer("news.example.net", 563, username = "u\u00e9", priority = 5)))
    }

    @Test
    fun `live stats ask the engine for the live session only and name its servers`() = runBlocking {
        val backup = NewsServer("backup.example.net", 563, priority = 3)
        val rig = Rig(accounts = UsenetAccounts(listOf(server, backup), listOf(indexer)))
        rig.dns["backup.example.net"] = listOf("93.184.216.36")
        engineServer.enqueue(opened(id1))
        val session = rig.sessions.open(1, rig.handle(), null, null)
        engineServer.takeRequest()

        // Any other URL: no request at all.
        assertNull(rig.sessions.liveStats(session.url + "x"))
        engineServer.enqueue(
            MockResponse().setBody(
                """{"providers":[{"server":0,"articles":120,"bytes":9000,"missing":2,"errors":1,"ttfbMs":84},""" +
                    """{"server":1,"articles":3,"bytes":10},{"server":7,"articles":5}],"streamFailure":"provider-quota"}""",
            ),
        )
        val stats = rig.sessions.liveStats(session.url)!!
        val request = engineServer.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/sessions/$id1/diagnostics", request.path)
        val token = Json.parseToJsonElement(rig.host.spawned.single().bootstrap).jsonObject["token"]!!.jsonPrimitive.content
        assertEquals("Bearer $token", request.getHeader("Authorization"))
        assertEquals(listOf("news.example.net", "backup.example.net"), stats.servers.map { it.host })
        assertEquals(listOf(false, true), stats.servers.map { it.backup })
        assertEquals(84L, stats.servers[0].ttfbMs)
        assertNull(stats.servers[1].ttfbMs)
        assertEquals(2L, stats.servers[0].missing)
        assertEquals("provider-quota", stats.streamFailure)

        // A failed answer is no stats, never an error.
        engineServer.enqueue(MockResponse().setResponseCode(404))
        assertNull(rig.sessions.liveStats(session.url))
    }

    @Test
    fun `stats answers that don't fit are null or skipped`() {
        val labels = UsenetSessions.labelsOf(listOf(server))
        assertNull(UsenetSessions.parseStats("not json", labels))
        val empty = UsenetSessions.parseStats("""{"streamFailure":""}""", labels)!!
        assertTrue(empty.servers.isEmpty())
        assertNull(empty.streamFailure)
        val bad = UsenetSessions.parseStats("""{"providers":[{"server":-1},{"articles":4},"x",{"server":0,"articles":-5}]}""", labels)!!
        assertEquals(1, bad.servers.size)
        assertEquals(0L, bad.servers.single().articles)
        assertFalse(bad.servers.single().backup)
        // Objects where numbers belong, a huge index, a huge count: no throw, nothing wrapped.
        val hostile = UsenetSessions.parseStats(
            """{"providers":[{"server":{"a":1}},{"server":4294967296},{"server":0,"articles":[1],"missing":9223372036854775807}],""" +
                """"streamFailure":{"x":1}}""",
            labels,
        )!!
        assertEquals(1, hostile.servers.size)
        assertEquals(0L, hostile.servers.single().articles)
        assertEquals(1L shl 40, hostile.servers.single().missing)
        assertNull(hostile.streamFailure)
    }
}
