package com.nuvio.tv.ui.screens.home

import android.content.Context
import com.nuvio.tv.core.artwork.ArtworkPickFailureMemory
import com.nuvio.tv.core.artwork.ArtworkPickFallback
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.MadePosterDrawing
import com.nuvio.tv.core.posters.RatingPosterFailureMemory
import com.nuvio.tv.core.posters.RatingPosterFallback
import com.nuvio.tv.core.posters.RatingPosterState
import com.nuvio.tv.core.posters.RatingPosterTemplate
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.ArtworkType.BACKDROP
import com.nuvio.tv.domain.artwork.ArtworkType.LANDSCAPE
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.artwork.BackdropArt
import com.nuvio.tv.ui.artwork.pickedBackdrop
import com.nuvio.tv.ui.theme.NuvioMarquee
import com.nuvio.tv.ui.util.asStable
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Spec 211 P3, P4, D10-D12: which picture a card asks for, and what follows when it fails. */
class ArtworkPickCardSpecTest {

    private val home = NuvioMarquee.tokens.home
    private var now = 1_000_000L
    private val failures = ArtworkPickFailureMemory { now }
    private val template = (RatingPosterTemplate.parse(
        "https://pp.example.com/poster?imdb_id={imdb_id?}&type={type}&access_key=SECRET"
    ) as RatingPosterTemplate.Parsed.Valid).template
    private val ratings = RatingPosterState.On(template)

    private val catalog = CatalogRow(
        addonId = "a", addonName = "A", addonBaseUrl = "https://a.example", catalogId = "top",
        catalogName = "Top", type = ContentType.MOVIE, items = emptyList()
    )

    private fun card(
        id: String = ID,
        shape: PosterShape = PosterShape.POSTER,
        poster: String? = ADDON_POSTER,
        background: String? = ADDON_BACKDROP,
        landscapePoster: String? = null
    ) = buildCatalogItem(
        MetaPreview(
            id = id, type = ContentType.MOVIE, name = "Title", poster = poster, posterShape = shape,
            background = background, logo = null, description = null, releaseInfo = null,
            imdbRating = null, genres = emptyList(), landscapePoster = landscapePoster
        ),
        catalog, useLandscapePosters = false, occurrence = 0
    )

    private fun continueWatching(thumbnail: String? = null, poster: String? = ADDON_POSTER, backdrop: String? = ADDON_BACKDROP) =
        ModernCarouselItem(
            key = "cw", title = "Show", subtitle = null, imageUrl = poster,
            heroPreview = HeroPreview(
                title = "Show", logo = null, description = null, episodeLabel = null, yearText = null, imdbText = null,
                genres = emptyList<String>().asStable(), poster = poster, backdrop = backdrop, imageUrl = poster
            ),
            payload = ModernPayload.ContinueWatching(
                ContinueWatchingItem.InProgress(
                    WatchProgress(
                        contentId = ID, contentType = "series", name = "Show", poster = poster,
                        backdrop = backdrop, logo = null, videoId = "$ID:3:9", season = 3, episode = 9,
                        episodeTitle = null, position = 1_000L, duration = 10_000L, lastWatched = 0L
                    ),
                    episodeThumbnail = thumbnail
                )
            )
        )

    private fun picks(vararg picked: Pair<ArtworkType, ArtworkPick>, key: String = ID) = ArtworkPicks(
        1,
        ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf(key), picked.associate { (t, p) -> t to PickedArtwork(p, 1) })))),
        allowed = true
    )

    private fun ModernCarouselItem.spec(
        picks: ArtworkPicks,
        landscape: Boolean = false,
        cwPoster: Boolean = false,
        thumbs: Boolean = false,
        blur: Boolean = false,
        ratings: RatingPosterState = RatingPosterState.Off
    ) = marqueeImageRequestSpec(landscape, cwPoster, thumbs, blur, home, ratings, RatingPosterFailureMemory(), picks, failures)

    /** The addresses the card tries, in order. */
    private fun MarqueeImageSpec?.chain(): List<String> = generateSequence(this) { it.fallback }.map { it.url }.toList()

    @Test
    fun `a poster card draws its poster pick, then the rating poster, then the addon's`() {
        val spec = card().spec(picks(POSTER to enPoster), ratings = ratings)!!
        assertEquals(listOf(EN_POSTER, RATING, ADDON_POSTER), spec.chain())
        assertEquals(ADDON_POSTER, spec.addonUrl)
        assertEquals(home.portraitCardWidth to home.portraitCardHeight, spec.width to spec.height)
        // A backdrop or landscape pick is not a poster.
        assertEquals(listOf(ADDON_POSTER), card().spec(picks(BACKDROP to plain, LANDSCAPE to enWide)).chain())
        // Another title's.
        assertEquals(listOf(ADDON_POSTER), card(id = "tt999").spec(picks(POSTER to enPoster)).chain())
    }

    @Test
    fun `a landscape card draws the landscape pick, then the backdrop pick, then its own`() {
        val both = picks(BACKDROP to plain, LANDSCAPE to enWide)
        assertEquals(listOf(EN_WIDE, PLAIN, ADDON_BACKDROP), card().spec(both, landscape = true).chain())
        assertEquals(listOf(PLAIN, ADDON_BACKDROP), card().spec(picks(BACKDROP to plain), landscape = true).chain())
        // A wide card in a mixed row is one too; a square card has no picks.
        assertEquals(EN_WIDE, card(shape = PosterShape.LANDSCAPE).spec(both)!!.url)
        assertEquals(1, card(shape = PosterShape.SQUARE).spec(picks(POSTER to enPoster, BACKDROP to plain)).chain().size)
    }

    @Test
    fun `the title text goes for a landscape pick and a backdrop marked as having a title only`() {
        assertTrue(card().spec(picks(LANDSCAPE to enWide), landscape = true)!!.titled)
        assertTrue(card().spec(picks(BACKDROP to enWide), landscape = true)!!.titled)
        assertFalse(card().spec(picks(BACKDROP to plain), landscape = true)!!.titled)
        assertFalse(card().spec(picks(BACKDROP to ArtworkPick.metaHub(ID)!!), landscape = true)!!.titled)
        assertFalse(card().spec(picks(), landscape = true)!!.titled)
    }

    @Test
    fun `the addon's own image, picked, replaces the rating poster, and the next pick where the place has none`() {
        val own = picks(POSTER to ArtworkPick.Own, LANDSCAPE to ArtworkPick.Own, BACKDROP to plain)
        assertEquals(ADDON_POSTER, card().spec(own, ratings = ratings)!!.url)
        assertEquals(ADDON_POSTER, card().spec(own)!!.url)
        assertEquals(ADDON_POSTER, continueWatching().spec(own, cwPoster = true, ratings = ratings)!!.url)
        val wide = card(landscapePoster = ADDON_WIDE).spec(own, landscape = true)!!
        assertEquals(listOf(ADDON_WIDE, PLAIN, ADDON_BACKDROP), wide.chain())
        assertTrue(wide.titled)
        assertEquals(listOf(PLAIN, ADDON_BACKDROP), continueWatching().spec(own, cwPoster = false).chain())
        val onlyOwn = picks(LANDSCAPE to ArtworkPick.Own)
        assertEquals(listOf(ADDON_BACKDROP), continueWatching().spec(onlyOwn).chain())
    }

    @Test
    fun `a title with no picture of its own shows its pick`() {
        val spec = card(poster = null, background = null).spec(picks(POSTER to enPoster))!!
        assertEquals(listOf(EN_POSTER), spec.chain())
        val request = spec.request(mockk<Context>(relaxed = true), 10, 10).build()
        assertNull(request.extras[ArtworkPickFallback.KEY]!!.next)
        assertEquals(EN_POSTER, continueWatching(poster = null, backdrop = null).spec(picks(POSTER to enPoster), cwPoster = true)!!.url)
    }

    @Test
    fun `continue watching keeps the episode's picture when that is on, and follows the pick else`() {
        val both = picks(BACKDROP to plain, LANDSCAPE to enWide, POSTER to enPoster)
        val withThumb = continueWatching(thumbnail = THUMB)
        val episode = withThumb.spec(both, thumbs = true, blur = true)!!
        assertEquals(listOf(THUMB), episode.chain())
        assertTrue(episode.blur)
        assertEquals(EN_WIDE, withThumb.spec(both, thumbs = false)!!.url)
        // On, but this episode has none: the card shows the show's art, so the pick.
        assertEquals(EN_WIDE, continueWatching().spec(both, thumbs = true)!!.url)
        // The poster style never shows an episode.
        assertEquals(EN_POSTER, withThumb.spec(both, cwPoster = true, thumbs = true)!!.url)
        // The big background follows the pick either way.
        assertEquals(PLAIN, both.pickedBackdrop(backdropArtOf(withThumb, ADDON_BACKDROP, both)))
    }

    @Test
    fun `folders and placeholders have no picks`() {
        val folder = buildCollectionFolderItem(
            Collection(id = "c", title = "C", folders = emptyList()),
            CollectionFolder(id = "f", title = "F", coverImageUrl = "https://img/cover.jpg")
        )
        val all = picks(POSTER to enPoster, BACKDROP to plain)
        assertEquals(listOf("https://img/cover.jpg"), folder.spec(all).chain())
        assertTrue(folder.artworkKeys().isEmpty())
    }

    @Test
    fun `a known-bad pick is skipped, and the pick is the first again once it is not`() {
        val both = picks(BACKDROP to plain, LANDSCAPE to enWide)
        failures.record(EN_WIDE, IOException())
        val spec = card().spec(both, landscape = true)!!
        assertEquals(listOf(PLAIN, ADDON_BACKDROP), spec.chain())
        assertFalse(spec.titled)
        now += ArtworkPickFailureMemory.TRANSIENT_TTL_MS + 1
        assertEquals(EN_WIDE, card().spec(both, landscape = true)!!.url)
    }

    @Test
    fun `only the wait for the limits holds a card, and only a card that can have a pick`() {
        fun state(state: ArtworkPickState) = ArtworkPicks(1, state, allowed = false)
        assertTrue(card().spec(state(ArtworkPickState.Waiting))!!.pending)
        assertFalse(card(shape = PosterShape.SQUARE).spec(state(ArtworkPickState.Waiting))!!.pending)
        assertFalse(continueWatching(thumbnail = THUMB).spec(state(ArtworkPickState.Waiting), thumbs = true)!!.pending)
        val asBefore = card().marqueeImageRequestSpec(false, false, false, false, home, RatingPosterState.Off)
        for (each in listOf(ArtworkPickState.NotRead, ArtworkPickState.NoPicks, ArtworkPickState.Off)) {
            assertEquals(asBefore, card().spec(state(each)))
        }
        assertEquals(asBefore, card().spec(picks(POSTER to enPoster, key = "tt999")))
        // A pick needs no answer about rating posters.
        assertFalse(card().spec(picks(POSTER to enPoster), ratings = RatingPosterState.Loading)!!.pending)
    }

    @Test
    fun `a pick's request names only the pick's fallback, whose next picture brings the rating poster's`() {
        val request = card().spec(picks(POSTER to enPoster), ratings = ratings)!!.request(mockk(relaxed = true), 100, 150).build()
        assertEquals("${EN_POSTER}_100x150", request.memoryCacheKey)
        assertNull(request.extras[RatingPosterFallback.KEY])
        val next = request.extras[ArtworkPickFallback.KEY]!!.next!!
        assertEquals(RATING, next.url)
        assertEquals("${RATING}_100x150", next.memoryCacheKey)
        assertEquals(ADDON_POSTER, next.rating!!.url)
        assertNull(next.pick)
        val wide = card().spec(picks(BACKDROP to plain, LANDSCAPE to enWide), landscape = true)!!.request(mockk(relaxed = true), 10, 5).build()
        val second = wide.extras[ArtworkPickFallback.KEY]!!.next!!
        assertEquals(PLAIN, second.url)
        assertEquals(ADDON_BACKDROP, second.pick!!.next!!.url)
    }

    @Test
    fun `a big background remembers the original and the ids, and never draws another title's pick`() {
        val shown = picks(BACKDROP to plain)
        val art = backdropArtOf(card(), ADDON_BACKDROP, shown)
        assertEquals(BackdropArt(ADDON_BACKDROP, setOf(ID)), art)
        assertEquals(PLAIN, shown.pickedBackdrop(art, failures))
        // A row's first backdrop stands in for a title without one: that title's own ids, not the picture's.
        assertNull(shown.pickedBackdrop(backdropArtOf(card(id = "tt999"), ADDON_BACKDROP, shown), failures))
        // No picture at all: the pick, else nothing new (the hero keeps what it shows).
        assertEquals(BackdropArt(null, setOf(ID)), backdropArtOf(card(), null, shown))
        assertNull(backdropArtOf(card(id = "tt999"), null, shown))
        failures.record(PLAIN, IOException())
        assertNull(shown.pickedBackdrop(art, failures))
    }

    @Test
    fun `a click hands Details the original address and Home every id the card knows`() {
        val item = card(id = "tmdb:5").let { it.copy(metaPreview = it.metaPreview!!.copy(imdbId = ID)) }
        val rows = listOf(HeroCarouselRow(key = "r", title = "R", globalRowIndex = 0, items = listOf(item).asStable()))
        HeroBackdropState.updateForTitle(
            "tmdb:5", "movie", clickedTitleBackdrop(rows, "tmdb:5", emptyMap()), clickedCard(rows, "tmdb:5")!!.artworkKeys()
        )
        val seed = HeroBackdropState.lastDisplayed
        assertEquals(ADDON_BACKDROP, HeroBackdropState.consumeForTitle("tmdb:5", "movie"))
        assertEquals(ADDON_BACKDROP, seed?.url)
        // Picked under the IMDb id alone: back on Home the first picture is the pick.
        assertEquals(PLAIN, picks(BACKDROP to plain).pickedBackdrop(seed, failures))
        HeroBackdropState.lastDisplayed = null
    }

    @Test
    fun `cards and prefetchers start over only for what changes a picture`() {
        val quiet = listOf(
            ArtworkPicks.NotRead, ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = false),
            ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true), ArtworkPicks(1, ArtworkPickState.Off, allowed = false)
        )
        assertEquals(1, quiet.map { it.drawn }.distinct().size)
        val on = picks(POSTER to enPoster)
        assertEquals(on.state, on.drawn)
        assertEquals(ArtworkPickState.Waiting, ArtworkPicks(1, ArtworkPickState.Waiting, allowed = false).drawn)
    }

    // --- Made posters (Spec 212 S2) ---

    private fun recipe(image: PosterImage = PosterImage.picture(plain, BACKDROP)!!, title: PosterTitle = PosterTitle.None) =
        MadePoster.of(image, 100, 500, 500, title, 78, 500, 850, PosterShade.MEDIUM)!!

    /** [made] in use, saved after [picked]. */
    private fun made(vararg made: Pair<ArtworkType, MadePoster>, picked: Map<ArtworkType, ArtworkPick> = emptyMap(), inUse: Boolean = true) =
        ArtworkPicks(
            1,
            ArtworkPickState.On(
                ArtworkPickIndex(
                    listOf(
                        PickedTitle(
                            setOf(ID), picked.mapValues { PickedArtwork(it.value, 1) },
                            made.associate { (type, poster) -> type to MadeArtwork(poster, inUse, 2) }
                        )
                    )
                )
            ),
            allowed = true
        )

    private fun MadePoster.address(own: String? = null, name: String = "Title") =
        MadePosterDrawing.of(MadeArtwork(this, inUse = true, savedOrder = 2), name, own)!!.address()

    @Test
    fun `a made poster comes before its type's pick, and gives way to it`() {
        val poster = recipe()
        val wide = recipe(title = PosterTitle.Text)
        val all = made(POSTER to poster, LANDSCAPE to wide, picked = mapOf(POSTER to enPoster, LANDSCAPE to enWide, BACKDROP to plain))
        assertEquals(listOf(poster.address(), EN_POSTER, RATING, ADDON_POSTER), card().spec(all, ratings = ratings).chain())
        assertEquals(listOf(wide.address(), EN_WIDE, PLAIN, ADDON_BACKDROP), card().spec(all, landscape = true).chain())
        // Continue Watching writes the show's own name.
        assertEquals(listOf(wide.address(name = "Show"), EN_WIDE, PLAIN, ADDON_BACKDROP), continueWatching().spec(all).chain())
        assertEquals(poster.address(), continueWatching().spec(all, cwPoster = true)!!.url)
        // Each is for its own shape only, and a square card has none.
        assertEquals(listOf(ADDON_BACKDROP), card().spec(made(POSTER to poster), landscape = true).chain())
        assertEquals(listOf(ADDON_POSTER), card(shape = PosterShape.SQUARE).spec(all).chain())
        // Kept but not in use, or known not to load: as without it.
        assertEquals(
            card().spec(picks(POSTER to enPoster), ratings = ratings),
            card().spec(made(POSTER to poster, picked = mapOf(POSTER to enPoster), inUse = false), ratings = ratings)
        )
        failures.record(poster.address(), IOException())
        assertEquals(card().spec(picks(POSTER to enPoster)), card().spec(made(POSTER to poster, picked = mapOf(POSTER to enPoster))))
        // Its request carries the whole chain.
        val request = card().spec(all, landscape = true)!!.request(mockk(relaxed = true), 10, 5).build()
        assertEquals(EN_WIDE, request.extras[ArtworkPickFallback.KEY]!!.next!!.url)
    }

    @Test
    fun `a landscape card drops its own title only when the made poster has one`() {
        fun titled(poster: MadePoster) = card().spec(made(LANDSCAPE to poster), landscape = true)!!.titled
        assertFalse(titled(recipe()))
        assertTrue(titled(recipe(title = PosterTitle.Text)))
        assertTrue(titled(recipe(title = PosterTitle.logo(enWide)!!)))
        assertTrue(titled(recipe(PosterImage.picture(enWide, BACKDROP)!!)))
    }

    @Test
    fun `a poster made on the addon's own shows only where that same one is`() {
        val poster = recipe(PosterImage.ownPoster(ADDON_POSTER))
        val both = made(POSTER to poster, LANDSCAPE to poster, picked = mapOf(POSTER to enPoster, LANDSCAPE to enWide))
        val address = poster.address(own = ADDON_POSTER)
        for (item in listOf(card(), card(poster = "$ADDON_POSTER "), continueWatching(), continueWatching(poster = " $ADDON_POSTER"))) {
            assertEquals(address, item.spec(both, cwPoster = true)!!.url)
            assertEquals(address, item.spec(both, landscape = true)!!.url)
        }
        for (item in listOf(card(poster = "https://img/other.jpg"), card(poster = null), continueWatching(poster = "https://img/other.jpg"))) {
            assertEquals(EN_POSTER, item.spec(both, cwPoster = true)!!.url)
            assertEquals(EN_WIDE, item.spec(both, landscape = true)!!.url)
        }
        // The calendar and More like this hold no addon poster.
        assertEquals(EN_WIDE, landscapePickSpec(ADDON_BACKDROP, setOf(ID), "Title", home.landscapeCardWidth, home.landscapeCardHeight, both, failures)!!.url)
        val written = made(LANDSCAPE to recipe(title = PosterTitle.Text))
        val spec = landscapePickSpec(ADDON_BACKDROP, setOf(ID), "Title", home.landscapeCardWidth, home.landscapeCardHeight, written, failures)
        assertEquals(listOf(recipe(title = PosterTitle.Text).address(), ADDON_BACKDROP), spec.chain())
    }

    @Test
    fun `what a focused card learns later changes no request`() {
        val poster = recipe(PosterImage.ownPoster(ADDON_POSTER), PosterTitle.Text)
        val item = card()
        val richer = item.copy(
            heroPreview = item.heroPreview.copy(title = "Title (enriched)", poster = "https://img/tmdb.jpg", logo = "https://img/logo.png"),
            metaPreview = item.metaPreview!!.copy(imdbId = ID, logo = "https://img/logo.png", background = "https://img/tmdb-bg.jpg")
        )
        for (landscape in listOf(false, true)) {
            val picks = made(POSTER to poster, LANDSCAPE to poster)
            assertEquals(item.spec(picks, landscape)!!.url, richer.spec(picks, landscape)!!.url)
        }
    }

    @Test
    fun `an addon's address inside a made poster's is not printed`() {
        val poster = recipe(PosterImage.ownPoster(ADDON_POSTER))
        val spec = card().spec(made(POSTER to poster))!!
        assertTrue("host=null" in spec.toString())
        assertFalse(spec.url in spec.toString())
    }

    private companion object {
        const val ID = "tt1727587"
        const val ADDON_POSTER = "https://img/poster.jpg"
        const val ADDON_BACKDROP = "https://img/bg.jpg"
        const val ADDON_WIDE = "https://img/wide.jpg"
        const val THUMB = "https://img/s3e9.jpg"
        const val RATING = "https://pp.example.com/poster?imdb_id=tt1727587&type=movie&access_key=SECRET"
        const val EN_POSTER = "https://image.tmdb.org/t/p/w500/posterposter.jpg"
        const val PLAIN = "https://image.tmdb.org/t/p/w1280/plainplain.jpg"
        const val EN_WIDE = "https://image.tmdb.org/t/p/w1280/englishwide.jpg"
        val enPoster = ArtworkPick.tmdb("/posterposter.jpg", "en")!!
        val plain = ArtworkPick.tmdb("/plainplain.jpg", null)!!
        val enWide = ArtworkPick.tmdb("/englishwide.jpg", "en")!!
    }
}
