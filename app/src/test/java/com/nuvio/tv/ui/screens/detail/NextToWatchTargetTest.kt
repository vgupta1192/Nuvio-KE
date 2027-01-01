package com.nuvio.tv.ui.screens.detail

import android.content.Context
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaBehaviorHints
import com.nuvio.tv.domain.model.NextToWatch
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.airedRule
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Spec 203 L8-01 and L8-03: what Details' Play button targets, and what its source line prefetches. */
class NextToWatchTargetTest {

    private val context = mockk<Context>(relaxed = true)

    private fun ep(season: Int, episode: Int, daysFromNow: Long? = -30) = Video(
        id = "s${season}e$episode", title = "", thumbnail = null, overview = null,
        released = daysFromNow?.let { Instant.now().plus(it, ChronoUnit.DAYS).toString() },
        season = season, episode = episode
    )

    private fun progress(season: Int, episode: Int, percent: Float = 100f) = WatchProgress(
        contentId = "tt1", contentType = "series", name = "",
        poster = null, backdrop = null, logo = null,
        videoId = "s${season}e$episode", season = season, episode = episode, episodeTitle = null,
        position = percent.toLong(), duration = 100L, lastWatched = 0L, progressPercent = percent
    )

    private fun next(
        episodes: List<Video>,
        vararg progress: WatchProgress,
        rewatch: Boolean = false,
        default: Video? = null
    ): NextToWatch = buildNextToWatchFromLatestProgress(
        context = context,
        latestProgress = progress.lastOrNull(),
        episodes = episodes.filter { it.available != false },
        isAired = episodes.airedRule(),
        fallbackProgressMap = progress.associateBy { it.season!! to it.episode!! },
        metaId = "tt1",
        defaultEpisode = default,
        isRewatchMode = rewatch
    )

    @Test
    fun `with every aired episode watched the show is caught up on the last aired one`() {
        val episodes = listOf(ep(1, 1), ep(1, 2), ep(1, 3, daysFromNow = 7), ep(2, 1, daysFromNow = 90), ep(2, 2, daysFromNow = null))

        for (rewatch in listOf(false, true)) {
            val result = next(episodes, progress(1, 1), progress(1, 2), rewatch = rewatch)
            assertTrue(result.isCaughtUp)
            assertEquals("s1e2", result.nextVideoId)
        }
    }

    @Test
    fun `an undated episode of a season whose first episode is flagged unavailable is not offered`() {
        val episodes = listOf(ep(1, 1), ep(2, 1, daysFromNow = null).copy(available = false), ep(2, 2, daysFromNow = null))

        val result = next(episodes, progress(1, 1))
        assertTrue(result.isCaughtUp)
        assertEquals("s1e1", result.nextVideoId)
    }

    @Test
    fun `the next aired or undated episode is offered`() {
        assertEquals("s1e2", next(listOf(ep(1, 1), ep(1, 2)), progress(1, 1)).nextVideoId)
        assertEquals("s1e2", next(listOf(ep(1, 1), ep(1, 2, daysFromNow = null)), progress(1, 1)).nextVideoId)
        assertEquals("s1e2", next(listOf(ep(1, 1), ep(1, 2)), progress(1, 1), rewatch = true).nextVideoId)
    }

    @Test
    fun `a series with nothing aired keeps its first episode`() {
        val result = next(listOf(ep(1, 1, daysFromNow = 7), ep(1, 2, daysFromNow = 14)))

        assertFalse(result.isCaughtUp)
        assertEquals("s1e1", result.nextVideoId)
    }

    @Test
    fun `an unaired episode with playback progress still resumes`() {
        val episodes = listOf(ep(1, 1), ep(1, 2, daysFromNow = 1))
        val result = next(episodes, progress(1, 1), progress(1, 2, percent = 40f))

        assertTrue(result.isResume)
        assertEquals("s1e2", result.nextVideoId)
    }

    @Test
    fun `an unaired default episode is not the start target`() {
        val upcoming = ep(1, 2, daysFromNow = 7)

        assertEquals("s1e1", next(listOf(ep(1, 1), upcoming), default = upcoming).nextVideoId)
    }

    @Test
    fun `a film prefetches the id Play requests, a series its next episode, a caught-up show nothing`() {
        val film = meta(ContentType.MOVIE, defaultVideoId = "tt0133093")
        // The early prefetch has no next yet, the observer has one: both must give Play's id.
        for (next in listOf(null, target(videoId = "tmdb:603"))) {
            val prefetch = heroPrefetchTarget(film, next, hasSeasons = false)
            assertEquals("tt0133093", prefetch?.videoId)
            assertEquals("tmdb:603", prefetch?.contentId)
        }

        val series = meta(ContentType.SERIES, defaultVideoId = "other")
        val next = target(videoId = "s1e2", season = 1, episode = 2)
        assertEquals("s1e2", heroPrefetchTarget(series, next, hasSeasons = true)?.videoId)
        assertNull(heroPrefetchTarget(series, next.copy(isCaughtUp = true), hasSeasons = true))
    }

    private fun target(videoId: String, season: Int? = null, episode: Int? = null) = NextToWatch(
        watchProgress = null, isResume = false, nextVideoId = videoId,
        nextSeason = season, nextEpisode = episode, displayText = ""
    )

    private fun meta(type: ContentType, defaultVideoId: String) = Meta(
        id = "tmdb:603", type = type, name = "", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(),
        videos = emptyList(), links = emptyList(), country = null, awards = null, language = null,
        behaviorHints = MetaBehaviorHints(defaultVideoId = defaultVideoId)
    )
}
