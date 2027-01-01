package com.nuvio.tv.ui.navigation

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Spec 164 P5 (Arshad 404603cb): a restored player leaves for Details on the episode playing when it died.
 * Spec 199 S2 (12/F38): only an episode switched in place overrides Details' own saved restore.
 */
class RestoredPlayerFocusTest {

    @Test
    fun `the episode switched to in place wins over the launch episode and overrides the restore`() {
        assertEquals(
            RestoredPlayerFocus(season = 1, episode = 2, switchedInPlace = true),
            restoredPlayerFocus(launchSeason = 1, launchEpisode = 1, playingSeason = 1, playingEpisode = 2)
        )
        assertEquals(
            RestoredPlayerFocus(season = 2, episode = 1, switchedInPlace = true),
            restoredPlayerFocus(launchSeason = 1, launchEpisode = 1, playingSeason = 2, playingEpisode = 1)
        )
    }

    @Test
    fun `the launch episode still playing keeps Details' own restore`() {
        assertEquals(
            RestoredPlayerFocus(season = 1, episode = 3, switchedInPlace = false),
            restoredPlayerFocus(launchSeason = 1, launchEpisode = 3, playingSeason = 1, playingEpisode = 3)
        )
    }

    @Test
    fun `with no episode saved the launch episode stays`() {
        assertEquals(
            RestoredPlayerFocus(season = 1, episode = 3, switchedInPlace = false),
            restoredPlayerFocus(launchSeason = 1, launchEpisode = 3, playingSeason = null, playingEpisode = null)
        )
    }

    @Test
    fun `a movie has no focus either way`() {
        assertEquals(RestoredPlayerFocus(null, null, switchedInPlace = false), restoredPlayerFocus(null, null, null, null))
    }

    // Spec 199 S2: the override mark moves with every request, so a later plain request never inherits it.
    @Test
    fun `the override mark is written with the request and cleared with it`() {
        val details = SavedStateHandle()
        val focus = restoredPlayerFocus(launchSeason = 1, launchEpisode = 1, playingSeason = 1, playingEpisode = 2)
        details.setDetailReturnFocus(focus.season, focus.episode, focus.switchedInPlace)
        assertEquals(1, details.get<Int>(RETURN_FOCUS_SEASON_KEY))
        assertEquals(2, details.get<Int>(RETURN_FOCUS_EPISODE_KEY))
        assertEquals(true, details.get<Boolean>(RETURN_FOCUS_OVERRIDES_RESTORE_KEY))

        details.setDetailReturnFocus(season = 1, episode = 3)
        assertEquals(false, details.get<Boolean>(RETURN_FOCUS_OVERRIDES_RESTORE_KEY))

        details.setDetailReturnFocus(focus.season, focus.episode, overridesRestore = true)
        details.setDetailReturnFocus(season = null, episode = null)
        assertNull(details.get<Int>(RETURN_FOCUS_EPISODE_KEY))
        assertEquals(false, details.get<Boolean>(RETURN_FOCUS_OVERRIDES_RESTORE_KEY))
    }
}
