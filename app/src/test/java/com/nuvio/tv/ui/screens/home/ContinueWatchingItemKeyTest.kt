package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.domain.model.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** A8 N1-50 (NM 4eb7dda70): a Continue Watching card is keyed by show, so moving to the next episode keeps it. */
class ContinueWatchingItemKeyTest {

    @Test
    fun `the next episode of a show keeps the card's key`() {
        assertEquals(continueWatchingItemKey(nextUp("tt1", 2)), continueWatchingItemKey(nextUp("tt1", 3)))
        assertNotEquals(continueWatchingItemKey(nextUp("tt1", 2)), continueWatchingItemKey(nextUp("tt2", 2)))
    }

    @Test
    fun `a finished episode's card becoming next up keeps its key`() {
        val inProgress = ContinueWatchingItem.InProgress(
            WatchProgress(
                contentId = "tt1",
                contentType = "series",
                name = "Show",
                poster = null,
                backdrop = null,
                logo = null,
                videoId = "tt1:1:2",
                season = 1,
                episode = 2,
                episodeTitle = null,
                position = 1_000L,
                duration = 2_000L,
                lastWatched = 1L
            )
        )
        assertEquals(continueWatchingItemKey(inProgress), continueWatchingItemKey(nextUp("tt1", 3)))
    }

    @Test
    fun `a blank id keeps the episode key`() {
        assertNotEquals(continueWatchingItemKey(nextUp("", 2)), continueWatchingItemKey(nextUp("", 3)))
    }

    private fun nextUp(id: String, episode: Int) = ContinueWatchingItem.NextUp(
        NextUpInfo(
            contentId = id,
            contentType = "series",
            name = "Show",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "$id:1:$episode",
            season = 1,
            episode = episode,
            episodeTitle = null,
            thumbnail = null,
            lastWatched = 1L,
            sortTimestamp = 1L
        )
    )
}
