package com.nuvio.tv.core.calendar

import kotlinx.serialization.Serializable

/**
 * Minimum season number treated as a calendar-year season (e.g. `season = 2026` on daily/talk
 * shows in Simkl's calendar feed) rather than a sequentially numbered season (`S1`, `S2`, ...).
 */
const val YEAR_SEASON_MIN: Int = 1900

/**
 * Returns `true` when [season] represents a calendar year (e.g. `2026` for dailies and talk shows)
 * rather than a numbered season. The chip rule needs no special case for it: a year-season is never
 * season 1, so it can never produce `PREMIERE`, and its episode 1 takes the `NEW_SEASON` path.
 */
fun isYearSeason(season: Int): Boolean = season >= YEAR_SEASON_MIN

/**
 * One scheduled episode decoded from one of Simkl's calendar feeds ([SimklCalendarFeed]) and joined with its
 * show metadata. Entries without an IMDb or TMDB ID are dropped by [SimklCalendarParser] because
 * they cannot be matched to a followed series.
 *
 * [season] is null for an anime episode: [episode] then counts within that Simkl title, which can be
 * one season of the followed series, so it matches none of its season and episode numbers.
 */
@Serializable
data class SimklCalendarEntry(
    val simklId: Long?,
    val imdbId: String?,
    val tmdbId: Long?,
    val showTitle: String,
    val posterPath: String?,
    val fanartPath: String? = null,
    val season: Int?,
    val episode: Int,
    val episodeTitle: String?,
    val airInstantEpochMs: Long?,
    val airDateIso: String,
    val hasAirTime: Boolean
) {
    /** Whether [season] is a calendar-year season rather than a sequentially numbered season. */
    val isYearSeason: Boolean
        get() = season != null && isYearSeason(season)

    val isAnime: Boolean
        get() = season == null
}

/**
 * Per-profile on-disk cache of the parsed Simkl calendar plus refresh backoff metadata.
 *
 * When a refresh fails while a valid snapshot exists (`fetchedAtEpochMs > 0`), [entries],
 * [fetchedAtEpochMs], and [horizonEndEpochMs] are preserved untouched and only
 * [consecutiveFailures] and [nextRetryAtEpochMs] advance. They also advance when only the anime feed
 * failed; the TV entries are then new and the anime entries the previous ones.
 *
 * [parseVersion] is the [SimklCalendarParser.PARSE_VERSION] the [entries] were parsed under; a
 * cache from an older parser is never fresh, so an update refetches at once instead of keeping the
 * old placement for up to the 6 h TTL (a cache written before the field existed decodes as `0`).
 */
@Serializable
data class CalendarCacheSnapshot(
    val fetchedAtEpochMs: Long,
    val horizonEndEpochMs: Long,
    val entries: List<SimklCalendarEntry>,
    val consecutiveFailures: Int = 0,
    val nextRetryAtEpochMs: Long = 0L,
    val parseVersion: Int = 0
) {
    /** Needs no refresh yet: young enough, from this parser, and no feed is waiting for a retry. */
    fun isFresh(nowEpochMs: Long): Boolean =
        parseVersion == SimklCalendarParser.PARSE_VERSION &&
            nextRetryAtEpochMs == 0L &&
            (nowEpochMs - fetchedAtEpochMs) in 0L until CalendarRepository.CACHE_TTL_MS
}

/** Result of loading or refreshing the Simkl calendar for a profile. */
sealed interface CalendarLoadResult {
    data class Ready(
        val snapshot: CalendarCacheSnapshot,
        val fromCache: Boolean,
        val stale: Boolean,
        val persisted: Boolean = true
    ) : CalendarLoadResult

    data class Error(
        val cause: Throwable,
        val cachedSnapshot: CalendarCacheSnapshot?
    ) : CalendarLoadResult
}
