package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.domain.model.WatchProgress
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W1d: what Continue Watching, Up next and the watched marks read from a WeTrakr snapshot. */
class WeTrakrProjectionTest {

    private val movie = WeTrakrIds(wetrakr = 11, imdb = "tt0133093", tmdb = 603)
    private val show = WeTrakrIds(wetrakr = 22, imdb = "tt0944947", tmdb = 1399)

    private fun at(minute: Int) = Instant.ofEpochMilli(BASE + minute * 60_000L).toString()

    private fun playingMovie(percent: Double, minute: Int, ids: WeTrakrIds = movie) =
        WeTrakrPlaying(ids = ids, title = "The Matrix", progressPercent = percent, trackedAt = at(minute))

    private fun playingEpisode(season: Int, number: Int, percent: Double, minute: Int, showIds: WeTrakrIds = show) = WeTrakrPlaying(
        ids = WeTrakrIds(wetrakr = 900L + number), title = "Episode $number", show = WeTrakrShowRef(showIds, "Game of Thrones"),
        season = season, number = number, progressPercent = percent, trackedAt = at(minute)
    )

    private fun watched(season: Int, number: Int, minute: Int, showIds: WeTrakrIds = show) =
        WeTrakrWatchedEpisode(showId = showIds.wetrakr, showIds = showIds, season = season, number = number, lastWatchedAt = at(minute))

    private fun showEntry(status: WeTrakrStatus, ids: WeTrakrIds = show) =
        status to listOf(WeTrakrListEntry(WeTrakrMediaType.SHOW, ids, "Game of Thrones"))

    @Test
    fun `a playing entry under 90 percent is a resume point named by its IMDb id`() {
        val projected = projectWeTrakr(WeTrakrSnapshot(playing = listOf(playingMovie(42.5, 5), playingEpisode(1, 3, 30.0, 9))))

        assertEquals(listOf("tt0944947", "tt0133093"), projected.progress.map(WatchProgress::contentId))
        val episode = projected.progress.first()
        assertEquals("tt0944947:1:3", episode.videoId)
        assertEquals("Game of Thrones", episode.name)
        assertEquals("Episode 3", episode.episodeTitle)
        assertEquals(42.5f, projected.progress.last().progressPercent)
        assertEquals("wetrakr", episode.trackingProviderId)
    }

    @Test
    fun `an episode's own title never becomes the series name`() {
        val untitled = playingEpisode(1, 3, 30.0, 9).copy(show = WeTrakrShowRef(show, null))
        assertEquals("", projectWeTrakr(WeTrakrSnapshot(playing = listOf(untitled))).progress.single().name)
    }

    @Test
    fun `a playing entry at 90 percent or more is not a resume point`() {
        assertTrue(projectWeTrakr(WeTrakrSnapshot(playing = listOf(playingMovie(90.0, 5)))).progress.isEmpty())
    }

    @Test
    fun `a show dropped or on hold and a dropped movie hide their resume points and up next`() {
        val playing = listOf(playingEpisode(1, 3, 30.0, 9), playingMovie(40.0, 5))
        val episodes = listOf(watched(1, 2, 1))
        listOf(WeTrakrStatus.DROPPED, WeTrakrStatus.HOLD).forEach { status ->
            val projected = projectWeTrakr(WeTrakrSnapshot(watchedEpisodes = episodes, lists = mapOf(showEntry(status)), playing = playing))
            assertEquals(status.name, listOf("tt0133093"), projected.progress.map(WatchProgress::contentId))
            assertTrue(status.name, projected.nextUpSeeds.isEmpty())
        }
        val droppedMovie = WeTrakrStatus.DROPPED to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, movie, "The Matrix"))
        assertTrue(projectWeTrakr(WeTrakrSnapshot(lists = mapOf(droppedMovie), playing = listOf(playingMovie(40.0, 5)))).progress.isEmpty())
    }

    @Test
    fun `a pause watched over later is hidden, a pause after the latest play is a rewatch`() {
        val overtaken = WeTrakrSnapshot(watchedEpisodes = listOf(watched(1, 3, 20)), playing = listOf(playingEpisode(1, 3, 30.0, 9)))
        assertTrue(projectWeTrakr(overtaken).progress.isEmpty())

        val rewatch = projectWeTrakr(WeTrakrSnapshot(watchedEpisodes = listOf(watched(1, 3, 5)), playing = listOf(playingEpisode(1, 3, 30.0, 9))))
        assertEquals(1, rewatch.progress.size)
        assertEquals(30f, rewatch.episodeProgress.getValue("tt0944947").getValue(1 to 3).progressPercent)
    }

    @Test
    fun `compact watched rows with only WeTrakr ids are named through the list and playing rows`() {
        val bare = WeTrakrIds(wetrakr = 22)
        val projected = projectWeTrakr(
            WeTrakrSnapshot(
                watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(wetrakr = 11), at(3))),
                watchedEpisodes = listOf(watched(1, 1, 2, bare)),
                lists = mapOf(WeTrakrStatus.WATCHED to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, movie, "The Matrix"))),
                playing = listOf(playingEpisode(1, 2, 10.0, 4))
            )
        )

        assertEquals(setOf("tt0133093", "tmdb:603"), projected.watchedMovieIds)
        assertEquals(listOf("tt0133093" to null, "tt0944947" to 1), projected.watchedItems.map { it.contentId to it.season })
        assertEquals("The Matrix", projected.watchedItems.first().title)
    }

    @Test
    fun `a title with no IMDb, TMDB or TVDB id is left out`() {
        val projected = projectWeTrakr(
            WeTrakrSnapshot(watchedMovies = listOf(WeTrakrWatchedMovie(WeTrakrIds(wetrakr = 5), at(1))), playing = listOf(playingMovie(20.0, 2, WeTrakrIds(wetrakr = 5))))
        )
        assertTrue(projected.watchedItems.isEmpty())
        assertTrue(projected.progress.isEmpty())
    }

    @Test
    fun `TMDB then TVDB name a title without an IMDb id`() {
        val projected = projectWeTrakr(
            WeTrakrSnapshot(watchedEpisodes = listOf(watched(1, 1, 1, WeTrakrIds(tmdb = 1399)), watched(2, 1, 1, WeTrakrIds(tvdb = 121361))))
        )
        assertEquals(setOf("tmdb:1399", "tvdb:121361"), projected.watchedItems.map { it.contentId }.toSet())
    }

    @Test
    fun `up next starts from each show's latest watched regular episode`() {
        val projected = projectWeTrakr(WeTrakrSnapshot(watchedEpisodes = listOf(watched(1, 1, 1), watched(1, 2, 5), watched(0, 1, 9))))

        val seed = projected.nextUpSeeds.single()
        assertEquals(1 to 2, seed.season to seed.episode)
        assertEquals(100f, seed.progressPercent)
        assertEquals(setOf(0 to 1, 1 to 1, 1 to 2), projected.episodeProgress.getValue("tt0944947").keys)
    }

    @Test
    fun `an optimistic finished play is watched and leaves continue watching, a removal hides the title`() {
        val base = projectWeTrakr(WeTrakrSnapshot(playing = listOf(playingMovie(40.0, 5))))
        val finished = base.progress.single().copy(progressPercent = 100f, lastWatched = BASE + 600_000L)

        val marked = applyWeTrakrOptimistic(base, mapOf("tt0133093" to WeTrakrOptimistic(finished, 1L)))
        assertTrue(marked.progress.isEmpty())
        assertTrue("tt0133093" in marked.watchedMovieIds)

        val removed = applyWeTrakrOptimistic(base, mapOf("tt0133093" to WeTrakrOptimistic(null, 1L)))
        assertTrue(removed.progress.isEmpty())
        assertFalse("tt0133093" in removed.watchedMovieIds)
    }

    @Test
    fun `only IMDb, TMDB and TVDB content ids are matchable`() {
        assertFalse(isWeTrakrUnmatchable("tt0133093"))
        assertFalse(isWeTrakrUnmatchable("tmdb:603"))
        assertFalse(isWeTrakrUnmatchable("tvdb:121361"))
        assertTrue(isWeTrakrUnmatchable("kitsu:1376"))
        assertTrue(isWeTrakrUnmatchable("someaddon:abc"))
    }

    private companion object {
        const val BASE = 1_790_000_000_000L
    }
}
