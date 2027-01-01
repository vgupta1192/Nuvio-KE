package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.UsenetSessionException.Reason
import com.nuvio.tv.core.stream.FailureCause
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.UsenetRow
import com.nuvio.tv.ui.components.sources.usenetAgeDays
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 163 U3c: the player's Usenet pieces that need no controller. */
class UsenetPlaybackTest {

    private val handle = "0123456789abcdef0123456789abcdef"

    private fun row(url: String? = null) = Stream(
        name = "Usenet 2160p · Geek",
        title = "Big.Buck.Bunny.2008.2160p",
        description = null,
        url = url,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = null,
        addonName = "Usenet",
        addonLogo = null,
        usenet = UsenetRow(handle, 0L, "Geek")
    )

    @Test
    fun `only a usenet target names a handle`() {
        assertEquals(handle, usenetHandleOf("usenet://$handle"))
        assertNull(usenetHandleOf("usenet://"))
        assertNull(usenetHandleOf("usenet://ab/../x"))
        assertNull(usenetHandleOf("https://cdn.example/usenet://$handle"))
        assertNull(usenetHandleOf(null))
        assertEquals(handle, usenetHandleOf(row().usenet!!.targetUrl()))
    }

    @Test
    fun `an unopened row has its target only, an opened copy its URL`() {
        assertTrue(row().isUnopenedUsenet())
        assertFalse(row(url = "http://127.0.0.1:1/stream/x/a.mkv").isUnopenedUsenet())
        assertFalse(row().copy(usenet = null).isUnopenedUsenet())
    }

    @Test
    fun `the release's subtitles are the stream's, under its source name, url kept out of toString`() {
        val subtitles = listOf(
            UsenetSubtitle("http://127.0.0.1:1/subtitle/s/0/a.en.srt", "a.en.srt", "en"),
            UsenetSubtitle("http://127.0.0.1:1/subtitle/s/1/a.srt", "a.srt", "und"),
        ).toStreamSubtitles(row())
        assertEquals(listOf("usenet:0:a.en.srt", "usenet:1:a.srt"), subtitles.map { it.id })
        assertEquals(listOf("en", "und"), subtitles.map { it.lang })
        assertTrue(subtitles.all { it.addonName == "Usenet" })
        val session = UsenetSession("http://127.0.0.1:1/stream/secret/a.mkv", "a.mkv", 1L)
        assertFalse(session.toString().contains("secret"))
        assertFalse(UsenetSubtitle("http://127.0.0.1:1/subtitle/secret/0/a.srt", "a.srt", "en").toString().contains("secret"))
    }

    @Test
    fun `every refusal maps to a failure cause`() {
        assertEquals(FailureCause.REMOVED, usenetFailureCause(Reason.UNPLAYABLE))
        assertEquals(FailureCause.LOGIN, usenetFailureCause(Reason.PROVIDER))
        assertEquals(FailureCause.BLOCKED, usenetFailureCause(Reason.PRIVATE_NETWORK))
        assertEquals(FailureCause.LINK_EXPIRED, usenetFailureCause(Reason.NOT_FOUND))
    }

    @Test
    fun `a post age counts whole days and never goes negative`() {
        val day = 86_400_000L
        assertEquals(0L, usenetAgeDays(postedAtMs = 10 * day, nowMs = 10 * day + day - 1))
        assertEquals(3L, usenetAgeDays(postedAtMs = 10 * day, nowMs = 13 * day))
        assertEquals(0L, usenetAgeDays(postedAtMs = 13 * day, nowMs = 10 * day))
    }

    @Test
    fun `D26 a Usenet play is never saved for reuse anywhere the link cache is written`() {
        val main = File("src/main/java/com/nuvio/tv")
        // Every save of the link cache sits behind a Usenet check in its file.
        mapOf(
            "core/player/PlayerRuntimeControllerStreams.kt" to "if (stream.usenet != null) {",
            "core/player/PlayerRuntimeControllerObservers.kt" to "currentUsenetHandle == null",
            "ui/screens/stream/StreamScreenViewModel.kt" to "if (stream.usenet != null) {",
        ).forEach { (path, guard) ->
            val code = File(main, path).readText()
            assertTrue(path, "streamLinkCacheDataStore.save(" in code && guard in code)
        }
        val savers = main.walkTopDown().filter { it.isFile && it.extension == "kt" && "streamLinkCacheDataStore.save(" in it.readText() }
            .map { it.relativeTo(main).path }.toSet()
        assertEquals(
            setOf(
                "core/player/PlayerRuntimeControllerStreams.kt",
                "core/player/PlayerRuntimeControllerObservers.kt",
                "ui/screens/stream/StreamScreenViewModel.kt",
            ),
            savers,
        )
    }
}
