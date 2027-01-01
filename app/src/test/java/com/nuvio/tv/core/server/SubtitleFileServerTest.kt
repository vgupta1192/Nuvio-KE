package com.nuvio.tv.core.server

import android.content.Context
import com.nuvio.tv.data.local.PhoneSubtitleAddResult
import com.nuvio.tv.data.local.PhoneSubtitleStore
import com.nuvio.tv.domain.model.Subtitle
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 222 X3-09: the subtitle page's token, guard, POST answers and what a closed panel answers. */
class SubtitleFileServerTest {

    private val token = "0123456789abcdef0123456789abcdef"
    private val upload = ByteArray(64) { it.toByte() }
    private val sent = PhoneSubtitleAddResult.Added(Subtitle("phone", "phone-subtitle:/x.srt", "", "", null, localFile = "/x"))

    private var answer: PhoneSubtitleAddResult = sent
    private var onAdd: () -> Unit = {}
    private val added = mutableListOf<Pair<String, ByteArray>>()

    private val server = SubtitleFileServer(
        token = token,
        pageHtml = { "<html>page</html>" },
        addFile = { name, bytes ->
            onAdd()
            added += name to bytes
            answer
        },
        hostname = null,
        port = 0
    )

    private fun session(
        name: String? = "Film.srt",
        declaredLength: String? = upload.size.toString(),
        path: String = "/s/$token/subtitle",
        origin: String? = null,
        failAfter: Int? = null
    ) = FakeUploadSession(
        path, kind = null, body = upload, declaredLength = declaredLength, origin = origin, failAfter = failAfter,
        extraParameters = name?.let { mapOf("name" to it) }.orEmpty()
    )

    private fun post(session: FakeUploadSession = session()): NanoHTTPD.Response = server.serve(session)

    private fun get(path: String, host: String = FAKE_HOST): NanoHTTPD.Response =
        server.serve(FakeUploadSession(path, method = NanoHTTPD.Method.GET, kind = null, host = host))

    private fun word(response: NanoHTTPD.Response): String =
        Json.parseToJsonElement(response.bodyText()).jsonObject["result"]!!.jsonPrimitive.content

    @Test
    fun `the page answers only under its token, uncached and inline only`() {
        val page = get("/s/$token/")
        assertEquals("<html>page</html>", page.bodyText())
        assertEquals("no-store", page.getHeader("Cache-Control"))
        assertEquals("no-referrer", page.getHeader("Referrer-Policy"))
        assertEquals(INLINE_PAGE_CSP, page.getHeader("Content-Security-Policy"))
        listOf("/s/ffffffffffffffffffffffffffffffff/", "/s/$token/subtitle", "/f/$token/", "/").forEach {
            assertEquals(it, Status.NOT_FOUND, get(it).status)
        }
        assertEquals(Status.FORBIDDEN, get("/s/$token/", host = "evil.example").status)
        assertEquals(Status.FORBIDDEN, post(session(origin = "http://evil.example")).status)
        assertTrue(added.isEmpty())
    }

    @Test
    fun `a sent file reaches the store as sent`() {
        val response = post()
        assertEquals(Status.OK, response.status)
        assertEquals(SubtitleFileServer.SAVED, word(response))
        assertEquals("close", response.getHeader("Connection"))
        assertEquals("Film.srt", added.single().first)
        assertArrayEquals(upload, added.single().second)
    }

    @Test
    fun `each store result maps to its word and status`() {
        fun check(result: PhoneSubtitleAddResult, status: Int, expected: String) {
            answer = result
            val response = post()
            assertEquals(status, response.status.requestStatus)
            assertEquals(expected, word(response))
        }
        check(PhoneSubtitleAddResult.TooBig, 413, SubtitleFileServer.TOO_BIG)
        check(PhoneSubtitleAddResult.NotASubtitle, 422, SubtitleFileServer.NOT_SUBTITLE)
        check(PhoneSubtitleAddResult.Unreadable, 422, SubtitleFileServer.UNREADABLE)
        check(PhoneSubtitleAddResult.Failed, 500, SubtitleFileServer.FAILED)
    }

    @Test
    fun `a bad upload never reaches the store and frees the page`() {
        assertEquals(Status.BAD_REQUEST, post(session(name = null)).status)
        assertEquals(Status.LENGTH_REQUIRED, post(session(declaredLength = null)).status)
        val tooBig = post(session(declaredLength = (PhoneSubtitleStore.MAX_BYTES + 1).toString()))
        assertEquals(Status.PAYLOAD_TOO_LARGE, tooBig.status)
        assertEquals(SubtitleFileServer.TOO_BIG, word(tooBig))
        assertEquals(Status.BAD_REQUEST, post(session(failAfter = 10)).status)
        assertTrue(added.isEmpty())
        onAdd = { throw IllegalStateException("store") }
        assertEquals(SubtitleFileServer.FAILED, word(post()))
        onAdd = {}
        assertEquals(Status.OK, post().status)
    }

    @Test
    fun `a closed panel answers expired to every request, a file still arriving too`() {
        val sending = CountDownLatch(1)
        val closed = CountDownLatch(1)
        // The panel closes while the body is being read: nothing is stored for a page the viewer has left.
        val slow = object : NanoHTTPD.IHTTPSession by session() {
            override fun getInputStream() = object : java.io.ByteArrayInputStream(upload) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    sending.countDown()
                    closed.await(5, TimeUnit.SECONDS)
                    return super.read(b, off, len)
                }
            }
        }
        var late: NanoHTTPD.Response? = null
        val thread = Thread { late = server.serve(slow) }.apply { start() }
        assertTrue(sending.await(5, TimeUnit.SECONDS))
        server.expire()
        closed.countDown()
        thread.join(5_000)
        assertEquals(SubtitleFileServer.EXPIRED, word(late!!))
        assertEquals(Status.NOT_FOUND, get("/s/$token/").status)
        val stale = session()
        assertEquals(SubtitleFileServer.EXPIRED, word(post(stale)))
        assertEquals("drained, so the phone reads the answer", 0, stale.stream.available())
        assertTrue(added.isEmpty())
    }

    @Test
    fun `the phone whose file closes the panel still reads saved`() {
        onAdd = { server.expire() }
        assertEquals(SubtitleFileServer.SAVED, word(post()))
    }

    @Test
    fun `a second upload is refused while the first is being saved`() {
        val saving = CountDownLatch(1)
        val finish = CountDownLatch(1)
        onAdd = {
            saving.countDown()
            finish.await(5, TimeUnit.SECONDS)
        }
        val thread = Thread { post() }.apply { start() }
        assertTrue(saving.await(5, TimeUnit.SECONDS))
        assertEquals(SubtitleFileServer.BUSY, word(post()))
        finish.countDown()
        thread.join(5_000)
        assertEquals(1, added.size)
    }

    private fun page(title: String, season: Int? = null, episode: Int? = null): String {
        val context = mockk<Context>(relaxed = true) {
            every { getString(any()) } returns "it's"
            every { getString(any(), *anyVararg()) } returns "S1 E3"
        }
        return SubtitleFileWebPage.html(context, title, season, episode)
    }

    @Test
    fun `the page escapes every text and handles every word`() {
        val html = page("Tears of Steel", 1, 3)
        assertNoAbsoluteSameOriginPath(html)
        assertFalse("an unescaped quote", "'it's'" in html)
        assertFalse("a Kotlin template left in", "\${" in html)
        assertTrue("const MAX_BYTES = ${PhoneSubtitleStore.MAX_BYTES};" in html)
        assertTrue("const TYPES = ['srt', 'vtt', 'ass', 'ssa']" in html)
        assertTrue("const FILM = 'Tears of Steel', EPISODE = 'S1 E3';" in html)
        listOf(
            SubtitleFileServer.SAVED, SubtitleFileServer.NOT_SUBTITLE, SubtitleFileServer.TOO_BIG,
            SubtitleFileServer.UNREADABLE, SubtitleFileServer.EXPIRED
        ).forEach { assertTrue(it, "case '$it':" in html) }
        assertFalse("innerHTML" in html)
        val keys = Regex("""^\s+(\w+): '""", RegexOption.MULTILINE).findAll(html.substringAfter("const T = {").substringBefore("};"))
            .map { it.groupValues[1] }.toSet()
        val used = Regex("""data-t="(\w+)"|[^.\w]T\.(\w+)""").findAll(html).map { it.groupValues[1] + it.groupValues[2] }.toSet()
        assertEquals("texts missing or unused", keys, used)
    }

    @Test
    fun `an addon's title cannot leave its string`() {
        val html = page("a'b\\c\n\r\u2028</script><script>alert(1)<!--")
        val line = html.lines().single { "const FILM" in it }
        assertEquals("""const FILM = 'a\'b\\c   \u003C/script>\u003Cscript>alert(1)\u003C!--', EPISODE = '';""", line.trim())
    }
}
