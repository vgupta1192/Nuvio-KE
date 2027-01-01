package com.nuvio.tv.core.artwork

import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.address
import com.nuvio.tv.domain.artwork.canonicalLanguage

/** One picture a source offers. [width], [height] and [likes] are null when the source does not say. */
data class ArtworkImage(
    val pick: ArtworkPick,
    val language: ArtworkLanguage,
    val width: Int? = null,
    val height: Int? = null,
    /** Comparable only within one source. */
    val likes: Double? = null,
    /** The addon's address, for [ArtworkPick.Own] only: shown in this panel, never saved. */
    val ownAddress: String? = null
) {
    fun address(type: ArtworkType, size: ArtworkSize): String? = ownAddress ?: pick.address(type, size)

    /** Without [ownAddress]: an addon's address can hold a private key, and this may reach a log. */
    override fun toString(): String = "ArtworkImage(${pick.imageKey}, $language, ${width}x$height)"
}

enum class ArtworkSort { BEST_MATCH, MOST_LIKED, LARGEST }

/** Null = all. */
data class ArtworkFilters(
    val source: ArtworkSource? = null,
    val language: ArtworkLanguage? = null,
    val sort: ArtworkSort = ArtworkSort.BEST_MATCH
)

data class ArtworkOption<T>(val value: T, val count: Int)

/**
 * The order of [images] for [type]. Best match puts pictures without text first for a backdrop, the viewer's
 * language first for the rest, then the most liked. [appLanguage] is a [com.nuvio.tv.domain.artwork.canonicalLanguage].
 */
internal fun sortArtwork(
    images: List<ArtworkImage>,
    type: ArtworkType,
    sort: ArtworkSort,
    appLanguage: String?
): List<ArtworkImage> {
    val mostLiked = compareByDescending<ArtworkImage> { it.likes ?: -1.0 }
    val wanted = if (type == ArtworkType.BACKDROP) ArtworkLanguage.NoText else appLanguage?.let(ArtworkLanguage::Tagged)
    return images.sortedWith(
        when (sort) {
            ArtworkSort.BEST_MATCH -> compareBy<ArtworkImage> { it.language != wanted }.then(mostLiked)
            ArtworkSort.MOST_LIKED -> mostLiked
            ArtworkSort.LARGEST -> compareByDescending<ArtworkImage> { it.pixels }.then(mostLiked)
        }
    )
}

private val ArtworkImage.pixels: Long get() = (width ?: 0).toLong() * (height ?: 0)

/**
 * One tab of the panel after Automatic, which is always the first tile and not in here. [pinned] is the pick that was
 * saved when the panel opened: always the first of [tiles], whatever the filters say (D14).
 */
class ArtworkShelf private constructor(
    val type: ArtworkType,
    private val appLanguage: String?,
    private val pinned: ArtworkImage?,
    val filters: ArtworkFilters,
    /** Every picture of this tab in the order shown, filtered or not. */
    private val images: List<ArtworkImage>
) {
    /**
     * [ownAddress] is the addon's image of this [type], for a pinned [ArtworkPick.Own]: that image is no longer offered
     * once the app draws it by itself. Null when the addon has none; its tile then has no address and shows Automatic (P1).
     * [appLanguage] is any language tag of the app.
     */
    constructor(type: ArtworkType, appLanguage: String?, pinned: ArtworkPick?, ownAddress: String?) : this(
        type,
        appLanguage?.let(::canonicalLanguage),
        pinned?.let { ArtworkImage(it, languageOf(it), ownAddress = ownAddress?.takeIf { address -> it is ArtworkPick.Own && address.isNotBlank() }) },
        ArtworkFilters(),
        emptyList()
    )

    private val matching: List<ArtworkImage> = images.filter { fits(it, filters.source, filters.language) }

    /** How many pictures fit the filters. The pinned one counts only when it does. */
    val count: Int get() = matching.size

    val tiles: List<ArtworkImage> = if (pinned == null) {
        matching
    } else {
        val key = pinned.pick.imageKey
        listOf(images.find { it.pick.imageKey == key } ?: pinned) + matching.filter { it.pick.imageKey != key }
    }

    private val sameLanguage = images.filter { fits(it, null, filters.language) }
    private val sameSource = images.filter { fits(it, filters.source, null) }

    /** Only values with pictures here, each with its number under the other filter, so a choice never comes up empty. */
    val sourceOptions: List<ArtworkOption<ArtworkSource>> =
        sameLanguage.countedBy { it.source }.sortedWith(compareByDescending<ArtworkOption<ArtworkSource>> { it.count }.thenBy { it.value })

    /** As [sourceOptions]: no text, the viewer's language, then the rest by number, unknown last. */
    val languageOptions: List<ArtworkOption<ArtworkLanguage>> =
        sameSource.countedBy { it.language }.sortedWith(
            compareBy<ArtworkOption<ArtworkLanguage>> {
                when (val language = it.value) {
                    ArtworkLanguage.NoText -> 0
                    is ArtworkLanguage.Tagged -> if (language.code == appLanguage) 1 else 2
                    ArtworkLanguage.Unknown -> 3
                }
            }.thenByDescending { it.count }.thenBy { (it.value as? ArtworkLanguage.Tagged)?.code }
        )

    /** A choice orders the whole tab afresh; a value this tab does not have becomes all. */
    fun withFilters(filters: ArtworkFilters): ArtworkShelf =
        copy(filters, sortArtwork(images, type, filters.sort, appLanguage))

    /**
     * [answer] replaces what [source] offered before; no answer for this tab changes nothing. The first pictures are
     * sorted; later ones go behind those already shown, so nothing moves under the focus.
     */
    fun withAnswer(source: ArtworkSource, answer: ArtworkAnswer): ArtworkShelf {
        if (type in answer.unanswered) return this
        val fresh = answer.images[type].orEmpty().associateBy { it.pick.imageKey }
        val kept = images.mapNotNull { if (it.source == source) fresh[it.pick.imageKey] else it }
        val shown = kept.mapTo(HashSet()) { it.pick.imageKey }
        val added = fresh.values.filter { it.pick.imageKey !in shown }
        return copy(filters, kept + sortArtwork(added, type, filters.sort, appLanguage))
    }

    private fun copy(filters: ArtworkFilters, images: List<ArtworkImage>): ArtworkShelf {
        val source = filters.source?.takeIf { wanted -> images.any { it.source == wanted } }
        val language = filters.language?.takeIf { wanted -> images.any { fits(it, source, wanted) } }
        return ArtworkShelf(type, appLanguage, pinned, filters.copy(source = source, language = language), images)
    }
}

private val ArtworkImage.source: ArtworkSource get() = pick.source

private fun fits(image: ArtworkImage, source: ArtworkSource?, language: ArtworkLanguage?): Boolean =
    (source == null || image.source == source) && (language == null || image.language == language)

private fun languageOf(pick: ArtworkPick): ArtworkLanguage = when (pick) {
    is ArtworkPick.Tmdb -> pick.language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText
    is ArtworkPick.MetaHub, ArtworkPick.Own -> ArtworkLanguage.Unknown
}

private fun <T> List<ArtworkImage>.countedBy(value: (ArtworkImage) -> T): List<ArtworkOption<T>> =
    groupingBy(value).eachCount().map { ArtworkOption(it.key, it.value) }
