package com.nuvio.tv.ui.screens.detail

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeasonEdgeNavigationTest {

    @Test
    fun `seasons sort ascending with specials last`() {
        assertEquals(listOf(1, 2, 3, 0), sortSeasonsSpecialsLast(listOf(0, 3, 1, 2)))
        assertEquals(listOf(1, 2, 0), sortSeasonsSpecialsLast(listOf(2, 0, 1, 2, 0)))
        assertEquals(listOf(0), sortSeasonsSpecialsLast(listOf(0)))
        assertEquals(emptyList<Int>(), sortSeasonsSpecialsLast(emptyList()))
    }

    @Test
    fun `next on last episode crosses to next season first episode`() {
        val result = resolveSeasonEdgeNavigation(
            seasons = listOf(1, 2, 3),
            currentSeason = 1,
            focusedEpisodeIndex = 7,
            episodeCount = 8,
            direction = EpisodeRowEdgeDirection.NEXT
        )
        assertEquals(SeasonEdgeNavigationTarget(season = 2, episodeTarget = SeasonEdgeEpisodeTarget.FIRST), result)
        assertEquals(0, result?.episodeTarget?.resolveIndex(episodeCount = 10))
    }

    @Test
    fun `previous on first episode crosses to previous season last episode`() {
        val result = resolveSeasonEdgeNavigation(
            seasons = listOf(1, 2, 3),
            currentSeason = 2,
            focusedEpisodeIndex = 0,
            episodeCount = 8,
            direction = EpisodeRowEdgeDirection.PREVIOUS
        )
        assertEquals(SeasonEdgeNavigationTarget(season = 1, episodeTarget = SeasonEdgeEpisodeTarget.LAST), result)
        assertEquals(9, result?.episodeTarget?.resolveIndex(episodeCount = 10))
    }

    @Test
    fun `middle episode does not cross in either direction`() {
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2, 3),
                currentSeason = 2,
                focusedEpisodeIndex = 3,
                episodeCount = 8,
                direction = EpisodeRowEdgeDirection.NEXT
            )
        )
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2, 3),
                currentSeason = 2,
                focusedEpisodeIndex = 3,
                episodeCount = 8,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
    }

    @Test
    fun `one-episode season crosses in both directions`() {
        val next = resolveSeasonEdgeNavigation(
            seasons = listOf(1, 2, 3),
            currentSeason = 2,
            focusedEpisodeIndex = 0,
            episodeCount = 1,
            direction = EpisodeRowEdgeDirection.NEXT
        )
        val previous = resolveSeasonEdgeNavigation(
            seasons = listOf(1, 2, 3),
            currentSeason = 2,
            focusedEpisodeIndex = 0,
            episodeCount = 1,
            direction = EpisodeRowEdgeDirection.PREVIOUS
        )
        assertEquals(SeasonEdgeNavigationTarget(season = 3, episodeTarget = SeasonEdgeEpisodeTarget.FIRST), next)
        assertEquals(SeasonEdgeNavigationTarget(season = 1, episodeTarget = SeasonEdgeEpisodeTarget.LAST), previous)
    }

    @Test
    fun `first season start and last season end do not wrap around`() {
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2, 3),
                currentSeason = 1,
                focusedEpisodeIndex = 0,
                episodeCount = 5,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2, 3),
                currentSeason = 3,
                focusedEpisodeIndex = 4,
                episodeCount = 5,
                direction = EpisodeRowEdgeDirection.NEXT
            )
        )
    }

    @Test
    fun `specials stay last in edge navigation order`() {
        val seasons = listOf(0, 2, 1)

        // First numbered season does not cross backward into specials.
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = seasons,
                currentSeason = 1,
                focusedEpisodeIndex = 0,
                episodeCount = 4,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
        // Last numbered season crosses forward into specials.
        assertEquals(
            SeasonEdgeNavigationTarget(season = 0, episodeTarget = SeasonEdgeEpisodeTarget.FIRST),
            resolveSeasonEdgeNavigation(
                seasons = seasons,
                currentSeason = 2,
                focusedEpisodeIndex = 3,
                episodeCount = 4,
                direction = EpisodeRowEdgeDirection.NEXT
            )
        )
        // Specials crosses backward into the last numbered season.
        assertEquals(
            SeasonEdgeNavigationTarget(season = 2, episodeTarget = SeasonEdgeEpisodeTarget.LAST),
            resolveSeasonEdgeNavigation(
                seasons = seasons,
                currentSeason = 0,
                focusedEpisodeIndex = 0,
                episodeCount = 2,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
        // Specials does not wrap forward.
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = seasons,
                currentSeason = 0,
                focusedEpisodeIndex = 1,
                episodeCount = 2,
                direction = EpisodeRowEdgeDirection.NEXT
            )
        )
    }

    @Test
    fun `empty or loading neighbouring season does not switch`() {
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2, 3),
                currentSeason = 1,
                focusedEpisodeIndex = 5,
                episodeCount = 6,
                direction = EpisodeRowEdgeDirection.NEXT,
                hasEpisodesInSeason = { it != 2 }
            )
        )
    }

    @Test
    fun `empty current season or invalid index returns null`() {
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2),
                currentSeason = 1,
                focusedEpisodeIndex = 0,
                episodeCount = 0,
                direction = EpisodeRowEdgeDirection.NEXT
            )
        )
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2),
                currentSeason = 1,
                focusedEpisodeIndex = -1,
                episodeCount = 4,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
        assertNull(
            resolveSeasonEdgeNavigation(
                seasons = listOf(1, 2),
                currentSeason = 99,
                focusedEpisodeIndex = 0,
                episodeCount = 4,
                direction = EpisodeRowEdgeDirection.PREVIOUS
            )
        )
    }

    @Test
    fun `resolveIndex handles empty, single, and multi-episode seasons`() {
        assertNull(SeasonEdgeEpisodeTarget.FIRST.resolveIndex(0))
        assertNull(SeasonEdgeEpisodeTarget.LAST.resolveIndex(0))
        assertEquals(0, SeasonEdgeEpisodeTarget.FIRST.resolveIndex(1))
        assertEquals(0, SeasonEdgeEpisodeTarget.LAST.resolveIndex(1))
        assertEquals(0, SeasonEdgeEpisodeTarget.FIRST.resolveIndex(6))
        assertEquals(5, SeasonEdgeEpisodeTarget.LAST.resolveIndex(6))
    }

    @Test
    fun `horizontal key mapping respects layout direction`() {
        assertEquals(EpisodeRowEdgeDirection.NEXT, horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_RIGHT, isRtl = false))
        assertEquals(EpisodeRowEdgeDirection.PREVIOUS, horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_LEFT, isRtl = false))
        assertEquals(EpisodeRowEdgeDirection.NEXT, horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_LEFT, isRtl = true))
        assertEquals(EpisodeRowEdgeDirection.PREVIOUS, horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_RIGHT, isRtl = true))
        assertNull(horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_UP, isRtl = false))
        assertNull(horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_DOWN, isRtl = true))
        assertNull(horizontalKeyToEdgeDirection(KeyEvent.KEYCODE_DPAD_CENTER, isRtl = false))
    }
}
