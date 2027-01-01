package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.NextUpInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 203 L7-01 (a card for an episode already watched) and L7-04 (its place in the row after a re-watch). */
class NextUpSeedAndOverlayTest {

    @Test
    fun `a card is behind only once the viewer watched past its seed`() {
        assertTrue(isSeedBehind(1, 4, currentSeed = 1 to 5))
        assertTrue(isSeedBehind(1, 10, currentSeed = 2 to 1))
        assertFalse(isSeedBehind(1, 4, currentSeed = 1 to 4))
        assertFalse(isSeedBehind(2, 1, currentSeed = 1 to 10))
        assertFalse(isSeedBehind(null, null, currentSeed = 1 to 5))
        assertFalse(isSeedBehind(1, 4, currentSeed = null))
    }

    @Test
    fun `an earlier enrichment gives artwork and text, never watch time or order`() {
        val fresh = card(lastWatched = 900L, sortTimestamp = 900L).copy(name = "raw", isReleaseAlert = false)
        val overlay = card(lastWatched = 100L, sortTimestamp = 500L).copy(
            name = "Enriched", backdrop = "art", episodeDescription = "text", isReleaseAlert = true, releaseTimestamp = 500L
        )

        val result = fresh.withEnrichmentFrom(overlay)

        assertEquals("Enriched", result.name)
        assertEquals("art", result.backdrop)
        assertEquals("text", result.episodeDescription)
        assertEquals(900L, result.lastWatched)
        assertEquals(900L, result.sortTimestamp)
        assertFalse(result.isReleaseAlert)
        assertEquals(null, result.releaseTimestamp)
    }

    @Test
    fun `a card built before its episode aired turns aired under the overlay`() {
        val stale = card(lastWatched = 1L, sortTimestamp = 1L).copy(released = "2020-01-01T00:00:00Z", hasAired = false)

        assertTrue(stale.withEnrichmentFrom(stale).hasAired)
    }

    private fun card(lastWatched: Long, sortTimestamp: Long) = NextUpInfo(
        contentId = "tt1", contentType = "series", name = "", poster = null, backdrop = null, logo = null,
        videoId = "tt1:1:4", season = 1, episode = 4, episodeTitle = null, thumbnail = null,
        lastWatched = lastWatched, sortTimestamp = sortTimestamp, seedSeason = 1, seedEpisode = 3
    )
}
