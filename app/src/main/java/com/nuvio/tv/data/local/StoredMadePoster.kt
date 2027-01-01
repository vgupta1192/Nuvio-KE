package com.nuvio.tv.data.local

import android.util.Log
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * A made poster as [ArtworkPickStore] keeps it. A missing or mistyped field drops this poster alone: no defaults, but
 * for the fields only some kinds have.
 */
@Serializable
private class StoredMadePoster(
    @SerialName("image") val image: StoredPart,
    @SerialName("zoom") val zoom: Int,
    @SerialName("x") val imageX: Int,
    @SerialName("y") val imageY: Int,
    @SerialName("title") val title: StoredPart,
    @SerialName("size") val titleSize: Int,
    @SerialName("titleX") val titleX: Int,
    @SerialName("titleY") val titleY: Int,
    @SerialName("shade") val shade: String,
    @SerialName("inUse") val inUse: Boolean,
    @SerialName("order") val order: Long
)

/** The image or the title: [path] and [language] for `tmdb`, [id] for `metahub`, [mark] for `own`, [colour] for `colour`, [photo] for `photo`. */
@Serializable
private class StoredPart(
    @SerialName("kind") val kind: String,
    @SerialName("path") val path: String? = null,
    @SerialName("language") val language: String? = null,
    @SerialName("id") val id: String? = null,
    @SerialName("from") val from: String? = null,
    @SerialName("mark") val mark: String? = null,
    @SerialName("colour") val colour: Int? = null,
    @SerialName("photo") val photo: String? = null
)

private const val TMDB = "tmdb"
private const val METAHUB = "metahub"
private const val OWN = "own"
private const val COLOUR = "colour"
private const val PHOTO = "photo"
private const val TEXT = "text"
private const val NONE = "none"

private val FROM = mapOf("backdrop" to ArtworkType.BACKDROP, "poster" to ArtworkType.POSTER)
private val SHADES = mapOf(
    "off" to PosterShade.OFF, "light" to PosterShade.LIGHT, "medium" to PosterShade.MEDIUM, "strong" to PosterShade.STRONG
)

internal fun toStoredMade(made: MadeArtwork): JsonElement = with(made.poster) {
    localStoreJson.encodeToJsonElement(
        StoredMadePoster(
            image = when (val image = image) {
                is PosterImage.Picture -> stored(image.pick, from = FROM.keyOf(image.from))
                is PosterImage.OwnPoster -> StoredPart(OWN, mark = image.mark)
                is PosterImage.Colour -> StoredPart(COLOUR, colour = image.index)
                is PosterImage.Photo -> StoredPart(PHOTO, photo = image.id)
            },
            zoom = zoom,
            imageX = imageX,
            imageY = imageY,
            title = when (val title = title) {
                is PosterTitle.Logo -> stored(title.pick)
                PosterTitle.Text -> StoredPart(TEXT)
                PosterTitle.None -> StoredPart(NONE)
            },
            titleSize = titleSize,
            titleX = titleX,
            titleY = titleY,
            shade = SHADES.keyOf(shade),
            inUse = made.inUse,
            order = made.savedOrder
        )
    )
}

private fun stored(pick: ArtworkPick, from: String? = null): StoredPart = when (pick) {
    is ArtworkPick.Tmdb -> StoredPart(TMDB, path = pick.path, language = pick.language, from = from)
    is ArtworkPick.MetaHub -> StoredPart(METAHUB, id = pick.imdbId, from = from)
    ArtworkPick.Own -> error("the made poster's factories refuse it")
}

private fun <T> Map<String, T>.keyOf(value: T): String = entries.first { it.value == value }.key

/** Null when a part does not pass the checks, a kind this version does not know included. */
internal fun toMade(stored: JsonElement): MadeArtwork? {
    val made = try {
        localStoreJson.decodeFromJsonElement<StoredMadePoster>(stored)
    } catch (e: IllegalArgumentException) { // includes SerializationException (KT-JSON-04)
        Log.w("ArtworkPickStore", "Made poster unreadable: ${e.javaClass.simpleName}")
        return null
    }
    val poster = MadePoster.of(
        image = toImage(made.image) ?: return null,
        zoom = made.zoom,
        imageX = made.imageX,
        imageY = made.imageY,
        title = toTitle(made.title) ?: return null,
        titleSize = made.titleSize,
        titleX = made.titleX,
        titleY = made.titleY,
        shade = SHADES[made.shade] ?: return null
    ) ?: return null
    return MadeArtwork(poster, made.inUse, checkedOrder(made.order))
}

private fun toImage(part: StoredPart): PosterImage? = when (part.kind) {
    TMDB, METAHUB -> toPick(part)?.let { pick -> FROM[part.from]?.let { PosterImage.picture(pick, it) } }
    OWN -> part.mark?.let(PosterImage::markedPoster)
    COLOUR -> part.colour?.let(PosterImage::colour)
    PHOTO -> part.photo?.let(PosterImage::photo)
    else -> null
}

private fun toTitle(part: StoredPart): PosterTitle? = when (part.kind) {
    TMDB, METAHUB -> toPick(part)?.let(PosterTitle::logo)
    TEXT -> PosterTitle.Text
    NONE -> PosterTitle.None
    else -> null
}

private fun toPick(part: StoredPart): ArtworkPick? = when (part.kind) {
    TMDB -> part.path?.let { ArtworkPick.tmdb(it, part.language) }
    METAHUB -> part.id?.let(ArtworkPick::metaHub)
    else -> null
}
