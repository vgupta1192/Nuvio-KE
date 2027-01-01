package com.nuvio.tv.data.wetrakr

import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import kotlinx.serialization.Serializable

/*
 * A profile's synced WeTrakr state (Spec 166 W1c; API Sync page read 2026-11-30 with web_fetch render). The same classes
 * are the stored snapshot, so a field added later must have a default.
 */

/** A title's ids: [wetrakr] is WeTrakr's own (the `id` of every row), the rest are the external ids KE plays by. */
@Serializable
data class WeTrakrIds(
    val wetrakr: Long? = null,
    val imdb: String? = null,
    val tmdb: Long? = null,
    val tvdb: Long? = null
) {
    val isEmpty: Boolean get() = wetrakr == null && imdb == null && tmdb == null && tvdb == null

    /** Same title: WeTrakr's id when both carry one (ids of different titles never share it), else any external id. */
    fun matches(other: WeTrakrIds): Boolean {
        if (wetrakr != null && other.wetrakr != null) return wetrakr == other.wetrakr
        return (imdb != null && imdb == other.imdb) || (tmdb != null && tmdb == other.tmdb) || (tvdb != null && tvdb == other.tvdb)
    }

    fun merged(other: WeTrakrIds) = WeTrakrIds(wetrakr ?: other.wetrakr, imdb ?: other.imdb, tmdb ?: other.tmdb, tvdb ?: other.tvdb)
}

@Serializable
enum class WeTrakrMediaType { MOVIE, SHOW }

/**
 * The tracking lists KE mirrors (Library shelves, D5), with the targets each accepts and their `last_activities`
 * stamps. [journalCategories] are the journal's names: the on-hold list is still `paused` there (`hold` read too, in
 * case the journal moves to the new name as `last_activities` did).
 */
@Serializable
enum class WeTrakrStatus(val apiValue: String, val journalCategories: Set<String>, val targets: List<WeTrakrMediaType>) {
    PLANNING("planning", setOf("planning"), listOf(WeTrakrMediaType.MOVIE, WeTrakrMediaType.SHOW)),
    WATCHING("watching", setOf("watching"), listOf(WeTrakrMediaType.SHOW)),
    WAITING("waiting", setOf("waiting"), listOf(WeTrakrMediaType.SHOW)),
    WATCHED("watched", setOf("watched"), listOf(WeTrakrMediaType.MOVIE, WeTrakrMediaType.SHOW)),
    HOLD("hold", setOf("paused", "hold"), listOf(WeTrakrMediaType.SHOW)),
    DROPPED("dropped", setOf("dropped"), listOf(WeTrakrMediaType.MOVIE, WeTrakrMediaType.SHOW));

    /** The stamps that move when this list changes for [target]; `hold` falls back to its old name `paused`. */
    fun stampKeys(target: WeTrakrMediaType): List<String> {
        val section = target.section
        return if (this == HOLD) listOf("$section.last_tracking_hold_at", "$section.last_tracking_paused_at")
        else listOf("$section.last_tracking_${apiValue}_at")
    }
}

/** The `last_activities` section and path segment of a target. */
internal val WeTrakrMediaType.section: String get() = if (this == WeTrakrMediaType.MOVIE) "movies" else "shows"

/** A title in one of the tracking lists. [listedAt] is when it entered (or was last watched, on `watched`). */
@Serializable
data class WeTrakrListEntry(
    val type: WeTrakrMediaType,
    val ids: WeTrakrIds,
    val title: String? = null,
    val year: Int? = null,
    /** A TMDB image path ("/abc.jpg") or a full URL, as WeTrakr gives it. */
    val posterPath: String? = null,
    val listedAt: String? = null
)

/** A watched movie (compact row): its latest play and how many it has. */
@Serializable
data class WeTrakrWatchedMovie(val ids: WeTrakrIds, val lastWatchedAt: String? = null, val plays: Int = 1)

/** A watched episode (compact row): [episodeId] is WeTrakr's, [showIds] the show's own ids. */
@Serializable
data class WeTrakrWatchedEpisode(
    val episodeId: Long? = null,
    val showId: Long? = null,
    val showIds: WeTrakrIds = WeTrakrIds(),
    val season: Int,
    val number: Int,
    val lastWatchedAt: String? = null,
    val plays: Int = 1
) {
    /** The same episode: WeTrakr's episode id, else the show and the numbers. */
    fun sameAs(other: WeTrakrWatchedEpisode): Boolean =
        if (episodeId != null && other.episodeId != null) episodeId == other.episodeId
        else season == other.season && number == other.number && showRefMatches(showId, showIds, other.showId, other.showIds)
}

/** A show as an episode row names it (`show` {id, title, ids}). */
@Serializable
data class WeTrakrShowRef(val ids: WeTrakrIds, val title: String? = null)

/** The user's own rating of a film or a show (W2d): 0-10, one decimal, as WeTrakr keeps it. */
@Serializable
data class WeTrakrRating(val type: WeTrakrMediaType, val ids: WeTrakrIds, val rating: Double, val ratedAt: String? = null)

/** A title left halfway (`/sync/tracking/playing/{movies,episodes}`): where, and when it was last updated. */
@Serializable
data class WeTrakrPlaying(
    /** The movie's ids, or the episode's own. */
    val ids: WeTrakrIds,
    val title: String? = null,
    /** Episodes only. */
    val show: WeTrakrShowRef? = null,
    val season: Int? = null,
    val number: Int? = null,
    val progressPercent: Double = 0.0,
    /** `playing` or `paused`. */
    val status: String? = null,
    val trackedAt: String? = null,
    val runtimeSeconds: Long? = null
) {
    val isEpisode: Boolean get() = show != null
}

/**
 * One profile's synced WeTrakr state. [activities] is the flattened `last_activities` reply the data is current to
 * ("all", "movies.last_tracking_watched_at", ...); [journalMark] the journal's next `from_date` (null: never fully synced,
 * the next sync is a full one). [appliedEntryIds] are the journal entries already applied near the mark, skipped when
 * the next read's overlap brings them again. [lastFullSyncEpochMs] is when the last full sync started (device clock;
 * null: due now): a full sync runs again a day later (D8). [fullAttemptEpochMs] is when a full sync over this snapshot
 * started and has not succeeded (null: none). [ratings] are the user's film and show ratings (W2d).
 */
@Serializable
data class WeTrakrSnapshot(
    val activities: Map<String, String> = emptyMap(),
    val journalMark: String? = null,
    val appliedEntryIds: List<String> = emptyList(),
    val lastFullSyncEpochMs: Long? = null,
    val fullAttemptEpochMs: Long? = null,
    val watchedMovies: List<WeTrakrWatchedMovie> = emptyList(),
    val watchedEpisodes: List<WeTrakrWatchedEpisode> = emptyList(),
    val lists: Map<WeTrakrStatus, List<WeTrakrListEntry>> = emptyMap(),
    val playing: List<WeTrakrPlaying> = emptyList(),
    val ratings: List<WeTrakrRating> = emptyList()
) {
    fun list(status: WeTrakrStatus): List<WeTrakrListEntry> = lists[status].orEmpty()
}

private fun showRefMatches(idA: Long?, idsA: WeTrakrIds, idB: Long?, idsB: WeTrakrIds): Boolean =
    if (idA != null && idB != null) idA == idB else idsA.matches(idsB)

/** WeTrakr's ISO-8601 UTC stamps ("2026-09-16T15:30:11.000Z", maybe with an offset); unreadable = null. */
internal fun parseWeTrakrTime(value: String?): Long? {
    val text = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return try {
        Instant.parse(text).toEpochMilli()
    } catch (_: DateTimeException) {
        try {
            OffsetDateTime.parse(text).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    } catch (_: ArithmeticException) {
        null
    }
}
