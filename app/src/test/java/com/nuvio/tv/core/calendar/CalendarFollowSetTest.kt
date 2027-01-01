package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarFollowSetTest {

    @Test
    fun `default constants match decided Spec 175 C1 arms`() {
        assertTrue(INCLUDE_WATCH_HISTORY_ONLY_DEFAULT)
        assertFalse(INCLUDE_PLAN_TO_WATCH_DEFAULT)
        assertEquals(150, MAX_FOLLOWED_SERIES)
    }

    @Test
    fun `includeWatchHistoryOnly switch toggles watch-history-only series`() {
        val library = listOf(
            librarySeries(id = "tt1000001", name = "Library Show", listedAt = 100L)
        )
        val progress = listOf(
            watchProgress(contentId = "tt2000002", name = "Progress Show", lastWatched = 500L)
        )
        val watched = listOf(
            watchedItem(contentId = "tmdb:3003", title = "Watched Show", watchedAt = 800L)
        )

        val included = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = progress,
            watchedItems = watched,
            includeWatchHistoryOnly = true
        )
        assertEquals(listOf("tt1000001", "tmdb:3003", "tt2000002"), included.map { it.contentId })
        assertTrue(included[0].fromLibrary)
        assertFalse(included[1].fromLibrary)
        assertFalse(included[2].fromLibrary)
        assertEquals(3003L, included[1].tmdbId)
        assertEquals("tt2000002", included[2].imdbId)

        val excluded = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = progress,
            watchedItems = watched,
            includeWatchHistoryOnly = false
        )
        assertEquals(listOf("tt1000001"), excluded.map { it.contentId })
    }

    @Test
    fun `includePlanToWatch switch toggles tracker Plan-to-Watch series`() {
        val library = listOf(
            librarySeries(
                id = "tt1000001",
                name = "Watching Show",
                listedAt = 100L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "tt1000002",
                name = "Planned Show",
                listedAt = 500L,
                trackerList = TrackingListStatus.PLAN_TO_WATCH
            )
        )

        val defaultExcluded = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            includePlanToWatch = false
        )
        assertEquals(listOf("tt1000001"), defaultExcluded.map { it.contentId })

        val included = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            includePlanToWatch = true
        )
        assertEquals(listOf("tt1000001", "tt1000002"), included.map { it.contentId })
        assertEquals(TrackingListStatus.PLAN_TO_WATCH, included[1].trackerList)
    }

    @Test
    fun `excludes Plan-to-Watch by default when includePlanToWatch is omitted`() {
        val library = listOf(
            librarySeries(
                id = "tt1000001",
                name = "Watching Show",
                listedAt = 100L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "tt1000002",
                name = "Planned Show",
                listedAt = 500L,
                trackerList = TrackingListStatus.PLAN_TO_WATCH
            )
        )

        val result = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = emptyList(),
            watchedItems = emptyList()
        )
        assertEquals(listOf("tt1000001"), result.map { it.contentId })
    }

    @Test
    fun `excludes movies and accepts series, tv or anime case-insensitively`() {
        val library = listOf(
            librarySeries(id = "tt1000001", type = "SERIES", name = "Upper Series", listedAt = 300L),
            librarySeries(id = "tt1000002", type = "Tv", name = "Mixed TV", listedAt = 200L),
            librarySeries(id = "tt1000005", type = "anime", name = "Anime", listedAt = 150L),
            librarySeries(id = "tt9000001", type = "movie", name = "A Movie", listedAt = 999L)
        )
        val progress = listOf(
            watchProgress(contentId = "tt9000002", contentType = "movie", name = "Watched Movie", lastWatched = 999L),
            watchProgress(contentId = "tt1000003", contentType = "tv", name = "Progress TV", lastWatched = 100L)
        )
        val watched = listOf(
            watchedItem(contentId = "tt9000003", contentType = "MOVIE", title = "Marked Movie", watchedAt = 999L),
            watchedItem(contentId = "tt1000004", contentType = "series", title = "Marked Series", watchedAt = 50L)
        )

        val result = buildCalendarFollowSet(library, progress, watched)
        assertEquals(
            listOf("tt1000001", "tt1000002", "tt1000005", "tt1000003", "tt1000004"),
            result.map { it.contentId }
        )
    }

    @Test
    fun `always excludes dropped and on-hold series even when watch history exists`() {
        val library = listOf(
            librarySeries(
                id = "tt1000001",
                name = "Watching",
                listedAt = 100L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "tt2000002",
                name = "Dropped",
                listedAt = 900L,
                trackerList = TrackingListStatus.DROPPED
            ),
            librarySeries(
                id = "tmdb:3003",
                name = "On Hold",
                listedAt = 800L,
                trackerList = TrackingListStatus.ON_HOLD
            ),
            librarySeries(
                id = "tt4000004",
                name = "Plan To Watch",
                listedAt = 700L,
                trackerList = TrackingListStatus.PLAN_TO_WATCH
            )
        )
        val progress = listOf(
            watchProgress(contentId = "tt2000002", name = "Dropped", lastWatched = 999L),
            watchProgress(contentId = "tmdb:3003", name = "On Hold", lastWatched = 998L),
            watchProgress(contentId = "tt4000004", name = "Plan To Watch", lastWatched = 997L)
        )
        val watched = listOf(
            watchedItem(contentId = "tt2000002", title = "Dropped", watchedAt = 996L)
        )

        val result = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = progress,
            watchedItems = watched,
            includeWatchHistoryOnly = true,
            includePlanToWatch = false
        )
        assertEquals(listOf("tt1000001"), result.map { it.contentId })
    }

    @Test
    fun `orders by tracker status then listedAt descending when tracker list is present`() {
        val library = listOf(
            librarySeries(id = "tt0000001", name = "PTW New", listedAt = 900L, trackerList = TrackingListStatus.PLAN_TO_WATCH),
            librarySeries(id = "tt0000002", name = "Completed Old", listedAt = 100L, trackerList = TrackingListStatus.COMPLETED),
            librarySeries(id = "tt0000003", name = "Completed New", listedAt = 500L, trackerList = TrackingListStatus.COMPLETED),
            librarySeries(id = "tt0000004", name = "Waiting", listedAt = 200L, trackerList = TrackingListStatus.WAITING),
            librarySeries(id = "tt0000005", name = "Watching Old", listedAt = 150L, trackerList = TrackingListStatus.WATCHING),
            librarySeries(id = "tt0000006", name = "Watching New", listedAt = 400L, trackerList = TrackingListStatus.WATCHING)
        )

        val result = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            includePlanToWatch = true
        )

        assertEquals(
            listOf("tt0000006", "tt0000005", "tt0000004", "tt0000003", "tt0000002", "tt0000001"),
            result.map { it.contentId }
        )
    }

    @Test
    fun `orders by listedAt descending when no tracker list is present`() {
        val library = listOf(
            librarySeries(id = "tt0000001", name = "Oldest", listedAt = 100L, trackerList = null),
            librarySeries(id = "tt0000002", name = "Newest", listedAt = 500L, trackerList = null),
            librarySeries(id = "tt0000003", name = "Middle", listedAt = 300L, trackerList = null)
        )

        val result = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = emptyList(),
            watchedItems = emptyList()
        )

        assertEquals(
            listOf("tt0000002", "tt0000003", "tt0000001"),
            result.map { it.contentId }
        )
    }

    @Test
    fun `deduplicates across library, watch progress, and watched items while keeping library metadata`() {
        val library = listOf(
            librarySeries(
                id = "tmdb:1399",
                name = "Game of Thrones (Library)",
                poster = "https://lib/poster.jpg",
                background = "https://lib/backdrop.jpg",
                listedAt = 200L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "TT0903747",
                name = "Breaking Bad",
                poster = "https://lib/bb.jpg",
                background = null,
                listedAt = 100L
            )
        )
        val progress = listOf(
            watchProgress(
                contentId = "tmdb:1399",
                videoId = "tt0944947:1:2",
                name = "GoT Progress",
                poster = "https://prog/poster.jpg",
                backdrop = "https://prog/backdrop.jpg",
                lastWatched = 900L
            ),
            watchProgress(
                contentId = "tt0903747",
                videoId = "tt0903747:2:1",
                name = "BB Progress",
                lastWatched = 800L
            ),
            watchProgress(
                contentId = "tt5555555",
                videoId = "tt5555555:1:1",
                name = "History Show",
                poster = null,
                lastWatched = 500L
            ),
            watchProgress(
                contentId = "tt5555555",
                videoId = "tt5555555:1:2",
                name = "History Show",
                poster = "https://hist/poster.jpg",
                lastWatched = 400L
            )
        )
        val watched = listOf(
            watchedItem(
                contentId = "tt0944947",
                title = "GoT Watched",
                watchedAt = 950L
            ),
            watchedItem(
                contentId = "tt5555555",
                title = "History Show",
                watchedAt = 300L
            )
        )

        val result = buildCalendarFollowSet(library, progress, watched)

        assertEquals(listOf("tmdb:1399", "TT0903747", "tt5555555"), result.map { it.contentId })

        val got = result[0]
        assertEquals("Game of Thrones (Library)", got.name)
        assertEquals("https://lib/poster.jpg", got.poster)
        assertEquals("https://lib/backdrop.jpg", got.backdrop)
        assertEquals(1399L, got.tmdbId)
        assertEquals("tt0944947", got.imdbId)
        assertTrue(got.fromLibrary)

        val bb = result[1]
        assertEquals("tt0903747", bb.imdbId)
        assertNull(bb.tmdbId)
        assertTrue(bb.fromLibrary)

        val historyOnly = result[2]
        assertEquals("History Show", historyOnly.name)
        assertEquals("https://hist/poster.jpg", historyOnly.poster)
        assertFalse(historyOnly.fromLibrary)
    }

    @Test
    fun `dedupe produces identical rows when history timestamps are reversed`() {
        val library = listOf(
            librarySeries(
                id = "tmdb:1399",
                name = "Game of Thrones (Library)",
                poster = "https://lib/poster.jpg",
                background = "https://lib/backdrop.jpg",
                listedAt = 200L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "TT0903747",
                name = "Breaking Bad",
                poster = "https://lib/bb.jpg",
                listedAt = 100L
            )
        )

        val forward = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = listOf(
                watchProgress(
                    contentId = "tmdb:1399",
                    videoId = "tt0944947:1:2",
                    name = "GoT Progress",
                    lastWatched = 900L
                ),
                watchProgress(
                    contentId = "tt5555555",
                    videoId = "tt5555555:1:1",
                    name = "History Show",
                    poster = "https://hist/poster.jpg",
                    lastWatched = 500L
                )
            ),
            watchedItems = listOf(
                watchedItem(
                    contentId = "tt0944947",
                    title = "GoT Watched",
                    watchedAt = 950L
                ),
                watchedItem(
                    contentId = "tt5555555",
                    title = "History Show",
                    poster = "https://hist/poster.jpg",
                    watchedAt = 300L
                )
            )
        )

        val reversed = buildCalendarFollowSet(
            libraryEntries = library,
            watchProgress = listOf(
                watchProgress(
                    contentId = "tt5555555",
                    videoId = "tt5555555:1:1",
                    name = "History Show",
                    poster = "https://hist/poster.jpg",
                    lastWatched = 300L
                ),
                watchProgress(
                    contentId = "tmdb:1399",
                    videoId = "tt0944947:1:2",
                    name = "GoT Progress",
                    lastWatched = 950L
                )
            ),
            watchedItems = listOf(
                watchedItem(
                    contentId = "tt5555555",
                    title = "History Show",
                    poster = "https://hist/poster.jpg",
                    watchedAt = 500L
                ),
                watchedItem(
                    contentId = "tt0944947",
                    title = "GoT Watched",
                    watchedAt = 900L
                )
            )
        )

        assertEquals(forward, reversed)
        assertEquals(listOf("tmdb:1399", "TT0903747", "tt5555555"), reversed.map { it.contentId })
    }

    @Test
    fun `deduplicates transitively across tmdb and imdb ids into a single library row`() {
        val library = listOf(
            librarySeries(
                id = "tmdb:1399",
                name = "Game of Thrones",
                poster = "https://lib/got.jpg",
                listedAt = 200L,
                trackerList = TrackingListStatus.WATCHING
            )
        )
        // Bridges tmdb:1399 (shared with library) and tt0944947 (shared with the watched item).
        val progress = listOf(
            watchProgress(
                contentId = "tmdb:1399",
                videoId = "tt0944947:1:1",
                name = "GoT Bridge",
                lastWatched = 100L
            )
        )
        // Shares only imdb id with the bridge record, and has a newer timestamp so it sorts first.
        val watched = listOf(
            watchedItem(
                contentId = "tt0944947",
                title = "GoT IMDb Only",
                watchedAt = 900L
            )
        )

        val result = buildCalendarFollowSet(library, progress, watched)

        assertEquals(1, result.size)
        val row = result.single()
        assertEquals("tmdb:1399", row.contentId)
        assertEquals("Game of Thrones", row.name)
        assertEquals("https://lib/got.jpg", row.poster)
        assertEquals(1399L, row.tmdbId)
        assertEquals("tt0944947", row.imdbId)
        assertTrue(row.fromLibrary)
        assertEquals(TrackingListStatus.WATCHING, row.trackerList)
    }

    @Test
    fun `collapses many episode rows for one show to a single row with newest activity winning`() {
        val manyWatched = (1..250).map { ep ->
            watchedItem(
                contentId = "tt7777777",
                title = if (ep == 250) "Long Running Show" else "",
                watchedAt = ep.toLong() * 10L,
                poster = if (ep == 120) "https://art/poster.jpg" else null,
                backdrop = if (ep == 50) "https://art/backdrop.jpg" else null
            )
        }
        val manyProgress = (1..50).map { ep ->
            watchProgress(
                contentId = "tt7777777",
                name = "Long Running Show",
                videoId = "tt7777777:10:$ep",
                lastWatched = if (ep == 42) 9_999L else ep.toLong() * 5L
            )
        }
        val otherShow = watchedItem(
            contentId = "tt8888888",
            title = "Intermediate Show",
            watchedAt = 5_000L
        )

        val result = buildCalendarFollowSet(
            libraryEntries = emptyList(),
            watchProgress = manyProgress,
            watchedItems = manyWatched + otherShow
        )

        assertEquals(listOf("tt7777777", "tt8888888"), result.map { it.contentId })
        val collapsed = result.first()
        assertEquals("Long Running Show", collapsed.name)
        assertEquals("https://art/poster.jpg", collapsed.poster)
        assertEquals("https://art/backdrop.jpg", collapsed.backdrop)
        assertEquals("tt7777777", collapsed.imdbId)
        assertFalse(collapsed.fromLibrary)
    }

    @Test
    fun `merges two library rows sharing an imdb id under different content ids keeping first row metadata`() {
        val library = listOf(
            librarySeries(
                id = "tt0944947",
                name = "Primary Library Title",
                poster = "https://lib/primary-poster.jpg",
                background = null,
                listedAt = 500L,
                trackerList = TrackingListStatus.WATCHING
            ),
            librarySeries(
                id = "imdb:tt0944947",
                name = "Secondary Duplicate Title",
                poster = "https://lib/secondary-poster.jpg",
                background = "https://lib/secondary-backdrop.jpg",
                listedAt = 100L,
                trackerList = TrackingListStatus.COMPLETED
            )
        )

        val result = buildCalendarFollowSet(library, emptyList(), emptyList())

        assertEquals(1, result.size)
        val merged = result.single()
        assertEquals("tt0944947", merged.contentId)
        assertEquals("Primary Library Title", merged.name)
        assertEquals("https://lib/primary-poster.jpg", merged.poster)
        assertEquals("https://lib/secondary-backdrop.jpg", merged.backdrop)
        assertEquals("tt0944947", merged.imdbId)
        assertEquals(TrackingListStatus.WATCHING, merged.trackerList)
        assertTrue(merged.fromLibrary)
    }

    @Test
    fun `orders tracker-tagged library rows before untagged library rows`() {
        val library = listOf(
            librarySeries(id = "tt0000001", name = "Untagged Newest", listedAt = 900L, trackerList = null),
            librarySeries(id = "tt0000002", name = "Completed", listedAt = 100L, trackerList = TrackingListStatus.COMPLETED),
            librarySeries(id = "tt0000003", name = "Untagged Older", listedAt = 700L, trackerList = null),
            librarySeries(id = "tt0000004", name = "Watching", listedAt = 50L, trackerList = TrackingListStatus.WATCHING),
            librarySeries(id = "tt0000005", name = "Waiting", listedAt = 75L, trackerList = TrackingListStatus.WAITING)
        )

        val result = buildCalendarFollowSet(library, emptyList(), emptyList())

        assertEquals(
            listOf("tt0000004", "tt0000005", "tt0000002", "tt0000001", "tt0000003"),
            result.map { it.contentId }
        )
    }

    @Test
    fun `collapsing history preserves richest metadata when newer rows are richer or blank`() {
        val result = buildCalendarFollowSet(
            libraryEntries = emptyList(),
            watchProgress = listOf(
                // Show A: older row has blank metadata; newer row fills all fields.
                watchProgress(
                    contentId = "tt1111111",
                    name = "",
                    poster = null,
                    backdrop = null,
                    lastWatched = 100L
                ),
                watchProgress(
                    contentId = "tt1111111",
                    name = "Filled By Newer",
                    poster = "https://new/poster.jpg",
                    backdrop = "https://new/backdrop.jpg",
                    lastWatched = 300L
                ),
                // Show B: older row has rich metadata; newer row has blank metadata and must not overwrite it.
                watchProgress(
                    contentId = "tt2222222",
                    name = "Rich Older Title",
                    poster = "https://old/poster.jpg",
                    backdrop = "https://old/backdrop.jpg",
                    lastWatched = 200L
                ),
                watchProgress(
                    contentId = "tt2222222",
                    name = "   ",
                    poster = "  ",
                    backdrop = null,
                    lastWatched = 400L
                )
            ),
            watchedItems = emptyList()
        )

        // Show B's newest activity (400) sorts ahead of Show A's (300).
        assertEquals(listOf("tt2222222", "tt1111111"), result.map { it.contentId })

        val showB = result[0]
        assertEquals("Rich Older Title", showB.name)
        assertEquals("https://old/poster.jpg", showB.poster)
        assertEquals("https://old/backdrop.jpg", showB.backdrop)

        val showA = result[1]
        assertEquals("Filled By Newer", showA.name)
        assertEquals("https://new/poster.jpg", showA.poster)
        assertEquals("https://new/backdrop.jpg", showA.backdrop)
    }

    @Test
    fun `an older row arriving after the newest one fills blanks without replacing its values`() {
        val result = buildCalendarFollowSet(
            libraryEntries = emptyList(),
            watchProgress = listOf(
                // Newest first, with blank metadata; the older row then arrives and may only fill blanks.
                watchProgress(contentId = "tt3333333", name = "", poster = null, backdrop = null, lastWatched = 900L),
                watchProgress(
                    contentId = "tt3333333",
                    name = "Older Title",
                    poster = "https://older/poster.jpg",
                    backdrop = "https://older/backdrop.jpg",
                    lastWatched = 500L
                )
            ),
            watchedItems = emptyList()
        )

        val show = result.single()
        assertEquals("Older Title", show.name)
        assertEquals("https://older/poster.jpg", show.poster)
        assertEquals("https://older/backdrop.jpg", show.backdrop)
    }

    @Test
    fun `equal activity times keep the input order of the history rows`() {
        val first = watchProgress(contentId = "tt4444444", name = "First", lastWatched = 700L)
        val second = watchProgress(contentId = "tt5555555", name = "Second", lastWatched = 700L)

        val forward = buildCalendarFollowSet(emptyList(), listOf(first, second), emptyList())
        assertEquals(listOf("tt4444444", "tt5555555"), forward.map { it.contentId })

        val reversed = buildCalendarFollowSet(emptyList(), listOf(second, first), emptyList())
        assertEquals(listOf("tt5555555", "tt4444444"), reversed.map { it.contentId })
    }

    @Test
    fun `caps result at MAX_FOLLOWED_SERIES (150)`() {
        val library = (1..120).map { i ->
            librarySeries(
                id = "tt${1000000 + i}",
                name = "Lib $i",
                listedAt = i.toLong()
            )
        }
        val progress = (1..60).map { i ->
            watchProgress(
                contentId = "tt${2000000 + i}",
                name = "Prog $i",
                lastWatched = i.toLong()
            )
        }

        val result = buildCalendarFollowSet(library, progress, emptyList())

        assertEquals(MAX_FOLLOWED_SERIES, result.size)
        // First 120 are library entries (highest listedAt first), remaining 30 are newest watch-history entries.
        assertEquals("tt1000120", result.first().contentId)
        assertEquals("tt1000001", result[119].contentId)
        assertEquals("tt2000060", result[120].contentId)
        assertEquals("tt2000031", result.last().contentId)
    }

    private fun librarySeries(
        id: String,
        name: String,
        type: String = "series",
        poster: String? = null,
        background: String? = null,
        listedAt: Long = 0L,
        trackerList: TrackingListStatus? = null
    ): LibraryEntry = LibraryEntry(
        id = id,
        type = type,
        name = name,
        poster = poster,
        background = background,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        listedAt = listedAt,
        trackerList = trackerList
    )

    private fun watchProgress(
        contentId: String,
        name: String,
        contentType: String = "series",
        videoId: String = "$contentId:1:1",
        poster: String? = null,
        backdrop: String? = null,
        lastWatched: Long = 0L
    ): WatchProgress = WatchProgress(
        contentId = contentId,
        contentType = contentType,
        name = name,
        poster = poster,
        backdrop = backdrop,
        logo = null,
        videoId = videoId,
        season = 1,
        episode = 1,
        episodeTitle = "Ep 1",
        position = 100L,
        duration = 1000L,
        lastWatched = lastWatched
    )

    private fun watchedItem(
        contentId: String,
        title: String,
        contentType: String = "series",
        watchedAt: Long = 0L,
        poster: String? = null,
        backdrop: String? = null
    ): WatchedItem = WatchedItem(
        contentId = contentId,
        contentType = contentType,
        title = title,
        season = 1,
        episode = 1,
        watchedAt = watchedAt,
        poster = poster,
        backdrop = backdrop
    )
}
