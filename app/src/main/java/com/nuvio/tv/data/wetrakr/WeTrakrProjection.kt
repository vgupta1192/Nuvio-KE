package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.model.watchProgressKey

/**
 * What Continue Watching, Up next and the watched marks read from a [WeTrakrSnapshot] (Spec 166 W1d), built once per
 * snapshot. Titles are named by the id Nuvio's catalogs use: IMDb, else TMDB, else TVDB ([weTrakrContentId]); a title
 * with none of them (only WeTrakr's own id) is left out. Posters stay empty: Continue Watching fills artwork from the
 * catalog as it does for local entries.
 */
data class WeTrakrProjected(
    /** Resume points, newest first, one per title. */
    val progress: List<WatchProgress> = emptyList(),
    val nextUpSeeds: List<WatchProgress> = emptyList(),
    val watchedItems: List<WatchedItem> = emptyList(),
    val watchedMovieIds: Set<String> = emptySet(),
    /** Per title: its resume points and watched episodes by (season, episode). */
    val episodeProgress: Map<String, Map<Pair<Int, Int>, WatchProgress>> = emptyMap()
) {
    /** [watchedItems] by `watchProgressKey`, for the per-title watched checks. */
    val watchedKeys: Set<String> by lazy { watchedItems.mapTo(HashSet()) { watchProgressKey(it.contentId, it.season, it.episode) } }
}

/**
 * The projection (W1d plan): a playing entry under [WETRAKR_WATCHED_PERCENT] is a resume point unless its title
 * is put away (a show dropped or on hold, a movie dropped: Simkl's rule, Spec 106) or was watched at or after the pause
 * (an overtaken leftover); a pause after the latest play is a rewatch and stays. Up next starts from each show's latest
 * watched regular episode, except shows dropped or on hold. Compact watched rows may carry only WeTrakr's id: the ids
 * the list and playing rows give the same title fill them in.
 */
fun projectWeTrakr(snapshot: WeTrakrSnapshot?): WeTrakrProjected {
    if (snapshot == null) return WeTrakrProjected()
    val titles = WeTrakrTitleIndex(snapshot)

    val putAway = (snapshot.list(WeTrakrStatus.DROPPED) + snapshot.list(WeTrakrStatus.HOLD))
        .mapNotNull { entry -> titles.resolve(entry.type, entry.ids).contentId()?.let { entry.type to it } }
        .toSet()

    val movies = snapshot.watchedMovies.mapNotNull { movie ->
        val ids = titles.resolve(WeTrakrMediaType.MOVIE, movie.ids)
        val contentId = ids.contentId() ?: return@mapNotNull null
        WatchedItem(
            contentId = contentId,
            contentType = "movie",
            title = titles.title(WeTrakrMediaType.MOVIE, ids).orEmpty(),
            watchedAt = parseWeTrakrTime(movie.lastWatchedAt) ?: 0L,
            trackingProviderId = TrackingProviderId.WETRAKR.storageId,
            trackingProviderItemId = ids.wetrakr?.toString()
        ) to ids
    }
    val episodes = snapshot.watchedEpisodes.mapNotNull { episode ->
        val ids = titles.resolve(WeTrakrMediaType.SHOW, episode.showIds.merged(WeTrakrIds(wetrakr = episode.showId)))
        val contentId = ids.contentId() ?: return@mapNotNull null
        WatchedItem(
            contentId = contentId,
            contentType = "series",
            title = titles.title(WeTrakrMediaType.SHOW, ids).orEmpty(),
            season = episode.season,
            episode = episode.number,
            watchedAt = parseWeTrakrTime(episode.lastWatchedAt) ?: 0L,
            trackingProviderId = TrackingProviderId.WETRAKR.storageId,
            trackingProviderItemId = ids.wetrakr?.toString()
        )
    }.distinctBy { Triple(it.contentId, it.season, it.episode) }
    val watchedItems = movies.map { it.first }.distinctBy { it.contentId } + episodes
    val watchedMovieIds = movies.flatMapTo(HashSet()) { (_, ids) -> ids.contentIdForms() }
    val watchedAt = watchedItems.associate { watchProgressKey(it.contentId, it.season, it.episode) to it.watchedAt }

    val visiblePlaying = snapshot.playing.mapNotNull { playing ->
        val type = if (playing.isEpisode) WeTrakrMediaType.SHOW else WeTrakrMediaType.MOVIE
        val entry = playing.toWatchProgress(titles) ?: return@mapNotNull null
        if ((type to entry.contentId) in putAway) return@mapNotNull null
        if (playing.progressPercent >= WETRAKR_WATCHED_PERCENT) return@mapNotNull null
        val watched = watchedAt[watchProgressKey(entry.contentId, entry.season, entry.episode)]
        if (watched != null && watched >= entry.lastWatched) return@mapNotNull null
        entry
    }
    val progress = visiblePlaying.sortedByDescending(WatchProgress::lastWatched).distinctBy(WatchProgress::contentId)

    val nextUpSeeds = episodes
        .filter { (it.season ?: 0) > 0 && (WeTrakrMediaType.SHOW to it.contentId) !in putAway }
        .groupBy(WatchedItem::contentId)
        .mapNotNull { (_, watched) -> watched.maxWithOrNull(compareBy({ it.watchedAt }, { it.season }, { it.episode })) }
        .map(WatchedItem::toFinishedProgress)
        .sortedByDescending(WatchProgress::lastWatched)

    val episodeProgress = buildMap<String, MutableMap<Pair<Int, Int>, WatchProgress>> {
        episodes.forEach { item ->
            getOrPut(item.contentId) { mutableMapOf() }[checkNotNull(item.season) to checkNotNull(item.episode)] = item.toFinishedProgress()
        }
        // A pause after the episode's latest play is a rewatch: its resume point wins.
        visiblePlaying.forEach { entry ->
            val key = (entry.season ?: return@forEach) to (entry.episode ?: return@forEach)
            val known = getOrPut(entry.contentId) { mutableMapOf() }
            if ((known[key]?.lastWatched ?: Long.MIN_VALUE) <= entry.lastWatched) known[key] = entry
        }
    }
    return WeTrakrProjected(progress, nextUpSeeds, watchedItems, watchedMovieIds, episodeProgress)
}

/**
 * The snapshot's playing sessions as Continue Watching names them (content id, type, season and episode, and the title's
 * WeTrakr id in [WatchProgress.trackingProviderItemId], ids filled in as the projection fills them), every one, hidden
 * or not: a removal finds its targets by them.
 */
internal fun weTrakrNamedPlaying(snapshot: WeTrakrSnapshot): List<WatchProgress> {
    val titles = WeTrakrTitleIndex(snapshot)
    return snapshot.playing.mapNotNull { it.toWatchProgress(titles) }
}

/**
 * True for a content id WeTrakr cannot hold for KE (no IMDb, TMDB or TVDB id: an addon's own id, or an anime one): its
 * local progress and marks stay visible while WeTrakr is the source, and its marks are never sent. An anime episode's
 * finished play is scrobbled (D10/D11) and WeTrakr files it under its own show, so it may come back as that show's watched
 * episode, a likely second Up next row beside the local anime one (the Close smoke checks it); its resume point is never sent and stays local.
 */
fun isWeTrakrUnmatchable(contentId: String): Boolean = parseTrackingExternalIds(contentId).toWeTrakrIds() == null

/** The ids WeTrakr is sent and read back by (IMDb, TMDB, TVDB); null when there are none. */
internal fun TrackingExternalIds.toWeTrakrIds(): WeTrakrIds? = WeTrakrIds(
    imdb = imdb?.trim()?.takeIf(WETRAKR_IMDB_ID::matches),
    tmdb = tmdb?.takeIf { it > 0 },
    tvdb = tvdb?.trim()?.toLongOrNull()?.takeIf { it > 0 }
).takeUnless { it.isEmpty }

/** The content id Nuvio's catalogs use for the title: IMDb, else `tmdb:`, else `tvdb:`; null for none. */
internal fun WeTrakrIds.contentId(): String? = imdb ?: tmdb?.let { "tmdb:$it" } ?: tvdb?.let { "tvdb:$it" }

private fun WeTrakrIds.contentIdForms(): List<String> = listOfNotNull(imdb, tmdb?.let { "tmdb:$it" }, tvdb?.let { "tvdb:$it" })

/** Same title as [contentId] names it (any of its IMDb, TMDB or TVDB ids). */
internal fun WeTrakrIds.namedBy(contentId: String): Boolean {
    val named = parseTrackingExternalIds(contentId).toWeTrakrIds() ?: return false
    return (named.imdb != null && named.imdb == imdb) || (named.tmdb != null && named.tmdb == tmdb) ||
        (named.tvdb != null && named.tvdb == tvdb)
}

/**
 * Every title the snapshot names with its ids and name, by type (lists, playing, then watched rows, which add ids but no
 * name): the ids a list or playing row gives a title fill in the ones a compact watched row lacks (the projection and Rate's watched check, [weTrakrWatchedTitleId]).
 */
internal class WeTrakrTitleIndex(snapshot: WeTrakrSnapshot) {
    private class Known(val ids: WeTrakrIds, val title: String?)

    private val byAlias = HashMap<String, Known>()

    init {
        snapshot.lists.values.forEach { entries -> entries.forEach { add(it.type, it.ids, it.title) } }
        snapshot.playing.forEach { playing ->
            val show = playing.show
            if (show != null) add(WeTrakrMediaType.SHOW, show.ids, show.title) else add(WeTrakrMediaType.MOVIE, playing.ids, playing.title)
        }
        // Watched rows carry ids too: a title rated and watched but on no list is still named (Scout, Spec 166 W3c).
        snapshot.watchedMovies.forEach { add(WeTrakrMediaType.MOVIE, it.ids, null) }
        snapshot.watchedEpisodes.forEach { add(WeTrakrMediaType.SHOW, it.showIds, null) }
    }

    private fun add(type: WeTrakrMediaType, ids: WeTrakrIds, title: String?) {
        val held = aliases(type, ids).firstNotNullOfOrNull(byAlias::get)
        val known = Known(held?.ids?.merged(ids) ?: ids, held?.title ?: title)
        aliases(type, known.ids).forEach { byAlias[it] = known }
    }

    fun resolve(type: WeTrakrMediaType, ids: WeTrakrIds): WeTrakrIds =
        aliases(type, ids).firstNotNullOfOrNull(byAlias::get)?.let { ids.merged(it.ids) } ?: ids

    fun title(type: WeTrakrMediaType, ids: WeTrakrIds): String? = aliases(type, ids).firstNotNullOfOrNull { byAlias[it]?.title }

    private fun aliases(type: WeTrakrMediaType, ids: WeTrakrIds): List<String> = listOfNotNull(
        ids.wetrakr?.let { "$type|w$it" }, ids.imdb?.let { "$type|$it" }, ids.tmdb?.let { "$type|t$it" }, ids.tvdb?.let { "$type|v$it" }
    )
}

private fun WeTrakrPlaying.toWatchProgress(titles: WeTrakrTitleIndex): WatchProgress? {
    val show = show
    val type = if (show != null) WeTrakrMediaType.SHOW else WeTrakrMediaType.MOVIE
    val ids = titles.resolve(type, show?.ids ?: ids)
    val contentId = ids.contentId() ?: return null
    if (show != null && (season == null || number == null)) return null
    return WatchProgress(
        contentId = contentId,
        contentType = if (show != null) "series" else "movie",
        // An episode row's own title is the episode's, never the series name.
        name = titles.title(type, ids) ?: (if (show != null) show.title else title).orEmpty(),
        poster = null,
        backdrop = null,
        logo = null,
        videoId = if (show != null) "$contentId:$season:$number" else contentId,
        season = season.takeIf { show != null },
        episode = number.takeIf { show != null },
        episodeTitle = title.takeIf { show != null },
        position = 0L,
        duration = 0L,
        lastWatched = parseWeTrakrTime(trackedAt) ?: 0L,
        progressPercent = progressPercent.toFloat().coerceIn(0f, 100f),
        trackingProviderId = TrackingProviderId.WETRAKR.storageId,
        trackingProviderItemId = ids.wetrakr?.toString()
    )
}

private fun WatchedItem.toFinishedProgress(): WatchProgress = WatchProgress(
    contentId = contentId,
    contentType = contentType,
    name = title,
    poster = null,
    backdrop = null,
    logo = null,
    videoId = "$contentId:$season:$episode",
    season = season,
    episode = episode,
    episodeTitle = null,
    position = 0L,
    duration = 0L,
    lastWatched = watchedAt,
    progressPercent = 100f,
    trackingProviderId = trackingProviderId,
    trackingProviderItemId = trackingProviderItemId
)

