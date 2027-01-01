package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import java.util.Locale

/**
 * Arshad decided 2026-12-05: a series being watched is one the household cares about, and it is
 * the only way a library-less Continue watching series gets rows.
 */
internal const val INCLUDE_WATCH_HISTORY_ONLY_DEFAULT = true

/**
 * Arshad decided 2026-12-05: KE has no Plan-to-Watch screen, so rows for series nobody opened are
 * noise.
 */
internal const val INCLUDE_PLAN_TO_WATCH_DEFAULT = false

internal const val MAX_FOLLOWED_SERIES = 150

/**
 * A followed series eligible to match against the Simkl TV calendar feed.
 */
data class FollowedSeries(
    val contentId: String,
    val name: String,
    val poster: String?,
    val backdrop: String?,
    val imdbId: String?,
    val tmdbId: Long?,
    val fromLibrary: Boolean,
    val trackerList: TrackingListStatus?,
    /** The library entry's genres, for the content filter; empty for a history-only series. */
    val genres: List<String> = emptyList()
)

/**
 * Builds the ordered, deduplicated list of series followed by the active profile for the Episode
 * Calendar (Spec 175 C1).
 *
 * Rules:
 * - Series only (`type` / `contentType` is `"series"`, `"tv"` or `"anime"`, case-insensitive).
 * - Excludes `DROPPED` and `ON_HOLD` tracker lists unconditionally, and `PLAN_TO_WATCH` when
 *   [includePlanToWatch] is `false`. Excluded library series are never re-added from watch history.
 * - Library series are ordered by tracker status (`WATCHING`, `WAITING`, `COMPLETED`, then
 *   `PLAN_TO_WATCH` when enabled, then untagged) and `listedAt` descending; when no tracker list
 *   is attached, this reduces to `listedAt` descending (preserving input order on ties).
 * - Watch-history-only series (from [watchProgress] and [watchedItems]) follow in most-recent
 *   activity descending order when [includeWatchHistoryOnly] is `true`.
 * - Deduplicates by content ID and shared IMDb/TMDB IDs, keeping library metadata when a series
 *   appears in both library and watch history.
 * - Caps the final list at [maxCount].
 */
fun buildCalendarFollowSet(
    libraryEntries: List<LibraryEntry>,
    watchProgress: List<WatchProgress>,
    watchedItems: List<WatchedItem>,
    includeWatchHistoryOnly: Boolean = INCLUDE_WATCH_HISTORY_ONLY_DEFAULT,
    includePlanToWatch: Boolean = INCLUDE_PLAN_TO_WATCH_DEFAULT,
    maxCount: Int = MAX_FOLLOWED_SERIES
): List<FollowedSeries> {
    if (maxCount <= 0) return emptyList()

    val dsu = IdDisjointSet()
    val excludedPrimaryKeys = ArrayList<String>()

    val eligibleLibrary = ArrayList<LibraryCandidate>(libraryEntries.size)
    for (entry in libraryEntries) {
        if (!isCalendarSeriesType(entry.type)) continue
        val contentId = entry.id.trim()
        if (contentId.isEmpty()) continue

        val contentIdKey = normalizeContentIdKey(contentId)
        val ids = parseTrackingExternalIds(contentId)
        val imdbId = normalizeImdbId(ids.imdb)
        val tmdbId = ids.tmdb?.takeIf { it > 0L }

        val primaryKey = dsu.unionCandidate(contentIdKey, imdbId, tmdbId)

        if (isExcludedTrackerStatus(entry.trackerList, includePlanToWatch)) {
            excludedPrimaryKeys += primaryKey
            continue
        }

        eligibleLibrary += LibraryCandidate(
            entry = entry,
            contentId = contentId,
            primaryKey = primaryKey,
            imdbId = imdbId,
            tmdbId = tmdbId
        )
    }

    // LinkedHashMap keeps insertion order so ties on activityAt break deterministically by input order.
    val collapsedHistory = LinkedHashMap<String, CollapsedHistoryRecord>()

    fun recordHistory(
        contentId: String,
        name: String,
        poster: String?,
        backdrop: String?,
        imdbId: String?,
        tmdbId: Long?,
        activityAt: Long
    ) {
        val contentIdKey = normalizeContentIdKey(contentId)
        val existing = collapsedHistory[contentIdKey]
        if (existing == null) {
            collapsedHistory[contentIdKey] = CollapsedHistoryRecord(
                contentId = contentId,
                contentIdKey = contentIdKey,
                name = name,
                poster = poster,
                backdrop = backdrop,
                imdbId = imdbId,
                tmdbId = tmdbId,
                activityAt = activityAt
            )
            return
        }
        collapsedHistory[contentIdKey] = if (activityAt > existing.activityAt) {
            CollapsedHistoryRecord(
                contentId = contentId,
                contentIdKey = contentIdKey,
                name = name.ifBlank { existing.name },
                poster = poster ?: existing.poster,
                backdrop = backdrop ?: existing.backdrop,
                imdbId = imdbId ?: existing.imdbId,
                tmdbId = tmdbId ?: existing.tmdbId,
                activityAt = activityAt
            )
        } else {
            existing.copy(
                name = existing.name.ifBlank { name },
                poster = existing.poster ?: poster,
                backdrop = existing.backdrop ?: backdrop,
                imdbId = existing.imdbId ?: imdbId,
                tmdbId = existing.tmdbId ?: tmdbId
            )
        }
    }

    for (progress in watchProgress) {
        if (!isCalendarSeriesType(progress.contentType)) continue
        val contentId = progress.contentId.trim()
        if (contentId.isEmpty()) continue
        val ids = parseTrackingExternalIds(contentId)
            .mergeMissing(parseTrackingExternalIds(progress.videoId))
        recordHistory(
            contentId = contentId,
            name = progress.name.trim(),
            poster = progress.poster.nonBlankOrNull(),
            backdrop = progress.backdrop.nonBlankOrNull(),
            imdbId = normalizeImdbId(ids.imdb),
            tmdbId = ids.tmdb?.takeIf { it > 0L },
            activityAt = progress.lastWatched
        )
    }
    for (watched in watchedItems) {
        if (!isCalendarSeriesType(watched.contentType)) continue
        val contentId = watched.contentId.trim()
        if (contentId.isEmpty()) continue
        val ids = parseTrackingExternalIds(contentId)
        recordHistory(
            contentId = contentId,
            name = watched.title.trim(),
            poster = watched.poster.nonBlankOrNull(),
            backdrop = watched.backdrop.nonBlankOrNull(),
            imdbId = normalizeImdbId(ids.imdb),
            tmdbId = ids.tmdb?.takeIf { it > 0L },
            activityAt = watched.watchedAt
        )
    }

    val historyRecords = ArrayList<HistoryCandidate>(collapsedHistory.size)
    for (record in collapsedHistory.values) {
        val primaryKey = dsu.unionCandidate(record.contentIdKey, record.imdbId, record.tmdbId)
        historyRecords += HistoryCandidate(
            contentId = record.contentId,
            primaryKey = primaryKey,
            name = record.name,
            poster = record.poster,
            backdrop = record.backdrop,
            imdbId = record.imdbId,
            tmdbId = record.tmdbId,
            activityAt = record.activityAt
        )
    }

    val excludedRoots = HashSet<String>(excludedPrimaryKeys.size)
    for (primaryKey in excludedPrimaryKeys) {
        excludedRoots.add(dsu.find(primaryKey))
    }

    val sortedLibrary = eligibleLibrary.sortedWith(LIBRARY_CANDIDATE_COMPARATOR)
    val accepted = ArrayList<FollowedSeries>(minOf(sortedLibrary.size, maxCount))
    val indexByRoot = HashMap<String, Int>()

    for (candidate in sortedLibrary) {
        val root = dsu.find(candidate.primaryKey)
        val existingIndex = indexByRoot[root]
        if (existingIndex != null) {
            val existing = accepted[existingIndex]
            accepted[existingIndex] = existing.copy(
                poster = existing.poster ?: candidate.entry.poster.nonBlankOrNull(),
                backdrop = existing.backdrop ?: candidate.entry.background.nonBlankOrNull(),
                imdbId = existing.imdbId ?: candidate.imdbId,
                tmdbId = existing.tmdbId ?: candidate.tmdbId
            )
            continue
        }

        indexByRoot[root] = accepted.size
        accepted += FollowedSeries(
            contentId = candidate.contentId,
            name = candidate.entry.name.trim(),
            poster = candidate.entry.poster.nonBlankOrNull(),
            backdrop = candidate.entry.background.nonBlankOrNull(),
            imdbId = candidate.imdbId,
            tmdbId = candidate.tmdbId,
            fromLibrary = true,
            trackerList = candidate.entry.trackerList,
            genres = candidate.entry.genres
        )
    }

    val sortedHistory = historyRecords.sortedByDescending { it.activityAt }

    for (candidate in sortedHistory) {
        val root = dsu.find(candidate.primaryKey)
        val existingIndex = indexByRoot[root]
        if (existingIndex != null) {
            val existing = accepted[existingIndex]
            accepted[existingIndex] = if (existing.fromLibrary) {
                // Keep library metadata intact; only fill missing external IDs for Simkl matching.
                existing.copy(
                    imdbId = existing.imdbId ?: candidate.imdbId,
                    tmdbId = existing.tmdbId ?: candidate.tmdbId
                )
            } else {
                existing.copy(
                    name = existing.name.ifBlank { candidate.name },
                    poster = existing.poster ?: candidate.poster,
                    backdrop = existing.backdrop ?: candidate.backdrop,
                    imdbId = existing.imdbId ?: candidate.imdbId,
                    tmdbId = existing.tmdbId ?: candidate.tmdbId
                )
            }
            continue
        }

        if (root in excludedRoots) continue
        if (!includeWatchHistoryOnly) continue

        indexByRoot[root] = accepted.size
        accepted += FollowedSeries(
            contentId = candidate.contentId,
            name = candidate.name,
            poster = candidate.poster,
            backdrop = candidate.backdrop,
            imdbId = candidate.imdbId,
            tmdbId = candidate.tmdbId,
            fromLibrary = false,
            trackerList = null
        )
    }

    return if (accepted.size <= maxCount) accepted else accepted.subList(0, maxCount).toList()
}

private class IdDisjointSet {
    private val parent = HashMap<String, String>()

    fun find(key: String): String {
        var root = parent[key] ?: run {
            parent[key] = key
            return key
        }
        while (true) {
            val next = parent[root] ?: break
            if (next == root) break
            root = next
        }
        var curr = key
        while (curr != root) {
            val next = parent[curr] ?: break
            parent[curr] = root
            curr = next
        }
        return root
    }

    fun union(a: String, b: String) {
        val rootA = find(a)
        val rootB = find(b)
        if (rootA != rootB) {
            parent[rootB] = rootA
        }
    }

    fun unionCandidate(contentIdKey: String, imdbId: String?, tmdbId: Long?): String {
        val primary = "c:$contentIdKey"
        find(primary)
        if (imdbId != null) union(primary, "i:$imdbId")
        if (tmdbId != null) union(primary, "t:$tmdbId")
        return primary
    }
}

private data class LibraryCandidate(
    val entry: LibraryEntry,
    val contentId: String,
    val primaryKey: String,
    val imdbId: String?,
    val tmdbId: Long?
)

private data class CollapsedHistoryRecord(
    val contentId: String,
    val contentIdKey: String,
    val name: String,
    val poster: String?,
    val backdrop: String?,
    val imdbId: String?,
    val tmdbId: Long?,
    val activityAt: Long
)

private data class HistoryCandidate(
    val contentId: String,
    val primaryKey: String,
    val name: String,
    val poster: String?,
    val backdrop: String?,
    val imdbId: String?,
    val tmdbId: Long?,
    val activityAt: Long
)

private val LIBRARY_CANDIDATE_COMPARATOR: Comparator<LibraryCandidate> =
    compareBy<LibraryCandidate> { trackerStatusOrder(it.entry.trackerList) }
        .thenByDescending { it.entry.listedAt }

private fun trackerStatusOrder(status: TrackingListStatus?): Int = when (status) {
    TrackingListStatus.WATCHING -> 0
    TrackingListStatus.WAITING -> 1
    TrackingListStatus.COMPLETED -> 2
    TrackingListStatus.PLAN_TO_WATCH -> 3
    null -> 4
    TrackingListStatus.ON_HOLD -> 5
    TrackingListStatus.DROPPED -> 6
}

private fun isExcludedTrackerStatus(
    status: TrackingListStatus?,
    includePlanToWatch: Boolean
): Boolean = when (status) {
    TrackingListStatus.DROPPED,
    TrackingListStatus.ON_HOLD -> true
    TrackingListStatus.PLAN_TO_WATCH -> !includePlanToWatch
    TrackingListStatus.WATCHING,
    TrackingListStatus.WAITING,
    TrackingListStatus.COMPLETED,
    null -> false
}

private fun isCalendarSeriesType(type: String?): Boolean {
    val normalized = type?.trim() ?: return false
    return normalized.equals("series", ignoreCase = true) ||
        normalized.equals("tv", ignoreCase = true) ||
        normalized.equals("anime", ignoreCase = true)
}

internal fun normalizeContentIdKey(contentId: String): String =
    contentId.trim().lowercase(Locale.ROOT)

internal fun normalizeImdbId(raw: String?): String? {
    val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
    if (normalized.length <= 2 || !normalized.startsWith("tt")) return null
    for (i in 2 until normalized.length) {
        if (!normalized[i].isDigit()) return null
    }
    return normalized
}

private fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
