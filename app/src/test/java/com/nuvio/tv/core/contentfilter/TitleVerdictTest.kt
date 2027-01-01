package com.nuvio.tv.core.contentfilter

import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.contentfilter.FilterPack
import com.nuvio.tv.domain.contentfilter.PackWord
import com.nuvio.tv.domain.contentfilter.TitleTags
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 122 V2: one title's verdict from its own text and its cached tags. */
class TitleVerdictTest {
    private val crime = FilterPack("p12", words = listOf(PackWord("mafia")), allowTitles = setOf("movie:238"))
    private val war = FilterPack("p11", words = listOf(PackWord("war")))
    private val filter = ContentFilter(listOf(war, crime))

    private val states = HashMap<String, TagState>()
    private var loaded = true
    private val aliases = HashMap<String, String>()
    private val lookup = mockk<TitleTagLookup> {
        every { state(any()) } answers { states[firstArg<TitleRef>().id] ?: TagState.WordsOnly }
        every { tagsLoaded } answers { loaded }
        every { tmdbKey(any()) } answers {
            val ref = firstArg<TitleRef>()
            if (ref.id.startsWith("tmdb:")) "${ref.kind.key}:${ref.id.removePrefix("tmdb:")}" else aliases[ref.id]
        }
    }

    private fun item(id: String, name: String, type: ContentType = ContentType.MOVIE, genres: List<String> = emptyList()) =
        MetaPreview(
            id = id, type = type, name = name, poster = null, posterShape = PosterShape.POSTER, background = null,
            logo = null, description = null, releaseInfo = null, imdbRating = null, genres = genres
        )

    private fun tagged(vararg keywords: String) = TagState.Tagged(
        TitleTags(emptySet(), keywords.map { 9_000 + KEYWORD_IDS.indexOf(it) }.toSet(), keywords.toList(), "en", false)
    )

    @Test
    fun `a clean decided title is clean`() {
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(filter, item("tt1", "Paddington")))
    }

    @Test
    fun `a clean title still waiting for tags is undecided`() {
        states["tt1"] = TagState.Undecided
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(filter, item("tt1", "Paddington")))
    }

    @Test
    fun `a word hit decides before the tags come`() {
        states["tt1"] = TagState.Undecided
        assertEquals(TitleVerdict.Hit(listOf("p11")), lookup.verdictOf(filter, item("tt1", "War Horse")))
    }

    @Test
    fun `every hitting pack is listed in pack order, tags included`() {
        states["tt1"] = tagged("mafia")
        assertEquals(TitleVerdict.Hit(listOf("p11", "p12")), lookup.verdictOf(filter, item("tt1", "War Games")))
    }

    @Test
    fun `an allowlisted pack's word hit waits while the IMDb id is unresolved`() {
        states["tt0068646"] = TagState.Undecided
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(filter, item("tt0068646", "Mafia Story")))
    }

    @Test
    fun `a tmdb id never waits for an alias`() {
        states["tmdb:500"] = TagState.Undecided
        assertEquals(TitleVerdict.Hit(listOf("p12")), lookup.verdictOf(filter, item("tmdb:500", "Mafia Story")))
    }

    @Test
    fun `a hit from a pack without an allowlist decides even while the alias is unresolved`() {
        states["tt0068646"] = TagState.Undecided
        assertEquals(
            TitleVerdict.Hit(listOf("p11", "p12")),
            lookup.verdictOf(filter, item("tt0068646", "Mafia War"))
        )
    }

    @Test
    fun `an allowlisted title is exempt from that pack only`() {
        aliases["tt0068646"] = "movie:238"
        states["tt0068646"] = tagged("mafia", "war")
        assertEquals(TitleVerdict.Hit(listOf("p11")), lookup.verdictOf(filter, item("tt0068646", "The Godfather")))
        states["tmdb:238"] = tagged("mafia")
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(filter, item("tmdb:238", "The Godfather")))
    }

    @Test
    fun `a type with no TMDB namespace is judged on words and genres`() {
        states["ch1"] = TagState.Undecided // never read: a channel has no TitleRef
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(filter, item("ch1", "Bluey", type = ContentType.CHANNEL)))
        assertEquals(
            TitleVerdict.Hit(listOf("p11")),
            lookup.verdictOf(filter, item("ch2", "War Diaries", type = ContentType.CHANNEL))
        )
    }

    // Spec 168 H1 (D4): rows carrying their TMDB keyword names.
    private fun row(
        id: String,
        name: String,
        keywords: List<String>?,
        type: ContentType = ContentType.MOVIE,
        genres: List<String> = listOf("Drama")
    ) = item(id, name, type, genres).copy(tmdbKeywordNames = keywords, tmdbId = 1)

    private val adultAnimation = FilterPack(
        "p20", animationKeywordIds = setOf(155722), keywordNamesById = mapOf(155722 to "crude humor")
    )
    private val rowFilter = ContentFilter(listOf(war, crime, adultAnimation))

    @Test
    fun `a row with keywords and no cached tags is decided on them, without waiting`() {
        states["tt1"] = TagState.Undecided
        val clean = row("tt1", "Paddington", listOf("bear", "london"))
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(rowFilter, clean))
        assertEquals(false, lookup.waitsForTags(rowFilter, clean, preview = false))
        assertEquals(false, lookup.waitsForTags(rowFilter, clean, preview = true))
        val hit = row("tt1", "Horse", listOf("world war i"))
        assertEquals(TitleVerdict.Hit(listOf("p11")), lookup.verdictOf(rowFilter, hit))
        assertEquals(false, lookup.waitsForTags(rowFilter, hit, preview = true))
    }

    @Test
    fun `with no keywords the row waits for TMDB as before`() {
        states["tt1"] = TagState.Undecided
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(rowFilter, row("tt1", "Paddington", null)))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(rowFilter, row("tt1", "Paddington", emptyList())))
    }

    @Test
    fun `an Animation movie waits for TMDB only while a pack matches Japanese animation (D4a)`() {
        states["tt1"] = TagState.Undecided
        val animatedMovie = row("tt1", "Toy Story", listOf("toy"), genres = listOf(" animation "))
        val withAnime = ContentFilter(listOf(war, crime, adultAnimation, FilterPack("anime", japaneseAnimation = true)))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(withAnime, animatedMovie))
        assertEquals(true, lookup.waitsForTags(withAnime, animatedMovie, preview = false))
        // No anime pack: decided on its row, animation-only keywords included.
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(rowFilter, animatedMovie))
        assertEquals(false, lookup.waitsForTags(rowFilter, animatedMovie, preview = false))
        val crude = row("tt1", "Movie", listOf("crude humor"), genres = listOf("Animation"))
        assertEquals(TitleVerdict.Hit(listOf("p20")), lookup.verdictOf(rowFilter, crude))
        // An Animation series decides on its row either way.
        val series = row("tt2", "Show", listOf("toy"), ContentType.SERIES, listOf("Animation"))
        states["tt2"] = TagState.Undecided
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(withAnime, series))
    }

    @Test
    fun `a row without genres waits for TMDB, which genre packs and the anime pack need`() {
        states["tt1"] = TagState.Undecided
        val withAnime = ContentFilter(listOf(war, crime, adultAnimation, FilterPack("anime", japaneseAnimation = true)))
        val noGenres = item("tt1", "Spirited", genres = emptyList()).copy(tmdbKeywordNames = listOf("spirit"), tmdbId = 1)
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(withAnime, noGenres))
        assertEquals(true, lookup.waitsForTags(withAnime, noGenres, preview = false))
        // Blank genre strings are no genres (review 43c5652c).
        val blankGenres = noGenres.copy(genres = listOf("", " "))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(withAnime, blankGenres))
    }

    @Test
    fun `a row with a genre not in English waits for TMDB, which genre packs need (Spec 202 L5-05)`() {
        states["tt1"] = TagState.Undecided
        val horror = ContentFilter(
            listOf(FilterPack("horror", genreNames = setOf("Horror"), keywordNamesById = mapOf(12339 to "slasher")))
        )
        val french = row("tt1", "La Nonne", listOf("nun"), genres = listOf("Drame", "Horreur"))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(horror, french))
        assertEquals(true, lookup.waitsForTags(horror, french, preview = false))
        // One foreign name among names that read the same in English is enough.
        val mixed = row("tt1", "La Nonne", listOf("nun"), genres = listOf("Action", "Horreur"))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(horror, mixed))
        // English rows still decide at once, whatever the case or padding.
        val english = row("tt1", "Paddington", listOf("bear"), genres = listOf(" family ", "Sci-Fi & Fantasy", ""))
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(horror, english))
        assertEquals(TitleVerdict.Hit(listOf("horror")), lookup.verdictOf(horror, english.copy(genres = listOf("HORROR"))))
    }

    @Test
    fun `a row without AIOMetadata's TMDB id, or read before the tag cache, waits for TMDB`() {
        states["tt1"] = TagState.Undecided
        val otherAddon = row("tt1", "Paddington", listOf("bear")).copy(tmdbId = null)
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(rowFilter, otherAddon))
        assertEquals(true, lookup.waitsForTags(rowFilter, otherAddon, preview = false))
        loaded = false
        val early = row("tt1", "Paddington", listOf("bear"))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(rowFilter, early))
        assertEquals(true, lookup.waitsForTags(rowFilter, early, preview = false))
        // A word hit before the load still waits while previewing, as before H1.
        assertEquals(true, lookup.waitsForTags(rowFilter, row("tt1", "War Horse", listOf("bear")), preview = true))
    }

    @Test
    fun `an Animation series is decided on its row, animation-only keywords included`() {
        states["tt2"] = TagState.Undecided
        val crude = row("tt2", "Show", listOf("Crude Humor"), ContentType.SERIES, listOf("Animation", "Comedy"))
        assertEquals(TitleVerdict.Hit(listOf("p20")), lookup.verdictOf(rowFilter, crude))
        val liveAction = row("tt2", "Show", listOf("crude humor"), ContentType.SERIES, listOf("Comedy"))
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(rowFilter, liveAction))
    }

    @Test
    fun `cached TMDB tags win over the row's keywords`() {
        states["tt1"] = tagged("mafia")
        assertEquals(
            TitleVerdict.Hit(listOf("p12")),
            lookup.verdictOf(rowFilter, row("tt1", "Plain", listOf("friendship")))
        )
        states["tt1"] = tagged("family")
        assertEquals(TitleVerdict.Clean, lookup.verdictOf(rowFilter, row("tt1", "Plain", listOf("world war ii"))))
    }

    @Test
    fun `a row hit only on allowlist packs waits for TMDB, which can exempt it`() {
        states["tt0068646"] = TagState.Undecided
        val godfather = row("tt0068646", "The Godfather", listOf("mafia"))
        assertEquals(TitleVerdict.Undecided, lookup.verdictOf(rowFilter, godfather))
        assertEquals(true, lookup.waitsForTags(rowFilter, godfather, preview = false))
        // A non-allowlist pack hitting too decides it at once.
        assertEquals(
            TitleVerdict.Hit(listOf("p11", "p12")),
            lookup.verdictOf(rowFilter, row("tt0068646", "The Godfather", listOf("mafia", "war hero")))
        )
    }

    private companion object {
        // One id per keyword name, as TMDB has: the matcher caches a keyword's name by its id.
        val KEYWORD_IDS = listOf("family", "zombie", "mafia", "war")
    }
}
