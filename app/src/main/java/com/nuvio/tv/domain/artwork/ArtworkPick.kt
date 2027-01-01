package com.nuvio.tv.domain.artwork

import com.nuvio.tv.core.contentfilter.TitleKind

/** The four pictures of a title a viewer can pick (Spec 211). */
enum class ArtworkType { BACKDROP, POSTER, LANDSCAPE, LOGO }

/** Where a picture comes from. [OWN] is the title's own addon image. */
enum class ArtworkSource { TMDB, METAHUB, OWN }

/** [TILE] is the panel's grid, [PREVIEW] the large picture of the focused tile. */
enum class ArtworkSize { TILE, PREVIEW }

/** What a source says about the text on a picture. Its label, not a promise: some are mislabelled. */
sealed interface ArtworkLanguage {
    data object NoText : ArtworkLanguage

    /** Two lower-case letters, as [canonicalLanguage] writes them. */
    data class Tagged(val code: String) : ArtworkLanguage

    /** The source does not say. */
    data object Unknown : ArtworkLanguage
}

/**
 * One picked picture (Spec 211 P1): no address, only what an address is built from, so nothing private can
 * reach a backup or a log (D15). Built only through the checking factories, on every read too (P5).
 */
sealed interface ArtworkPick {
    val source: ArtworkSource

    /** The same picture always has the same key, whatever its source says about the language today. */
    val imageKey: String

    @ConsistentCopyVisibility
    data class Tmdb internal constructor(val path: String, val language: String?) : ArtworkPick {
        override val source get() = ArtworkSource.TMDB
        override val imageKey get() = "tmdb:$path"
    }

    @ConsistentCopyVisibility
    data class MetaHub internal constructor(val imdbId: String) : ArtworkPick {
        override val source get() = ArtworkSource.METAHUB
        override val imageKey get() = "metahub:$imdbId"
    }

    /** The title's addon image, as the place drawing it already holds it. */
    data object Own : ArtworkPick {
        override val source get() = ArtworkSource.OWN
        override val imageKey get() = "own"
    }

    companion object {
        // No SVG: TMDB lists a few, and their shape is code to parse.
        private val TMDB_PATH = Regex("^/[A-Za-z0-9_-]{8,64}\\.(jpg|jpeg|png)$")
        private val METAHUB_ID = Regex("^tt\\d{5,10}$")

        /** Null when [path] or [language] is not in TMDB's form; [language] null = tagged as having no text. */
        fun tmdb(path: String, language: String?): Tmdb? =
            if (TMDB_PATH.matches(path) && (language == null || isLanguageCode(language))) Tmdb(path, language) else null

        fun metaHub(imdbId: String): MetaHub? = if (METAHUB_ID.matches(imdbId)) MetaHub(imdbId) else null
    }
}

/** A pick and its place in the order of saves: the highest is the newest. */
data class PickedArtwork(val pick: ArtworkPick, val savedOrder: Long)

/** One title with at least one pick or made poster (of [MADE_POSTER_TYPES]), known by any of [keys] ([artworkTitleKeys]). */
data class PickedTitle(
    val keys: Set<String>,
    val picks: Map<ArtworkType, PickedArtwork>,
    val made: Map<ArtworkType, MadeArtwork> = emptyMap()
) {
    val isEmpty: Boolean get() = picks.isEmpty() && made.isEmpty()
}

private val LANGUAGE_CODE = Regex("^[a-z]{2}$")

internal fun isLanguageCode(code: String): Boolean = LANGUAGE_CODE.matches(code)

/**
 * The two-letter code TMDB tags pictures with, for a language tag of the app or of TMDB (`pt-BR` -> `pt`, `iw` ->
 * `he`, `nb` -> `no`); null when [tag] does not start with one.
 */
fun canonicalLanguage(tag: String): String? {
    val code = tag.substringBefore('-').substringBefore('_').lowercase()
    return when (code) {
        "iw" -> "he"
        "in" -> "id"
        "nb", "nn" -> "no"
        else -> code.takeIf(::isLanguageCode)
    }
}

/**
 * The address of this pick as a [type] picture; null for [ArtworkPick.Own] (its place holds it) and where the
 * source has no such picture. Host and scheme are ours, so a stored value can never point anywhere else.
 */
fun ArtworkPick.address(type: ArtworkType, size: ArtworkSize): String? = when (this) {
    is ArtworkPick.Tmdb -> "https://image.tmdb.org/t/p/${tmdbSize(type, size)}$path"
    is ArtworkPick.MetaHub -> metaHubKind(type)?.let { kind ->
        "https://images.metahub.space/$kind/${if (size == ArtworkSize.TILE) "small" else "medium"}/$imdbId/img"
    }
    ArtworkPick.Own -> null
}

private fun tmdbSize(type: ArtworkType, size: ArtworkSize): String = when (type) {
    ArtworkType.BACKDROP, ArtworkType.LANDSCAPE -> if (size == ArtworkSize.TILE) "w300" else "w1280"
    ArtworkType.POSTER -> if (size == ArtworkSize.TILE) "w185" else "w500"
    ArtworkType.LOGO -> if (size == ArtworkSize.TILE) "w300" else "w500"
}

/** MetaHub's word for [type]; it has no landscape pictures. */
internal fun metaHubKind(type: ArtworkType): String? = when (type) {
    ArtworkType.BACKDROP -> "background"
    ArtworkType.POSTER -> "poster"
    ArtworkType.LOGO -> "logo"
    ArtworkType.LANDSCAPE -> null
}

/** [TitleKind.fromType] plus the two addon types that say which kind of anime; plain `anime` stays unknown. */
fun artworkKindOf(type: String): TitleKind? = when (type.lowercase()) {
    "anime.movie" -> TitleKind.MOVIE
    "anime.series" -> TitleKind.TV
    else -> TitleKind.fromType(type)
}

/**
 * The keys a pick of this title is saved and found under (Spec 211 P1); empty = no picks and no button.
 *
 * [ownId] is the id in the route or on the card, never `meta.id`, which an addon may change. With an IMDb or TMDB id
 * of its own the title is known by every such id, [knownImdbId] and [knownTmdbId] included. Any other id counts alone
 * and exactly, even when the show's IMDb id is known: two seasons that share a show keep separate picks.
 */
fun artworkTitleKeys(
    type: String,
    ownId: String,
    knownImdbId: String? = null,
    knownTmdbId: Int? = null
): Set<String> {
    val own = withoutEpisode(ownId.trim())
    val ownImdb = own.takeIf(::isImdbId)
    val ownTmdb = tmdbNumber(own)
    if (ownImdb == null && ownTmdb == null) return if (TITLE_ID.matches(own)) setOf(own) else emptySet()
    // A film and a show can have the same TMDB number, so without the kind a number names no title.
    val kind = artworkKindOf(type)
    return buildSet {
        ownImdb?.let(::add)
        knownImdbId?.takeIf(::isImdbId)?.let(::add)
        if (kind != null) {
            ownTmdb?.let { add("${kind.key}:tmdb:$it") }
            knownTmdbId?.takeIf { it > 0 }?.let { add("${kind.key}:tmdb:$it") }
        }
    }
}

/** Letters, digits and separators only, so a link is never stored as an id. */
private val TITLE_ID = Regex("^[A-Za-z0-9:._-]{1,64}$")
private val IMDB_ID = Regex("^tt\\d{1,12}$")

internal fun isImdbId(id: String): Boolean = IMDB_ID.matches(id)

private const val TMDB_PREFIX = "tmdb:"

/** Whether [key] has the form [artworkTitleKeys] gives, for one read back from storage. */
internal fun isArtworkTitleKey(key: String): Boolean = TITLE_ID.matches(key)

/** Schemes whose ids are `scheme:number`, so what follows is a season or an episode. */
private val NUMBERED_SCHEMES = setOf("kitsu", "mal", "anilist", "anidb", "tvdb")

/** `tt1:2:3` -> `tt1`, `kitsu:1:3` -> `kitsu:1`; any other scheme's id is kept whole, as its parts may name the title. */
private fun withoutEpisode(id: String): String {
    val parts = id.split(':')
    return when {
        isImdbId(parts[0]) -> parts[0]
        parts[0] in NUMBERED_SCHEMES && parts.getOrNull(1)?.toIntOrNull() != null -> "${parts[0]}:${parts[1]}"
        else -> id
    }
}

private fun tmdbNumber(id: String): Int? =
    if (id.startsWith(TMDB_PREFIX)) id.removePrefix(TMDB_PREFIX).substringBefore(':').toIntOrNull()?.takeIf { it > 0 } else null
