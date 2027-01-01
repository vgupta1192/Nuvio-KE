package com.nuvio.tv.ui.screens.home

import android.content.Context
import android.content.res.Resources
import com.nuvio.tv.R
import com.nuvio.tv.core.calendar.CalendarCacheSnapshot
import com.nuvio.tv.core.calendar.CalendarLoadResult
import com.nuvio.tv.core.calendar.SimklCalendarEntry
import com.nuvio.tv.data.local.CachedNextUpItem
import com.nuvio.tv.data.local.toNextUpInfo
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.ContinueWatchingSortMode
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.components.ExpiringUrlBlacklist
import com.nuvio.tv.ui.navigation.continueWatchingClickRoute
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class ContinueWatchingPremiereTest {

    private val utc = ZoneOffset.UTC
    private val nowMs = Instant.parse("2026-12-05T15:00:00Z").toEpochMilli()

    @Test
    fun `emits flagged premiere NextUp when both calendarEnabled and showUnairedNextUp are true`() {
        val items = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(librarySeries("tt1000001", "New Sci-Fi")),
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(timedS1E1("tt1000001", "2026-12-08T21:00:00Z")),
            dismissedNextUp = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(1, items.size)
        val info = items.single().info
        assertEquals("tt1000001", info.contentId)
        assertEquals("series", info.contentType)
        assertEquals("New Sci-Fi", info.name)
        assertEquals("", info.videoId)
        assertEquals(1, info.season)
        assertEquals(1, info.episode)
        assertFalse(info.hasAired)
        assertTrue(info.isPremiere)
        assertFalse(info.isReleaseAlert)
        assertFalse(info.isNewSeasonRelease)
        assertNull(info.seedSeason)
        assertNull(info.seedEpisode)
        assertEquals("2026-12-08T21:00:00Z", info.released)
    }

    @Test
    fun `showUnairedNextUp false hides unaired premiere cards while allowing aired S1E1 as normal NextUp`() {
        val items = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = false,
            libraryEntries = listOf(
                librarySeries("tt1000001", "Unaired Premiere"),
                librarySeries("tt1000002", "Aired Premiere")
            ),
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(
                timedS1E1("tt1000001", "2026-12-08T21:00:00Z"),
                timedS1E1("tt1000002", "2026-12-04T21:00:00Z")
            ),
            dismissedNextUp = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertEquals(1, items.size)
        val aired = items.single().info
        assertEquals("tt1000002", aired.contentId)
        assertTrue(aired.hasAired)
        assertFalse(aired.isPremiere)
        assertFalse(aired.isReleaseAlert)
    }

    @Test
    fun `dismissedNextUp suppresses premiere card via bare contentId key`() {
        val visible = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(librarySeries("tt1000001", "Dismissed Show")),
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(timedS1E1("tt1000001", "2026-12-08T21:00:00Z")),
            dismissedNextUp = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )
        assertEquals(1, visible.size)
        // Pin what the options menu sends to nextUpDismissKey(contentId, season(), episode()).
        assertNull(visible.single().season())
        assertNull(visible.single().episode())

        val dismissed = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(librarySeries("tt1000001", "Dismissed Show")),
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(timedS1E1("tt1000001", "2026-12-08T21:00:00Z")),
            dismissedNextUp = setOf("tt1000001"),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        assertTrue(dismissed.isEmpty())
    }

    @Test
    fun `cold-start gate drops calendar premieres when calendarEnabled is off and unaired when showUnairedNextUp is off`() {
        val unairedPremiere = NextUpInfo(
            contentId = "tt1000001",
            contentType = "series",
            name = "Unaired Premiere",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            hasAired = false,
            lastWatched = nowMs,
            sortTimestamp = -nowMs,
            isPremiere = true
        )
        val airedPremiere = unairedPremiere.copy(
            contentId = "tt1000002",
            hasAired = true,
            isPremiere = false,
            sortTimestamp = nowMs
        )
        val ordinaryNextUp = NextUpInfo(
            contentId = "tt1000003",
            contentType = "series",
            name = "Ordinary Show",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "tt1000003:1:2",
            season = 1,
            episode = 2,
            episodeTitle = "Ep 2",
            thumbnail = null,
            hasAired = true,
            lastWatched = nowMs,
            sortTimestamp = nowMs,
            isPremiere = false,
            seedSeason = 1,
            seedEpisode = 1
        )

        assertFalse(unairedPremiere.shouldIncludeAtColdStart(calendarEnabled = false, showUnairedNextUp = true))
        assertFalse(unairedPremiere.shouldIncludeAtColdStart(calendarEnabled = true, showUnairedNextUp = false))
        assertTrue(unairedPremiere.shouldIncludeAtColdStart(calendarEnabled = true, showUnairedNextUp = true))

        assertFalse(airedPremiere.shouldIncludeAtColdStart(calendarEnabled = false, showUnairedNextUp = true))
        assertTrue(airedPremiere.shouldIncludeAtColdStart(calendarEnabled = true, showUnairedNextUp = false))

        assertTrue(ordinaryNextUp.shouldIncludeAtColdStart(calendarEnabled = false, showUnairedNextUp = false))
        assertTrue(ordinaryNextUp.shouldIncludeAtColdStart(calendarEnabled = true, showUnairedNextUp = true))
    }

    @Test
    fun `calendar refresh bump requires persisted changed entries on the active profile`() {
        val initialEntry = timedS1E1("tt1000001", "2026-12-08T21:00:00Z")
        val updatedEntry = timedS1E1("tt1000002", "2026-12-10T21:00:00Z")
        val previous = listOf(initialEntry)

        val changedSnapshot = CalendarCacheSnapshot(
            fetchedAtEpochMs = nowMs,
            horizonEndEpochMs = nowMs + 86_400_000L,
            entries = listOf(updatedEntry)
        )
        val unchangedSnapshot = CalendarCacheSnapshot(
            fetchedAtEpochMs = nowMs,
            horizonEndEpochMs = nowMs + 86_400_000L,
            entries = listOf(initialEntry)
        )

        assertFalse(shouldTriggerCalendarRefreshBump(null, previous, activeProfileId = 1, pipelineProfileId = 1))
        assertFalse(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Error(IllegalStateException("offline"), changedSnapshot),
                previous,
                activeProfileId = 1,
                pipelineProfileId = 1
            )
        )
        // Realistic disk-write failure: entries differ from disk cache, persisted = false -> must NOT bump.
        assertFalse(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Ready(changedSnapshot, fromCache = false, stale = false, persisted = false),
                previous,
                activeProfileId = 1,
                pipelineProfileId = 1
            )
        )
        // Persisted unchanged entries -> no redundant cycle.
        assertFalse(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Ready(unchangedSnapshot, fromCache = false, stale = false, persisted = true),
                previous,
                activeProfileId = 1,
                pipelineProfileId = 1
            )
        )
        // Stale profile after a profile switch -> must NOT bump.
        assertFalse(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Ready(changedSnapshot, fromCache = false, stale = false, persisted = true),
                previous,
                activeProfileId = 2,
                pipelineProfileId = 1
            )
        )
        // Persisted changed entries from network on active profile -> bumps.
        assertTrue(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Ready(changedSnapshot, fromCache = false, stale = false, persisted = true),
                previous,
                activeProfileId = 1,
                pipelineProfileId = 1
            )
        )
        // Mutex-race case: another caller persisted fresh entries between readCache and getOrRefresh -> bumps.
        assertTrue(
            shouldTriggerCalendarRefreshBump(
                CalendarLoadResult.Ready(changedSnapshot, fromCache = true, stale = false, persisted = true),
                previous,
                activeProfileId = 1,
                pipelineProfileId = 1
            )
        )
    }

    @Test
    fun `toFreshNextUpInfo keeps already-aired cached premiere non-alert with positive sortTimestamp`() {
        val airMs = Instant.parse("2026-12-04T21:00:00Z").toEpochMilli()
        val cachedAiredPremiere = CachedNextUpItem(
            contentId = "tt1000009",
            contentType = "series",
            name = "Already Aired Premiere",
            poster = null,
            backdrop = "https://example.com/bd.jpg",
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            released = "2026-12-04T21:00:00Z",
            hasAired = true,
            lastWatched = airMs,
            sortTimestamp = airMs,
            releaseTimestamp = airMs,
            isPremiere = false,
            seedSeason = null,
            seedEpisode = null
        )

        val fresh = cachedAiredPremiere.toFreshNextUpInfo(nowMs = nowMs, zoneId = utc)
        assertTrue(fresh.hasAired)
        assertFalse(fresh.isPremiere)
        assertFalse(fresh.isReleaseAlert)
        assertFalse(fresh.isNewSeasonRelease)
        assertEquals(airMs, fresh.sortTimestamp)
    }

    @Test
    fun `date-only premiere on air day stays unaired premiere after cache round-trip and shows TODAY chip`() {
        val zone = java.time.ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val airDayTenAmMs = today.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val nextDayMs = today.plusDays(1).atTime(1, 0).atZone(zone).toInstant().toEpochMilli()
        val dateOnlyEntry = SimklCalendarEntry(
            simklId = 42L,
            imdbId = "tt1000010",
            tmdbId = null,
            showTitle = "Date Only Show",
            posterPath = null,
            fanartPath = null,
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            airInstantEpochMs = null,
            airDateIso = today.toString(),
            hasAirTime = false
        )

        val built = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(librarySeries("tt1000010", "Date Only Show")),
            watchProgress = emptyList(),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(dateOnlyEntry),
            dismissedNextUp = emptySet(),
            nowEpochMs = airDayTenAmMs,
            zoneId = zone
        )
        assertEquals(1, built.size)
        val blacklist = ExpiringUrlBlacklist(ttlMs = 60_000L, maxEntries = 16)
        val cached = built.toCachedNextUpSnapshot(blacklist).single()

        // Cold start at 10:00 local on air day: must still be an unaired premiere with negative sortTimestamp.
        val restoredAirDay = cached.toFreshNextUpInfo(nowMs = airDayTenAmMs, zoneId = zone)
        assertFalse(restoredAirDay.hasAired)
        assertTrue(restoredAirDay.isPremiere)
        assertTrue("Expected negative sortTimestamp, got ${restoredAirDay.sortTimestamp}", restoredAirDay.sortTimestamp < 0L)

        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.season_episode_format, 1, 1) } returns "S1 E1"
        every { context.getString(R.string.cw_premiere_today) } returns "Today"
        val card = buildContinueWatchingItem(
            item = ContinueWatchingItem.NextUp(restoredAirDay),
            useLandscapePosters = true,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )
        assertEquals("S1 E1", card.cornerLabel)
        assertEquals("TODAY", card.cornerLabelTrailing)
        assertEquals(CardChipTone.PREMIERE, card.cornerLabelTone)

        // The next local day: flips to an ordinary aired Next Up with positive sortTimestamp.
        val restoredNextDay = cached.toFreshNextUpInfo(nowMs = nextDayMs, zoneId = zone)
        assertTrue(restoredNextDay.hasAired)
        assertFalse(restoredNextDay.isPremiere)
        assertTrue("Expected positive sortTimestamp, got ${restoredNextDay.sortTimestamp}", restoredNextDay.sortTimestamp > 0L)
    }

    @Test
    fun `date-only premiere uses local zone rather than UTC across midnight in toFreshNextUpInfo and withRefreshedAiring`() {
        val laZone = java.time.ZoneId.of("America/Los_Angeles")
        // 2026-12-15 20:00 PST == 2026-12-16 04:00Z (UTC is already the next day).
        val airDayEveningLa = java.time.ZonedDateTime.of(2026, 12, 15, 20, 0, 0, 0, laZone).toInstant()
        val nextDayMorningLa = java.time.ZonedDateTime.of(2026, 12, 16, 0, 1, 0, 0, laZone).toInstant()
        val airDateStartMs = LocalDate.of(2026, 12, 15).atStartOfDay(laZone).toInstant().toEpochMilli()

        val cached = CachedNextUpItem(
            contentId = "tt1000011",
            contentType = "series",
            name = "West Coast Date-Only",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            released = "2026-12-15",
            hasAired = false,
            lastWatched = airDateStartMs,
            sortTimestamp = -airDateStartMs,
            releaseTimestamp = airDateStartMs,
            isPremiere = true
        )

        // toFreshNextUpInfo at 20:00 LA (04:00Z next day): still unaired premiere in LA.
        val freshEvening = cached.toFreshNextUpInfo(nowMs = airDayEveningLa.toEpochMilli(), zoneId = laZone)
        assertFalse(freshEvening.hasAired)
        assertTrue(freshEvening.isPremiere)
        assertEquals(-airDateStartMs, freshEvening.sortTimestamp)

        // toFreshNextUpInfo at 00:01 LA next day: aired ordinary NextUp.
        val freshNextDay = cached.toFreshNextUpInfo(nowMs = nextDayMorningLa.toEpochMilli(), zoneId = laZone)
        assertTrue(freshNextDay.hasAired)
        assertFalse(freshNextDay.isPremiere)
        assertEquals(airDateStartMs, freshNextDay.sortTimestamp)

        // NextUpInfo.withRefreshedAiring agrees in both instants.
        val info = cached.toNextUpInfo()
        val refreshedEvening = info.withRefreshedAiring(Clock.fixed(airDayEveningLa, laZone))
        assertFalse(refreshedEvening.hasAired)
        assertTrue(refreshedEvening.isPremiere)
        assertEquals(-airDateStartMs, refreshedEvening.sortTimestamp)

        val refreshedNextDay = info.withRefreshedAiring(Clock.fixed(nextDayMorningLa, laZone))
        assertTrue(refreshedNextDay.hasAired)
        assertFalse(refreshedNextDay.isPremiere)
        assertEquals(airDateStartMs, refreshedNextDay.sortTimestamp)
    }

    @Test
    fun `withRefreshedAiring falls back to parsed timed instant when releaseTimestamp is null`() {
        val airInstant = Instant.parse("2026-12-15T21:00:00Z")
        val info = NextUpInfo(
            contentId = "tt1000012",
            contentType = "series",
            name = "Null ReleaseTimestamp Premiere",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            released = "2026-12-15T21:00:00Z",
            hasAired = false,
            lastWatched = airInstant.toEpochMilli(),
            sortTimestamp = -airInstant.toEpochMilli(),
            releaseTimestamp = null,
            isPremiere = true
        )

        val afterAir = info.withRefreshedAiring(Clock.fixed(airInstant.plusSeconds(60), utc))
        assertTrue(afterAir.hasAired)
        assertFalse(afterAir.isPremiere)
        assertEquals(airInstant.toEpochMilli(), afterAir.sortTimestamp)
    }

    @Test
    fun `toFreshNextUpInfo and withRefreshedAiring clear isPremiere once aired without raising release alert`() {
        val airMs = Instant.parse("2026-12-08T21:00:00Z").toEpochMilli()
        val cached = CachedNextUpItem(
            contentId = "tt1000001",
            contentType = "series",
            name = "Premiere Show",
            poster = null,
            backdrop = "https://example.com/bd.jpg",
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            released = "2026-12-08T21:00:00Z",
            hasAired = false,
            lastWatched = airMs,
            sortTimestamp = -airMs,
            releaseTimestamp = airMs,
            isPremiere = true
        )

        // Before air time: stays unaired premiere with negative sortTimestamp and preserved releaseTimestamp
        val beforeAir = cached.toFreshNextUpInfo(nowMs = airMs - 60_000L)
        assertFalse(beforeAir.hasAired)
        assertTrue(beforeAir.isPremiere)
        assertFalse(beforeAir.isReleaseAlert)
        assertEquals(-airMs, beforeAir.sortTimestamp)
        assertEquals(airMs, beforeAir.releaseTimestamp)

        // After air time: ordinary NextUp, no premiere badge, no release alert (D8), sorts by air time
        val afterAir = cached.toFreshNextUpInfo(nowMs = airMs + 60_000L)
        assertTrue(afterAir.hasAired)
        assertFalse(afterAir.isPremiere)
        assertFalse(afterAir.isReleaseAlert)
        assertFalse(afterAir.isNewSeasonRelease)
        assertEquals(airMs, afterAir.sortTimestamp)
        assertEquals(airMs, afterAir.releaseTimestamp)

        // NextUpInfo.withRefreshedAiring transitions identically
        val beforeClock = Clock.fixed(Instant.ofEpochMilli(airMs - 60_000L), utc)
        val afterClock = Clock.fixed(Instant.ofEpochMilli(airMs + 60_000L), utc)
        val initialInfo = cached.toNextUpInfo()
        val refreshedBefore = initialInfo.withRefreshedAiring(beforeClock)
        assertTrue(refreshedBefore.isPremiere)
        assertEquals(-airMs, refreshedBefore.sortTimestamp)
        val refreshedAfter = initialInfo.withRefreshedAiring(afterClock)
        assertTrue(refreshedAfter.hasAired)
        assertFalse(refreshedAfter.isPremiere)
        assertFalse(refreshedAfter.isReleaseAlert)
        assertEquals(airMs, refreshedAfter.sortTimestamp)
    }

    @Test
    fun `toCachedNextUpSnapshot round-trips isPremiere`() {
        val airMs = Instant.parse("2026-12-08T21:00:00Z").toEpochMilli()
        val premiereItem = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt1000001",
                contentType = "series",
                name = "Premiere Show",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "Pilot",
                thumbnail = null,
                released = "2026-12-08T21:00:00Z",
                hasAired = false,
                lastWatched = airMs,
                sortTimestamp = airMs,
                releaseTimestamp = airMs,
                isPremiere = true
            )
        )
        val blacklist = ExpiringUrlBlacklist(ttlMs = 60_000L, maxEntries = 16)
        val snapshot = listOf<ContinueWatchingItem>(premiereItem).toCachedNextUpSnapshot(blacklist)
        assertEquals(1, snapshot.size)
        assertTrue(snapshot.single().isPremiere)
        assertTrue(snapshot.single().toNextUpInfo().isPremiere)
    }

    @Test
    fun `premiere cards follow SPLIT_UPCOMING and STREAMING_STYLE ordering`() {
        val inProgress = ContinueWatchingItem.InProgress(
            progress = WatchProgress(
                contentId = "tt0000001",
                contentType = "series",
                name = "Watching Now",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt0000001:1:3",
                season = 1,
                episode = 3,
                episodeTitle = "Ep 3",
                position = 500L,
                duration = 2000L,
                lastWatched = nowMs - 1_000L,
                progressPercent = 25f
            )
        )
        val premieres = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(
                librarySeries("tt1000001", "Later Premiere"),
                librarySeries("tt1000002", "Sooner Premiere"),
                librarySeries("tt1000003", "Already Aired Premiere")
            ),
            watchProgress = listOf(inProgress.progress),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(
                timedS1E1("tt1000001", "2026-12-18T21:00:00Z"),
                timedS1E1("tt1000002", "2026-12-08T21:00:00Z"),
                timedS1E1("tt1000003", "2026-12-04T21:00:00Z")
            ),
            dismissedNextUp = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        val splitMerged = mergeContinueWatchingItems(
            inProgressItems = listOf(inProgress),
            nextUpItems = premieres,
            mode = ContinueWatchingSortMode.SPLIT_UPCOMING
        )
        val (main, upcoming) = splitUpcomingItems(splitMerged, ContinueWatchingSortMode.SPLIT_UPCOMING)
        assertEquals(listOf("tt0000001", "tt1000003"), main.map(::contentIdOf))
        assertEquals(listOf("tt1000002", "tt1000001"), upcoming.map(::contentIdOf))

        val streamingMerged = mergeContinueWatchingItems(
            inProgressItems = listOf(inProgress),
            nextUpItems = premieres,
            mode = ContinueWatchingSortMode.STREAMING_STYLE
        )
        assertEquals(
            listOf("tt0000001", "tt1000003", "tt1000002", "tt1000001"),
            streamingMerged.map(::contentIdOf)
        )
    }

    @Test
    fun `DEFAULT mode sorts in-progress and aired items above unaired premieres in soonest-first air order`() {
        val inProgress = ContinueWatchingItem.InProgress(
            progress = WatchProgress(
                contentId = "tt0000001",
                contentType = "series",
                name = "Watching Now",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt0000001:1:3",
                season = 1,
                episode = 3,
                episodeTitle = "Ep 3",
                position = 500L,
                duration = 2000L,
                lastWatched = nowMs - 1_000L,
                progressPercent = 25f
            )
        )
        val premieres = buildCalendarPremiereNextUpItems(
            calendarEnabled = true,
            showUnairedNextUp = true,
            libraryEntries = listOf(
                librarySeries("tt1000001", "Later Premiere"),
                librarySeries("tt1000002", "Sooner Premiere"),
                librarySeries("tt1000003", "Already Aired Premiere")
            ),
            watchProgress = listOf(inProgress.progress),
            watchedItems = emptyList(),
            nextUpSeeds = emptyList(),
            calendarEntries = listOf(
                timedS1E1("tt1000001", "2026-12-18T21:00:00Z"),
                timedS1E1("tt1000002", "2026-12-08T21:00:00Z"),
                timedS1E1("tt1000003", "2026-12-04T21:00:00Z")
            ),
            dismissedNextUp = emptySet(),
            nowEpochMs = nowMs,
            zoneId = utc
        )

        val defaultMerged = mergeContinueWatchingItems(
            inProgressItems = listOf(inProgress),
            nextUpItems = premieres,
            mode = ContinueWatchingSortMode.DEFAULT
        )
        // In-progress and aired items sort above unaired premieres; unaired premieres sort soonest-first.
        assertEquals(
            listOf("tt0000001", "tt1000003", "tt1000002", "tt1000001"),
            defaultMerged.map(::contentIdOf)
        )
        // SPLIT_UPCOMING preserves the same relative order before splitting upcoming into its own row.
        val splitMerged = mergeContinueWatchingItems(
            inProgressItems = listOf(inProgress),
            nextUpItems = premieres,
            mode = ContinueWatchingSortMode.SPLIT_UPCOMING
        )
        assertEquals(
            listOf("tt0000001", "tt1000003", "tt1000002", "tt1000001"),
            splitMerged.map(::contentIdOf)
        )
    }

    @Test
    fun `firstCwPrefetchTarget skips leading premiere items and picks first playable item`() {
        val unairedPremiere = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt1000001",
                contentType = "series",
                name = "Unaired Premiere",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "Pilot",
                thumbnail = null,
                hasAired = false,
                lastWatched = nowMs + 10_000L,
                sortTimestamp = nowMs + 10_000L,
                isPremiere = true
            )
        )
        val airedBlankPremiere = ContinueWatchingItem.NextUp(
            unairedPremiere.info.copy(
                contentId = "tt1000002",
                hasAired = true,
                isPremiere = false,
                videoId = ""
            )
        )
        val playableInProgress = ContinueWatchingItem.InProgress(
            progress = WatchProgress(
                contentId = "tt0000001",
                contentType = "series",
                name = "Watching Now",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt0000001:1:3",
                season = 1,
                episode = 3,
                episodeTitle = "Ep 3",
                position = 500L,
                duration = 2000L,
                lastWatched = nowMs - 1_000L,
                progressPercent = 25f
            )
        )

        val target = firstCwPrefetchTarget(listOf(unairedPremiere, airedBlankPremiere, playableInProgress))
        assertEquals("tt0000001:1:3", target?.videoId)
        assertEquals("tt0000001", target?.contentId)

        assertNull(firstCwPrefetchTarget(listOf(unairedPremiere, airedBlankPremiere)))
    }

    @Test
    fun `real NextUp and premiere for the same series collapse to one card keeping the real NextUp`() {
        val realNextUp = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt7000001",
                contentType = "series",
                name = "Real Next Up",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt7000001:1:2",
                season = 1,
                episode = 2,
                episodeTitle = "Episode 2",
                thumbnail = null,
                hasAired = true,
                lastWatched = nowMs - 5_000L,
                sortTimestamp = nowMs - 5_000L,
                isPremiere = false,
                seedSeason = 1,
                seedEpisode = 1
            )
        )
        val premiere = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt7000001",
                contentType = "series",
                name = "Premiere Duplicate",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "Pilot",
                thumbnail = null,
                hasAired = false,
                lastWatched = nowMs + 10_000L,
                sortTimestamp = nowMs + 10_000L,
                isPremiere = true,
                seedSeason = null,
                seedEpisode = null
            )
        )

        val merged = mergeContinueWatchingItems(
            inProgressItems = emptyList(),
            nextUpItems = listOf(realNextUp, premiere),
            mode = ContinueWatchingSortMode.DEFAULT
        )
        assertEquals(1, merged.size)
        val retained = (merged.single() as ContinueWatchingItem.NextUp).info
        assertEquals("tt7000001:1:2", retained.videoId)
        assertEquals(2, retained.episode)
        assertFalse(retained.isPremiere)
    }

    @Test
    fun `cached premiere predicate flags unaired and aired blank-videoId items but not seeded NextUp`() {
        val unairedPremiere = CachedNextUpItem(
            contentId = "tt8000001",
            contentType = "series",
            name = "Unaired Premiere",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "",
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            thumbnail = null,
            hasAired = false,
            lastWatched = nowMs,
            sortTimestamp = nowMs,
            isPremiere = true,
            seedSeason = null,
            seedEpisode = null
        )
        val airedPremiere = unairedPremiere.copy(
            contentId = "tt8000002",
            hasAired = true,
            isPremiere = false
        )
        val ordinaryNextUp = unairedPremiere.copy(
            contentId = "tt8000003",
            videoId = "tt8000003:1:2",
            episode = 2,
            hasAired = true,
            isPremiere = false,
            seedSeason = 1,
            seedEpisode = 1
        )

        assertTrue(unairedPremiere.isCalendarPremiereItem())
        assertTrue(airedPremiere.isCalendarPremiereItem())
        assertFalse(ordinaryNextUp.isCalendarPremiereItem())
    }

    @Test
    fun `formats D7 chip countdown and D8 hero dot line with and without air time`() {
        val today = LocalDate.of(2026, 12, 15)
        val inDays: (Int) -> String = { d -> if (d == 1) "In 1 day" else "In $d days" }

        assertEquals(
            "Today",
            formatPremiereChipCountdown("2026-12-15T21:00:00Z", today, utc, "Today", inDays)
        )
        assertEquals(
            "In 3 days",
            formatPremiereChipCountdown("2026-12-18T21:00:00Z", today, utc, "Today", inDays)
        )
        assertEquals(
            "In 1 day",
            formatPremiereChipCountdown("2026-12-16", today, utc, "Today", inDays)
        )

        assertEquals(
            "Premieres today · 21:00",
            formatPremiereHeroLine(
                releasedIso = "2026-12-15T21:00:00Z",
                today = today,
                zoneId = utc,
                locale = Locale.UK,
                todayWithTime = { t -> "Premieres today · $t" },
                todayNoTime = "Premieres today",
                onDateWithTime = { d, t -> "Premieres $d · $t" },
                onDateNoTime = { d -> "Premieres $d" }
            )
        )
        assertEquals(
            "Premieres today",
            formatPremiereHeroLine(
                releasedIso = "2026-12-15",
                today = today,
                zoneId = utc,
                locale = Locale.UK,
                todayWithTime = { t -> "Premieres today · $t" },
                todayNoTime = "Premieres today",
                onDateWithTime = { d, t -> "Premieres $d · $t" },
                onDateNoTime = { d -> "Premieres $d" }
            )
        )
        assertEquals(
            "Premieres Fri 18 Dec · 21:00",
            formatPremiereHeroLine(
                releasedIso = "2026-12-18T21:00:00Z",
                today = today,
                zoneId = utc,
                locale = Locale.UK,
                todayWithTime = { t -> "Premieres today · $t" },
                todayNoTime = "Premieres today",
                onDateWithTime = { d, t -> "Premieres $d · $t" },
                onDateNoTime = { d -> "Premieres $d" }
            )
        )
        assertEquals(
            "Premieres Fri 18 Dec",
            formatPremiereHeroLine(
                releasedIso = "2026-12-18",
                today = today,
                zoneId = utc,
                locale = Locale.UK,
                todayWithTime = { t -> "Premieres today · $t" },
                todayNoTime = "Premieres today",
                onDateWithTime = { d, t -> "Premieres $d · $t" },
                onDateNoTime = { d -> "Premieres $d" }
            )
        )
        // Zoneless LocalDateTime honours the caller's zoneId instead of shifting via systemDefault().
        for (zone in listOf(java.time.ZoneId.of("Pacific/Kiritimati"), java.time.ZoneId.of("Pacific/Pago_Pago"))) {
            assertEquals(
                "Premieres today · 21:00",
                formatPremiereHeroLine(
                    releasedIso = "2026-12-15T21:00:00",
                    today = today,
                    zoneId = zone,
                    locale = Locale.UK,
                    todayWithTime = { t -> "Premieres today · $t" },
                    todayNoTime = "Premieres today",
                    onDateWithTime = { d, t -> "Premieres $d · $t" },
                    onDateNoTime = { d -> "Premieres $d" }
                )
            )
        }
    }

    @Test
    fun `formatPremiereChipCountdown returns null for missing or invalid date and card falls back to bare episode code`() {
        val today = LocalDate.of(2026, 12, 15)
        val inDays: (Int) -> String = { d -> "In $d days" }

        assertNull(formatPremiereChipCountdown(null, today, utc, "Today", inDays))
        assertNull(formatPremiereChipCountdown("not-a-date", today, utc, "Today", inDays))

        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.season_episode_format, 1, 1) } returns "S1 E1"

        val premiereWithoutDate = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt6000001",
                contentType = "series",
                name = "No Date Premiere",
                poster = null,
                backdrop = "https://example.com/bd.jpg",
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "Pilot",
                thumbnail = null,
                released = null,
                hasAired = false,
                lastWatched = nowMs,
                sortTimestamp = nowMs,
                isPremiere = true
            )
        )

        val card = buildContinueWatchingItem(
            item = premiereWithoutDate,
            useLandscapePosters = true,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )

        assertEquals("S1 E1", card.cornerLabel)
        assertNull(card.cornerLabelTrailing)
        assertEquals(CardChipTone.DEFAULT, card.cornerLabelTone)
        // Spec 191 D1: no countdown, so a poster card falls back to the episode code.
        assertEquals(listOf(CardChip("S1 E1")), card.cornerChips(posterCard = true))
    }

    @Test
    fun `unaired premiere yields separate episode-code and countdown chips while aired premiere has no trailing chip`() {
        val resources = mockk<Resources>(relaxed = true)
        every { resources.getQuantityString(R.plurals.cw_premiere_in_days, 3, 3) } returns "In 3 days"
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns resources
        every { context.getString(R.string.season_episode_format, 1, 1) } returns "S1 E1"
        every { context.getString(R.string.cw_next_up) } returns "Next Up"

        val inThreeDaysIso = LocalDate.now().plusDays(3).toString()
        val unairedPremiere = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt6000002",
                contentType = "series",
                name = "Spring",
                poster = null,
                backdrop = "https://example.com/bd.jpg",
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "The Proposal",
                thumbnail = null,
                released = inThreeDaysIso,
                hasAired = false,
                lastWatched = nowMs,
                sortTimestamp = -nowMs,
                isPremiere = true
            )
        )
        val unairedCard = buildContinueWatchingItem(
            item = unairedPremiere,
            useLandscapePosters = true,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )
        assertEquals("S1 E1", unairedCard.cornerLabel)
        assertEquals("IN 3 DAYS", unairedCard.cornerLabelTrailing)
        // cornerLabelTone applies only to the trailing countdown chip; episode code stays as-built.
        assertEquals(CardChipTone.PREMIERE, unairedCard.cornerLabelTone)
        // Spec 191 D1: landscape keeps both chips; a poster card shows the countdown alone.
        assertEquals(
            listOf(CardChip("S1 E1"), CardChip("IN 3 DAYS", CardChipTone.PREMIERE)),
            unairedCard.cornerChips(posterCard = false)
        )
        assertEquals(listOf(CardChip("IN 3 DAYS", CardChipTone.PREMIERE)), unairedCard.cornerChips(posterCard = true))

        val airedPremiere = ContinueWatchingItem.NextUp(
            unairedPremiere.info.copy(
                hasAired = true,
                isPremiere = false,
                sortTimestamp = nowMs
            )
        )
        val airedCard = buildContinueWatchingItem(
            item = airedPremiere,
            useLandscapePosters = true,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )
        assertEquals("NEXT UP · S1 E1", airedCard.cornerLabel)
        assertNull(airedCard.cornerLabelTrailing)
        assertEquals(CardChipTone.DEFAULT, airedCard.cornerLabelTone)
        assertEquals(listOf(CardChip("NEXT UP · S1 E1")), airedCard.cornerChips(posterCard = false))
        assertEquals(listOf(CardChip("S1 E1")), airedCard.cornerChips(posterCard = true))
        // A non-CW card (Library shelf) sets no short label: a poster keeps its full label.
        assertEquals(
            listOf(CardChip("NEXT UP · S1 E1")),
            airedCard.copy(cornerLabelShort = null).cornerChips(posterCard = true)
        )
    }

    @Test
    fun `New Season release alert in Continue Watching keeps the as-built DEFAULT chip tone`() {
        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.season_episode_format, 2, 1) } returns "S2 E1"
        every { context.getString(R.string.cw_new_season) } returns "New Season"

        val newSeasonAlert = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt9000001",
                contentType = "series",
                name = "Returning Show",
                poster = null,
                backdrop = "https://example.com/bd.jpg",
                logo = null,
                videoId = "tt9000001:2:1",
                season = 2,
                episode = 1,
                episodeTitle = "Season 2 Premiere",
                thumbnail = null,
                hasAired = true,
                lastWatched = nowMs - 10_000L,
                sortTimestamp = nowMs - 1_000L,
                releaseTimestamp = nowMs - 1_000L,
                isReleaseAlert = true,
                isNewSeasonRelease = true,
                isPremiere = false,
                seedSeason = 1,
                seedEpisode = 10
            )
        )

        val card = buildContinueWatchingItem(
            item = newSeasonAlert,
            useLandscapePosters = true,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )

        assertEquals("NEW SEASON · S2 E1", card.cornerLabel)
        assertEquals(CardChipTone.DEFAULT, card.cornerLabelTone)
        assertEquals(listOf(CardChip("S2 E1")), card.cornerChips(posterCard = true))
    }

    @Test
    fun `poster card chips keep the episode code for in-progress series and none for movies (Spec 191 D1)`() {
        val context = mockk<Context>(relaxed = true)
        every { context.getString(R.string.season_episode_format, 2, 4) } returns "S2 E4"
        fun progress(type: String, season: Int?, episode: Int?) = ContinueWatchingItem.InProgress(
            WatchProgress(
                contentId = "tt7000001",
                contentType = type,
                name = "Sintel",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt7000001:2:4",
                season = season,
                episode = episode,
                episodeTitle = null,
                position = 600_000L,
                duration = 1_800_000L,
                lastWatched = nowMs
            )
        )
        fun card(item: ContinueWatchingItem) = buildContinueWatchingItem(
            item = item,
            useLandscapePosters = false,
            airsDateTemplate = "Airs %s",
            upcomingLabel = "Upcoming",
            context = context
        )

        val series = card(progress("series", 2, 4))
        assertEquals("S2 E4", series.cornerLabel)
        assertEquals(listOf(CardChip("S2 E4")), series.cornerChips(posterCard = true))
        assertEquals(listOf(CardChip("S2 E4")), series.cornerChips(posterCard = false))

        val movie = card(progress("movie", null, null))
        assertNull(movie.cornerLabel)
        assertNull(movie.cornerLabelShort)
        assertTrue(movie.cornerChips(posterCard = true).isEmpty())
    }

    @Test
    fun `premiere or blank-videoId NextUp click routes to Detail instead of Stream`() {
        val premiereItem = ContinueWatchingItem.NextUp(
            NextUpInfo(
                contentId = "tt1000001",
                contentType = "series",
                name = "Premiere Show",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "",
                season = 1,
                episode = 1,
                episodeTitle = "Pilot",
                thumbnail = null,
                hasAired = false,
                lastWatched = nowMs,
                sortTimestamp = nowMs,
                isPremiere = true
            )
        )
        val airedBlankVideoIdItem = ContinueWatchingItem.NextUp(
            premiereItem.info.copy(hasAired = true, isPremiere = false, videoId = "")
        )
        val regularItem = ContinueWatchingItem.NextUp(
            premiereItem.info.copy(hasAired = true, isPremiere = false, videoId = "tt1000001:1:1")
        )

        val premiereRoute = continueWatchingClickRoute(premiereItem)
        assertTrue("Expected detail route, got $premiereRoute", premiereRoute.startsWith("detail/"))
        assertTrue(premiereRoute.contains("tt1000001"))

        val blankVideoRoute = continueWatchingClickRoute(airedBlankVideoIdItem)
        assertTrue("Expected detail route, got $blankVideoRoute", blankVideoRoute.startsWith("detail/"))

        val streamRoute = continueWatchingClickRoute(regularItem)
        assertTrue("Expected stream route, got $streamRoute", streamRoute.startsWith("stream/"))
    }

    private fun contentIdOf(item: ContinueWatchingItem): String = when (item) {
        is ContinueWatchingItem.InProgress -> item.progress.contentId
        is ContinueWatchingItem.NextUp -> item.info.contentId
    }

    private fun librarySeries(id: String, name: String) = LibraryEntry(
        id = id,
        type = "series",
        name = name,
        poster = null,
        background = "https://example.com/backdrop/$id.jpg",
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        listedAt = 1_000L
    )

    private fun timedS1E1(imdbId: String, iso: String): SimklCalendarEntry {
        val instant = Instant.parse(iso)
        return SimklCalendarEntry(
            simklId = 1L,
            imdbId = imdbId,
            tmdbId = null,
            showTitle = "Show",
            posterPath = null,
            fanartPath = null,
            season = 1,
            episode = 1,
            episodeTitle = "Pilot",
            airInstantEpochMs = instant.toEpochMilli(),
            airDateIso = iso.substring(0, 10),
            hasAirTime = true
        )
    }
}
