package com.nuvio.tv.core.scout

import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.simkl.SimklAnimeSeasons
import com.nuvio.tv.data.simkl.SimklListStatus
import com.nuvio.tv.data.simkl.SimklSnapshot
import com.nuvio.tv.data.simkl.SimklSyncStore
import com.nuvio.tv.data.simkl.animeMode
import com.nuvio.tv.data.simkl.contentId
import com.nuvio.tv.data.simkl.parseSimklTime
import com.nuvio.tv.data.wetrakr.WeTrakrMediaType
import com.nuvio.tv.data.wetrakr.WeTrakrSnapshot
import com.nuvio.tv.data.wetrakr.WeTrakrStatus
import com.nuvio.tv.data.wetrakr.WeTrakrSyncStore
import com.nuvio.tv.data.wetrakr.WeTrakrTitleIndex
import com.nuvio.tv.data.wetrakr.contentId
import com.nuvio.tv.data.wetrakr.parseWeTrakrTime
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A title the profile put on the tracker's Dropped list without rating it (Spec 139 C1): a mild minus, whatever the
 * history says, and never picked. Ids as [ScoutRatingEntry] keeps them ([keys]).
 */
data class ScoutDropped(
    val contentId: String,
    val tv: Boolean,
    val name: String,
    val at: Long,
    val imdbId: String? = null,
    val tmdbId: Int? = null
) {
    val keys: Set<String> get() = scoutTitleKeys(contentId, tv, imdbId, tmdbId)
}

/**
 * What the profile told its tracker (Spec 139 C1): [ratings] mapped onto the Rate choices, and [dropped] titles. Never
 * stored, never written back: read for one build, and a detail Rate on the same title wins ([scoutMergeRatings]).
 */
data class ScoutTrackerSignals(
    val ratings: List<ScoutRatingEntry> = emptyList(),
    val dropped: List<ScoutDropped> = emptyList()
) {
    companion object {
        val NONE = ScoutTrackerSignals()
    }
}

/**
 * A tracker's 1-10 rating as a Rate choice: 9-10 Love, 6-8 Like, 1-4 Not for me; a 5, or anything outside 1-10, says
 * nothing. Map from Nuvio Arc's `scoutRatingFromTracker` (ysosrs main 5575b0be0, GPL-3.0), Spec 139 F1.
 */
fun scoutRatingFromTracker(value: Double): ScoutRating? = when {
    value > 10.0 -> null
    value >= 9.0 -> ScoutRating.LOVE
    value >= 6.0 -> ScoutRating.LIKE
    value >= 1.0 && value < 5.0 -> ScoutRating.NOT_FOR_ME
    else -> null
}

/** [own] (the detail Rate store) plus every [tracker] rating of a title [own] does not rate: Rate wins. */
fun scoutMergeRatings(own: List<ScoutRatingEntry>, tracker: List<ScoutRatingEntry>): List<ScoutRatingEntry> {
    if (tracker.isEmpty()) return own
    val ownKeys = scoutRatedKeys(own)
    return own + tracker.filter { entry -> entry.keys.none { it in ownKeys } }
}

/**
 * The signals in one Simkl [snapshot], titles named as [com.nuvio.tv.data.simkl.projectSimkl] names them under the
 * profile's [anime] mode, so they meet the history Scout reads by id. Simkl keeps an anime season per entry, and
 * several entries can be one title here (one id per show, or seasons sharing a show's TMDB / IMDb id): they count
 * once, as one title (keyed by typed TMDB id, else IMDb id, else content id). Its newest rated entry gives the
 * rating; unrated, it is [ScoutDropped] when its newest entry is Dropped (given up last). A title Nuvio cannot name
 * is left out. The snapshot keeps no rating time, so an entry's time is its last watch (else when it was listed).
 */
fun simklScoutSignals(snapshot: SimklSnapshot?, anime: SimklAnimeSeasons): ScoutTrackerSignals {
    if (snapshot == null) return ScoutTrackerSignals.NONE
    val titles = LinkedHashMap<String, MutableList<TrackerEntry>>()
    snapshot.entries.forEach { entry ->
        val media = entry.media ?: return@forEach
        val contentId = media.contentId(entry.animeMode(anime)) ?: return@forEach
        val tv = !entry.isMovie
        val imdbId = media.id("imdb")?.takeIf { it.startsWith("tt") }
        val tmdbId = media.id("tmdb")?.toIntOrNull()?.takeIf { it > 0 }
        val title = TrackerEntry(
            contentId, tv, media.title.orEmpty().trim(), imdbId, tmdbId,
            at = parseSimklTime(entry.lastWatchedAt) ?: parseSimklTime(entry.addedToWatchlistAt) ?: 0L,
            rating = entry.userRating?.let(::scoutRatingFromTracker),
            dropped = entry.status == SimklListStatus.DROPPED
        )
        val identity = tmdbId?.let { scoutKey(it, tv) } ?: imdbId?.let { "imdb:$it" } ?: ((if (tv) "tv|" else "movie|") + contentId)
        titles.getOrPut(identity) { ArrayList() } += title
    }
    val ratings = ArrayList<ScoutRatingEntry>()
    val dropped = ArrayList<ScoutDropped>()
    titles.values.forEach { entries ->
        val rated = entries.mapNotNull { entry -> entry.rating?.let { entry to it } }.maxByOrNull { (entry, _) -> entry.at }
        val newest = entries.maxBy { it.at }
        // Ids any entry of the title knows, so the merged one meets history under each of them.
        val imdbId = entries.firstNotNullOfOrNull { it.imdbId }
        val tmdbId = entries.firstNotNullOfOrNull { it.tmdbId }
        when {
            rated != null -> rated.let { (e, rating) -> ratings += ScoutRatingEntry(e.contentId, e.tv, e.name, rating, e.at, imdbId, tmdbId) }
            newest.dropped -> with(newest) { dropped += ScoutDropped(contentId, tv, name, at, imdbId, tmdbId) }
        }
    }
    return ScoutTrackerSignals(ratings, dropped)
}

/**
 * The signals in one WeTrakr [snapshot] (Spec 166 D1, Spec 139 C1 parity): its ratings mapped onto the Rate choices, and
 * unrated titles on its Dropped list. Titles are named as the projection names them (IMDb > `tmdb:` > `tvdb:`, ids filled
 * through [WeTrakrTitleIndex]), so they meet the history Scout reads; a title Nuvio cannot name is left out. WeTrakr keeps
 * one rating per title and a title on one list, so nothing merges; a rated title on Dropped counts by its rating (a 5
 * says nothing, as Simkl's, so it stays Dropped). A
 * rating's time is when it was given, a drop's when it was listed (else 0).
 */
internal fun weTrakrScoutSignals(snapshot: WeTrakrSnapshot?): ScoutTrackerSignals {
    if (snapshot == null) return ScoutTrackerSignals.NONE
    val titles = WeTrakrTitleIndex(snapshot)
    val rated = HashSet<String>()
    val ratings = snapshot.ratings.mapNotNull { row ->
        val ids = titles.resolve(row.type, row.ids)
        val contentId = ids.contentId() ?: return@mapNotNull null
        val tv = row.type == WeTrakrMediaType.SHOW
        // A rating with no Rate choice (a 5) says nothing, as Simkl's: a Dropped title so rated stays Dropped.
        val rating = scoutRatingFromTracker(row.rating) ?: return@mapNotNull null
        if (!rated.add((if (tv) "tv|" else "movie|") + contentId)) return@mapNotNull null
        ScoutRatingEntry(
            contentId, tv, titles.title(row.type, ids).orEmpty().trim(), rating,
            parseWeTrakrTime(row.ratedAt) ?: 0L, ids.imdb, ids.tmdb?.toScoutTmdbId()
        )
    }
    val dropped = snapshot.lists[WeTrakrStatus.DROPPED].orEmpty().mapNotNull { entry ->
        val ids = titles.resolve(entry.type, entry.ids)
        val contentId = ids.contentId() ?: return@mapNotNull null
        val tv = entry.type == WeTrakrMediaType.SHOW
        if ((if (tv) "tv|" else "movie|") + contentId in rated) return@mapNotNull null
        ScoutDropped(
            contentId, tv, (entry.title ?: titles.title(entry.type, ids)).orEmpty().trim(),
            parseWeTrakrTime(entry.listedAt) ?: 0L, ids.imdb, ids.tmdb?.toScoutTmdbId()
        )
    }.distinctBy { (if (it.tv) "tv|" else "movie|") + it.contentId }
    return ScoutTrackerSignals(ratings, dropped)
}

private fun Long.toScoutTmdbId(): Int? = takeIf { it in 1..Int.MAX_VALUE }?.toInt()

/** One Simkl entry as Scout reads it, before entries of one title are merged. */
private data class TrackerEntry(
    val contentId: String,
    val tv: Boolean,
    val name: String,
    val imdbId: String?,
    val tmdbId: Int?,
    val at: Long,
    val rating: ScoutRating?,
    val dropped: Boolean
)

/**
 * The tracker signals of the active profile's Continue Watching source (Spec 139 C1; Spec 166 per provider): that
 * tracker's only (Simkl's or WeTrakr's), the same gate as the history Scout reads (another source's snapshot is not
 * refreshed for it). MDBList gives none. Never a request: the stored snapshot.
 */
@Singleton
class ScoutTrackerSource @Inject constructor(
    private val sources: TrackingSourceController,
    private val simkl: SimklSyncStore,
    private val weTrakr: WeTrakrSyncStore,
    private val settings: ContinueWatchingSettingsDataStore
) {
    /** [profileId] is the active profile the caller read the history for. */
    suspend fun signals(profileId: Int): ScoutTrackerSignals = when (sources.activeProgressProvider.first()?.providerId) {
        TrackingProviderId.SIMKL -> simklScoutSignals(simkl.get(profileId), settings.simklAnimeSeasons(profileId).first())
        TrackingProviderId.WETRAKR -> weTrakrScoutSignals(weTrakr.get(profileId))
        else -> ScoutTrackerSignals.NONE
    }
}
