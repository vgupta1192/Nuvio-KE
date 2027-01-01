package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewznabIndexer
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 163 U2: the Newznab client against a local indexer. */
class NewznabClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private var nowMs = 1_763_000_000_000L
    private val key = "nzbKey123456"
    private val indexer by lazy { NewznabIndexer("Geek", server.url("/").toString(), apiKey = key) }
    private val stateFile by lazy { File(tmp.root, NewznabClient.STATE_FILE) }
    private var built = 0

    private fun client() = NewznabClient(
        httpClient = { built++; OkHttpClient() },
        states = NewznabIndexerStates({ stateFile }, { nowMs }),
        now = { nowMs },
        io = Dispatchers.Unconfined,
    )

    /** Answers by `t`: caps, or search pages of [perPage] numbered items out of [total]. */
    private fun indexerServing(total: Int, perPage: Int = 100, title: (Int) -> String = { "Interstellar.2014.1080p.R$it" }) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                return when (url.queryParameter("t")) {
                    "caps" -> MockResponse().setBody(CAPS)
                    else -> {
                        val offset = url.queryParameter("offset")!!.toInt()
                        val limit = url.queryParameter("limit")!!.toInt()
                        val items = (offset until minOf(total, offset + minOf(limit, perPage))).joinToString("") {
                            "<item><title>${title(it)}</title><link>/getnzb/$it?apikey=$key</link></item>"
                        }
                        MockResponse().setBody("""<rss><channel><newznab:response xmlns:newznab="x" offset="$offset" total="$total"/>$items</channel></rss>""")
                    }
                }
            }
        }
    }

    private val movie = UsenetSearchRequest(imdbId = "tt0816692", title = "Interstellar", year = 2014)
    private val caps = NewznabCapabilities(movieParams = setOf("q", "imdbid"), tvParams = setOf("q", "imdbid", "season", "ep"))

    @After
    fun stop() = server.shutdown()

    @Test
    fun `Z4 building it builds no HTTP client and writes nothing`() {
        client()
        assertEquals(0, built)
        assertFalse(stateFile.exists())
    }

    @Test
    fun `caps are asked once a week, an expired copy stands in when the indexer fails`() = runBlocking {
        server.enqueue(MockResponse().setBody(CAPS))
        val client = client()
        val first = client.capabilities(indexer)
        assertEquals(first, client.capabilities(indexer))
        assertEquals(1, server.requestCount)
        assertTrue(stateFile.readText().isNotEmpty())
        assertFalse(stateFile.readText().contains(key))
        // A new process reads the saved caps.
        assertEquals(first, client().capabilities(indexer))
        assertEquals(1, server.requestCount)

        nowMs += NewznabClient.CAPS_TTL_MS + 1
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(first, client.capabilities(indexer))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `pages are read up to the result limit and stop at the total`() = runBlocking {
        indexerServing(total = 250)
        val found = client().search(indexer, movie, caps)!!
        assertEquals(NewznabClient.DEFAULT_RESULTS, found.size)
        assertEquals(2, server.requestCount)
        assertEquals(found.size, found.map { it.nzbUrl }.toSet().size)

        // A short page moves the offset by what came, so nothing is skipped.
        indexerServing(total = 130, perPage = 40)
        val short = client().search(indexer, movie, caps)!!
        assertEquals(130, short.size)
    }

    @Test
    fun `an indexer that ignores offsets ends the paging`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                "<rss><channel>" + (0 until 100).joinToString("") { "<item><title>Interstellar.2014.R$it</title><link>/n/$it</link></item>" } + "</channel></rss>",
            )
        }
        assertEquals(100, client().search(indexer, movie, caps, results = 1000)!!.size)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a search spends at most ten pages, whatever the caps or total`() = runBlocking {
        indexerServing(total = 50_000)
        assertEquals(10, client().search(indexer, movie, caps.copy(limit = 1))!!.size)
        assertEquals(NewznabClient.MAX_PAGES, server.requestCount)
    }

    @Test
    fun `a body over 4 MiB or nested too deep is refused, never parsed`() = runBlocking {
        server.enqueue(MockResponse().setBody("<rss>" + " ".repeat(NewznabClient.MAX_XML_BYTES.toInt()) + "</rss>"))
        val big = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$big", big is NewznabResponseException)
        server.enqueue(MockResponse().setBody("<a>".repeat(100_000)))
        val deep = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$deep", deep is NewznabResponseException)
        // An error status runs the body through the error check first: no crash there either.
        server.enqueue(MockResponse().setResponseCode(500).setBody("<a x=\"/>\">".repeat(100_000)))
        val failed = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$failed", failed is IndexerHttpException && failed.code == 500)
    }

    @Test
    fun `releases are checked against the request and passworded ones dropped`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """<rss xmlns:newznab="x"><channel>
                <item><title>Interstellar.2014.1080p</title><link>/n/1</link></item>
                <item><title>Interstellar.1999.1080p</title><link>/n/2</link></item>
                <item><title>Interstellar.2014.2160p</title><link>/n/3</link><newznab:attr name="password" value="1"/></item>
                </channel></rss>""",
            ),
        )
        assertEquals(listOf("Interstellar.2014.1080p"), client().search(indexer, movie, caps)!!.map { it.title })
        assertNull(client().search(indexer, UsenetSearchRequest(), caps))
    }

    @Test
    fun `a 429 pauses the indexer across restarts, and a paused indexer is not asked`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        val client = client()
        val paused = runCatching { client.search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$paused", paused is IndexerCooldownException && paused.until == nowMs + 120_000)
        val again = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$again", again is IndexerCooldownException)
        assertEquals(1, server.requestCount)

        nowMs += 120_001
        indexerServing(total = 1)
        assertEquals(1, client.search(indexer, movie, caps)!!.size)
    }

    @Test
    fun `a spent quota pauses 30 minutes, a 0-left header 15`() = runBlocking {
        server.enqueue(MockResponse().setBody("""<error code="429" description="limit"/>"""))
        val quota = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$quota", quota is IndexerCooldownException && quota.until == nowMs + NewznabClient.QUOTA_MS)

        nowMs += NewznabClient.QUOTA_MS + 1
        server.enqueue(MockResponse().setBody("<rss><channel></channel></rss>").setHeader("x-api-remaining", "0"))
        assertEquals(emptyList<UsenetRelease>(), client().search(indexer, movie, caps))
        val next = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$next", next is IndexerCooldownException && next.until == nowMs + NewznabClient.EXHAUSTED_MS)
    }

    @Test
    fun `Retry-After dates pause until then, and no pause outlasts a day`() = runBlocking {
        val inTwoMinutes = java.time.Instant.ofEpochMilli(nowMs + 120_000).atZone(java.time.ZoneOffset.UTC)
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(inTwoMinutes)))
        val dated = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$dated", dated is IndexerCooldownException && dated.until == nowMs + 120_000)

        nowMs += 120_001
        server.enqueue(MockResponse().setBody("""<error code="500"/>""").setHeader("Retry-After", "99999999999999999"))
        val quota = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$quota", quota is IndexerCooldownException && quota.until == nowMs + NewznabClient.MAX_QUOTA_MS)

        // A key check whose own answer says nothing is left keeps that pause.
        server.enqueue(MockResponse().setBody(CAPS))
        server.enqueue(MockResponse().setBody("<rss><channel></channel></rss>").setHeader("x-api-remaining", "0"))
        client().verify(indexer)
        val kept = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()
        assertTrue("$kept", kept is IndexerCooldownException && kept.until == nowMs + NewznabClient.EXHAUSTED_MS)

        // A passing key check lifts the pause that was there before it.
        nowMs += 1
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "600"))
        runCatching { client().capabilities(indexer, live = true) }
        server.enqueue(MockResponse().setBody(CAPS))
        server.enqueue(MockResponse().setBody("<rss><channel></channel></rss>"))
        client().verify(indexer)
        indexerServing(total = 1)
        assertEquals(1, client().search(indexer, movie, caps)!!.size)
    }

    @Test
    fun `failures are categories that never carry the key, the host or the body`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("bad key $key"))
        val auth = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()!!
        assertTrue("$auth", auth is NewznabAuthException)
        server.enqueue(MockResponse().setResponseCode(404))
        val missing = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()!!
        assertTrue("$missing", missing is IndexerHttpException && isSearchRejection(missing))

        val host = server.hostName
        server.shutdown()
        val down = runCatching { client().search(indexer, movie, caps) }.exceptionOrNull()!!
        assertTrue("$down", down is IOException)
        for (e in listOf(auth, missing, down)) {
            val text = e.toString() + e.cause
            assertFalse(text, text.contains(key) || text.contains(host) || text.contains("bad key"))
        }
    }

    @Test
    fun `a season is asked once and serves its episodes, numbered only`() = runBlocking {
        val show = UsenetSearchRequest(imdbId = "tt0903747", title = "Breaking Bad", season = 2, episode = 3, series = true)
        indexerServing(total = 3) { listOf("Breaking.Bad.S02.1080p", "Breaking.Bad.S02E03.720p", "a1b2c3obfuscated")[it] }
        val client = client()
        val packs = client.seasonPacks(indexer, show, caps)!!
        assertEquals(listOf("Breaking.Bad.S02.1080p", "Breaking.Bad.S02E03.720p"), packs.map { it.title })
        assertNull(server.takeRequest().requestUrl!!.queryParameter("ep"))
        val requests = server.requestCount
        assertEquals(listOf("Breaking.Bad.S02.1080p"), client.seasonPacks(indexer, show.copy(episode = 4), caps)!!.map { it.title })
        assertEquals(requests, server.requestCount)
        assertNull(client.seasonPacks(indexer, show.copy(imdbId = null), caps.copy(tvParams = setOf("q", "season", "ep"))))
    }

    @Test
    fun `a key check fails on a login page served beside public caps`() = runBlocking {
        server.enqueue(MockResponse().setBody(CAPS))
        server.enqueue(MockResponse().setBody("<html><body>Sign in</body></html>"))
        val failed = runCatching { client().verify(indexer) }.exceptionOrNull()
        assertTrue("$failed", failed is NewznabResponseException)
        assertEquals(IndexerStatus(checkedAt = 0, pausedUntil = 0), client().status(indexer))
        server.enqueue(MockResponse().setBody(CAPS))
        server.enqueue(MockResponse().setBody("<rss><channel></channel></rss>"))
        client().verify(indexer)
        assertEquals(key, server.takeRequest().requestUrl!!.queryParameter("apikey"))
    }

    @Test
    fun `U4 status shows the last passed check and a pause still running, without a request`() = runBlocking {
        server.enqueue(MockResponse().setBody(CAPS))
        server.enqueue(MockResponse().setBody("<rss><channel></channel></rss>"))
        client().verify(indexer)
        val checked = nowMs
        nowMs += 60_000
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "600"))
        runCatching { client().search(indexer, movie, caps) }
        val requests = server.requestCount

        assertEquals(IndexerStatus(checkedAt = checked, pausedUntil = nowMs + 600_000), client().status(indexer))
        nowMs += 600_001
        assertEquals(IndexerStatus(checkedAt = checked, pausedUntil = 0), client().status(indexer))
        assertEquals(requests, server.requestCount)
    }

    private companion object {
        const val CAPS = """<caps><limits max="100"/><searching><search available="yes" supportedParams="q"/>
            <movie-search available="yes" supportedParams="q,imdbid"/><tv-search available="yes" supportedParams="q,imdbid,season,ep"/></searching></caps>"""
    }
}
