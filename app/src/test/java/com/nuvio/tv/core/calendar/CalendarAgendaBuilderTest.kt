package com.nuvio.tv.core.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class CalendarAgendaBuilderTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val nowMs: Long = Instant.parse("2026-12-05T15:00:00Z").toEpochMilli()
    private val horizonEndMs: Long = Instant.parse("2026-12-20T23:59:59Z").toEpochMilli()

    @Test
    fun `filters to 7-day lookback and horizon edges and omits empty days`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show A", imdbId = "tt1000001"))
        val entries = listOf(
            // 8 days before today (2026-11-27) -> excluded
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-11-27T20:00:00Z"),
            // Exactly 7 days before today (2026-11-28) -> included
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-11-28T20:00:00Z"),
            // Today (2026-12-05) -> included
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-05T20:00:00Z"),
            // Exactly on horizonEndDate (2026-12-20) -> included
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 4, isoInstant = "2026-12-20T20:00:00Z"),
            // 1 day past horizonEndDate (2026-12-21) -> excluded
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 5, isoInstant = "2026-12-21T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(
            followed = followed,
            entries = entries,
            watchedEpisodesByContentId = emptyMap(),
            nowEpochMs = nowMs,
            horizonEndEpochMs = horizonEndMs,
            zoneId = utc
        )

        assertEquals(
            listOf(
                LocalDate.of(2026, 11, 28),
                LocalDate.of(2026, 12, 5),
                LocalDate.of(2026, 12, 20)
            ),
            agenda.days.map { it.date }
        )
        assertEquals(LocalDate.of(2026, 12, 20), agenda.horizonEndDate)
        assertFalse(agenda.days[0].isToday)
        assertTrue(agenda.days[1].isToday)
        assertFalse(agenda.days[2].isToday)
    }

    @Test
    fun `matches followed series by imdbId or tmdbId and ignores unfollowed entries`() {
        val followed = listOf(
            followedSeries(contentId = "tt1000001", name = "IMDb Show", imdbId = "tt1000001", tmdbId = null),
            followedSeries(contentId = "tmdb:42", name = "TMDB Show", imdbId = null, tmdbId = 42L)
        )
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", tmdbId = null, season = 1, episode = 2, isoInstant = "2026-12-05T18:00:00Z"),
            calendarEntry(imdbId = null, tmdbId = 42L, season = 2, episode = 3, isoInstant = "2026-12-05T19:00:00Z"),
            calendarEntry(imdbId = "tt9999999", tmdbId = 999L, season = 1, episode = 1, isoInstant = "2026-12-05T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        assertEquals(1, agenda.days.size)
        assertEquals(listOf("tt1000001", "tmdb:42"), agenda.days.single().episodes.map { it.contentId })
        // Its picked artwork is found by every id the series is known by (Spec 211).
        assertEquals(listOf(setOf("tt1000001"), setOf("tv:tmdb:42")), agenda.days.single().episodes.map { it.titleKeys })
    }

    @Test
    fun `orders episodes within a day by air time ascending with no-time last, then name, season, episode`() {
        val followed = listOf(
            followedSeries(contentId = "tt1", name = "Beta", imdbId = "tt1000001"),
            followedSeries(contentId = "tt2", name = "Alpha", imdbId = "tt1000002")
        )
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 5, airDateIso = "2026-12-05", hasAirTime = false),
            calendarEntry(imdbId = "tt1000002", season = 1, episode = 2, airDateIso = "2026-12-05", hasAirTime = false),
            calendarEntry(imdbId = "tt1000001", season = 2, episode = 1, isoInstant = "2026-12-05T20:00:00Z"),
            calendarEntry(imdbId = "tt1000002", season = 1, episode = 4, isoInstant = "2026-12-05T20:00:00Z"),
            calendarEntry(imdbId = "tt1000002", season = 1, episode = 3, isoInstant = "2026-12-05T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T18:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)
        val ordered = agenda.days.single().episodes.map { "${it.seriesName} S${it.season}E${it.episode} (${it.hasAirTime})" }

        assertEquals(
            listOf(
                "Beta S1E1 (true)",
                "Alpha S1E3 (true)",
                "Alpha S1E4 (true)",
                "Beta S2E1 (true)",
                "Alpha S1E2 (false)",
                "Beta S1E5 (false)"
            ),
            ordered
        )
    }

    @Test
    fun `computes aired and watched states for timed and untimed episodes`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show A", imdbId = "tt1000001"))
        val entries = listOf(
            // Yesterday without air time -> aired
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, airDateIso = "2026-12-04", hasAirTime = false),
            // Today at exact nowMs -> aired
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-05T15:00:00Z"),
            // Today after nowMs -> unaired
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-05T15:00:01Z"),
            // Today without air time -> unaired (date is not before today)
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 4, airDateIso = "2026-12-05", hasAirTime = false)
        )
        val watched = mapOf("tt1000001" to setOf(1 to 1, 1 to 2))

        val agenda = buildCalendarAgenda(followed, entries, watched, nowMs, horizonEndMs, utc)

        val yesterdayEp = agenda.days[0].episodes.single()
        assertTrue(yesterdayEp.isAired)
        assertTrue(yesterdayEp.isWatched)

        val todayEps = agenda.days[1].episodes
        assertEquals(3, todayEps.size)
        assertTrue(todayEps[0].isAired)
        assertTrue(todayEps[0].isWatched)
        assertFalse(todayEps[1].isAired)
        assertFalse(todayEps[1].isWatched)
        assertFalse(todayEps[2].isAired)
        assertFalse(todayEps[2].isWatched)
    }

    @Test
    fun `assigns PREMIERE and NEW_SEASON chips including year-season rule both ways`() {
        assertEquals(CalendarEpisodeChip.PREMIERE, calendarEpisodeChip(season = 1, episode = 1))
        assertEquals(CalendarEpisodeChip.NONE, calendarEpisodeChip(season = 1, episode = 2))
        assertEquals(CalendarEpisodeChip.NEW_SEASON, calendarEpisodeChip(season = 2, episode = 1))
        assertEquals(CalendarEpisodeChip.NONE, calendarEpisodeChip(season = 2, episode = 2))

        // Year-seasons (>= YEAR_SEASON_MIN): never PREMIERE; only episode 1 may produce NEW_SEASON.
        assertEquals(CalendarEpisodeChip.NEW_SEASON, calendarEpisodeChip(season = YEAR_SEASON_MIN, episode = 1))
        assertEquals(CalendarEpisodeChip.NONE, calendarEpisodeChip(season = YEAR_SEASON_MIN, episode = 2))
        assertEquals(CalendarEpisodeChip.NEW_SEASON, calendarEpisodeChip(season = 2026, episode = 1))
        assertEquals(CalendarEpisodeChip.NONE, calendarEpisodeChip(season = 2026, episode = 2))

        val followed = listOf(
            followedSeries(contentId = "tt1", name = "Drama", imdbId = "tt1000001"),
            followedSeries(contentId = "tt2", name = "Daily", imdbId = "tt1000002")
        )
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T18:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 2, episode = 1, isoInstant = "2026-12-05T19:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 2, episode = 2, isoInstant = "2026-12-05T20:00:00Z"),
            calendarEntry(imdbId = "tt1000002", season = 2026, episode = 1, isoInstant = "2026-12-05T21:00:00Z"),
            calendarEntry(imdbId = "tt1000002", season = 2026, episode = 2, isoInstant = "2026-12-05T22:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)
        val chips = agenda.days.single().episodes.map { it.chip }

        assertEquals(
            listOf(
                CalendarEpisodeChip.PREMIERE,
                CalendarEpisodeChip.NEW_SEASON,
                CalendarEpisodeChip.NONE,
                CalendarEpisodeChip.NEW_SEASON,
                CalendarEpisodeChip.NONE
            ),
            chips
        )
    }

    @Test
    fun `sets overflowCount only when a day has more than three episodes`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001"))
        val entries = listOf(
            // Day 1: 3 episodes -> overflowCount == null
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T18:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-05T19:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-05T20:00:00Z"),
            // Day 2: 4 episodes -> overflowCount == 4
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 4, isoInstant = "2026-12-06T18:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 5, isoInstant = "2026-12-06T19:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 6, isoInstant = "2026-12-06T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 7, isoInstant = "2026-12-06T21:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        assertNull(agenda.days[0].overflowCount)
        assertEquals(4, agenda.days[1].overflowCount)
    }

    @Test
    fun `entry focus picks today's next unaired episode and initial scroll sits one row above today`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001"))
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-03T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-04T20:00:00Z"),
            // Today: ep 3 aired (10:00), ep 4 unaired (18:00), ep 5 unaired (20:00)
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-05T10:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 4, isoInstant = "2026-12-05T18:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 5, isoInstant = "2026-12-05T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 6, isoInstant = "2026-12-06T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        // Days: [Dec 3 (0), Dec 4 (1), Dec 5 Today (2), Dec 6 (3)]
        assertEquals(2, agenda.entryFocusDayIndex)
        assertEquals(1, agenda.entryFocusEpisodeIndex)
        assertEquals(1, agenda.initialScrollDayIndex)
    }

    @Test
    fun `entry focus falls back to today's first card when all of today's episodes have aired`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001"))
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T10:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-05T12:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-06T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        // No past rows: initialScrollDayIndex == 0
        assertEquals(0, agenda.entryFocusDayIndex)
        assertEquals(0, agenda.entryFocusEpisodeIndex)
        assertEquals(0, agenda.initialScrollDayIndex)
    }

    @Test
    fun `entry focus picks first day after today when today has no episodes`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001"))
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-04T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-07T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 3, isoInstant = "2026-12-08T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        // Days: [Dec 4 (0), Dec 7 (1), Dec 8 (2)]
        assertEquals(1, agenda.entryFocusDayIndex)
        assertEquals(0, agenda.entryFocusEpisodeIndex)
        assertEquals(0, agenda.initialScrollDayIndex)
    }

    @Test
    fun `entry focus picks last past day when only past days exist`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show", imdbId = "tt1000001"))
        val entries = listOf(
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-01T20:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 2, isoInstant = "2026-12-04T20:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        // Days: [Dec 1 (0), Dec 4 (1)]
        assertEquals(1, agenda.entryFocusDayIndex)
        assertEquals(0, agenda.entryFocusEpisodeIndex)
        assertEquals(0, agenda.initialScrollDayIndex)
    }

    @Test
    fun `groups near-midnight UTC entry into the local calendar day of a non-UTC timezone`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Late Night", imdbId = "tt1000001"))
        // 2026-12-06T02:00:00Z is 2026-12-05 20:00 in America/Chicago (UTC-6)
        // and 2026-12-06 11:00 in Asia/Tokyo (UTC+9).
        val entry = calendarEntry(
            imdbId = "tt1000001",
            season = 1,
            episode = 1,
            isoInstant = "2026-12-06T02:00:00Z"
        )

        val chicagoAgenda = buildCalendarAgenda(
            followed = followed,
            entries = listOf(entry),
            watchedEpisodesByContentId = emptyMap(),
            nowEpochMs = Instant.parse("2026-12-05T18:00:00Z").toEpochMilli(),
            horizonEndEpochMs = horizonEndMs,
            zoneId = ZoneId.of("America/Chicago")
        )
        val chicagoDay = chicagoAgenda.days.single()
        assertEquals(LocalDate.of(2026, 12, 5), chicagoDay.date)
        assertTrue(chicagoDay.isToday)
        assertEquals(LocalTime.of(20, 0), chicagoDay.episodes.single().airLocalTime)

        val tokyoAgenda = buildCalendarAgenda(
            followed = followed,
            entries = listOf(entry),
            watchedEpisodesByContentId = emptyMap(),
            nowEpochMs = Instant.parse("2026-12-05T18:00:00Z").toEpochMilli(),
            horizonEndEpochMs = horizonEndMs,
            zoneId = ZoneId.of("Asia/Tokyo")
        )
        val tokyoDay = tokyoAgenda.days.single()
        assertEquals(LocalDate.of(2026, 12, 6), tokyoDay.date)
        assertTrue(tokyoDay.isToday)
        assertEquals(LocalTime.of(11, 0), tokyoDay.episodes.single().airLocalTime)
    }

    @Test
    fun `matches watched episodes across differing content id forms in both directions`() {
        val followed = listOf(
            // Followed by TMDB id only; watched map is keyed by IMDb id.
            followedSeries(contentId = "tmdb:1399", name = "Show TMDB", imdbId = null, tmdbId = 1399L),
            // Followed by IMDb id only; watched map is keyed by TMDB id.
            followedSeries(contentId = "tt0903747", name = "Show IMDb", imdbId = "tt0903747", tmdbId = null)
        )
        val entries = listOf(
            calendarEntry(
                imdbId = "tt0944947",
                tmdbId = 1399L,
                season = 1,
                episode = 2,
                isoInstant = "2026-12-05T10:00:00Z"
            ),
            calendarEntry(
                imdbId = "tt0903747",
                tmdbId = 1396L,
                season = 2,
                episode = 3,
                isoInstant = "2026-12-05T11:00:00Z"
            )
        )
        val watched = mapOf(
            "TT0944947" to setOf(1 to 2),
            "tmdb:1396" to setOf(2 to 3)
        )

        val agenda = buildCalendarAgenda(followed, entries, watched, nowMs, horizonEndMs, utc)
        val episodes = agenda.days.single().episodes

        assertEquals(2, episodes.size)
        assertEquals("tmdb:1399", episodes[0].contentId)
        assertTrue(episodes[0].isWatched)
        assertEquals("tt0903747", episodes[1].contentId)
        assertTrue(episodes[1].isWatched)
    }

    @Test
    fun `returns empty agenda with zero focus and scroll indices for empty inputs or past horizon`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show A", imdbId = "tt1000001"))
        val entry = calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T18:00:00Z")

        val noFollowed = buildCalendarAgenda(emptyList(), listOf(entry), emptyMap(), nowMs, horizonEndMs, utc)
        assertTrue(noFollowed.days.isEmpty())
        assertEquals(0, noFollowed.entryFocusDayIndex)
        assertEquals(0, noFollowed.entryFocusEpisodeIndex)
        assertEquals(0, noFollowed.initialScrollDayIndex)

        val noEntries = buildCalendarAgenda(followed, emptyList(), emptyMap(), nowMs, horizonEndMs, utc)
        assertTrue(noEntries.days.isEmpty())
        assertEquals(0, noEntries.entryFocusDayIndex)
        assertEquals(0, noEntries.entryFocusEpisodeIndex)
        assertEquals(0, noEntries.initialScrollDayIndex)

        val pastHorizonMs = Instant.parse("2026-11-20T00:00:00Z").toEpochMilli()
        val pastHorizon = buildCalendarAgenda(followed, listOf(entry), emptyMap(), nowMs, pastHorizonMs, utc)
        assertTrue(pastHorizon.days.isEmpty())
        assertEquals(0, pastHorizon.entryFocusDayIndex)
        assertEquals(0, pastHorizon.entryFocusEpisodeIndex)
        assertEquals(0, pastHorizon.initialScrollDayIndex)
        assertEquals(LocalDate.of(2026, 11, 20), pastHorizon.horizonEndDate)
    }

    @Test
    fun `deduplicates duplicate calendar entries for the same episode with timed entry winning`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show A", imdbId = "tt1000001"))
        val untimed = calendarEntry(
            imdbId = "tt1000001",
            season = 1,
            episode = 4,
            airDateIso = "2026-12-05",
            hasAirTime = false
        )
        val timed = calendarEntry(
            imdbId = "tt1000001",
            season = 1,
            episode = 4,
            isoInstant = "2026-12-05T21:30:00Z"
        )

        val untimedFirst = buildCalendarAgenda(followed, listOf(untimed, timed), emptyMap(), nowMs, horizonEndMs, utc)
        val ep1 = untimedFirst.days.single().episodes.single()
        assertTrue(ep1.hasAirTime)
        assertEquals(LocalTime.of(21, 30), ep1.airLocalTime)

        val timedFirst = buildCalendarAgenda(followed, listOf(timed, untimed), emptyMap(), nowMs, horizonEndMs, utc)
        val ep2 = timedFirst.days.single().episodes.single()
        assertTrue(ep2.hasAirTime)
        assertEquals(LocalTime.of(21, 30), ep2.airLocalTime)
    }

    @Test
    fun `anime cards show Simkl's title and number, with no tick or chip, and stay apart per title`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Show A", imdbId = "tt1000001"))
        fun anime(simklId: Long, title: String, episode: Int, iso: String) = calendarEntry(
            simklId = simklId, showTitle = title, imdbId = "tt1000001", season = null, episode = episode, isoInstant = iso
        )
        val entries = listOf(
            anime(1, "Show A Season 2", 1, "2026-12-05T10:00:00Z"),
            anime(2, "Show A Side Stories", 1, "2026-12-05T11:00:00Z"),
            anime(2, "Show A Side Stories", 1, "2026-12-05T11:00:00Z"),
            calendarEntry(imdbId = "tt1000001", season = 1, episode = 1, isoInstant = "2026-12-05T12:00:00Z")
        )
        val watched = mapOf("tt1000001" to setOf(1 to 1, 0 to 1))

        val episodes = buildCalendarAgenda(followed, entries, watched, nowMs, horizonEndMs, utc).days.single().episodes

        assertEquals(listOf("Show A Season 2", "Show A Side Stories", "Show A"), episodes.map { it.seriesName })
        assertEquals(listOf(null, null, 1), episodes.map { it.season })
        assertEquals(listOf(false, false, true), episodes.map { it.isWatched })
        assertEquals(
            listOf(CalendarEpisodeChip.NONE, CalendarEpisodeChip.NONE, CalendarEpisodeChip.PREMIERE),
            episodes.map { it.chip }
        )
        assertEquals(3, episodes.map { it.key }.distinct().size)
        assertEquals(setOf("tt1000001"), episodes.map { it.contentId }.toSet())
    }

    @Test
    fun `returns empty agenda with zero indices when followed series and calendar entries never match`() {
        val followed = listOf(followedSeries(contentId = "tt1000001", name = "Followed Show", imdbId = "tt1000001"))
        val entries = listOf(
            calendarEntry(imdbId = "tt9999999", tmdbId = 9999L, season = 1, episode = 1, isoInstant = "2026-12-05T18:00:00Z")
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)

        assertTrue(agenda.days.isEmpty())
        assertEquals(0, agenda.entryFocusDayIndex)
        assertEquals(0, agenda.entryFocusEpisodeIndex)
        assertEquals(0, agenda.initialScrollDayIndex)
        assertEquals(LocalDate.of(2026, 12, 20), agenda.horizonEndDate)
    }

    @Test
    fun `watched lookup does not falsely match a different show or a tmdb id colliding with imdb digits`() {
        val followed = listOf(
            followedSeries(contentId = "tt0001399", name = "IMDb 1399", imdbId = "tt0001399", tmdbId = null)
        )
        val entries = listOf(
            calendarEntry(
                imdbId = "tt0001399",
                tmdbId = null,
                season = 1,
                episode = 1,
                isoInstant = "2026-12-05T10:00:00Z"
            )
        )
        val watched = mapOf(
            "tt9999999" to setOf(1 to 1),
            "tmdb:1399" to setOf(1 to 1)
        )

        val agenda = buildCalendarAgenda(followed, entries, watched, nowMs, horizonEndMs, utc)

        assertFalse(agenda.days.single().episodes.single().isWatched)
    }

    @Test
    fun `prefers followed series artwork and falls back to Simkl fanart and poster paths`() {
        val followed = listOf(
            followedSeries(
                contentId = "tt1000001",
                name = "Own Art",
                imdbId = "tt1000001",
                poster = "https://lib/poster.jpg",
                backdrop = "https://lib/backdrop.jpg"
            ),
            followedSeries(
                contentId = "tt1000002",
                name = "Fallback Art",
                imdbId = "tt1000002",
                poster = null,
                backdrop = null
            )
        )
        val entries = listOf(
            calendarEntry(
                imdbId = "tt1000001",
                season = 1,
                episode = 1,
                isoInstant = "2026-12-05T18:00:00Z",
                posterPath = "20/2057056587c85987cd",
                fanartPath = "20/2059544517b3814067"
            ),
            calendarEntry(
                imdbId = "tt1000002",
                season = 1,
                episode = 1,
                isoInstant = "2026-12-05T19:00:00Z",
                posterPath = "20/2057056587c85987cd",
                fanartPath = "20/2059544517b3814067"
            )
        )

        val agenda = buildCalendarAgenda(followed, entries, emptyMap(), nowMs, horizonEndMs, utc)
        val episodes = agenda.days.single().episodes

        assertEquals("https://lib/backdrop.jpg", episodes[0].backdropUrl)
        assertEquals("https://lib/poster.jpg", episodes[0].posterUrl)
        assertEquals(
            "https://wsrv.nl/?url=https://simkl.in/fanart/20/2059544517b3814067_w.webp&q=90",
            episodes[1].backdropUrl
        )
        assertEquals(
            "https://wsrv.nl/?url=https://simkl.in/posters/20/2057056587c85987cd_m.webp&q=90",
            episodes[1].posterUrl
        )
    }

    private fun followedSeries(
        contentId: String,
        name: String,
        imdbId: String? = null,
        tmdbId: Long? = null,
        poster: String? = null,
        backdrop: String? = null
    ): FollowedSeries = FollowedSeries(
        contentId = contentId,
        name = name,
        poster = poster,
        backdrop = backdrop,
        imdbId = imdbId,
        tmdbId = tmdbId,
        fromLibrary = true,
        trackerList = null
    )

    private fun calendarEntry(
        imdbId: String? = null,
        tmdbId: Long? = null,
        season: Int?,
        episode: Int,
        simklId: Long = 1000L + episode,
        isoInstant: String? = null,
        airDateIso: String = isoInstant?.substringBefore('T') ?: "2026-12-05",
        hasAirTime: Boolean = isoInstant != null,
        showTitle: String = "Show",
        episodeTitle: String? = "Episode $episode",
        posterPath: String? = null,
        fanartPath: String? = null
    ): SimklCalendarEntry = SimklCalendarEntry(
        simklId = simklId,
        imdbId = imdbId,
        tmdbId = tmdbId,
        showTitle = showTitle,
        posterPath = posterPath,
        fanartPath = fanartPath,
        season = season,
        episode = episode,
        episodeTitle = episodeTitle,
        airInstantEpochMs = isoInstant?.let { Instant.parse(it).toEpochMilli() },
        airDateIso = airDateIso,
        hasAirTime = hasAirTime
    )
}
