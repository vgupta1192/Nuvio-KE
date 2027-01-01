package com.nuvio.tv.core.server

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Spec 163 U4: the Usenet phone page's token, guard, forms, answers and close. */
class UsenetSetupServerTest {

    private val token = "0123456789abcdef0123456789abcdef"
    private val sends = mutableListOf<UsenetSetupSend>()
    private var result: UsenetSetupAnswer = UsenetSetupAnswer.Passed(saved = true)
    private val started = mutableListOf<UsenetSetupServer>()

    @After
    fun stopServers() = started.forEach { it.stop() }

    private fun newServer(
        stopGraceMs: Long = 0,
        handle: (UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer = { _, send -> sends += send; result },
    ) = UsenetSetupServer(token, { "<html>page</html>" }, handle, "127.0.0.1", 0, stopGraceMs, 5_000)

    private fun post(
        server: UsenetSetupServer,
        body: String = SERVER_JSON,
        path: String = "/u/$token/server",
        declaredLength: String? = body.toByteArray().size.toString(),
        origin: String? = null,
    ): NanoHTTPD.Response = server.serve(
        FakeUploadSession(path, kind = null, body = body.toByteArray(), declaredLength = declaredLength, origin = origin)
    )

    private fun get(server: UsenetSetupServer, path: String): NanoHTTPD.Response =
        server.serve(FakeUploadSession(path, method = NanoHTTPD.Method.GET, kind = null))

    private fun json(response: NanoHTTPD.Response) = Json.parseToJsonElement(response.bodyText()).jsonObject

    @Test
    fun `the page answers only under its token, with the token-path headers and the CSP`() {
        val server = newServer()
        val page = get(server, "/u/$token/")
        assertEquals(Status.OK, page.status)
        assertEquals("<html>page</html>", page.bodyText())
        assertEquals(INLINE_PAGE_CSP, page.getHeader("Content-Security-Policy"))
        assertEquals("no-store", page.getHeader("Cache-Control"))
        assertEquals("no-referrer", page.getHeader("Referrer-Policy"))
        assertEquals(Status.NOT_FOUND, get(server, "/u/ffffffffffffffffffffffffffffffff/").status)
        assertEquals(Status.NOT_FOUND, get(server, "/u/$token/server").status)
        assertEquals(Status.NOT_FOUND, post(server, path = "/u/$token/").status)
        assertEquals(Status.NOT_FOUND, post(server, path = "/u/$token/other").status)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a send under another token answers 404 after draining its body`() {
        val server = newServer()
        val stale = FakeUploadSession("/u/ffffffffffffffffffffffffffffffff/server", kind = null, body = SERVER_JSON.toByteArray())
        assertEquals(Status.NOT_FOUND, server.serve(stale).status)
        assertEquals(0, stale.stream.available())
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `the guard runs before the token and the handler`() {
        val server = newServer()
        assertEquals(Status.FORBIDDEN, post(server, origin = "https://evil.example").status)
        assertEquals(
            Status.FORBIDDEN,
            server.serve(FakeUploadSession("/u/$token/", method = NanoHTTPD.Method.GET, kind = null, host = "evil.example")).status,
        )
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `each form reaches the handler typed, its secrets kept out of toString`() {
        val server = newServer()
        assertEquals(Status.OK, post(server).status)
        assertEquals(Status.OK, post(server, INDEXER_JSON, "/u/$token/indexer").status)
        val form = (sends[0] as UsenetSetupSend.Server).form
        assertEquals("news.example.com", form.host)
        assertEquals(563, form.port)
        assertEquals(20, form.connections)
        assertTrue(form.backup)
        assertTrue(form.save)
        assertEquals(SECRET, form.password)
        val indexer = (sends[1] as UsenetSetupSend.Indexer).form
        assertEquals("https://api.indexer.example", indexer.url)
        assertEquals(SECRET, indexer.apiKey)
        assertFalse(SECRET in sends.toString())
        assertFalse("news.example.com" in sends.toString())
    }

    @Test
    fun `each answer has its status and carries no value`() {
        val server = newServer()
        result = UsenetSetupAnswer.Passed(saved = false, searchesBy = listOf("IMDb", "TVDB"))
        val passed = post(server)
        assertEquals(Status.OK, passed.status)
        val body = passed.bodyText()
        assertFalse(SECRET in body)
        val answer = Json.parseToJsonElement(body).jsonObject
        assertEquals("false", answer["saved"]!!.jsonPrimitive.content)
        assertEquals(listOf("IMDb", "TVDB"), answer["searchesBy"]!!.jsonArray.map { it.jsonPrimitive.content })

        result = UsenetSetupAnswer.Failed(UsenetSetupProblem.AUTH)
        val failed = post(server)
        assertEquals(422, failed.status.requestStatus)
        assertEquals("AUTH", json(failed)["problem"]!!.jsonPrimitive.content)

        result = UsenetSetupAnswer.NotSaved
        assertEquals(Status.SERVICE_UNAVAILABLE, post(server).status)
        result = UsenetSetupAnswer.SaveFailed
        assertEquals(Status.INTERNAL_ERROR, post(server).status)
        result = UsenetSetupAnswer.Closed
        assertEquals(Status.GONE, post(server).status)
    }

    @Test
    fun `the list answers under its token with the saved list, 503 unreadable, 410 closed`() {
        val list = UsenetSavedList(
            profile = "Arshad",
            servers = listOf(UsenetSavedServer("r1", "Eweka", "news.eweka.nl", 563, true, 20, "me", backup = true)),
            indexers = listOf(UsenetSavedIndexer("r2", "Nzbgeek", "https://api.nzbgeek.info", "/api")),
        )
        var answer: UsenetSetupAnswer = UsenetSetupAnswer.Listed(list)
        val server = newServer { _, send -> sends += send; answer }
        val ok = get(server, "/u/$token/list")
        assertEquals(Status.OK, ok.status)
        assertEquals("no-store", ok.getHeader("Cache-Control"))
        val body = json(ok)
        assertEquals("Arshad", body["profile"]!!.jsonPrimitive.content)
        assertEquals("r1", body["servers"]!!.jsonArray[0].jsonObject["ref"]!!.jsonPrimitive.content)
        assertEquals(listOf<UsenetSetupSend>(UsenetSetupSend.List), sends)
        assertEquals(Status.NOT_FOUND, get(server, "/u/ffffffffffffffffffffffffffffffff/list").status)
        assertEquals(Status.NOT_FOUND, post(server, path = "/u/$token/list").status)

        answer = UsenetSetupAnswer.NotSaved
        assertEquals(Status.SERVICE_UNAVAILABLE, get(server, "/u/$token/list").status)
        answer = UsenetSetupAnswer.Passed(saved = false)
        assertEquals(Status.INTERNAL_ERROR, get(server, "/u/$token/list").status)
        // A list answer to a form send is a handler bug, never sent as a list.
        answer = UsenetSetupAnswer.Listed(list)
        assertEquals(Status.INTERNAL_ERROR, post(server).status)
        server.close()
        assertEquals(Status.GONE, get(server, "/u/$token/list").status)
    }

    @Test
    fun `an edit's ref reaches the handler`() {
        val server = newServer()
        post(server, SERVER_JSON.dropLast(1) + ""","ref":"abc"}""")
        post(server, INDEXER_JSON.dropLast(1) + ""","ref":"def"}""", "/u/$token/indexer")
        assertEquals("abc", (sends[0] as UsenetSetupSend.Server).form.ref)
        assertEquals("def", (sends[1] as UsenetSetupSend.Indexer).form.ref)
        assertEquals("", UsenetIndexerForm(url = "u", apiKey = "k").ref)
    }

    @Test
    fun `bodies that are not a form answer 400, 411 and 413 without reaching the handler`() {
        val server = newServer()
        assertEquals(Status.BAD_REQUEST, post(server, body = "not json").status)
        assertEquals(Status.BAD_REQUEST, post(server, body = """{"host":"a"}""").status)
        assertEquals(Status.BAD_REQUEST, post(server, body = INDEXER_JSON).status)
        assertEquals(Status.LENGTH_REQUIRED, post(server, declaredLength = null).status)
        val big = "x".repeat(UsenetSetupServer.MAX_BODY_BYTES + 1)
        assertEquals(Status.PAYLOAD_TOO_LARGE, post(server, body = big).status)
        val dropped = FakeUploadSession("/u/$token/server", kind = null, body = SERVER_JSON.toByteArray(), failAfter = 4)
        assertEquals(Status.BAD_REQUEST, server.serve(dropped).status)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `after close a send answers 410 at once, drained and unhandled`() {
        val server = newServer()
        server.close()
        assertTrue(server.isClosed)
        val late = FakeUploadSession("/u/$token/server", kind = null, body = SERVER_JSON.toByteArray())
        assertEquals(Status.GONE, server.serve(late).status)
        assertEquals(0, late.stream.available())
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a close during a test still delivers the answer, then the server stops`() {
        val testing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val server = newServer(stopGraceMs = 200) { _, _ ->
            testing.countDown()
            finish.await(5, TimeUnit.SECONDS)
            UsenetSetupAnswer.Passed(saved = true)
        }.also(::startOnLoopback)
        var reply = ""
        val client = Thread { reply = rawPost(server.listeningPort) }.apply { start() }
        assertTrue(testing.await(5, TimeUnit.SECONDS))

        server.close()
        Thread.sleep(300)
        assertTrue(server.isAlive)
        finish.countDown()
        client.join(5_000)

        assertTrue(reply, reply.startsWith("HTTP/1.1 200"))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (server.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(server.isAlive)
    }

    @Test
    fun `the page escapes every text, names every problem and leaves no template behind`() {
        val context = mockk<Context>(relaxed = true) {
            every { getString(any()) } returns "it's"
        }
        val html = UsenetSetupWebPage.html(context)
        assertNoAbsoluteSameOriginPath(html)
        UsenetSetupProblem.entries.forEach { problem ->
            assertTrue(problem.name, "  ${problem.name}: '" in html || "  ${problem.name}_server: '" in html)
        }
        assertTrue("  INVALID_indexer: '" in html && "  AUTH_indexer: '" in html)
        assertFalse("an unescaped quote", "'it's'" in html)
        assertTrue("it\\'s" in html)
        assertFalse("a Kotlin template left in", "\${" in html)
    }

    private fun startOnLoopback(server: UsenetSetupServer) {
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        started += server
    }

    private fun rawPost(port: Int): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 10_000
        val body = SERVER_JSON.toByteArray(StandardCharsets.UTF_8)
        val head = "POST /u/$token/server HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(StandardCharsets.US_ASCII))
            write(body)
            flush()
        }
        val received = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        try {
            while (true) {
                val read = socket.getInputStream().read(buffer)
                if (read <= 0) break
                received.write(buffer, 0, read)
            }
        } catch (_: IOException) {
        }
        received.toString(StandardCharsets.UTF_8.name())
    }

    private companion object {
        const val SECRET = "s3cr3t-value-1234567890"
        val SERVER_JSON = """{"host":"news.example.com","port":563,"tls":true,"connections":20,"username":"me",""" +
            """"password":"$SECRET","backup":true,"save":true}"""
        val INDEXER_JSON = """{"url":"https://api.indexer.example","apiPath":"/api","apiKey":"$SECRET","save":false}"""
    }
}
