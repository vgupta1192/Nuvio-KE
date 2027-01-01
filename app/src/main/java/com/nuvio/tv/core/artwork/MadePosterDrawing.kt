package com.nuvio.tv.core.artwork

import coil3.map.Mapper
import com.nuvio.tv.data.local.localStoreJson
import com.nuvio.tv.data.local.toMade
import com.nuvio.tv.data.local.toStoredMade
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.artwork.address
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import kotlin.io.encoding.Base64

/**
 * All a made poster is drawn from (Spec 212 C6): the recipe, and its parts as the place drawing it knows them. As an
 * [address] it goes wherever a picture's address goes: cards, prefetchers, the failure memory, Coil's cache.
 */
@ConsistentCopyVisibility
internal data class MadePosterDrawing private constructor(
    val made: MadeArtwork,
    /** Null on a colour. */
    val imageUrl: String?,
    val logoUrl: String?,
    /** The title as text. */
    val text: String?
) {
    /** The title is on the picture, so a landscape card drops its own (Spec 211 D11). */
    val titled: Boolean get() = isTitled(made.poster)

    /** The order of saves is in it: a poster saved again has a new address, so an earlier failure does not count. */
    fun address(): String = PREFIX + base64.encode(
        localStoreJson.encodeToString(Parts(toStoredMade(made), imageUrl, logoUrl, text)).encodeToByteArray()
    )

    // An addon's address is private: none is printed.
    override fun toString(): String = "MadePosterDrawing"

    /** What [address] holds. */
    @Serializable
    private class Parts(
        @SerialName("made") val made: JsonElement,
        @SerialName("image") val image: String? = null,
        @SerialName("logo") val logo: String? = null,
        @SerialName("text") val text: String? = null
    )

    companion object {
        const val SCHEME = "nuvio-made"
        private const val PREFIX = "$SCHEME://"
        private const val MAX_TEXT = 200
        private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        private val SPACE = Regex("[\\s\\p{Z}\\p{Cc}]+")

        /**
         * [name] and [ownPoster] are the title's as the place holds them. Null when the place lacks what the recipe
         * needs; the title's next picture shows then (T2).
         */
        fun of(made: MadeArtwork, name: String?, ownPoster: String?): MadePosterDrawing? = checked(
            made,
            imageUrl = made.poster.image.address(ownPoster),
            logoUrl = made.poster.title.address(),
            text = if (made.poster.title == PosterTitle.Text) name else null
        )

        /** Null when [address] is not one of ours. */
        fun parse(address: String): MadePosterDrawing? {
            if (!address.startsWith(PREFIX)) return null
            val parts = try {
                localStoreJson.decodeFromString<Parts>(base64.decode(address.removePrefix(PREFIX)).decodeToString())
            } catch (_: IllegalArgumentException) { // damaged Base64, and SerializationException (KT-JSON-04)
                return null
            }
            return toMade(parts.made)?.let { checked(it, parts.image, parts.logo, parts.text) }
        }

        fun isTitled(poster: MadePoster): Boolean =
            poster.title != PosterTitle.None || ((poster.image as? PosterImage.Picture)?.pick as? ArtworkPick.Tmdb)?.language != null

        /** [name] as it is written on a poster; null = there is nothing to write. */
        fun titleText(name: String?): String? = name?.replace(SPACE, " ")?.trim()?.take(MAX_TEXT)?.takeIf { it.isNotEmpty() }

        /** Every part the recipe names is there, and web addresses only (or the recipe's own photo): an addon can write an address too. */
        private fun checked(made: MadeArtwork, imageUrl: String?, logoUrl: String?, text: String?): MadePosterDrawing? {
            val clean = titleText(text)
            val hasImage = when (val image = made.poster.image) {
                is PosterImage.Colour -> true
                is PosterImage.Photo -> imageUrl == image.address()
                is PosterImage.Picture, is PosterImage.OwnPoster -> imageUrl?.toHttpUrlOrNull() != null
            }
            val hasTitle = when (made.poster.title) {
                is PosterTitle.Logo -> logoUrl?.toHttpUrlOrNull() != null
                PosterTitle.Text -> clean != null
                PosterTitle.None -> true
            }
            return if (hasImage && hasTitle) MadePosterDrawing(made, imageUrl, logoUrl, clean) else null
        }
    }
}

/** Where this picture is loaded from; [ownPoster] is the title's as the place holds it. Null on a colour, or when that is another one now. */
internal fun PosterImage.address(ownPoster: String?, size: ArtworkSize = ArtworkSize.PREVIEW): String? = when (this) {
    is PosterImage.Picture -> pick.address(from, size)
    is PosterImage.OwnPoster -> ownPoster?.trim()?.takeIf(::matches)
    is PosterImage.Photo -> address()
    is PosterImage.Colour -> null
}

/** Not a file's path: [posterPhotoMapper] finds the file. */
private fun PosterImage.Photo.address(): String = POSTER_PHOTO + id

private const val POSTER_PHOTO = "nuvio-photo://"

/** Turns a photo's address into its file in My photos ([dir]); the id is checked, so it stays inside the folder. */
internal fun posterPhotoMapper(dir: File): Mapper<String, File> = Mapper { data, _ ->
    if (!data.startsWith(POSTER_PHOTO)) null else PosterImage.photo(data.removePrefix(POSTER_PHOTO))?.let { File(dir, "${it.id}.jpg") }
}

/** Null when the title is no logo. */
internal fun PosterTitle.address(size: ArtworkSize = ArtworkSize.PREVIEW): String? =
    (this as? PosterTitle.Logo)?.pick?.address(ArtworkType.LOGO, size)
