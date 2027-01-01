package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.simkl.simklImageUrl
import com.nuvio.tv.data.simkl.simklPosterUrl
import com.nuvio.tv.domain.artwork.artworkTitleKeys
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.TreeMap

private const val AGENDA_LOOKBACK_DAYS: Long = 7L
private const val VISIBLE_CARDS_PER_BAND: Int = 3

/** Highlight chip shown beside the episode code on a calendar card (Spec 175 D7). */
enum class CalendarEpisodeChip {
    NONE,
    PREMIERE,
    NEW_SEASON
}

/**
 * One matched episode scheduled on a single agenda day. [season] is null for an anime episode, whose
 * [episode] is not one of the series page's numbers. [key] tells an agenda's episodes apart.
 */
data class CalendarAgendaEpisode(
    val key: String,
    val contentId: String,
    val seriesName: String,
    val season: Int?,
    val episode: Int,
    val episodeTitle: String?,
    val backdropUrl: String?,
    val posterUrl: String?,
    val airInstantEpochMs: Long?,
    val airLocalTime: LocalTime?,
    val hasAirTime: Boolean,
    val isAired: Boolean,
    val isWatched: Boolean,
    val chip: CalendarEpisodeChip,
    /** Every id the series is known by (`artworkTitleKeys`), for the viewer's picked artwork (Spec 211). */
    val titleKeys: Set<String> = emptySet()
)

/** One non-empty day row in the Episode Calendar agenda. */
data class CalendarAgendaDay(
    val date: LocalDate,
    val isToday: Boolean,
    val episodes: List<CalendarAgendaEpisode>,
    val overflowCount: Int?
)

/** Complete agenda state plus the initial scroll position and the card the agenda suggests for focus (today's next unaired
 *  episode, else today's first card). Nothing requests focus automatically: the top bar's Down handler picks the target. */
data class CalendarAgenda(
    val days: List<CalendarAgendaDay>,
    val initialScrollDayIndex: Int,
    val entryFocusDayIndex: Int,
    val entryFocusEpisodeIndex: Int,
    val horizonEndDate: LocalDate
)

/**
 * Pure chip decision for a scheduled episode (Spec 175 D7).
 *
 * - Normal seasons (`season < YEAR_SEASON_MIN`): S1E1 is [CalendarEpisodeChip.PREMIERE], episode 1
 *   of any later season is [CalendarEpisodeChip.NEW_SEASON], all other episodes are
 *   [CalendarEpisodeChip.NONE].
 * - Year-seasons (`season >= YEAR_SEASON_MIN`, e.g. `2026` on daily/talk shows): never produce
 *   [CalendarEpisodeChip.PREMIERE], and only episode 1 of that year may produce
 *   [CalendarEpisodeChip.NEW_SEASON].
 * - Anime (no season) never gets a chip (Spec 203 D5).
 */
internal fun calendarEpisodeChip(season: Int?, episode: Int): CalendarEpisodeChip {
    if (season == null || season <= 0 || episode != 1) return CalendarEpisodeChip.NONE
    return if (season == 1) CalendarEpisodeChip.PREMIERE else CalendarEpisodeChip.NEW_SEASON
}

/**
 * Builds the Episode Calendar agenda from [followed] series and Simkl calendar [entries] within
 * `[today - 7 days, horizonEndEpochMs]` in [zoneId].
 */
fun buildCalendarAgenda(
    followed: List<FollowedSeries>,
    entries: List<SimklCalendarEntry>,
    watchedEpisodesByContentId: Map<String, Set<Pair<Int, Int>>>,
    nowEpochMs: Long,
    horizonEndEpochMs: Long,
    zoneId: ZoneId
): CalendarAgenda {
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
    val minDate = today.minusDays(AGENDA_LOOKBACK_DAYS)
    val horizonEndDate = Instant.ofEpochMilli(horizonEndEpochMs).atZone(zoneId).toLocalDate()

    if (followed.isEmpty() || entries.isEmpty() || horizonEndDate.isBefore(minDate)) {
        return CalendarAgenda(
            days = emptyList(),
            initialScrollDayIndex = 0,
            entryFocusDayIndex = 0,
            entryFocusEpisodeIndex = 0,
            horizonEndDate = horizonEndDate
        )
    }

    val followedByImdb = HashMap<String, FollowedSeries>(followed.size)
    val followedByTmdb = HashMap<Long, FollowedSeries>(followed.size)
    for (series in followed) {
        series.imdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { imdb ->
            followedByImdb.putIfAbsent(imdb, series)
        }
        series.tmdbId?.takeIf { it > 0L }?.let { tmdb ->
            followedByTmdb.putIfAbsent(tmdb, series)
        }
    }

    val watchedIndex = WatchedEpisodesIndex(watchedEpisodesByContentId)

    val matchedByEpisodeKey = LinkedHashMap<String, ScheduledEpisode>()
    for (entry in entries) {
        val series = matchFollowedSeries(entry, followedByImdb, followedByTmdb) ?: continue
        val resolvedAir = resolveAirDateTime(entry, zoneId) ?: continue
        val airDate = resolvedAir.date
        if (airDate.isBefore(minDate) || airDate.isAfter(horizonEndDate)) continue

        val isAired = if (resolvedAir.hasAirTime && resolvedAir.airInstantEpochMs != null) {
            resolvedAir.airInstantEpochMs <= nowEpochMs
        } else {
            airDate.isBefore(today)
        }
        val isWatched = watchedIndex.isWatched(series, entry)

        val key = if (entry.isAnime) {
            // Several Simkl titles, each counting from 1, can belong to one followed series.
            "${series.contentId}:anime-${entry.simklId}:${entry.episode}"
        } else {
            "${series.contentId}:${entry.season}:${entry.episode}"
        }
        val agendaEpisode = CalendarAgendaEpisode(
            key = key,
            contentId = series.contentId,
            // An anime title names the season its number counts in ("... Season 2").
            seriesName = if (entry.isAnime) entry.showTitle else series.name.ifBlank { entry.showTitle },
            season = entry.season,
            episode = entry.episode,
            episodeTitle = entry.episodeTitle,
            backdropUrl = series.backdrop?.takeIf(String::isNotBlank)
                ?: simklImageUrl("fanart", entry.fanartPath, "_w"),
            posterUrl = series.poster?.takeIf(String::isNotBlank)
                ?: simklPosterUrl(entry.posterPath),
            airInstantEpochMs = resolvedAir.airInstantEpochMs,
            airLocalTime = resolvedAir.localTime,
            hasAirTime = resolvedAir.hasAirTime,
            isAired = isAired,
            isWatched = isWatched,
            chip = calendarEpisodeChip(entry.season, entry.episode),
            titleKeys = artworkTitleKeys(
                "series", series.contentId, series.imdbId, series.tmdbId?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
            )
        )

        val existing = matchedByEpisodeKey[key]
        if (existing == null || (!existing.episode.hasAirTime && agendaEpisode.hasAirTime)) {
            matchedByEpisodeKey[key] = ScheduledEpisode(date = airDate, episode = agendaEpisode)
        }
    }

    if (matchedByEpisodeKey.isEmpty()) {
        return CalendarAgenda(
            days = emptyList(),
            initialScrollDayIndex = 0,
            entryFocusDayIndex = 0,
            entryFocusEpisodeIndex = 0,
            horizonEndDate = horizonEndDate
        )
    }

    val grouped = TreeMap<LocalDate, MutableList<CalendarAgendaEpisode>>()
    for (scheduled in matchedByEpisodeKey.values) {
        grouped.getOrPut(scheduled.date) { ArrayList() }.add(scheduled.episode)
    }

    val days = ArrayList<CalendarAgendaDay>(grouped.size)
    for ((date, dayEpisodes) in grouped) {
        dayEpisodes.sortWith(EPISODE_COMPARATOR)
        days += CalendarAgendaDay(
            date = date,
            isToday = date == today,
            episodes = dayEpisodes,
            overflowCount = dayEpisodes.size.takeIf { it > VISIBLE_CARDS_PER_BAND }
        )
    }

    val todayIndex = days.indexOfFirst { it.isToday }
    val entryFocusDayIndex: Int
    val entryFocusEpisodeIndex: Int

    if (todayIndex >= 0) {
        entryFocusDayIndex = todayIndex
        val nextUnairedIndex = days[todayIndex].episodes.indexOfFirst { !it.isAired }
        entryFocusEpisodeIndex = if (nextUnairedIndex >= 0) nextUnairedIndex else 0
    } else {
        val firstAtOrAfterToday = days.indexOfFirst { !it.date.isBefore(today) }
        entryFocusDayIndex = if (firstAtOrAfterToday >= 0) firstAtOrAfterToday else days.lastIndex
        entryFocusEpisodeIndex = 0
    }

    val initialScrollDayIndex = (entryFocusDayIndex - 1).coerceAtLeast(0)

    return CalendarAgenda(
        days = days,
        initialScrollDayIndex = initialScrollDayIndex,
        entryFocusDayIndex = entryFocusDayIndex,
        entryFocusEpisodeIndex = entryFocusEpisodeIndex,
        horizonEndDate = horizonEndDate
    )
}

private class WatchedEpisodesIndex(
    watchedEpisodesByContentId: Map<String, Set<Pair<Int, Int>>>
) {
    private val byContentId = HashMap<String, MutableSet<Pair<Int, Int>>>(watchedEpisodesByContentId.size)
    private val byImdb = HashMap<String, MutableSet<Pair<Int, Int>>>()
    private val byTmdb = HashMap<Long, MutableSet<Pair<Int, Int>>>()

    init {
        for ((rawKey, episodes) in watchedEpisodesByContentId) {
            if (episodes.isEmpty()) continue
            val contentIdKey = normalizeContentIdKey(rawKey)
            if (contentIdKey.isEmpty()) continue

            byContentId.getOrPut(contentIdKey) { HashSet() }.addAll(episodes)

            val parsed = parseTrackingExternalIds(rawKey)
            normalizeImdbId(parsed.imdb)?.let { imdb ->
                byImdb.getOrPut(imdb) { HashSet() }.addAll(episodes)
            }
            parsed.tmdb?.takeIf { it > 0L }?.let { tmdb ->
                byTmdb.getOrPut(tmdb) { HashSet() }.addAll(episodes)
            }
        }
    }

    fun isWatched(series: FollowedSeries, entry: SimklCalendarEntry): Boolean {
        val coord = (entry.season ?: return false) to entry.episode
        val contentIdKey = normalizeContentIdKey(series.contentId)
        if (byContentId[contentIdKey]?.contains(coord) == true) return true

        val imdbId = normalizeImdbId(series.imdbId) ?: normalizeImdbId(entry.imdbId)
        if (imdbId != null && byImdb[imdbId]?.contains(coord) == true) return true

        val tmdbId = series.tmdbId?.takeIf { it > 0L } ?: entry.tmdbId?.takeIf { it > 0L }
        if (tmdbId != null && byTmdb[tmdbId]?.contains(coord) == true) return true

        return false
    }
}

private data class ScheduledEpisode(
    val date: LocalDate,
    val episode: CalendarAgendaEpisode
)

private data class ResolvedAirDateTime(
    val date: LocalDate,
    val localTime: LocalTime?,
    val airInstantEpochMs: Long?,
    val hasAirTime: Boolean
)

private fun matchFollowedSeries(
    entry: SimklCalendarEntry,
    byImdb: Map<String, FollowedSeries>,
    byTmdb: Map<Long, FollowedSeries>
): FollowedSeries? {
    entry.imdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { imdb ->
        byImdb[imdb]?.let { return it }
    }
    entry.tmdbId?.takeIf { it > 0L }?.let { tmdb ->
        byTmdb[tmdb]?.let { return it }
    }
    return null
}

private fun resolveAirDateTime(
    entry: SimklCalendarEntry,
    zoneId: ZoneId
): ResolvedAirDateTime? {
    if (entry.hasAirTime && entry.airInstantEpochMs != null) {
        val zoned = Instant.ofEpochMilli(entry.airInstantEpochMs).atZone(zoneId)
        return ResolvedAirDateTime(
            date = zoned.toLocalDate(),
            localTime = zoned.toLocalTime(),
            airInstantEpochMs = entry.airInstantEpochMs,
            hasAirTime = true
        )
    }
    val date = try {
        LocalDate.parse(entry.airDateIso.trim())
    } catch (_: DateTimeParseException) {
        return null
    }
    return ResolvedAirDateTime(
        date = date,
        localTime = null,
        airInstantEpochMs = null,
        hasAirTime = false
    )
}

private val EPISODE_COMPARATOR: Comparator<CalendarAgendaEpisode> =
    compareBy<CalendarAgendaEpisode>(
        { !it.hasAirTime },
        { it.airInstantEpochMs ?: Long.MAX_VALUE },
        { it.seriesName.lowercase(Locale.ROOT) },
        { it.seriesName },
        { it.season },
        { it.episode }
    )
