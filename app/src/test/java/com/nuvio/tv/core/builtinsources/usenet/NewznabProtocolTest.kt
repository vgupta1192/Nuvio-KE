package com.nuvio.tv.core.builtinsources.usenet

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 163 U2: Newznab URLs, parsing, errors and the release checks. */
class NewznabProtocolTest {

    private val endpoint = "https://indexer.example.org/api".toHttpUrl()
    private val key = "nzbKey123456"
    private val caps = NewznabCapabilities(
        movieParams = setOf("q", "imdbid", "tmdbid", "year"),
        tvParams = setOf("q", "imdbid", "tvdbid", "season", "ep"),
    )
    private val movie = UsenetSearchRequest(imdbId = "tt0816692", tmdbId = "157336", title = "Interstellar", year = 2014)
    private val episode = UsenetSearchRequest(imdbId = "tt0903747", tvdbId = "81189", title = "Breaking Bad", year = 2008, season = 2, episode = 3, series = true)

    private fun release(title: String) = UsenetRelease(title, "https://indexer.example.org/getnzb/1")

    @Test
    fun `an id search takes the first id the caps accept, a movie in 2000 and an episode in 5000`() {
        val url = NewznabProtocol.searchUrl(endpoint, key, movie, caps)!!
        assertEquals("movie", url.queryParameter("t"))
        assertEquals("0816692", url.queryParameter("imdbid"))
        assertNull(url.queryParameter("q"))
        assertEquals("2000", url.queryParameter("cat"))
        assertEquals(key, url.queryParameter("apikey"))
        assertTrue(NewznabProtocol.isIdSearch(url))

        val tmdbOnly = NewznabProtocol.searchUrl(endpoint, key, movie, caps.copy(movieParams = setOf("tmdbid")))!!
        assertEquals("157336", tmdbOnly.queryParameter("tmdbid"))

        val ep = NewznabProtocol.searchUrl(endpoint, key, episode, caps)!!
        assertEquals("tvsearch", ep.queryParameter("t"))
        assertEquals("2", ep.queryParameter("season"))
        assertEquals("3", ep.queryParameter("ep"))
        assertEquals("5000", ep.queryParameter("cat"))
        val tvdb = NewznabProtocol.searchUrl(endpoint, key, episode.copy(imdbId = null), caps)!!
        assertEquals("81189", tvdb.queryParameter("tvdbid"))
    }

    @Test
    fun `without an id the title is searched as releases spell it, and a series needs its episode`() {
        val noIds = NewznabCapabilities(movieParams = setOf("q", "year"), tvParams = setOf("q", "season", "ep"))
        val url = NewznabProtocol.searchUrl(endpoint, key, UsenetSearchRequest(title = "Amélie", year = 2001), noIds)!!
        assertEquals("Amelie", url.queryParameter("q"))
        assertEquals("2001", url.queryParameter("year"))
        assertFalse(NewznabProtocol.isIdSearch(url))
        val show = NewznabProtocol.searchUrl(endpoint, key, episode.copy(imdbId = null, tvdbId = null, title = "Marvel's Daredevil"), noIds)!!
        assertEquals("Marvels Daredevil S02E03", show.queryParameter("q"))

        assertNull(NewznabProtocol.searchUrl(endpoint, key, episode.copy(episode = null), caps))
        assertNull(NewznabProtocol.searchUrl(endpoint, key, UsenetSearchRequest(), caps))
        // Season packs by id only, and never for a movie.
        assertNull(NewznabProtocol.searchUrl(endpoint, key, episode.copy(imdbId = null, tvdbId = null), noIds, wholeSeason = true))
        assertNull(NewznabProtocol.searchUrl(endpoint, key, movie, caps, wholeSeason = true))
        val season = NewznabProtocol.searchUrl(endpoint, key, episode, caps, wholeSeason = true)!!
        assertEquals("2", season.queryParameter("season"))
        assertNull(season.queryParameter("ep"))
    }

    @Test
    fun `caps are read, with the page limit kept within 1 to 100`() {
        val xml = """<?xml version="1.0"?><caps><limits max="500" default="100"/><searching>
            <search available="yes" supportedParams="q"/><tv-search available="yes" supportedParams="q,rid,tvdbid,season,ep"/>
            <movie-search available="no" supportedParams="q,imdbid"/></searching></caps>"""
        val read = NewznabProtocol.capabilities(xml)
        assertEquals(setOf("q", "rid", "tvdbid", "season", "ep"), read.tvParams)
        assertEquals(emptySet<String>(), read.movieParams)
        assertTrue(read.searchAvailable)
        assertEquals(100, read.limit)
    }

    @Test
    fun `releases resolve relative links, read size, date and the password flag`() {
        val xml = """<?xml version="1.0"?><rss xmlns:newznab="http://www.newznab.com/DTD/2010/feeds/attributes/"><channel>
            <newznab:response offset="0" total="2"/>
            <item><title>Interstellar.2014.2160p.UHD.BluRay.REMUX</title><link>/getnzb/abc?apikey=nzbKey123456</link>
              <pubDate>Mon, 05 Jan 2015 10:00:00 +0000</pubDate><newznab:attr name="size" value="80000000000"/></item>
            <item><title>Locked.Release</title><enclosure url="https://indexer.example.org/getnzb/def" length="10" type="application/x-nzb"/>
              <newznab:attr name="password" value="1"/><newznab:attr name="usenetdate" value="1420452000"/></item>
            <item><title></title><link>/getnzb/none</link></item>
            </channel></rss>"""
        val page = NewznabProtocol.releases(xml, endpoint, "Geek")
        assertEquals(2, page.total)
        assertEquals(3, page.items)
        val (first, second) = page.releases
        assertEquals("https://indexer.example.org/getnzb/abc?apikey=nzbKey123456", first.nzbUrl)
        assertEquals(80_000_000_000L, first.size)
        assertEquals(1_420_452_000_000L, first.publishedAt)
        assertEquals("Geek", first.indexerName)
        assertFalse(first.passworded)
        assertTrue(second.passworded)
        assertEquals(10L, second.size)
        assertEquals(1_420_452_000_000L, second.publishedAt)
        assertFalse(first.toString().contains(key))
    }

    @Test
    fun `Newznab errors become typed, and entity tricks or junk are refused without echoing the body`() {
        fun error(code: String) = """<?xml version="1.0"?><error code="$code" description="nzbKey123456"/>"""
        assertThrows(NewznabAuthException::class.java) { NewznabProtocol.capabilities(error("100")) }
        assertThrows(NewznabQuotaException::class.java) { NewznabProtocol.capabilities(error("429")) }
        assertThrows(NewznabUnsupportedSearchException::class.java) { NewznabProtocol.capabilities(error("201")) }
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.capabilities(error("900")) }
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/passwd">]><caps>&x;</caps>"""
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.capabilities(xxe) }
        val junk = assertThrows(NewznabResponseException::class.java) { NewznabProtocol.releases("<html>login nzbKey123456", endpoint, "G") }
        assertFalse(junk.message!!.contains(key))
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.releases("<caps/>", endpoint, "G") }
        // Depth is counted by the parser itself: quoted "/>" and processing instructions can't hide nesting.
        for (deep in listOf("<a>".repeat(50_000), "<a x=\"/>\">".repeat(50_000), "<a><?p </x></x></x>?>".repeat(50_000))) {
            assertThrows(NewznabResponseException::class.java) { NewznabProtocol.capabilities(deep) }
            NewznabProtocol.throwIfKnownError(deep)
        }
        // Attributes count against the cap too: one element with a huge attribute list is refused.
        val attrs = (0 until NewznabProtocol.MAX_ELEMENTS).joinToString(" ") { "a$it=\"\"" }
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.capabilities("<caps $attrs/>") }
        val wide = "<rss><channel>" + "<item/>".repeat(NewznabProtocol.MAX_ELEMENTS) + "</channel></rss>"
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.releases(wide, endpoint, "G") }
        // 32 levels read; CDATA and comments are text, not elements.
        val ok = "<rss>" + "<a>".repeat(NewznabProtocol.MAX_DEPTH - 1) + "</a>".repeat(NewznabProtocol.MAX_DEPTH - 1) +
            "<channel><item><title><![CDATA[Interstellar <2014>]]></title><!-- <x> --><link>/n/1</link></item></channel></rss>"
        assertEquals("Interstellar <2014>", NewznabProtocol.releases(ok, endpoint, "G").releases.single().title)
        // A key check: results or a refused search accept the key; a login page does not.
        NewznabProtocol.requireSearchAnswer(error("201"))
        assertThrows(NewznabResponseException::class.java) { NewznabProtocol.requireSearchAnswer("<html><body>Sign in</body></html>") }
    }

    @Test
    fun `a title search needs the release named after the title, and the year within one`() {
        val byTitle = movie.copy(imdbId = null, tmdbId = null)
        assertTrue(NewznabProtocol.matches(release("Interstellar.2014.1080p.BluRay.x264"), byTitle, idSearch = false))
        assertTrue(NewznabProtocol.matches(release("Interstellar 2015 2160p WEB-DL"), byTitle, idSearch = false))
        assertFalse(NewznabProtocol.matches(release("The.Science.of.Interstellar.2015.1080p"), byTitle, idSearch = false))
        assertFalse(NewznabProtocol.matches(release("Interstellar.1999.DVDRip"), byTitle, idSearch = false))
        // An id search trusts the id but not a contradicting year.
        assertTrue(NewznabProtocol.matches(release("a1b2c3d4e5f6"), movie, idSearch = true))
        assertFalse(NewznabProtocol.matches(release("Interstellar.2009.1080p"), movie, idSearch = true))
        // Year-like title words are no release year.
        assertTrue(NewznabProtocol.matches(release("1917.2019.1080p.BluRay"), UsenetSearchRequest(title = "1917", year = 2019), idSearch = false))
    }

    @Test
    fun `an episode release must number this episode, or be a pack of its season`() {
        fun ok(title: String, idSearch: Boolean = true, numbering: Boolean = false) =
            NewznabProtocol.matches(release(title), episode, idSearch, numbering)
        assertTrue(ok("Breaking.Bad.S02E03.1080p.BluRay"))
        assertTrue(ok("Breaking.Bad.2x03.720p"))
        assertTrue(ok("Breaking.Bad.S02E01-E05.1080p"))
        assertFalse(ok("Breaking.Bad.S02E01E05.1080p"))
        assertFalse(ok("Breaking.Bad.S02E04.1080p"))
        assertFalse(ok("Breaking.Bad.S03E03.1080p"))
        assertFalse(ok("Breaking.Bad.S02E02-10-00.A.M.1080p"))
        assertTrue(ok("Breaking.Bad.S02.1080p.BluRay"))
        assertTrue(ok("Breaking.Bad.S01-S03.1080p"))
        assertFalse(ok("Breaking.Bad.S03.1080p"))
        // Unnumbered: an id search only, never the season search.
        assertTrue(ok("a1b2c3d4e5f6"))
        assertFalse(ok("a1b2c3d4e5f6", numbering = true))
        assertFalse(ok("a1b2c3d4e5f6", idSearch = false))
        // By title the series name must lead: not a longer show holding it.
        assertFalse(NewznabProtocol.matches(release("Supernoobs.S02E03.Breaking.Bad"), episode, idSearch = false))
    }

    @Test
    fun `a pack's size counts per episode once each season's count is known`() {
        val pack = UsenetRelease("Show.S01-S02.1080p", "u", size = 20_000)
        assertEquals(listOf(1, 2), pack.packSeasons)
        assertEquals(1_000L, pack.episodeSize(mapOf(1 to 10, 2 to 10)))
        assertEquals(20_000L, pack.episodeSize(mapOf(1 to 10)))
        assertEquals(20_000L, pack.episodeSize(null))
        assertEquals(500L, UsenetRelease("Show.S01E01", "u", size = 500).episodeSize(mapOf(1 to 10)))
    }

    @Test
    fun `release spelling drops accents and apostrophes, umlauts both ways`() {
        assertEquals("Koenig", NewznabProtocol.releaseSpelling("König"))
        assertEquals("Konig", NewznabProtocol.releaseSpelling("König", umlauts = false))
        assertEquals("Amelie Marvels", NewznabProtocol.releaseSpelling("Amélie Marvel's"))
        assertEquals("Strasse", NewznabProtocol.releaseSpelling("Straße"))
    }
}
