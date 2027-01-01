package com.nuvio.tv.ui.screens.detail.artwork

import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 212 C12: what the maker offers, and what it opens on. */
class PosterOffersTest {

    private fun tmdb(path: String, language: String? = null, likes: Double = 1.0) = ArtworkImage(
        ArtworkPick.tmdb(path, language)!!, language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText, 3840, 2160, likes
    )

    private val titled = tmdb("/titledbackdrop.jpg", "en", likes = 9.0)
    private val clean = tmdb("/cleanbackdrop.jpg")
    private val logo = tmdb("/logoenglish.png", "en")
    private val tmdbPoster = tmdb("/posterenglish.jpg", "en")
    private val hub = ArtworkImage(ArtworkPick.metaHub("tt1234567")!!, ArtworkLanguage.Unknown)
    private val everything = ArtworkAnswer(
        mapOf(ArtworkType.BACKDROP to listOf(titled, clean), ArtworkType.POSTER to listOf(tmdbPoster), ArtworkType.LOGO to listOf(logo))
    )

    private fun page(backdrop: String? = null, poster: String? = null, logo: String? = null, automaticPoster: String? = poster, fromAddon: Boolean = true,
        picked: Map<ArtworkType, ArtworkPick> = emptyMap()
    ) =
        pagePictures(
            ArtworkPanelContent(
                title = ArtworkPanelTitle(
                    "movie", "tt1", "tt1", null,
                    ArtworkRequest(
                        TitleKind.MOVIE, "tt1", null,
                        automatic = listOfNotNull(
                            backdrop?.let { ArtworkType.BACKDROP to it },
                            automaticPoster?.let { ArtworkType.POSTER to it },
                            logo?.let { ArtworkType.LOGO to it }
                        ).toMap(),
                        own = listOfNotNull(poster?.let { ArtworkType.POSTER to it }).toMap(),
                        appLanguage = "en"
                    )
                ),
                name = "Sintel", automaticPoster = null, addonName = "AIOMetadata", backdropFromAddon = fromAddon
            ),
            ArtworkPicks(1, ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), picked.mapValues { PickedArtwork(it.value, 1) })))), allowed = true)
        )

    private fun offers(page: PagePictures = page(), vararg answers: ArtworkAnswer) = PosterOffers(page, answers.toList(), "en")
    private fun PosterOffers.keys(type: ArtworkType) = shelf(type).tiles.map { it.pick.imageKey }

    @Test
    fun `it opens on the first picture without text and the page's own logo`() {
        val russian = "https://image.tmdb.org/t/p/w500/logorussian.png"
        val offers = offers(page(logo = russian, picked = mapOf(ArtworkType.BACKDROP to titled.pick)), everything)
        assertTrue(offers.hasBackdropWithoutText)
        assertEquals(clean.posterImage(ArtworkType.BACKDROP), offers.openingImage())
        assertEquals(PosterTitle.logo(ArtworkPick.tmdb("/logorussian.png", null)!!), offers.openingTitle())
        val picked = offers(page(logo = russian, picked = mapOf(ArtworkType.LOGO to logo.pick)), everything)
        assertEquals(PosterTitle.logo(logo.pick), picked.openingTitle())
        assertEquals(PosterTitle.logo(logo.pick), offers(answers = arrayOf(everything)).openingTitle())
        val addons = offers(page(picked = mapOf(ArtworkType.LOGO to ArtworkPick.Own)), everything)
        assertEquals(PosterTitle.logo(logo.pick), addons.openingTitle())
    }

    @Test
    fun `without one it opens on the page's backdrop, then any picture, the addon's poster, a colour`() {
        val onlyTitled = ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(titled)))
        val own = page(backdrop = "https://image.tmdb.org/t/p/original/ownbackdrop.jpg")
        assertEquals(
            PosterImage.picture(ArtworkPick.tmdb("/ownbackdrop.jpg", null)!!, ArtworkType.BACKDROP),
            offers(own, onlyTitled).openingImage()
        )
        assertEquals(PosterImage.picture(hub.pick, ArtworkType.BACKDROP), offers(
            page(backdrop = "https://image.tmdb.org/t/p/original/ownbackdrop.jpg", picked = mapOf(ArtworkType.BACKDROP to hub.pick)), onlyTitled
        ).openingImage())
        assertEquals(titled.posterImage(ArtworkType.BACKDROP), offers(page(), onlyTitled).openingImage())
        val address = "https://addon/p.jpg"
        val onlyPoster = ArtworkAnswer(mapOf(ArtworkType.POSTER to listOf(tmdbPoster)))
        assertEquals(tmdbPoster.posterImage(ArtworkType.POSTER), offers(page(poster = address), onlyPoster).openingImage())
        assertEquals(PosterImage.ownPoster(address), offers(page(poster = address)).openingImage())
        assertEquals(PosterImage.colour(0), offers().openingImage())
        assertEquals(PosterTitle.Text, offers().openingTitle())
    }

    @Test
    fun `the page's own picture is offered once, under the addon's name, with or without a source`() {
        val own = page(
            backdrop = "https://image.tmdb.org/t/p/w1280/titledbackdrop.jpg",
            poster = "https://images.metahub.space/poster/small/tt1234567/img",
            logo = "https://live.metahub.space/logo/medium/tt1234567/img"
        )
        val offers = offers(own, everything)
        assertEquals(listOf(clean, titled), offers.shelf(ArtworkType.BACKDROP).tiles)
        assertTrue(offers.isFromAddon(ArtworkType.BACKDROP, titled))
        assertFalse(offers.isFromAddon(ArtworkType.BACKDROP, clean))
        assertEquals(listOf(tmdbPoster.pick.imageKey, "metahub:tt1234567"), offers.keys(ArtworkType.POSTER))
        assertEquals(listOf(logo.pick.imageKey, "metahub:tt1234567"), offers.keys(ArtworkType.LOGO))
        assertEquals(listOf("tmdb:/titledbackdrop.jpg"), offers(own).keys(ArtworkType.BACKDROP))
        val fromHome = page(backdrop = "https://image.tmdb.org/t/p/w1280/titledbackdrop.jpg", fromAddon = false)
        assertFalse(offers(fromHome, everything).isFromAddon(ArtworkType.BACKDROP, titled))
    }

    @Test
    fun `of another host only the poster is offered, never a rating poster and never as a backdrop`() {
        val own = page(
            backdrop = "https://addon/b.jpg", poster = "https://addon/p.jpg", logo = "https://addon/l.png",
            automaticPoster = "https://ratings/tt1.jpg"
        )
        val offers = offers(own)
        assertEquals(emptyList<ArtworkImage>(), offers.shelf(ArtworkType.BACKDROP).tiles)
        assertEquals(emptyList<ArtworkImage>(), offers.shelf(ArtworkType.LOGO).tiles)
        assertEquals("https://addon/p.jpg", offers.shelf(ArtworkType.POSTER).tiles.single().ownAddress)
        // A page without a backdrop draws its poster there.
        val poster = "https://image.tmdb.org/t/p/w500/posterenglish.jpg"
        assertEquals(emptyList<ArtworkImage>(), offers(page(backdrop = poster, poster = poster)).shelf(ArtworkType.BACKDROP).tiles)
    }
}
