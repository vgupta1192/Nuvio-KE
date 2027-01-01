package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.domain.model.UsenetRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 163 U3a: the search request from a stream request, Usenet rows, and the handle registry. */
class UsenetStreamsTest {

    private val key = "https://indexer.example/api?t=get&id=abc&apikey=SECRETKEY123"

    @Test
    fun `IMDb and TMDB ids search, a series only with its episode, anything else not at all`() {
        assertEquals(UsenetSearchRequest(imdbId = "tt1341338"), UsenetStreams.requestFor("movie", "tt1341338", null, null))
        assertEquals(
            UsenetSearchRequest(imdbId = "tt0944947", season = 1, episode = 2, series = true),
            UsenetStreams.requestFor("series", "tt0944947:1:2", 1, 2),
        )
        assertEquals(UsenetSearchRequest(tmdbId = "1399", season = 3, episode = 9, series = true), UsenetStreams.requestFor("Series", "tmdb:1399:3:9", 3, 9))
        assertNull(UsenetStreams.requestFor("series", "tt0944947", null, null))
        assertNull(UsenetStreams.requestFor("movie", "kitsu:1", null, null))
        assertNull(UsenetStreams.requestFor("movie", "tmdb:abc", null, null))
        assertNull(UsenetStreams.requestFor("channel", "tt1341338", null, null))
        // A movie never carries a season into the search.
        assertNull(UsenetStreams.requestFor("movie", "tt1341338", 1, 2)!!.season)
    }

    @Test
    fun `a release becomes a row named as drawn, with no link anywhere in it`() {
        val release = UsenetRelease("Tears.of.Steel.2012.2160p.WEB-DL.DDP5.1-FLUX", key, 14_900_000_000L, 1_700_000_000_000L, "NZBGeek")
        val row = UsenetStreams.rowOf(release, "h1")
        assertEquals("Usenet 2160p · NZBGeek", row.name)
        assertEquals("Usenet", row.addonName)
        assertEquals(release.title, row.title)
        assertEquals(release.title, row.behaviorHints?.filename)
        assertEquals(14_900_000_000L, row.behaviorHints?.videoSize)
        assertEquals(UsenetRow("h1", 1_700_000_000_000L, "NZBGeek"), row.usenet)
        assertNull(row.getStreamUrl())
        assertFalse(row.isTorrent())
        assertFalse(row.isExternal())
        assertEquals("usenet://h1", row.usenet!!.targetUrl())
        assertFalse(row.toString().contains("SECRETKEY123"))
        // No resolution in the name, no indexer name, no size: each left out.
        val bare = UsenetStreams.rowOf(UsenetRelease("Some.Release", key), "h2")
        assertEquals("Usenet", bare.name)
        assertNull(bare.behaviorHints?.videoSize)
    }

    @Test
    fun `rows are told apart by their handle, not their text`() {
        val release = UsenetRelease("Same.Title.1080p", key, 1L, 0L, "Geek")
        val a = UsenetStreams.rowOf(release, "h1")
        val b = UsenetStreams.rowOf(release, "h2")
        assertNotEquals(a.badgeMergeKey(), b.badgeMergeKey())
        assertNotEquals(a.stableKey(), b.stableKey())
    }

    @Test
    fun `one handle per profile and link, kept while found again`() {
        val releases = UsenetReleases()
        val first = releases.register(ListedRelease(1, "k", key, "T", 1L))
        assertTrue(first.matches(Regex("[0-9a-f]{32}")))
        assertEquals(first, releases.register(ListedRelease(1, "k", key, "T", 1L)))
        assertNotEquals(first, releases.register(ListedRelease(2, "k", key, "T", 1L)))
        assertEquals(key, releases.get(first)!!.nzbUrl)
        assertFalse(releases.get(first).toString().contains("SECRETKEY123"))
        releases.clear()
        assertNull(releases.get(first))
        assertNotEquals(first, releases.register(ListedRelease(1, "k", key, "T", 1L)))
    }

    @Test
    fun `the registry keeps the most recent releases only, and forgets their links too`() {
        val releases = UsenetReleases()
        val oldest = releases.register(ListedRelease(1, "k", "$key&n=0", "T", 1L))
        repeat(UsenetReleases.MAX_ENTRIES) { releases.register(ListedRelease(1, "k", "$key&n=${it + 1}", "T", 1L)) }
        assertNull(releases.get(oldest))
        // Found again after it was dropped: a new handle (its old link entry went with it).
        assertNotEquals(oldest, releases.register(ListedRelease(1, "k", "$key&n=0", "T", 1L)))
    }

    @Test
    fun `an indexer's search maps its releases and registers each`() = kotlinx.coroutines.test.runTest {
        val client = io.mockk.mockk<NewznabClient>()
        val indexer = NewznabIndexer("Geek", "https://geek.example", apiKey = "SECRETKEY123")
        val request = UsenetSearchRequest(imdbId = "tt1", season = 1, episode = 2, series = true)
        io.mockk.coEvery { client.capabilities(indexer) } returns NewznabCapabilities(limit = 50)
        io.mockk.coEvery { client.search(indexer, request, any(), any()) } returns listOf(UsenetRelease("Show.S01E02.1080p", key, indexerName = "Geek"))
        io.mockk.coEvery { client.seasonPacks(indexer, request, any(), any()) } returns null
        val releases = UsenetReleases()
        val streams = UsenetStreams(client, releases)

        val rows = streams.search(7, indexer, request, wholeSeason = false)
        assertEquals(listOf("Show.S01E02.1080p"), rows.map { it.title })
        val listed = releases.get(rows.single().usenet!!.handle)!!
        assertEquals(7, listed.profileId)
        assertEquals(NewznabIndexerStates.keyOf(indexer), listed.indexerKey)
        assertTrue(streams.search(7, indexer, request, wholeSeason = true).isEmpty())
        // One page per search: the indexer's page size, never a second API hit.
        io.mockk.coVerify { client.search(indexer, request, any(), 50) }
        io.mockk.coVerify { client.seasonPacks(indexer, request, any(), 50) }
    }

    @Test
    fun `a season pack listed for an episode carries no size, an episode release keeps its own`() {
        val pack = UsenetRelease("Show.S01.1080p.WEB-DL", key, 30_000_000_000L, 0L, "Geek")
        assertNull(UsenetStreams.rowOf(pack, "h1", series = true).behaviorHints?.videoSize)
        val episode = UsenetRelease("Show.S01E02.1080p.WEB-DL", key, 2_000_000_000L, 0L, "Geek")
        assertEquals(2_000_000_000L, UsenetStreams.rowOf(episode, "h2", series = true).behaviorHints?.videoSize)
    }

    @Test
    fun `clearing the registry moves its epoch`() {
        val releases = UsenetReleases()
        val before = releases.epoch
        releases.clear()
        assertNotEquals(before, releases.epoch)
    }
}
