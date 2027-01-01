package com.nuvio.tv.core.artwork

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 211 S5: the hold-OK row's request reaches the page of its own title, once. */
class ArtworkPanelRequestTest {

    @Test
    fun `the asked title's page takes the request once`() {
        ArtworkPanelRequest.askFor("tt1", "movie")
        assertTrue(ArtworkPanelRequest.consumeForTitle("tt1", "movie"))
        assertFalse(ArtworkPanelRequest.consumeForTitle("tt1", "movie"))
    }

    @Test
    fun `another title's page does not open with the panel, and clears the request`() {
        ArtworkPanelRequest.askFor("tmdb:5", "movie")
        assertFalse(ArtworkPanelRequest.consumeForTitle("tmdb:5", "series"))
        assertFalse(ArtworkPanelRequest.consumeForTitle("tmdb:5", "movie"))
    }
}
