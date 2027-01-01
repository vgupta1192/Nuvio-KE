package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.UsenetRow
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 163 U3c: a playing built-in Usenet row has no URL; the release handle finds it (marker, limit, failover). */
class CurrentStreamIndexUsenetTest {

    private fun row(handle: String?, url: String? = null) = Stream(
        name = "n", title = "Big.Buck.Bunny.2008", description = null, url = url, ytId = null, infoHash = null,
        fileIdx = null, externalUrl = null, behaviorHints = null, addonName = "Usenet", addonLogo = null,
        usenet = handle?.let { UsenetRow(it, 0L, "Geek") }
    )

    @Test
    fun `the playing release is found by its handle, not the session URL`() {
        val streams = listOf(row(null, url = "https://cdn.example/a.mkv"), row("a".repeat(32)), row("b".repeat(32)))
        val session = "http://127.0.0.1:9/stream/x/a.mkv"
        assertEquals(2, findCurrentStreamIndex(streams, null, null, "Usenet", session, currentStreamUsenetHandle = "b".repeat(32)))
        assertEquals(-1, findCurrentStreamIndex(streams, null, null, "Usenet", session, currentStreamUsenetHandle = "c".repeat(32)))
        assertEquals(-1, findCurrentStreamIndex(streams, null, null, "Usenet", session))
        assertEquals(0, findCurrentStreamIndex(streams, null, null, null, "https://cdn.example/a.mkv"))
    }
}
