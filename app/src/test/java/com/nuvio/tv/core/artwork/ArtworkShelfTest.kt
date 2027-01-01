package com.nuvio.tv.core.artwork

import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkLanguage.NoText
import com.nuvio.tv.domain.artwork.ArtworkLanguage.Tagged
import com.nuvio.tv.domain.artwork.ArtworkLanguage.Unknown
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource.METAHUB
import com.nuvio.tv.domain.artwork.ArtworkSource.OWN
import com.nuvio.tv.domain.artwork.ArtworkSource.TMDB
import com.nuvio.tv.domain.artwork.ArtworkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ArtworkShelfTest {

    private fun tmdb(name: String, language: String?, likes: Double, side: Int = 1000) = ArtworkImage(
        ArtworkPick.tmdb("/tmdbpic$name.jpg", language)!!, language?.let(::Tagged) ?: NoText, side, side, likes
    )

    private val metaHub = ArtworkImage(ArtworkPick.metaHub("tt3521164")!!, Unknown)
    private val german = tmdb("de", "de", 9.0, side = 3000)
    private val english = tmdb("en", "en", 5.0)
    private val clean = tmdb("clean", null, 1.0)
    private val cleaner = tmdb("cleaner", null, 2.0, side = 2000)
    private val all = listOf(german, clean, english, cleaner)

    private fun shelf(type: ArtworkType = ArtworkType.BACKDROP, pinned: ArtworkPick? = null, ownAddress: String? = null) =
        ArtworkShelf(type, "en-US", pinned, ownAddress)
    private fun answer(images: List<ArtworkImage>, type: ArtworkType = ArtworkType.BACKDROP) = ArtworkAnswer(mapOf(type to images))

    @Test
    fun `best match puts clean backdrops first, and the viewer's language first elsewhere`() {
        assertEquals(listOf(cleaner, clean, german, english), shelf().withAnswer(TMDB, answer(all)).tiles)
        val posters = shelf(ArtworkType.POSTER).withAnswer(TMDB, answer(all, ArtworkType.POSTER))
        assertEquals(listOf(english, german, cleaner, clean), posters.tiles)
    }

    @Test
    fun `the other sorts, with unknown likes and sizes last`() {
        val shelf = shelf().withAnswer(METAHUB, answer(listOf(metaHub))).withAnswer(TMDB, answer(all))
        assertEquals(
            listOf(german, english, cleaner, clean, metaHub),
            shelf.withFilters(ArtworkFilters(sort = ArtworkSort.MOST_LIKED)).tiles
        )
        assertEquals(
            listOf(german, cleaner, english, clean, metaHub),
            shelf.withFilters(ArtworkFilters(sort = ArtworkSort.LARGEST)).tiles
        )
    }

    @Test
    fun `a late source goes to the end until the viewer sorts or filters again`() {
        val shelf = shelf().withAnswer(METAHUB, answer(listOf(metaHub))).withAnswer(TMDB, answer(all))
        assertEquals(listOf(metaHub, cleaner, clean, german, english), shelf.tiles)
        assertEquals(listOf(cleaner, clean, german, english, metaHub), shelf.withFilters(shelf.filters).tiles)
    }

    @Test
    fun `an answer after a retry keeps places, and a missing one keeps the pictures`() {
        val shelf = shelf().withAnswer(TMDB, answer(listOf(clean, english)))
        assertEquals(listOf(clean, english, cleaner, german), shelf.withAnswer(TMDB, answer(all)).tiles)
        val noAnswer = ArtworkAnswer(emptyMap(), setOf(ArtworkType.BACKDROP))
        assertEquals(listOf(clean, english), shelf.withAnswer(TMDB, noAnswer).tiles)
    }

    @Test
    fun `options count under the other filter and never lead to an empty tab`() {
        val shelf = shelf().withAnswer(TMDB, answer(all)).withAnswer(METAHUB, answer(listOf(metaHub)))
        assertEquals(listOf(ArtworkOption(TMDB, 4), ArtworkOption(METAHUB, 1)), shelf.sourceOptions)
        assertEquals(
            listOf<ArtworkOption<ArtworkLanguage>>(
                ArtworkOption(NoText, 2), ArtworkOption(Tagged("en"), 1), ArtworkOption(Tagged("de"), 1), ArtworkOption(Unknown, 1)
            ),
            shelf.languageOptions
        )
        val cleanOnly = shelf.withFilters(ArtworkFilters(language = NoText))
        assertEquals(listOf(ArtworkOption(TMDB, 2)), cleanOnly.sourceOptions)
        assertEquals(2, cleanOnly.count)
        for (source in shelf.sourceOptions) {
            val chosen = shelf.withFilters(ArtworkFilters(source = source.value))
            assertEquals(source.count, chosen.count)
            for (language in chosen.languageOptions) {
                assertEquals(language.count, chosen.withFilters(chosen.filters.copy(language = language.value)).count)
            }
        }
    }

    @Test
    fun `a value the tab does not have becomes all`() {
        val shelf = shelf().withAnswer(TMDB, answer(all))
        assertEquals(ArtworkFilters(), shelf.withFilters(ArtworkFilters(OWN, Tagged("fr"))).filters)
        // Both exist, but not together: the source stays.
        val both = shelf.withAnswer(METAHUB, answer(listOf(metaHub))).withFilters(ArtworkFilters(METAHUB, NoText))
        assertEquals(ArtworkFilters(METAHUB, null), both.filters)
    }

    @Test
    fun `the saved pick is first at once and stays there under any filter`() {
        val loading = shelf(pinned = english.pick)
        assertEquals(listOf(english.pick), loading.tiles.map { it.pick })
        assertEquals(Tagged("en"), loading.tiles.single().language)
        assertEquals(0, loading.count)

        val shelf = loading.withAnswer(TMDB, answer(all))
        assertEquals(listOf(english, cleaner, clean, german), shelf.tiles)
        assertEquals(4, shelf.count)

        // Outside the filter it is still shown, but not counted.
        val cleanOnly = shelf.withFilters(ArtworkFilters(language = NoText))
        assertEquals(listOf(english, cleaner, clean), cleanOnly.tiles)
        assertEquals(2, cleanOnly.count)
    }

    @Test
    fun `a saved addon image keeps its picture when the app now draws it by itself and offers it no more`() {
        val address = "https://addon.example/p.jpg"
        val shelf = shelf(ArtworkType.POSTER, ArtworkPick.Own, address)
        for (state in listOf(shelf, shelf.withAnswer(OWN, answer(emptyList(), ArtworkType.POSTER)))) {
            assertEquals(address, state.tiles.single().address(ArtworkType.POSTER, ArtworkSize.TILE))
        }
        assertEquals(null, shelf(pinned = ArtworkPick.Own, ownAddress = " ").tiles.single().ownAddress)
        // Another source's pick never takes the addon's address.
        assertEquals(null, shelf(pinned = english.pick, ownAddress = address).tiles.single().ownAddress)
    }

    @Test
    fun `an addon's address never reaches a log line`() {
        val own = ArtworkImage(ArtworkPick.Own, Unknown, ownAddress = "https://addon.example/secret-key/p.jpg")
        assertFalse("secret-key" in answer(listOf(own)).toString())
    }
}
