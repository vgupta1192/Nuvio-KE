package com.nuvio.tv.ui.screens.stream

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * X17 pin: the pure helpers behind the stream request id vs playback videoId split on the
 * Stream screen. They take test-chosen ids, so which ids the ViewModel passes is not pinned.
 */
class StreamRequestIdTest {

    @Test
    fun `route request id wins over the video id`() {
        assertEquals("yt_id:v1", resolveStreamRequestId("yt_id:v1", "yt_channel:abc"))
    }

    @Test
    fun `absent or blank route request id falls back to the video id`() {
        assertEquals("tt1:1:2", resolveStreamRequestId(null, "tt1:1:2"))
        assertEquals("tt1", resolveStreamRequestId("  ", "tt1"))
    }

    @Test
    fun `request id follows the route arg while the link cache key uses the given video id`() {
        val videoId = "yt_channel:abc"

        val requestId = resolveStreamRequestId("yt_id:v1", videoId)
        val cacheKey = streamLinkCacheKey("movie", videoId)

        assertEquals("yt_id:v1", requestId)
        assertEquals("movie|yt_channel:abc", cacheKey)
    }

    @Test
    fun `link cache key format is lowercase type pipe video id`() {
        // Persisted key: must stay byte-identical across releases.
        assertEquals("series|tt1:1:2", streamLinkCacheKey("Series", "tt1:1:2"))
    }

    @Test
    fun `embedded lookup runs first for a movie whose request id is not the meta id`() {
        // Regression (L5-25): gated on videoId (= meta id) this was skipped, so the
        // request-id match in the embedded lookup was unreachable.
        assertEquals(EmbeddedLookup.BEFORE_SEARCH, embeddedMetaStreamLookup("mymeta", "movie", "mymeta-video1"))
        assertEquals(EmbeddedLookup.BEFORE_SEARCH, embeddedMetaStreamLookup("yt_channel:abc", "movie", "yt_id:v1"))
        // Not an episode id of kitsu:12, though it starts with it.
        assertEquals(EmbeddedLookup.BEFORE_SEARCH, embeddedMetaStreamLookup("kitsu:12", "series", "kitsu:123:4"))
    }

    @Test
    fun `embedded lookup is skipped when the request id belongs to an unprefixed meta`() {
        assertEquals(EmbeddedLookup.NEVER, embeddedMetaStreamLookup("tt1", "series", "tt1:1:2"))
        assertEquals(EmbeddedLookup.NEVER, embeddedMetaStreamLookup("tt1", "movie", "tt1"))
    }

    @Test
    fun `a prefixed title's own id searches first and looks only when nothing was found`() {
        // Spec 204 L8-04: only the prefix was compared, so these waited for the meta.
        assertEquals(EmbeddedLookup.IF_SEARCH_EMPTY, embeddedMetaStreamLookup("kitsu:123", "series", "kitsu:123:4"))
        assertEquals(EmbeddedLookup.IF_SEARCH_EMPTY, embeddedMetaStreamLookup("tmdb:603", "movie", "TMDB:603"))
    }

    @Test
    fun `embedded lookup always runs first for type other and never without a meta id`() {
        assertEquals(EmbeddedLookup.BEFORE_SEARCH, embeddedMetaStreamLookup("tt1", "other", "tt1"))
        assertEquals(EmbeddedLookup.NEVER, embeddedMetaStreamLookup(null, "movie", "x:1"))
        assertEquals(EmbeddedLookup.NEVER, embeddedMetaStreamLookup("meta", "", "x:1"))
    }
}
