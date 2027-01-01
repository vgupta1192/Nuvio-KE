package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.core.contentfilter.ActiveFilter
import com.nuvio.tv.core.contentfilter.TagPriority
import com.nuvio.tv.core.contentfilter.TagState
import com.nuvio.tv.core.contentfilter.TitleRef
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.contentfilter.titleKeysOf
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.contentfilter.FilterPack
import com.nuvio.tv.domain.contentfilter.PackWord
import com.nuvio.tv.domain.contentfilter.TitleTags
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 117 S8b (P8, M1 stages 7, 7b): what Detail's content-filter gate decides for a title. */
class DetailContentFilterGateTest {
    private val filter = ContentFilter(
        listOf(
            FilterPack("p5", words = listOf(PackWord("zombie"))),
            FilterPack("own:1", words = listOf(PackWord("night")))
        )
    )
    private val own = mapOf("own:1" to "Grandma's list")
    private var state: TagState = TagState.WordsOnly
    private val waits = mutableListOf<Triple<List<String>, TagPriority, Long>>()
    // A wait that ends with [afterWait] as the title's state (its tags arrived), or as it was (timeout).
    private var afterWait: TagState? = null
    private val lookup = mockk<TitleTagLookup> {
        // As the real lookup: an id TMDB has no namespace for is words-only (TitleTagLookupTest).
        every { state(any()) } answers { if (firstArg<TitleRef>().id.startsWith("kitsu:")) TagState.WordsOnly else state }
        every { tmdbKey(any()) } returns null
        every { retry(any()) } answers { retried += firstArg<TitleRef>().id }
        coEvery { awaitDecided(any(), any(), any()) } coAnswers {
            waits += Triple(firstArg<Collection<TitleRef>>().map { it.id }, secondArg(), thirdArg())
            afterWait?.let { state = it }
        }
    }

    private val retried = mutableListOf<String>()

    private fun gate(preview: Boolean = false) = DetailFilterGate.of(ActiveFilter(filter, preview, own), "Zayn")

    @Test
    fun `a words hit is blocked at once, naming the packs known without waiting for tags`() = runTest {
        state = TagState.Undecided
        assertEquals(
            DetailFilterBlock.Hidden("Zombie Night", "Zayn", listOf("p5", "own:1"), own),
            gate().judge(meta("Zombie Night"), lookup)
        )
        assertEquals("a hit by words decides without waiting", emptyList<Any>(), waits)
    }

    @Test
    fun `the filters may hide a title while they filter or are broken, not while previewing or with none on`() {
        assertTrue(gate().mayHide)
        assertTrue(DetailFilterGate.broken("Zayn").mayHide)
        assertFalse(gate(preview = true).mayHide)
        assertFalse(DetailFilterGate.of(null, "Zayn").mayHide)
    }

    @Test
    fun `a clean title opens`() = runTest {
        assertNull(gate().judge(meta("Spring"), lookup))
    }

    @Test
    fun `previewing, a hit opens normally (122 V2), without waiting for tags that cannot change that`() = runTest {
        state = TagState.Undecided
        assertNull(gate(preview = true).judge(meta("Zombie Night"), lookup))
        assertEquals(emptyList<Any>(), waits)
    }

    @Test
    fun `tags that arrive during the wait and hit are the block`() = runTest {
        state = TagState.Undecided
        afterWait = TagState.Tagged(TitleTags(emptySet(), setOf(1), listOf("zombie"), "en", adult = false))
        assertEquals(listOf("p5"), (gate().judge(meta("Spring"), lookup) as DetailFilterBlock.Hidden).packIds)
    }

    @Test
    fun `every open forgets an untagged title's failed-fetch backoff before it waits`() = runTest {
        state = TagState.Undecided
        gate().judge(meta("Spring"), lookup)
        assertEquals(listOf("tt1"), retried)
        coVerifyOrder {
            lookup.retry(match { it.id == "tt1" })
            lookup.awaitDecided(any(), TagPriority.NOW, any())
        }
    }

    @Test
    fun `an allowlisted pack's words hit waits for the title's TMDB id, then counts if none exempts it`() = runTest {
        val allow = ContentFilter(listOf(FilterPack("p11", words = listOf(PackWord("war")), allowTitles = setOf("movie:1"))))
        state = TagState.Undecided
        val block = DetailFilterGate.of(ActiveFilter(allow, preview = false), "Zayn").judge(meta("War Games"), lookup)
        assertEquals(DetailFilterBlock.Unchecked("War Games", "Zayn"), block)
        assertEquals(1, waits.size)
    }

    @Test
    fun `a title with no TMDB namespace is judged on its words at once`() = runTest {
        state = TagState.Undecided
        assertEquals(listOf("p5"), (gate().judge(meta("Zombie Hunt", id = "kitsu:9"), lookup) as DetailFilterBlock.Hidden).packIds)
        assertNull(gate().judge(meta("Spring", id = "kitsu:9"), lookup))
        assertEquals(emptyList<Any>(), waits)
    }

    @Test
    fun `an untagged title waits first in line for 8 s, then opens when its tags come clean`() = runTest {
        state = TagState.Undecided
        afterWait = TagState.WordsOnly
        assertNull(gate().judge(meta("Spring"), lookup))
        assertEquals(listOf(Triple(listOf("tt1"), TagPriority.NOW, DetailFilterGate.BUDGET_MS)), waits)
    }

    @Test
    fun `still untagged after the wait is Couldn't check, previewing too (122 N7)`() = runTest {
        state = TagState.Undecided
        assertEquals(DetailFilterBlock.Unchecked("Spring", "Zayn"), gate().judge(meta("Spring"), lookup))
        assertEquals(DetailFilterBlock.Unchecked("Spring", "Zayn"), gate(preview = true).judge(meta("Spring"), lookup))
    }

    @Test
    fun `no filter opens everything, a broken pack file checks nothing`() = runTest {
        assertNull(DetailFilterGate.of(null, "Zayn").judge(meta("Zombie Night"), lookup))
        assertNull(DetailFilterGate.of(ActiveFilter(null, preview = true), "Zayn").judge(meta("Zombie Night"), lookup))
        assertEquals(DetailFilterBlock.Unchecked("Spring", null), DetailFilterGate.broken(null).judge(meta("Spring"), lookup))
    }

    @Test
    fun `a hidden title is blocked at once on any id its page stored, named before other packs (Spec 167 C)`() = runTest {
        state = TagState.Undecided
        val hidden = FilterPack(ContentFilterSettings.HIDDEN_TITLES_ID, titleKeys = setOf("movie:tt1", "movie:tmdb:55"))
        val withHidden = ContentFilter(listOf(hidden) + filter.packs)
        val gate = DetailFilterGate.of(ActiveFilter(withHidden, preview = false, own), "Zayn")
        assertEquals(
            listOf(ContentFilterSettings.HIDDEN_TITLES_ID, "p5"),
            (gate.judge(meta("Zombie Spring"), lookup) as DetailFilterBlock.Hidden).packIds
        )
        assertEquals(
            listOf(ContentFilterSettings.HIDDEN_TITLES_ID),
            (gate.judge(meta("Spring", id = "tmdb:55"), lookup) as DetailFilterBlock.Hidden).packIds
        )
        assertEquals("a hidden title never waits for tags", emptyList<Any>(), waits)
        // Another IMDb id, whose TMDB id the cache knows: hidden through `movie:tmdb:55`.
        every { lookup.tmdbKey(match { it.id == "tt9" }) } returns "movie:55"
        assertEquals(
            listOf(ContentFilterSettings.HIDDEN_TITLES_ID),
            (gate.judge(meta("Spring", id = "tt9"), lookup) as DetailFilterBlock.Hidden).packIds
        )
        assertEquals(
            "the meta's IMDb id counts when the page came through another id",
            listOf(ContentFilterSettings.HIDDEN_TITLES_ID),
            (gate.judge(meta("Spring", id = "kitsu:4", imdbId = "tt1"), lookup) as DetailFilterBlock.Hidden).packIds
        )
        state = TagState.WordsOnly
        assertNull("a series with the same id is another title", gate.judge(meta("Spring", type = ContentType.SERIES), lookup))
        assertNull(gate.judge(meta("Spring", id = "tt2"), lookup))
    }

    @Test
    fun `with only hidden titles, an untagged title opens at once, tags can't change it (Spec 167 C)`() = runTest {
        state = TagState.Undecided
        val onlyHidden = ContentFilter(listOf(FilterPack(ContentFilterSettings.HIDDEN_TITLES_ID, titleKeys = setOf("movie:tt5"))))
        assertFalse(onlyHidden.needsTags)
        val gate = DetailFilterGate.of(ActiveFilter(onlyHidden, preview = false), "Zayn")
        assertNull(gate.judge(meta("Zombie Night"), lookup))
        assertEquals(DetailFilterBlock.Hidden("Spring", "Zayn", listOf(ContentFilterSettings.HIDDEN_TITLES_ID), emptyMap()), gate.judge(meta("Spring", id = "tt5"), lookup))
        assertEquals("never waits", emptyList<Any>(), waits)
        assertEquals(emptyList<String>(), retried)
    }

    @Test
    fun `title keys are every id the title is known by, in its kind's namespace`() {
        every { lookup.tmdbKey(match { it.id == "tt7" }) } returns "tv:70"
        assertEquals(setOf("tv:tt7", "tv:tmdb:70"), lookup.titleKeysOf("series", "tt7:1:2", null))
        assertEquals(setOf("tv:kitsu:3", "tv:tt7", "tv:tmdb:70", "tv:tmdb:71"), lookup.titleKeysOf("series", "kitsu:3", "tt7", 71))
        assertEquals(setOf("movie:tmdb:5"), lookup.titleKeysOf("movie", "tmdb:5", "not-imdb"))
        assertEquals("an id TMDB can't be asked about keys as given", setOf("tv:tmdb:tv:1399"), lookup.titleKeysOf("series", "tmdb:tv:1399", null))
        assertEquals(emptySet<String>(), lookup.titleKeysOf("channel", "tt7", "tt7"))
        assertEquals(emptySet<String>(), lookup.titleKeysOf("movie", " ", "tt7"))
    }

    private fun meta(name: String, id: String = "tt1", type: ContentType = ContentType.MOVIE, imdbId: String? = null) = Meta(
        id = id, type = type, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), writer = emptyList(), cast = emptyList(),
        castMembers = emptyList(), videos = emptyList(), country = null, awards = null, language = null,
        links = emptyList(), imdbId = imdbId
    )
}
