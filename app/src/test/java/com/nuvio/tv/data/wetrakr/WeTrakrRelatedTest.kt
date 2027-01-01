package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.domain.model.ContentType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W3b (A6/F7): More like this from WeTrakr's similar titles, app-key reads only. */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrRelatedTest {

    private val clock = FakeClock()
    private val engine = FakeWeTrakrEngine()
    private val quota = WeTrakrQuota { clock.now }

    private fun related() = WeTrakrRelated(weTrakrClient(engine, clock), quota, UnconfinedTestDispatcher())

    private val similar = """
        [
          {"id": 11, "type": "movie", "title": "Sintel", "ids": {"imdb": "tt1727587", "tmdb": 45745},
           "release_date": "2010-09-27", "poster_path": "/p.jpg", "backdrop_path": "/b.jpg"},
          {"id": 12, "type": "movie", "title": "Spring", "ids": {"tmdb": 563441}},
          {"id": 13, "type": "movie", "title": "No ids"},
          {"id": 14, "type": "show", "title": "A show in a movie list", "ids": {"imdb": "tt0000014"}}
        ]
    """.trimIndent()

    @Test
    fun `looks the title up, reads its similar titles and names them as the projection does`() = runTest {
        engine.reply(200, """{"id": 126, "type": "movie"}""")
        engine.reply(200, similar, mapOf("X-App-Quota-Limit" to "2000", "X-App-Quota-Remaining" to "1500"))

        val items = related().related("tt0468569", "movie")

        assertEquals(listOf("tt1727587", "tmdb:563441"), items.map { it.id })
        val first = items.first()
        assertEquals("Sintel", first.name)
        assertEquals(ContentType.MOVIE, first.type)
        assertEquals("2010", first.releaseInfo)
        assertEquals("https://image.tmdb.org/t/p/w780/b.jpg", first.poster)
        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", first.rawPosterUrl)
        assertEquals("/media/external/imdb/tt0468569", engine.calls[0].path)
        assertEquals("movie", engine.calls[0].query("type"))
        assertEquals("/movies/126/similar", engine.calls[1].path)
        assertEquals("12", engine.calls[1].query("limit"))
        // App-key reads: no sign-in sent, counted on the app key's allowance.
        assertTrue(engine.calls.none { call -> call.headers.keys.any { it.equals("Authorization", ignoreCase = true) } })
        assertEquals(1500, quota.app.value.remaining)
    }

    @Test
    fun `a series looks up a show and reads shows' similar, an answer is reused`() = runTest {
        engine.reply(200, """{"id": 7}""")
        engine.reply(200, """[{"id": 8, "type": "show", "title": "Agent 327", "ids": {"tvdb": 99}}]""")
        val related = related()

        assertEquals(listOf("tvdb:99"), related.related("tmdb:1399", "series").map { it.id })
        assertEquals(listOf("tvdb:99"), related.related("tmdb:1399", "series").map { it.id })

        assertEquals(2, engine.calls.size)
        assertEquals("/media/external/tmdb/1399", engine.calls[0].path)
        assertEquals("show", engine.calls[0].query("type"))
        assertEquals("/shows/7/similar", engine.calls[1].path)
    }

    @Test
    fun `a title WeTrakr does not know is empty and not asked again`() = runTest {
        engine.reply(404, """{"error": "NOT_FOUND"}""")
        val related = related()

        assertTrue(related.related("tt0000001", "movie").isEmpty())
        assertTrue(related.related("tt0000001", "movie").isEmpty())
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `a title whose similar list WeTrakr does not have is empty and not asked again`() = runTest {
        engine.reply(200, """{"id": 3}""")
        engine.reply(404, """{"error": "NOT_FOUND"}""")
        val related = related()

        assertTrue(related.related("tt0000003", "movie").isEmpty())
        assertTrue(related.related("tt0000003", "movie").isEmpty())
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `a title with no backdrop shows its poster, a string id still finds its backdrop`() {
        val items = weTrakrSimilarTitles(
            """[{"id": 1, "title": "Spring", "ids": {"tmdb": 5}, "poster_path": "/p.jpg"},
               {"id": "2", "title": "Sintel", "ids": {"tmdb": 6}, "backdrop_path": "/b.jpg"}]""",
            WeTrakrMediaType.MOVIE,
            12
        )
        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", items[0].poster)
        assertNull(items[0].background)
        assertEquals("https://image.tmdb.org/t/p/w780/b.jpg", items[1].poster)
    }

    @Test
    fun `a failure is empty and tried again next time`() = runTest {
        engine.reply(400, """{"error": "BAD"}""")
        engine.reply(200, """{"id": 5}""")
        engine.reply(200, "[]")
        val related = related()

        assertTrue(related.related("tt0000002", "movie").isEmpty())
        assertTrue(related.related("tt0000002", "movie").isEmpty())
        assertEquals(3, engine.calls.size)
    }

    @Test
    fun `a paused app key sends nothing`() = runTest {
        quota.recordFailure(null, WeTrakrApiException(423, null))

        assertTrue(related().related("tt0468569", "movie").isEmpty())
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `an id WeTrakr cannot look up sends nothing`() = runTest {
        assertTrue(related().related("kitsu:41370", "series").isEmpty())
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `the lookup id comes from IMDb, then TMDB, then TVDB`() {
        assertEquals("imdb" to "tt0468569", weTrakrLookup("tt0468569"))
        assertEquals("tmdb" to "155", weTrakrLookup("tmdb:155"))
        assertNull(weTrakrLookup("kitsu:1"))
        assertNull(weTrakrMediaId("""{"type": "movie"}"""))
        assertNull(weTrakrMediaId("not json"))
        assertEquals(126L, weTrakrMediaId("""{"id": "126"}"""))
    }
}
