package com.nuvio.tv.core.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class CalendarPremiereCandidatesTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val nowMs: Long = Instant.parse("2026-12-05T15:00:00Z").toEpochMilli()

    @Test
    fun `an anime title's first episode is no premiere`() {
        val candidates = findCalendarPremiereCandidates(
            followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001")),
            entries = listOf(timedEntry("tt1000001", iso = "2026-12-06T15:00:00Z").copy(season = null)),
            progressContentIds = emptySet(),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `respects -7 to +60 day window edges for timed and date-only entries`() {
        val followed = listOf(
            followedSeries(contentId = "tt1000001", name = "Too Old", imdbId = "tt1000001"),
            followedSeries(contentId = "tt1000002", name = "Exact -7d", imdbId = "tt1000002"),
            followedSeries(contentId = "tt1000003", name = "Exact +60d", imdbId = "tt1000003"),
            followedSeries(contentId = "tt1000004", name = "Too Far", imdbId = "tt1000004"),
            followedSeries(contentId = "tt1000005", name = "Date Only -7d", imdbId = "tt1000005"),
            followedSeries(contentId = "tt1000006", name = "Date Only -8d", imdbId = "tt1000006"),
            followedSeries(contentId = "tt1000007", name = "Date Only +60d", imdbId = "tt1000007"),
            followedSeries(contentId = "tt1000008", name = "Date Only +61d", imdbId = "tt1000008")
        )
        val entries = listOf(
            // 1 ms before -7d -> excluded
            timedEntry("tt1000001", iso = "2026-11-28T14:59:59Z"),
            // Exactly -7d -> included, hasAired = true
            timedEntry("tt1000002", iso = "2026-11-28T15:00:00Z"),
            // Exactly +60d (2027-02-03T15:00:00Z) -> included, hasAired = false
            timedEntry("tt1000003", iso = "2027-02-03T15:00:00Z"),
            // 1 s past +60d -> excluded
            timedEntry("tt1000004", iso = "2027-02-03T15:00:01Z"),
            // Date-only -7d (2026-11-28) -> included, hasAired = true
            dateOnlyEntry("tt1000005", dateIso = "2026-11-28"),
            // Date-only -8d (2026-11-27) -> excluded
            dateOnlyEntry("tt1000006", dateIso = "2026-11-27"),
            // Date-only +60d (2027-02-03) -> included, hasAired = false
            dateOnlyEntry("tt1000007", dateIso = "2027-02-03"),
            // Date-only +61d (2027-02-04) -> excluded
            dateOnlyEntry("tt1000008", dateIso = "2027-02-04")
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = emptySet(),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(
            listOf("tt1000005", "tt1000002", "tt1000007", "tt1000003"),
            candidates.map { it.series.contentId }
        )
        assertTrue(candidates[0].hasAired)
        assertTrue(candidates[1].hasAired)
        assertFalse(candidates[2].hasAired)
        assertFalse(candidates[3].hasAired)
    }

    @Test
    fun `excludes watch-history-only series and any series with progress or watched items`() {
        val followed = listOf(
            followedSeries(contentId = "tt2000001", name = "Eligible", imdbId = "tt2000001", fromLibrary = true),
            followedSeries(contentId = "tt2000002", name = "Not From Library", imdbId = "tt2000002", fromLibrary = false),
            followedSeries(contentId = "tt2000003", name = "Has Progress", imdbId = "tt2000003", fromLibrary = true),
            followedSeries(contentId = "tt2000004", name = "Has Watched", imdbId = "tt2000004", fromLibrary = true),
            followedSeries(contentId = "tmdb:555", name = "Cross-ID Watched", imdbId = "tt2000005", tmdbId = 555L, fromLibrary = true)
        )
        val entries = listOf(
            timedEntry("tt2000001", iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt2000002", iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt2000003", iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt2000004", iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt2000005", tmdbId = 555L, iso = "2026-12-10T20:00:00Z")
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = setOf("tt2000003"),
            watchedContentIds = setOf("tt2000004", "TT2000005"),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(listOf("tt2000001"), candidates.map { it.series.contentId })
    }

    @Test
    fun `blocks library series when progress uses another id namespace matched by the calendar entry`() {
        val followed = listOf(
            followedSeries(
                contentId = "tmdb:456",
                name = "Cross-Namespace Watching",
                imdbId = null,
                tmdbId = 456L,
                fromLibrary = true
            )
        )
        val entries = listOf(
            timedEntry(
                imdbId = "tt1234567",
                tmdbId = 456L,
                iso = "2026-12-10T20:00:00Z"
            )
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = setOf("tt1234567"),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `matches only S1E1 and ignores S2E1 S1E2 and year-seasons`() {
        val followed = listOf(
            followedSeries(contentId = "tt3000001", name = "Show A", imdbId = "tt3000001"),
            followedSeries(contentId = "tt3000002", name = "Show B", imdbId = "tt3000002"),
            followedSeries(contentId = "tt3000003", name = "Show C", imdbId = "tt3000003"),
            followedSeries(contentId = "tt3000004", name = "Daily Show", imdbId = "tt3000004")
        )
        val entries = listOf(
            timedEntry("tt3000001", season = 1, episode = 1, iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt3000002", season = 2, episode = 1, iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt3000003", season = 1, episode = 2, iso = "2026-12-10T20:00:00Z"),
            timedEntry("tt3000004", season = 2026, episode = 1, iso = "2026-12-10T20:00:00Z")
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = emptySet(),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(listOf("tt3000001"), candidates.map { it.series.contentId })
    }

    @Test
    fun `deduplicates to one earliest card per series and sorts ascending by air date`() {
        val followed = listOf(
            followedSeries(contentId = "tt4000001", name = "Later Show", imdbId = "tt4000001"),
            followedSeries(contentId = "tt4000002", name = "Earlier Show", imdbId = "tt4000002"),
            followedSeries(contentId = "tmdb:900", name = "Middle Show", tmdbId = 900L)
        )
        val entries = listOf(
            timedEntry("tt4000001", iso = "2026-12-20T21:00:00Z", episodeTitle = "Later Repeat"),
            timedEntry("tt4000001", iso = "2026-12-18T21:00:00Z", episodeTitle = "Original Airing"),
            timedEntry("tt4000002", iso = "2026-12-06T18:00:00Z", episodeTitle = "Pilot"),
            timedEntry(imdbId = null, tmdbId = 900L, iso = "2026-12-12T20:00:00Z", episodeTitle = "First Ep")
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = emptySet(),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(
            listOf("tt4000002", "tmdb:900", "tt4000001"),
            candidates.map { it.series.contentId }
        )
        assertEquals("Original Airing", candidates[2].entry.episodeTitle)
    }

    @Test
    fun `computes hasAired accurately around now for timed and date-only entries`() {
        val followed = listOf(
            followedSeries(contentId = "tt5000001", name = "Aired Exact", imdbId = "tt5000001"),
            followedSeries(contentId = "tt5000002", name = "Unaired 1s Later", imdbId = "tt5000002"),
            followedSeries(contentId = "tt5000003", name = "Date-only Today", imdbId = "tt5000003"),
            followedSeries(contentId = "tt5000004", name = "Date-only Yesterday", imdbId = "tt5000004")
        )
        val entries = listOf(
            timedEntry("tt5000001", iso = "2026-12-05T15:00:00Z"),
            timedEntry("tt5000002", iso = "2026-12-05T15:00:01Z"),
            dateOnlyEntry("tt5000003", dateIso = "2026-12-05"),
            dateOnlyEntry("tt5000004", dateIso = "2026-12-04")
        )

        val candidates = findCalendarPremiereCandidates(
            followed = followed,
            entries = entries,
            progressContentIds = emptySet(),
            watchedContentIds = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        ).associateBy { it.series.contentId }

        assertTrue(candidates.getValue("tt5000001").hasAired)
        assertFalse(candidates.getValue("tt5000002").hasAired)
        assertFalse(candidates.getValue("tt5000003").hasAired)
        assertTrue(candidates.getValue("tt5000004").hasAired)
    }

    private fun followedSeries(
        contentId: String,
        name: String,
        imdbId: String? = null,
        tmdbId: Long? = null,
        fromLibrary: Boolean = true
    ) = FollowedSeries(
        contentId = contentId,
        name = name,
        poster = null,
        backdrop = "https://example.com/backdrop/$contentId.jpg",
        imdbId = imdbId,
        tmdbId = tmdbId,
        fromLibrary = fromLibrary,
        trackerList = null
    )

    private fun timedEntry(
        imdbId: String?,
        tmdbId: Long? = null,
        season: Int = 1,
        episode: Int = 1,
        iso: String,
        episodeTitle: String? = "Pilot"
    ): SimklCalendarEntry {
        val instant = Instant.parse(iso)
        return SimklCalendarEntry(
            simklId = 1L,
            imdbId = imdbId,
            tmdbId = tmdbId,
            showTitle = "Show",
            posterPath = null,
            fanartPath = null,
            season = season,
            episode = episode,
            episodeTitle = episodeTitle,
            airInstantEpochMs = instant.toEpochMilli(),
            airDateIso = iso.substring(0, 10),
            hasAirTime = true
        )
    }

    private fun dateOnlyEntry(
        imdbId: String,
        dateIso: String,
        season: Int = 1,
        episode: Int = 1
    ) = SimklCalendarEntry(
        simklId = 2L,
        imdbId = imdbId,
        tmdbId = null,
        showTitle = "Show",
        posterPath = null,
        fanartPath = null,
        season = season,
        episode = episode,
        episodeTitle = "Pilot",
        airInstantEpochMs = null,
        airDateIso = dateIso,
        hasAirTime = false
    )
}
