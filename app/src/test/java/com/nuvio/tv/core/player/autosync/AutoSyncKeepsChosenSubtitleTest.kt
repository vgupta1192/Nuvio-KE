package com.nuvio.tv.core.player.autosync

import com.nuvio.tv.core.player.SubtitleSyncCue
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Spec 216 L5-07: the startup search keeps the chosen subtitle when another upload has the same timing. */
class AutoSyncKeepsChosenSubtitleTest {

    private val chosen = "https://subs.example/chosen.srt"
    private val other = "https://subs.example/other.srt"

    @Before
    fun setUp() = mockkObject(EmbeddedSubtitleTimelineLoader, AutoSyncSubtitleHttp, AutoSyncSubtitleCueParser)

    @After
    fun tearDown() {
        // MockK keeps recorded calls, whole subtitle files here, for the whole test run.
        clearMocks(EmbeddedSubtitleTimelineLoader, AutoSyncSubtitleHttp, AutoSyncSubtitleCueParser)
        unmockkObject(EmbeddedSubtitleTimelineLoader, AutoSyncSubtitleHttp, AutoSyncSubtitleCueParser)
    }

    @Test
    fun `an identical upload listed first does not replace the chosen one`() = runBlocking {
        val film = film()
        val bothParsed = CompletableDeferred<Unit>()
        val parsed = AtomicInteger()
        every { AutoSyncSubtitleCueParser.parse(any(), any(), any()) } answers {
            callOriginal().also { if (parsed.incrementAndGet() == 2) bothParsed.complete(Unit) }
        }
        coEvery { EmbeddedSubtitleTimelineLoader.load(any(), any()) } coAnswers {
            // Both files are read before the search starts, so both are in the winning family.
            bothParsed.await()
            delay(200)
            IndexedEmbeddedTimeline(
                tracks = listOf(ReferenceTrack(key = "1", language = "en", cues = film)),
                source = "test",
                bytesDownloaded = 0,
                rangeRequests = 0,
                loadMs = 0
            )
        }
        coEvery { AutoSyncSubtitleHttp.get(any(), any(), any(), any()) } coAnswers {
            val url = firstArg<String>()
            AutoSyncRawHttpResponse(200, "OK", url, srt(film, text = url), emptyMap())
        }

        val result = withTimeout(30_000L) {
            AutomaticSubtitleSync.findTimelineRetime(
                sourceKey = "https://cdn.example/title.mkv",
                selectedSubtitleUrl = chosen,
                selectedSubtitleHeaders = emptyMap(),
                preferredLanguage = "en",
                alternativeSubtitles = listOf(
                    AutoSyncSubtitleCandidate(other, "eng"),
                    AutoSyncSubtitleCandidate(chosen, "en")
                )
            )
        }

        assertEquals(chosen, result?.subtitleUrl)
    }

    private fun film(): List<SubtitleSyncCue> {
        var startMs = 30_000L
        return List(200) { index ->
            startMs += 1_400L + (index * 977L) % 4_300L
            SubtitleSyncCue(startMs, startMs + 900L + (index * 313L) % 400L, "A line of dialogue $index")
        }
    }

    private fun srt(cues: List<SubtitleSyncCue>, text: String) = cues.withIndex().joinToString("\n\n") { (index, cue) ->
        "${index + 1}\n${stamp(cue.startTimeMs)} --> ${stamp(cue.endTimeMs)}\nSpoken $index of $text"
    }

    private fun stamp(ms: Long) =
        "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
}
