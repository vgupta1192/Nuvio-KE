package com.nuvio.tv.core.contentfilter

import com.nuvio.tv.domain.contentfilter.ContentFilter
import com.nuvio.tv.domain.contentfilter.FilterSubject
import com.nuvio.tv.domain.model.MetaPreview
import java.util.Locale

/** What a gate does with one title (Spec 122 V2). */
sealed interface TitleVerdict {
    data object Clean : TitleVerdict

    /** Every pack that hides it, in pack order: hidden, or kept and marked while previewing. */
    data class Hit(val packIds: List<String>) : TitleVerdict

    /** Its TMDB tags may still come: hidden either way (117/D10). */
    data object Undecided : TitleVerdict
}

/**
 * [item] as a gate shows it: unmarked when clean, marked with its packs when a hit is previewed, null
 * when hidden (a hit not previewed, or undecided either way).
 */
fun TitleVerdict.shown(item: MetaPreview, preview: Boolean): MetaPreview? = when (this) {
    TitleVerdict.Clean -> if (item.filterHits.isEmpty()) item else item.copy(filterHits = emptyList())
    is TitleVerdict.Hit -> if (preview) item.copy(filterHits = packIds) else null
    TitleVerdict.Undecided -> null
}

/** The lookup identity of a catalog title; null for a type TMDB has no namespace for (words + genres only). */
fun MetaPreview.titleRef(): TitleRef? = TitleRef.of(apiType, id)

/** Queues [item]'s tag lookup at [priority], with its row's TMDB id as the `find`-skipping hint (Spec 168 H2). */
fun TitleTagLookup.request(item: MetaPreview, priority: TagPriority) {
    item.titleRef()?.let { request(it, priority, item.tmdbId) }
}

/**
 * Spec 167 C (D9): every key a title of [type] is known by, for hidden titles: its own id's and its
 * IMDb id's [TitleRef.cacheKey] (`tv:tt0121955`, `tv:tmdb:2190`, `tv:kitsu:1`), plus `tv:tmdb:<id>`
 * for each whose TMDB id the cache knows, and for [tmdbId] when the caller resolved one. Empty for a
 * type TMDB has no namespace for. An id TMDB can't be asked about keys as given (`tv:tmdb:tv:1399`):
 * normalising it (`tmdb:tv`) would give every title of that addon one key. One home for the key shape:
 * what a hide stores is what a gate checks.
 */
fun TitleTagLookup.titleKeysOf(type: String, id: String, imdbId: String?, tmdbId: Int? = null): Set<String> {
    val own = id.takeIf { it.isNotBlank() }?.let { TitleRef.of(type, it) } ?: return emptySet()
    val imdb = imdbId?.let { TitleRef.of(type, it) }?.takeIf { it.target() is TmdbTarget.ByImdb }
    return buildSet {
        add(if (own.target() == TmdbTarget.Unresolvable) TitleRef(own.kind, id).cacheKey else own.cacheKey)
        imdb?.let { add(it.cacheKey) }
        for (ref in listOfNotNull(own, imdb)) {
            tmdbKey(ref)?.substringAfter(':')?.toIntOrNull()?.let { add(tmdbTitleKey(ref.kind, it)) }
        }
        tmdbId?.takeIf { it > 0 }?.let { add(tmdbTitleKey(own.kind, it)) }
    }
}

/** The hidden-title key of TMDB id [tmdbId]: what a catalog row with id `tmdb:<id>` carries. */
private fun tmdbTitleKey(kind: TitleKind, tmdbId: Int): String = TitleRef(kind, "tmdb:$tmdbId").cacheKey

/**
 * Judges [item] as it is (its own name, description, genres and, for a TMDB list row, its genre ids and
 * adult flag) plus its cached TMDB tags, or, with none cached, the TMDB keyword names its row carries (Spec 168
 * H1): a map read, no waiting. A hit on words, genres or a hidden title's key decides at once, unless every hitting
 * pack's allowlist (117/D30) could still exempt the title once its IMDb id resolves to a TMDB id.
 */
fun TitleTagLookup.verdictOf(filter: ContentFilter, item: MetaPreview): TitleVerdict {
    val ref = item.titleRef()
    val state = ref?.let(::state) ?: TagState.WordsOnly
    val tmdbKey = ref?.let(::tmdbKey)
    // Spec 167 C: worked out only while a hidden title is listed (Home judges every card on every pass).
    val titleKeys = if (filter.matchesTitleKeys) titleKeysOf(item.apiType, item.id, item.imdbId) else emptySet()
    // Spec 168 H1 (D4): no cached tags yet, but the row carries its TMDB keywords: judged on those now.
    // Not before the cache file is read: a title's cached tags, which win, would read as missing (review 39cc1438).
    val rowDecided = state == TagState.Undecided && filter.needsTags && item.decidesOnRowKeywords(filter) && tagsLoaded
    val rowAnimation = if (rowDecided && item.hasGenre(ANIMATION)) setOf(ContentFilter.ANIMATION_GENRE_ID) else emptySet()
    val hits = filter.hits(
        FilterSubject(
            name = item.name,
            description = item.description,
            genreNames = item.genres,
            genreIds = item.tmdbGenreIds.toSet() + rowAnimation,
            adult = item.tmdbAdult,
            tags = (state as? TagState.Tagged)?.tags,
            rowKeywordNames = if (rowDecided) item.tmdbKeywordNames.orEmpty() else emptyList(),
            tmdbKey = tmdbKey,
            titleKeys = titleKeys
        )
    )
    // Spec 167 C: with only hidden titles, tags can't change the verdict, so nothing is held for them.
    val undecided = state == TagState.Undecided && filter.needsTags && !rowDecided
    return when {
        hits.isEmpty() -> if (undecided) TitleVerdict.Undecided else TitleVerdict.Clean
        // A row-decided hit on allowlist packs only still waits for TMDB: the row's own TMDB id never exempts.
        (undecided || rowDecided) && tmdbKey == null &&
            filter.packs.filter { it.id in hits }.all { it.allowTitles.isNotEmpty() } ->
            TitleVerdict.Undecided
        else -> TitleVerdict.Hit(hits)
    }
}

private const val ANIMATION = "Animation"

/**
 * The English genre names TMDB, TVDB and IMDb send, lowercase. A name outside them may be a pack's genre in
 * another language (AIOMetadata passes TMDB's localised names on: `Horreur`), so its row can't decide.
 */
private val ENGLISH_GENRES = setOf(
    "action", "action & adventure", "adventure", "animation", "anime", "awards show", "biography", "children",
    "comedy", "crime", "documentary", "drama", "family", "fantasy", "film-noir", "food", "game show", "game-show",
    "history", "home and garden", "horror", "indie", "kids", "martial arts", "mini-series", "music", "musical",
    "mystery", "news", "podcast", "politics", "reality", "reality-tv", "romance", "sci-fi", "sci-fi & fantasy",
    "science fiction", "short", "soap", "sport", "sports", "suspense", "talk", "talk show", "talk-show", "thriller",
    "travel", "tv movie", "war", "war & politics", "western"
)

/**
 * Spec 168 H1 (D4, D4a): whether the row's own keywords may stand in for TMDB tags: it carries some along with
 * AIOMetadata's `_tmdbId` (so another addon's `keywords` field, whatever it means there, never skips the TMDB
 * check; review 39cc1438) and its genres (genre packs and the Animation checks need them; review 1542f651), all of
 * them English ([ENGLISH_GENRES], as those checks compare English names; Spec 202 L5-05), and it
 * is not an Animation movie while [filter] matches Japanese animation (movie
 * rows carry no original language, which only that pack needs from TMDB).
 */
private fun MetaPreview.decidesOnRowKeywords(filter: ContentFilter): Boolean =
    !tmdbKeywordNames.isNullOrEmpty() && tmdbId != null && genres.any { it.isNotBlank() } &&
        genres.all { it.isBlank() || it.trim().lowercase(Locale.ROOT) in ENGLISH_GENRES } &&
        !(filter.matchesJapaneseAnimation && TitleKind.fromType(apiType) == TitleKind.MOVIE && hasGenre(ANIMATION))

private fun MetaPreview.hasGenre(name: String): Boolean = genres.any { it.trim().equals(name, ignoreCase = true) }

/**
 * Whether [item]'s tags could still change what a gate shows: its [verdict] is undecided or, while
 * previewing, a hit whose tags may add packs to its mark. Not previewing, a hit hides whatever its
 * tags add, so it never waits; a row judged on its own keywords waits only while an allowlist could still exempt
 * it. [verdict], when the caller has it, saves judging again.
 */
fun TitleTagLookup.waitsForTags(
    filter: ContentFilter,
    item: MetaPreview,
    preview: Boolean,
    verdict: TitleVerdict? = null
): Boolean {
    if (!filter.needsTags) return false
    val ref = item.titleRef() ?: return false
    if (state(ref) != TagState.Undecided) return false
    val judged = verdict ?: verdictOf(filter, item)
    // Spec 168 H1: a row judged on its own keywords waits only for an allowlist exemption.
    if (item.decidesOnRowKeywords(filter) && tagsLoaded) return judged == TitleVerdict.Undecided
    return preview || judged !is TitleVerdict.Hit
}
