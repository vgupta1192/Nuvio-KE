package com.nuvio.tv.domain.artwork

import java.security.MessageDigest

/** The two pictures of a title a viewer can make (Spec 212 D3). */
val MADE_POSTER_TYPES: List<ArtworkType> = listOf(ArtworkType.POSTER, ArtworkType.LANDSCAPE)

/** What a made poster is drawn on. No address is kept (Spec 211 D15). */
sealed interface PosterImage {

    /** A TMDB or MetaHub picture; [from] is what it is there, [ArtworkType.BACKDROP] or [ArtworkType.POSTER]. */
    @ConsistentCopyVisibility
    data class Picture internal constructor(val pick: ArtworkPick, val from: ArtworkType) : PosterImage

    /**
     * The addon's own poster, known by the [mark] of its address: two places can hold different ones, and a saved crop
     * is right for one only.
     */
    @ConsistentCopyVisibility
    data class OwnPoster internal constructor(val mark: String) : PosterImage {
        fun matches(address: String): Boolean = markOf(address) == mark
    }

    /** One of the fixed colours, by its place in the list. */
    @ConsistentCopyVisibility
    data class Colour internal constructor(val index: Int) : PosterImage

    /** A photo the viewer sent from a phone, by its [id] in My photos (Spec 212 H9): never a path. It can be gone. */
    @ConsistentCopyVisibility
    data class Photo internal constructor(val id: String) : PosterImage

    companion object {
        const val COLOURS = 8
        private const val MARK_BYTES = 8
        private val MARK = Regex("^[0-9a-f]{${2 * MARK_BYTES}}$")

        /** `MyPhotosStore`'s own name form, of its two poster kinds. */
        private val PHOTO = Regex("^(?:poster|landscape)-[0-9]{1,19}-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

        fun picture(pick: ArtworkPick, from: ArtworkType): Picture? =
            if (pick != ArtworkPick.Own && (from == ArtworkType.BACKDROP || from == ArtworkType.POSTER)) Picture(pick, from) else null

        fun ownPoster(address: String): OwnPoster = OwnPoster(markOf(address))

        fun markedPoster(mark: String): OwnPoster? = if (MARK.matches(mark)) OwnPoster(mark) else null

        fun colour(index: Int): Colour? = if (index in 0 until COLOURS) Colour(index) else null

        fun photo(id: String): Photo? = if (PHOTO.matches(id)) Photo(id) else null

        /** Trimmed: Details trims an addon's address and a catalog card does not. */
        private fun markOf(address: String): String =
            MessageDigest.getInstance("SHA-256").digest(address.trim().encodeToByteArray())
                .take(MARK_BYTES).joinToString("") { "%02x".format(it) }
    }
}

/** The title on a made poster. */
sealed interface PosterTitle {
    @ConsistentCopyVisibility
    data class Logo internal constructor(val pick: ArtworkPick) : PosterTitle

    /** The name the place drawing it holds. */
    data object Text : PosterTitle
    data object None : PosterTitle

    companion object {
        fun logo(pick: ArtworkPick): Logo? = if (pick != ArtworkPick.Own) Logo(pick) else null
    }
}

/** How dark the picture gets behind the title. */
enum class PosterShade { OFF, LIGHT, MEDIUM, STRONG }

/**
 * A poster the viewer made (Spec 212): what it is drawn from, never a finished picture. Built only through [of], on
 * every read too. Whole numbers, so nothing rounds between saving and drawing.
 */
@ConsistentCopyVisibility
data class MadePoster private constructor(
    val image: PosterImage,
    /** Percent of the size at which [image] just covers the card. */
    val zoom: Int,
    /** Which part of the hidden rest shows, 0 (left, top) to [SHARE]. */
    val imageX: Int,
    val imageY: Int,
    val title: PosterTitle,
    /** Percent of the card's width. */
    val titleSize: Int,
    /** The title's middle on the card, 0 (left, top) to [SHARE]. Drawing keeps all of the title inside the card. */
    val titleX: Int,
    val titleY: Int,
    val shade: PosterShade
) {
    companion object {
        /** A whole, for the shares. */
        const val SHARE = 1000
        val ZOOM = 100..200
        val TITLE_SIZE = 20..92

        /** Null when a number is outside the maker's own limits. */
        fun of(
            image: PosterImage,
            zoom: Int,
            imageX: Int,
            imageY: Int,
            title: PosterTitle,
            titleSize: Int,
            titleX: Int,
            titleY: Int,
            shade: PosterShade
        ): MadePoster? {
            if (zoom !in ZOOM || titleSize !in TITLE_SIZE) return null
            if (listOf(imageX, imageY, titleX, titleY).any { it !in 0..SHARE }) return null
            return MadePoster(image, zoom, imageX, imageY, title, titleSize, titleX, titleY, shade)
        }
    }
}

/** A made poster and its place in the order of saves; not [inUse] = kept while another picture is picked (D2). */
data class MadeArtwork(val poster: MadePoster, val inUse: Boolean, val savedOrder: Long)

/**
 * The made poster to draw for a title known by these entries: the newest in use, unless a pick of the [type] is newer
 * (two entries can match one title before a save joins them). Null = the pick or Automatic.
 */
internal fun List<PickedTitle>.madeInUse(type: ArtworkType): MadeArtwork? {
    val newest = mapNotNull { it.made[type] }.filter { it.inUse }.maxByOrNull { it.savedOrder } ?: return null
    return newest.takeUnless { any { title -> (title.picks[type]?.savedOrder ?: -1) > newest.savedOrder } }
}

/** The one to keep, or to open for editing: the one drawn, else the newest. */
internal fun List<PickedTitle>.madeToKeep(type: ArtworkType): MadeArtwork? =
    madeInUse(type) ?: mapNotNull { it.made[type] }.maxByOrNull { it.savedOrder }

/** Every photo a made poster of these titles is drawn on, in use or not. */
internal fun List<PickedTitle>.photoIds(): Set<String> =
    flatMap { it.made.values }.mapNotNullTo(HashSet()) { (it.poster.image as? PosterImage.Photo)?.id }
