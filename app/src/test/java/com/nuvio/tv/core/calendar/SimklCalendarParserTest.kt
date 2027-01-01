package com.nuvio.tv.core.calendar

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class SimklCalendarParserTest {

    private val nowEpochMs: Long = Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()

    private fun parse(
        json: String,
        nowMs: Long = nowEpochMs,
        feed: SimklCalendarFeed = SimklCalendarFeed.TV
    ): List<SimklCalendarEntry> =
        SimklCalendarParser.parse(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)), nowMs, feed)

    @Test
    fun `anime episodes keep their own number without a season, films and specials are dropped`() {
        val entries = parse(ANIME_EXCERPT_JSON, feed = SimklCalendarFeed.ANIME)

        assertEquals(listOf("Case Closed", "Late Show Season 2"), entries.map { it.showTitle })
        val timed = entries[0]
        assertTrue(timed.isAnime)
        assertNull(timed.season)
        assertEquals(1224, timed.episode)
        assertEquals("tt0131179", timed.imdbId)
        assertEquals(Instant.parse("2026-12-05T09:00:00Z").toEpochMilli(), timed.airInstantEpochMs)
        assertFalse(timed.isYearSeason)
        // has_time false is midnight in Tokyo, so 15:00Z is the next day there.
        val dayOnly = entries[1]
        assertFalse(dayOnly.hasAirTime)
        assertEquals("2026-12-07", dayOnly.airDateIso)

        // The TV feed still needs a season.
        assertTrue(parse(ANIME_EXCERPT_JSON, feed = SimklCalendarFeed.TV).isEmpty())
    }

    @Test
    fun `parses live excerpt and drops tvdb-only shows`() {
        val entries = parse(LIVE_EXCERPT_JSON)

        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals(2465711L, entry.simklId)
        assertEquals("tt32375763", entry.imdbId)
        assertEquals(254630L, entry.tmdbId)
        assertEquals("12 12 12", entry.showTitle)
        assertEquals("20/2057056587c85987cd", entry.posterPath)
        assertEquals("20/2059544517b3814067", entry.fanartPath)
        assertEquals(1, entry.season)
        assertEquals(5, entry.episode)
        assertEquals("One for the Money, Two for the Show", entry.episodeTitle)
        assertEquals(Instant.parse("2026-12-04T05:00:00Z").toEpochMilli(), entry.airInstantEpochMs)
        assertEquals("2026-12-04", entry.airDateIso)
        assertTrue(entry.hasAirTime)
        assertFalse(entry.isYearSeason)
    }

    @Test
    fun `parses midnight UTC as a real air time and keeps year-season with null runtime`() {
        val entries = parse(LIVE_EXCERPT_ALL_MATCHABLE_JSON)

        assertEquals(3, entries.size)

        val timed = entries[0]
        assertTrue(timed.hasAirTime)
        assertEquals(Instant.parse("2026-12-04T05:00:00Z").toEpochMilli(), timed.airInstantEpochMs)
        assertEquals("2026-12-04", timed.airDateIso)
        assertFalse(timed.isYearSeason)
        assertFalse(isYearSeason(timed.season!!))

        val midnight = entries[1]
        assertEquals(1361012L, midnight.simklId)
        assertEquals("tt0068049", midnight.imdbId)
        assertNull(midnight.tmdbId)
        assertEquals(11, midnight.season)
        assertEquals(10, midnight.episode)
        assertEquals("5th November 1972", midnight.episodeTitle)
        assertTrue(midnight.hasAirTime)
        assertEquals(Instant.parse("2026-12-05T00:00:00Z").toEpochMilli(), midnight.airInstantEpochMs)
        assertEquals("2026-12-05", midnight.airDateIso)
        assertFalse(midnight.isYearSeason)

        val yearSeason = entries[2]
        assertEquals(3338227L, yearSeason.simklId)
        assertNull(yearSeason.imdbId)
        assertEquals(998877L, yearSeason.tmdbId)
        assertEquals(2026, yearSeason.season)
        assertEquals(1, yearSeason.episode)
        assertEquals("Highlights", yearSeason.episodeTitle)
        assertTrue(yearSeason.hasAirTime)
        assertEquals(Instant.parse("2026-12-12T05:00:00Z").toEpochMilli(), yearSeason.airInstantEpochMs)
        assertEquals("2026-12-12", yearSeason.airDateIso)
        assertTrue(yearSeason.isYearSeason)
        assertTrue(isYearSeason(yearSeason.season!!))
    }

    @Test
    fun `places 7 pm ET airings at exact UTC midnight on their local air day with a time`() {
        // Live 2026-12-12 feed: Jeopardy! Fri 11 Dec 7 pm ET is 2026-12-12T00:00:00Z (Spec 193 / 12/F36).
        val entries = parse(HOUSEHOLD_EXCERPT_JSON, nowMs = Instant.parse("2026-12-11T18:00:00Z").toEpochMilli())
        assertEquals(listOf("Jeopardy!", "The Simpsons", "Date Only"), entries.map { it.showTitle })

        val jeopardy = entries[0]
        assertTrue(jeopardy.hasAirTime)
        assertEquals(Instant.parse("2026-12-12T00:00:00Z").toEpochMilli(), jeopardy.airInstantEpochMs)
        val simpsons = entries[1]
        assertTrue(simpsons.hasAirTime)
        assertEquals(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli(), simpsons.airInstantEpochMs)
        val dateOnly = entries[2]
        assertFalse(dateOnly.hasAirTime)
        assertNull(dateOnly.airInstantEpochMs)
        assertEquals("2026-12-13", dateOnly.airDateIso)

        val followed = listOf(
            FollowedSeries("tt0159881", "Jeopardy!", null, null, "tt0159881", 2912L, true, null),
            FollowedSeries("tt0096697", "The Simpsons", null, null, "tt0096697", 456L, true, null),
            FollowedSeries("tmdb:777", "Date Only", null, null, null, 777L, true, null)
        )
        // Edmonton's December offset depends on the tzdata in use (Alberta's permanent-daylight change),
        // so its expected times come from the zone rules; New York and Los Angeles are fixed.
        fun edmonton(iso: String) = Instant.parse(iso).atZone(ZoneId.of("America/Edmonton")).toLocalTime()
        val expected = mapOf(
            "America/Edmonton" to listOf(edmonton("2026-12-12T00:00:00Z"), edmonton("2026-12-14T01:00:00Z")),
            "America/New_York" to listOf(LocalTime.of(19, 0), LocalTime.of(20, 0)),
            "America/Los_Angeles" to listOf(LocalTime.of(16, 0), LocalTime.of(17, 0))
        )
        for ((zone, times) in expected) {
            val agenda = buildCalendarAgenda(
                followed = followed,
                entries = entries,
                watchedEpisodesByContentId = emptyMap(),
                nowEpochMs = Instant.parse("2026-12-11T18:00:00Z").toEpochMilli(),
                horizonEndEpochMs = Instant.parse("2026-12-20T00:00:00Z").toEpochMilli(),
                zoneId = ZoneId.of(zone)
            )
            val byTitle = agenda.days.flatMap { day -> day.episodes.map { it.seriesName to (day.date to it.airLocalTime) } }.toMap()
            assertEquals(zone, LocalDate.of(2026, 12, 11) to times[0], byTitle["Jeopardy!"])
            assertEquals(zone, LocalDate.of(2026, 12, 13) to times[1], byTitle["The Simpsons"])
            assertEquals(zone, LocalDate.of(2026, 12, 13) to null, byTitle["Date Only"])
        }
    }

    @Test
    fun `a has_time false entry is its New York day with no time, a true or missing flag keeps the instant`() {
        fun entry(hasTime: String) = parse(
            """{"calendar":[{"simkl_id":1,"date":"2026-12-25T05:00:00Z",$hasTime"episode":{"season":1,"episode":1}}],
            "metadata":{"1":{"title":"Harry Potter","ids":{"imdb":"tt1"}}}}""",
            nowMs = Instant.parse("2026-12-22T12:00:00Z").toEpochMilli()
        ).single()

        val dayOnly = entry("\"has_time\":false,")
        assertFalse(dayOnly.hasAirTime)
        assertNull(dayOnly.airInstantEpochMs)
        assertEquals("2026-12-25", dayOnly.airDateIso)
        assertTrue(entry("\"has_time\":true,").hasAirTime)
        assertTrue(entry("").hasAirTime)
    }

    @Test
    fun `timestamp formats are real instants, a bare date stays all-day, and a zoneless time is dropped`() {
        val midnight = Instant.parse("2026-12-12T00:00:00Z").toEpochMilli()
        // input -> expected instant (null = all-day); absent from the map = dropped
        val cases = linkedMapOf<String, Long?>(
            "2026-12-12T00:00:00Z" to midnight,
            "2026-12-12T00:00:00.000Z" to midnight,
            "2026-12-11T19:00:00-05:00" to midnight,
            "2026-12-12T00:00:00+00:00" to midnight,
            "2026-12-12t00:00:00z" to midnight,
            "2026-12-12" to null
        )
        val inputs = cases.keys + "2026-12-12T00:00:00"
        val rows = inputs.mapIndexed { i, date ->
            """{"simkl_id": 1, "date": "$date", "episode": {"season": 1, "episode": ${i + 1}, "title": "$date"}}"""
        }
        val json = """{"calendar": [${rows.joinToString(",")}],
            "metadata": {"1": {"title": "Formats", "ids": {"simkl_id": 1, "tmdb": "42"}}}}"""

        val entries = parse(json)
        assertEquals(cases.keys.toList(), entries.map { it.episodeTitle })
        for (entry in entries) {
            val expected = cases.getValue(entry.episodeTitle!!)
            assertEquals(entry.episodeTitle, expected, entry.airInstantEpochMs)
            assertEquals(entry.episodeTitle, expected != null, entry.hasAirTime)
            assertEquals(entry.episodeTitle, "2026-12-12", entry.airDateIso)
        }
    }

    @Test
    fun `normalizes imdb lowercase and accepts string or numeric tmdb ids`() {
        val json = """
            {
              "calendar": [
                {"simkl_id": 100, "date": "2026-12-05T20:00:00Z", "episode": {"season": 2, "episode": 1, "title": "A"}},
                {"simkl_id": 101, "date": "2026-12-05T21:00:00Z", "episode": {"season": 2, "episode": 2, "title": "B"}},
                {"simkl_id": 102, "date": "2026-12-05T22:00:00Z", "episode": {"season": 2, "episode": 3, "title": "C"}}
              ],
              "metadata": {
                "100": {"title": "Show A", "ids": {"simkl_id": 100, "imdb": "TT0944947", "tmdb": 1399}},
                "101": {"title": "Show B", "ids": {"simkl_id": 101, "imdb": "not-an-imdb", "tmdb": "254630"}},
                "102": {"title": "Show C", "ids": {"simkl_id": 102, "imdb": "tt", "tmdb": "0"}}
              }
            }
        """.trimIndent()

        val entries = parse(json)
        assertEquals(2, entries.size)
        assertEquals("tt0944947", entries[0].imdbId)
        assertEquals(1399L, entries[0].tmdbId)
        assertNull(entries[1].imdbId)
        assertEquals(254630L, entries[1].tmdbId)
    }

    @Test
    fun `drops specials, non-positive episodes, and entries missing metadata`() {
        val json = """
            {
              "calendar": [
                {"simkl_id": 1, "date": "2026-12-05T20:00:00Z", "episode": {"season": 0, "episode": 1, "title": "Special"}},
                {"simkl_id": 1, "date": "2026-12-05T20:00:00Z", "episode": {"season": 1, "episode": 0, "title": "Zero ep"}},
                {"simkl_id": 999, "date": "2026-12-05T20:00:00Z", "episode": {"season": 1, "episode": 1, "title": "No meta"}},
                {"simkl_id": 1, "date": "2026-12-05T20:00:00Z", "episode": {"season": 1, "episode": 1, "title": "Valid"}}
              ],
              "metadata": {
                "1": {"title": "Valid Show", "ids": {"simkl_id": 1, "imdb": "tt1234567"}}
              }
            }
        """.trimIndent()

        val entries = parse(json)
        assertEquals(1, entries.size)
        assertEquals("Valid", entries.single().episodeTitle)
    }

    @Test
    fun `enforces yesterday through plus 33 days UTC horizon`() {
        val json = """
            {
              "calendar": [
                {"simkl_id": 1, "date": "2026-12-03T23:59:59Z", "episode": {"season": 1, "episode": 1, "title": "Too old"}},
                {"simkl_id": 1, "date": "2026-12-04T00:00:00Z", "episode": {"season": 1, "episode": 2, "title": "Yesterday"}},
                {"simkl_id": 1, "date": "2027-01-07T18:00:00Z", "episode": {"season": 1, "episode": 3, "title": "Day 33"}},
                {"simkl_id": 1, "date": "2027-01-08T00:00:00Z", "episode": {"season": 1, "episode": 4, "title": "Day 34"}}
              ],
              "metadata": {
                "1": {"title": "Horizon Show", "ids": {"simkl_id": 1, "tmdb": "42"}}
              }
            }
        """.trimIndent()

        val entries = parse(json)
        assertEquals(listOf("Yesterday", "Day 33"), entries.map { it.episodeTitle })
    }

    @Test
    fun `throws SerializationException on malformed JSON or wrong wrapper`() {
        try {
            parse("""{"calendar":[""")
            fail("Expected SerializationException for truncated JSON")
        } catch (_: SerializationException) {
            // expected
        }

        try {
            parse("""{"error":"unavailable"}""")
            fail("Expected SerializationException for missing calendar/metadata wrapper")
        } catch (_: SerializationException) {
            // expected
        }
    }

    companion object {
        /** Shaped like the live 2026-12-22 anime feed: two episodes, a special (season 0) and a film. */
        const val ANIME_EXCERPT_JSON = """{"calendar":[
            {"simkl_id":1,"date":"2026-12-05T09:00:00Z","has_time":true,"episode":{"episode":1224,"title":"The Lost Island"}},
            {"simkl_id":2,"date":"2026-12-06T15:00:00Z","has_time":false,"episode":{"episode":5,"title":"Episode 5"}},
            {"simkl_id":2,"date":"2026-12-06T09:00:00Z","has_time":true,"episode":{"season":0,"episode":5,"title":"Special"}},
            {"simkl_id":3,"date":"2026-12-06T09:00:00Z","has_time":true,"episode":{"episode":1,"title":"Complete Movie"}}],
            "metadata":{
            "1":{"title":"Case Closed","anime_type":"tv","ids":{"imdb":"tt0131179","tmdb":"30983"}},
            "2":{"title":"Late Show Season 2","anime_type":"ona","ids":{"tmdb":"555"}},
            "3":{"title":"A Film","anime_type":"movie","ids":{"imdb":"tt0000003"}}}}"""

        internal val LIVE_EXCERPT_JSON = """
            {"calendar":[
             {"simkl_id":2465711,"date":"2026-12-04T05:00:00Z","finale_type":null,"episode":{"season":1,"episode":5,"title":"One for the Money, Two for the Show","runtime":54,"url":"https://simkl.com/tv/2465711/12-12-12/season-1/episode-5/"}},
             {"simkl_id":1361012,"date":"2026-12-05T00:00:00Z","finale_type":null,"episode":{"season":11,"episode":10,"title":"5th November 1972","runtime":60,"url":"https://simkl.com/tv/1361012/the-big-match-revisited/season-11/episode-10/"}},
             {"simkl_id":3338227,"date":"2026-12-12T05:00:00Z","finale_type":null,"episode":{"season":2026,"episode":1,"title":"Highlights","runtime":null,"url":"https://simkl.com/tv/3338227/capitals-jingle-bell-ball/season-2026/episode-1/"}}],
             "metadata":{
             "2465711":{"title":"12 12 12","poster":"20/2057056587c85987cd","fanart":"20/2059544517b3814067","ids":{"simkl_id":2465711,"imdb":"tt32375763","tmdb":"254630","tvdb":"450094"},"status":"ongoing","genres":["Action","Crime","Drama","Thriller"],"total_episodes":8,"network":"Apple TV"},
             "1361012":{"title":"The Big Match Revisited","poster":"98/984345825ccf2ab95","fanart":"98/9843460fd79e15a7c","ids":{"simkl_id":1361012,"tvdb":"382920"},"status":"ongoing","genres":["Sport"],"total_episodes":213,"network":"ITV4"},
             "3338227":{"title":"Capital's Jingle Bell Ball","poster":"21/211979015b9435e951","fanart":"21/21197905e59c87fe55","ids":{"simkl_id":3338227,"tvdb":"321493"},"status":"ongoing","genres":["Musical"],"total_episodes":67,"network":"ITV1"}}}
        """.trimIndent()

        // Jeopardy! and The Simpsons rows verbatim from the live 2026-12-12 feed; "Date Only" is synthetic
        // (the feed carries no bare dates, but the parser keeps them as all-day).
        private val HOUSEHOLD_EXCERPT_JSON = """
            {"calendar":[
             {"simkl_id": 6754, "date": "2026-12-12T00:00:00Z", "finale_type": null, "episode": {"season": 2026, "episode": 212, "title": "Michael Land, Katie Choi, Adam Kelsey", "runtime": 20, "url": "https://simkl.com/tv/6754/jeopardy/season-2026/episode-212/"}},
             {"simkl_id": 1218, "date": "2026-12-14T01:00:00Z", "finale_type": null, "episode": {"season": 38, "episode": 11, "title": "Bog", "runtime": 23, "url": "https://simkl.com/tv/1218/the-simpsons/season-38/episode-11/"}},
             {"simkl_id": 777, "date": "2026-12-13", "finale_type": null, "episode": {"season": 1, "episode": 1, "title": "Pilot", "runtime": null, "url": "https://simkl.com/tv/777/date-only/season-1/episode-1/"}}],
             "metadata":{
             "6754":{"title":"Jeopardy!","ids":{"simkl_id":6754,"imdb":"tt0159881","tmdb":"2912","tvdb":"77075"},"network":"Syndication"},
             "1218":{"title":"The Simpsons","ids":{"simkl_id":1218,"imdb":"tt0096697","tmdb":"456","tvdb":"71663"},"network":"FOX"},
             "777":{"title":"Date Only","ids":{"simkl_id":777,"tmdb":"777"}}}}
        """.trimIndent()

        internal val LIVE_EXCERPT_ALL_MATCHABLE_JSON = """
            {"calendar":[
             {"simkl_id":2465711,"date":"2026-12-04T05:00:00Z","finale_type":null,"episode":{"season":1,"episode":5,"title":"One for the Money, Two for the Show","runtime":54,"url":"https://simkl.com/tv/2465711/12-12-12/season-1/episode-5/"}},
             {"simkl_id":1361012,"date":"2026-12-05T00:00:00Z","finale_type":null,"episode":{"season":11,"episode":10,"title":"5th November 1972","runtime":60,"url":"https://simkl.com/tv/1361012/the-big-match-revisited/season-11/episode-10/"}},
             {"simkl_id":3338227,"date":"2026-12-12T05:00:00Z","finale_type":null,"episode":{"season":2026,"episode":1,"title":"Highlights","runtime":null,"url":"https://simkl.com/tv/3338227/capitals-jingle-bell-ball/season-2026/episode-1/"}}],
             "metadata":{
             "2465711":{"title":"12 12 12","poster":"20/2057056587c85987cd","fanart":"20/2059544517b3814067","ids":{"simkl_id":2465711,"imdb":"tt32375763","tmdb":"254630","tvdb":"450094"},"status":"ongoing","genres":["Action","Crime","Drama","Thriller"],"total_episodes":8,"network":"Apple TV"},
             "1361012":{"title":"The Big Match Revisited","poster":"98/984345825ccf2ab95","fanart":"98/9843460fd79e15a7c","ids":{"simkl_id":1361012,"imdb":"tt0068049","tvdb":"382920"},"status":"ongoing","genres":["Sport"],"total_episodes":213,"network":"ITV4"},
             "3338227":{"title":"Capital's Jingle Bell Ball","poster":"21/211979015b9435e951","fanart":"21/21197905e59c87fe55","ids":{"simkl_id":3338227,"tmdb":"998877","tvdb":"321493"},"status":"ongoing","genres":["Musical"],"total_episodes":67,"network":"ITV1"}}}
        """.trimIndent()
    }
}
