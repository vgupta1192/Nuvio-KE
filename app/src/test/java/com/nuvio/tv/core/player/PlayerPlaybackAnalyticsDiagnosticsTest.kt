package com.nuvio.tv.core.player

import androidx.media3.exoplayer.upstream.Loader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlayerPlaybackAnalyticsDiagnosticsTest {

    @Test
    fun `unexpectedLoaderFrames returns null for non-unexpected-loader errors`() {
        assertNull(unexpectedLoaderFrames(IOException("plain")))
        assertNull(unexpectedLoaderFrames(IllegalStateException("crash")))
    }

    @Test
    fun `unexpectedLoaderFrames returns null when cause has empty stack trace`() {
        val cause = IllegalStateException("empty").apply {
            stackTrace = emptyArray()
        }
        assertNull(unexpectedLoaderFrames(Loader.UnexpectedLoaderException(cause)))
    }

    @Test
    fun `unexpectedLoaderFrames keeps complete frames that survive toTraceDetails without truncation`() {
        val cause = IllegalStateException("extractor crash").apply {
            stackTrace = arrayOf(
                StackTraceElement(
                    "androidx.media3.extractor.mkv.MatroskaExtractor",
                    "read",
                    "MatroskaExtractor.java",
                    412
                ),
                StackTraceElement(
                    "androidx.media3.exoplayer.source.ProgressiveMediaPeriod",
                    "load",
                    "ProgressiveMediaPeriod.java",
                    998
                ),
                StackTraceElement(
                    "androidx.media3.exoplayer.upstream.Loader\$LoadTask",
                    "run",
                    "Loader.java",
                    421
                ),
                StackTraceElement(
                    "java.util.concurrent.ThreadPoolExecutor",
                    "runWorker",
                    "ThreadPoolExecutor.java",
                    1145
                ),
                StackTraceElement(
                    "java.lang.Thread",
                    "run",
                    "Thread.java",
                    1012
                )
            )
        }

        val formatted = unexpectedLoaderFrames(Loader.UnexpectedLoaderException(cause))
        assertNotNull(formatted)
        val expected =
            "androidx#media3#extractor#mkv#MatroskaExtractor#read(412) < " +
                "androidx#media3#exoplayer#source#ProgressiveMediaPeriod#load(998)"
        assertEquals(expected, formatted)

        // Pin through the exact log-line formatter (`toTraceDetails` -> `compactTraceValue`)
        // so neither a frame-count bump nor a tighter trace cap can silently sever a frame.
        assertEquals(
            "thrownAt=$expected",
            mapOf("thrownAt" to formatted!!).toTraceDetails()
        )
    }

    @Test
    fun `unexpectedLoaderFrames keeps an over-long first frame rather than dropping the trace`() {
        // A lambda-heavy R8 name can exceed the line cap on its own. The frame must still be
        // reported (the log line cuts it, not the helper): losing the throw site is worse than a
        // cut name.
        val longName = "androidx.media3.extractor." + "x".repeat(180)
        val cause = IllegalStateException("long frame").apply {
            stackTrace = arrayOf(StackTraceElement(longName, "read", "MatroskaExtractor.java", 412))
        }

        val formatted = unexpectedLoaderFrames(Loader.UnexpectedLoaderException(cause))
        assertNotNull(formatted)
        assertTrue(formatted!!.isNotEmpty())
        assertEquals(
            "thrownAt=" + formatted.take(160),
            mapOf("thrownAt" to formatted).toTraceDetails()
        )
    }

    @Test
    fun `unexpectedLoaderFrames keeps up to four short frames and survives toTraceDetails`() {
        val cause = IllegalStateException("obfuscated crash").apply {
            stackTrace = arrayOf(
                StackTraceElement("a.b.c.Matroska", "a", "SourceFile", 12),
                StackTraceElement("a.b.d.Period", "b", "SourceFile", 34),
                StackTraceElement("a.b.e.Loader", "c", "SourceFile", 56),
                StackTraceElement("a.b.f.Pool", "d", "SourceFile", 78),
                StackTraceElement("java.lang.Thread", "run", "Thread.java", 90)
            )
        }

        val formatted = unexpectedLoaderFrames(Loader.UnexpectedLoaderException(cause))
        val expected = "a#b#c#Matroska#a(12) < a#b#d#Period#b(34) < a#b#e#Loader#c(56) < a#b#f#Pool#d(78)"
        assertEquals(expected, formatted)
        assertEquals(
            "thrownAt=$expected",
            mapOf("thrownAt" to formatted!!).toTraceDetails()
        )
        assertEquals(
            "a#b#c#Matroska#a(12) < a#b#d#Period#b(34)",
            unexpectedLoaderFrames(Loader.UnexpectedLoaderException(cause), maxFrames = 2)
        )
    }
}
