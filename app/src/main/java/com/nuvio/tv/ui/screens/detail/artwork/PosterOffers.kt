package com.nuvio.tv.ui.screens.detail.artwork

import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkShelf
import com.nuvio.tv.core.artwork.pictureOf
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle

/** The kinds of picture a poster is made from. */
private val PARTS = listOf(ArtworkType.BACKDROP, ArtworkType.POSTER, ArtworkType.LOGO)

/** The title's own pictures as its page has them, by address, and those [picked] over them. */
internal class PagePictures(
    private val byType: Map<ArtworkType, String>,
    val picked: Map<ArtworkType, ArtworkPick>,
    private val backdropFromAddon: Boolean
) {
    operator fun get(type: ArtworkType): String? = byType[type]
    fun isFromAddon(type: ArtworkType): Boolean = type != ArtworkType.BACKDROP || backdropFromAddon
}

internal fun pagePictures(content: ArtworkPanelContent, picks: ArtworkPicks): PagePictures {
    val automatic = content.title.request.automatic
    // The addon's: the automatic one can be a rating poster.
    val poster = content.title.request.own[ArtworkType.POSTER]
    return PagePictures(
        byType = listOfNotNull(
            // A page without a backdrop draws its poster there.
            automatic[ArtworkType.BACKDROP]?.takeIf { it != poster }?.let { ArtworkType.BACKDROP to it },
            poster?.let { ArtworkType.POSTER to it },
            automatic[ArtworkType.LOGO]?.let { ArtworkType.LOGO to it }
        ).toMap(),
        picked = PARTS.mapNotNull { type -> picks.pickFor(content.title.keys, type)?.let { type to it } }.toMap(),
        backdropFromAddon = content.backdropFromAddon
    )
}

/**
 * What the maker offers (Spec 212 C12): each kind's pictures, best first, the page's own among them. That one is a TMDB
 * or MetaHub picture like any other; from another host only the poster is offered, as [ArtworkPick.Own] (D14).
 */
internal class PosterOffers(private val page: PagePictures, answers: Collection<ArtworkAnswer>, appLanguage: String) {
    private val offered = PARTS.associateWith { type -> offered(type, page, answers) }
    private val shelves = offered.mapValues { (type, it) ->
        // One answer, so the shelf sorts them all together.
        ArtworkShelf(type, appLanguage, pinned = null, ownAddress = null)
            .withAnswer(ArtworkSource.OWN, ArtworkAnswer(mapOf(type to it.images)))
    }

    private fun own(type: ArtworkType): ArtworkImage? = offered.getValue(type).own

    fun shelf(type: ArtworkType): ArtworkShelf = shelves.getValue(type)

    /** Whether [image] is what the title's addon sent. */
    fun isFromAddon(type: ArtworkType, image: ArtworkImage): Boolean =
        page.isFromAddon(type) && own(type)?.pick?.imageKey == image.pick.imageKey

    val hasBackdropWithoutText: Boolean get() = backdropWithoutText != null
    private val backdropWithoutText get() = shelf(ArtworkType.BACKDROP).tiles.firstOrNull { it.language == ArtworkLanguage.NoText }

    /** A picture without text first, since the title goes on top; then what the page draws, then what there is. */
    fun openingImage(): PosterImage {
        val backdrops = shelf(ArtworkType.BACKDROP).tiles
        val posters = shelf(ArtworkType.POSTER).tiles
        return backdropWithoutText?.posterImage(ArtworkType.BACKDROP)
            ?: page.picked[ArtworkType.BACKDROP]?.let { PosterImage.picture(it, ArtworkType.BACKDROP) }
            ?: (own(ArtworkType.BACKDROP) ?: backdrops.firstOrNull())?.posterImage(ArtworkType.BACKDROP)
            ?: (posters.firstOrNull { it.pick != ArtworkPick.Own } ?: posters.firstOrNull())?.posterImage(ArtworkType.POSTER)
            ?: checkNotNull(PosterImage.colour(0))
    }

    /** What the page writes the title with, then the first logo there is. */
    fun openingTitle(): PosterTitle =
        page.picked[ArtworkType.LOGO]?.let(PosterTitle::logo)
            ?: (own(ArtworkType.LOGO) ?: shelf(ArtworkType.LOGO).tiles.firstOrNull())?.let { PosterTitle.logo(it.pick) }
            ?: PosterTitle.Text
}

/** [own] is the page's, one of [images]. */
private class Offered(val images: List<ArtworkImage>, val own: ArtworkImage?)

private fun offered(type: ArtworkType, page: PagePictures, answers: Collection<ArtworkAnswer>): Offered {
    val listed = answers.flatMap { it.images[type].orEmpty() }
    val address = page[type] ?: return Offered(listed, null)
    val pick = pictureOf(address, type)
        ?: return if (type == ArtworkType.POSTER) {
            val poster = ArtworkImage(ArtworkPick.Own, ArtworkLanguage.Unknown, ownAddress = address)
            Offered(listed + poster, poster)
        } else {
            Offered(listed, null)
        }
    // The source's own entry knows the language and the size.
    listed.find { it.pick.imageKey == pick.imageKey }?.let { return Offered(listed, it) }
    val image = ArtworkImage(pick, ArtworkLanguage.Unknown)
    return Offered(listed + image, image)
}

/** This picture, offered as a [type], as a poster's background; null when it cannot be one. */
internal fun ArtworkImage.posterImage(type: ArtworkType): PosterImage? =
    if (pick == ArtworkPick.Own) ownAddress?.let(PosterImage::ownPoster) else PosterImage.picture(pick, type)
