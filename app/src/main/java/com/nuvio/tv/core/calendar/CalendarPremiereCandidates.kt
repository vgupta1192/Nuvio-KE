package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale

internal const val PREMIERE_WINDOW_PAST_DAYS: Long = 7L
internal const val PREMIERE_WINDOW_FUTURE_DAYS: Long = 60L

private const val MILLIS_PER_DAY: Long = 24L * 60L * 60L * 1000L

/**
 * A library series with no watch progress whose S1E1 falls within the Continue Watching premiere
 * window (`[-7d, +60d]`, Spec 175 C1 / D8).
 */
data class CalendarPremiereCandidate(
    val series: FollowedSeries,
    val entry: SimklCalendarEntry,
    val hasAired: Boolean
)

/**
 * Finds library-only series with no watch progress at all whose S1E1 airs within
 * `[now - 7 days, now + 60 days]`, deduplicated to one earliest card per series and sorted
 * ascending by air date/time (Spec 175 C1 / D8).
 */
fun findCalendarPremiereCandidates(
    followed: List<FollowedSeries>,
    entries: List<SimklCalendarEntry>,
    progressContentIds: Set<String>,
    watchedContentIds: Set<String>,
    nowEpochMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault()
): List<CalendarPremiereCandidate> {
    if (followed.isEmpty() || entries.isEmpty()) return emptyList()

    val blockedIds = BlockedSeriesIndex(progressContentIds, watchedContentIds)

    val eligibleByImdb = HashMap<String, FollowedSeries>()
    val eligibleByTmdb = HashMap<Long, FollowedSeries>()
    for (series in followed) {
        if (!series.fromLibrary) continue
        if (blockedIds.isBlocked(series)) continue

        normalizeImdbId(series.imdbId)?.let { imdb ->
            eligibleByImdb.putIfAbsent(imdb, series)
        }
        series.tmdbId?.takeIf { it > 0L }?.let { tmdb ->
            eligibleByTmdb.putIfAbsent(tmdb, series)
        }
    }
    if (eligibleByImdb.isEmpty() && eligibleByTmdb.isEmpty()) return emptyList()

    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
    val minDate = today.minusDays(PREMIERE_WINDOW_PAST_DAYS)
    val maxDate = today.plusDays(PREMIERE_WINDOW_FUTURE_DAYS)
    val minEpochMs = nowEpochMs - PREMIERE_WINDOW_PAST_DAYS * MILLIS_PER_DAY
    val maxEpochMs = nowEpochMs + PREMIERE_WINDOW_FUTURE_DAYS * MILLIS_PER_DAY

    val bestByContentId = HashMap<String, ResolvedPremiereCandidate>()
    for (entry in entries) {
        if (entry.season != 1 || entry.episode != 1) continue
        if (blockedIds.isBlocked(entry)) continue

        val series = matchEligibleSeries(entry, eligibleByImdb, eligibleByTmdb) ?: continue
        val resolved = resolvePremiereAir(
            entry = entry,
            nowEpochMs = nowEpochMs,
            minEpochMs = minEpochMs,
            maxEpochMs = maxEpochMs,
            today = today,
            minDate = minDate,
            maxDate = maxDate,
            zoneId = zoneId
        ) ?: continue

        val candidate = ResolvedPremiereCandidate(
            candidate = CalendarPremiereCandidate(
                series = series,
                entry = entry,
                hasAired = resolved.hasAired
            ),
            sortEpochMs = resolved.sortEpochMs,
            hasAirTime = resolved.hasAirTime
        )

        val key = normalizeContentIdKey(series.contentId)
        val existing = bestByContentId[key]
        if (existing == null || isEarlierOrMorePrecise(candidate, existing)) {
            bestByContentId[key] = candidate
        }
    }

    if (bestByContentId.isEmpty()) return emptyList()

    return bestByContentId.values
        .sortedWith(PREMIERE_CANDIDATE_COMPARATOR)
        .map { it.candidate }
}

private data class ResolvedPremiereAir(
    val sortEpochMs: Long,
    val hasAired: Boolean,
    val hasAirTime: Boolean
)

private data class ResolvedPremiereCandidate(
    val candidate: CalendarPremiereCandidate,
    val sortEpochMs: Long,
    val hasAirTime: Boolean
)

private fun resolvePremiereAir(
    entry: SimklCalendarEntry,
    nowEpochMs: Long,
    minEpochMs: Long,
    maxEpochMs: Long,
    today: LocalDate,
    minDate: LocalDate,
    maxDate: LocalDate,
    zoneId: ZoneId
): ResolvedPremiereAir? {
    if (entry.hasAirTime && entry.airInstantEpochMs != null) {
        val airMs = entry.airInstantEpochMs
        if (airMs < minEpochMs || airMs > maxEpochMs) return null
        return ResolvedPremiereAir(
            sortEpochMs = airMs,
            hasAired = airMs <= nowEpochMs,
            hasAirTime = true
        )
    }

    val date = try {
        LocalDate.parse(entry.airDateIso.trim())
    } catch (_: DateTimeParseException) {
        return null
    }
    if (date.isBefore(minDate) || date.isAfter(maxDate)) return null
    return ResolvedPremiereAir(
        sortEpochMs = date.atStartOfDay(zoneId).toInstant().toEpochMilli(),
        hasAired = date.isBefore(today),
        hasAirTime = false
    )
}

private fun isEarlierOrMorePrecise(
    incoming: ResolvedPremiereCandidate,
    existing: ResolvedPremiereCandidate
): Boolean {
    if (incoming.sortEpochMs != existing.sortEpochMs) {
        return incoming.sortEpochMs < existing.sortEpochMs
    }
    return incoming.hasAirTime && !existing.hasAirTime
}

private fun matchEligibleSeries(
    entry: SimklCalendarEntry,
    byImdb: Map<String, FollowedSeries>,
    byTmdb: Map<Long, FollowedSeries>
): FollowedSeries? {
    normalizeImdbId(entry.imdbId)?.let { imdb ->
        byImdb[imdb]?.let { return it }
    }
    entry.tmdbId?.takeIf { it > 0L }?.let { tmdb ->
        byTmdb[tmdb]?.let { return it }
    }
    return null
}

private class BlockedSeriesIndex(
    progressContentIds: Set<String>,
    watchedContentIds: Set<String>
) {
    private val contentIds = HashSet<String>(progressContentIds.size + watchedContentIds.size)
    private val imdbIds = HashSet<String>()
    private val tmdbIds = HashSet<Long>()

    init {
        addAll(progressContentIds)
        addAll(watchedContentIds)
    }

    private fun addAll(rawIds: Set<String>) {
        for (raw in rawIds) {
            val normalized = normalizeContentIdKey(raw)
            if (normalized.isEmpty()) continue
            contentIds.add(normalized)
            val parsed = parseTrackingExternalIds(raw)
            normalizeImdbId(parsed.imdb)?.let(imdbIds::add)
            parsed.tmdb?.takeIf { it > 0L }?.let(tmdbIds::add)
        }
    }

    fun isBlocked(series: FollowedSeries): Boolean {
        if (normalizeContentIdKey(series.contentId) in contentIds) return true
        normalizeImdbId(series.imdbId)?.let { if (it in imdbIds) return true }
        series.tmdbId?.takeIf { it > 0L }?.let { if (it in tmdbIds) return true }
        return false
    }

    fun isBlocked(entry: SimklCalendarEntry): Boolean {
        normalizeImdbId(entry.imdbId)?.let { if (it in imdbIds) return true }
        entry.tmdbId?.takeIf { it > 0L }?.let { if (it in tmdbIds) return true }
        return false
    }
}

private val PREMIERE_CANDIDATE_COMPARATOR: Comparator<ResolvedPremiereCandidate> =
    compareBy<ResolvedPremiereCandidate>(
        { it.sortEpochMs },
        { !it.hasAirTime },
        { it.candidate.series.name.lowercase(Locale.ROOT) },
        { it.candidate.series.contentId }
    )
