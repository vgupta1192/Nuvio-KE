package com.nuvio.tv.domain.artwork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkPickTest {

    @Test
    fun `a title with an IMDb or TMDB id is known by every such id`() {
        assertEquals(setOf("tt123", "movie:tmdb:5"), artworkTitleKeys("movie", "tt123", knownTmdbId = 5))
        assertEquals(setOf("tt123", "tv:tmdb:5"), artworkTitleKeys("series", "tmdb:5", knownImdbId = "tt123"))
        assertEquals(setOf("tt123"), artworkTitleKeys("series", "tt123:1:2"))
        assertEquals(setOf("tv:tmdb:5"), artworkTitleKeys("series", "tmdb:5:1:2"))
    }

    @Test
    fun `a film and a show with the same TMDB number are two titles`() {
        assertEquals(setOf("movie:tmdb:5"), artworkTitleKeys("movie", "tmdb:5"))
        assertEquals(setOf("tv:tmdb:5"), artworkTitleKeys("tv", "tmdb:5"))
        assertEquals(setOf("movie:tmdb:5"), artworkTitleKeys("anime.movie", "tmdb:5"))
        assertEquals(setOf("tv:tmdb:5"), artworkTitleKeys("anime.series", "tmdb:5"))
        // Which of the two is unknown: no picks, unless an IMDb id names the title.
        assertEquals(emptySet<String>(), artworkTitleKeys("anime", "tmdb:5"))
        assertEquals(setOf("tt123"), artworkTitleKeys("anime", "tmdb:5", knownImdbId = "tt123"))
        assertEquals(setOf("tt123"), artworkTitleKeys("anime", "tt123", knownTmdbId = 5))
    }

    @Test
    fun `any other id counts alone, whatever else is known`() {
        assertEquals(setOf("kitsu:12"), artworkTitleKeys("series", "kitsu:12", knownImdbId = "tt123", knownTmdbId = 5))
        assertEquals(setOf("kitsu:12"), artworkTitleKeys("series", "kitsu:12:3"))
        assertEquals(setOf("tvdb:9"), artworkTitleKeys("series", "tvdb:9:1:2"))
        // Another addon's parts may name the title, so they are never cut.
        assertEquals(setOf("shop:1:100"), artworkTitleKeys("movie", "shop:1:100"))
        assertEquals(setOf("kitsu:anime:12"), artworkTitleKeys("series", "kitsu:anime:12"))
    }

    @Test
    fun `an id that could be a link or is too long has no keys`() {
        for (id in listOf("", "https://a.example/x?key=1", "a b", "a/b", "x".repeat(65), "tt123/../x")) {
            assertEquals(id, emptySet<String>(), artworkTitleKeys("movie", id))
        }
        assertEquals(setOf("tt123"), artworkTitleKeys("movie", "tt123", knownImdbId = "https://a.example", knownTmdbId = -1))
    }

    @Test
    fun `only TMDB's own form of path and language is accepted`() {
        assertNotNull(ArtworkPick.tmdb("/9F7daAmibx8ZHTE17CdM5FAwiHE.png", "en"))
        assertNotNull(ArtworkPick.tmdb("/9F7daAmibx8ZHTE17CdM5FAwiHE.jpg", null))
        for (path in listOf(
            "9F7daAmibx8ZHTE17CdM5FAwiHE.png", "/short.png", "/9F7daAmibx8ZHTE17CdM5FAwiHE.svg", "/../../abcdefgh.png",
            "//evil.example/abcdefgh.png", "/abcdefgh.png?x=1", "/abcdefgh.png\n", "/${"a".repeat(65)}.png"
        )) assertNull(path, ArtworkPick.tmdb(path, null))
        for (language in listOf("", "EN", "eng", "e", "en-US")) assertNull(language, ArtworkPick.tmdb("/abcdefgh.png", language))
        for (id in listOf("tt1234", "tt12345678901", "tmdb:5", "tt12345/../x")) assertNull(id, ArtworkPick.metaHub(id))
    }

    @Test
    fun `addresses are built on the source's own host`() {
        val tmdb = ArtworkPick.tmdb("/abcdefgh.jpg", null)!!
        assertEquals("https://image.tmdb.org/t/p/w300/abcdefgh.jpg", tmdb.address(ArtworkType.BACKDROP, ArtworkSize.TILE))
        assertEquals("https://image.tmdb.org/t/p/w1280/abcdefgh.jpg", tmdb.address(ArtworkType.BACKDROP, ArtworkSize.PREVIEW))
        assertEquals("https://image.tmdb.org/t/p/w185/abcdefgh.jpg", tmdb.address(ArtworkType.POSTER, ArtworkSize.TILE))
        val metaHub = ArtworkPick.metaHub("tt3521164")!!
        assertEquals(
            "https://images.metahub.space/background/small/tt3521164/img",
            metaHub.address(ArtworkType.BACKDROP, ArtworkSize.TILE)
        )
        assertNull(metaHub.address(ArtworkType.LANDSCAPE, ArtworkSize.TILE))
        assertNull(ArtworkPick.Own.address(ArtworkType.POSTER, ArtworkSize.TILE))
    }

    @Test
    fun `app and TMDB language tags meet in one code`() {
        val expected = mapOf(
            "en" to "en", "pt-BR" to "pt", "zh_TW" to "zh", "es-419" to "es", "iw" to "he", "in" to "id", "nb" to "no",
            "" to null, "fil" to null
        )
        assertEquals(expected, expected.mapValues { canonicalLanguage(it.key) })
    }
}
