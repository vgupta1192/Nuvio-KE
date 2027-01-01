package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 221 L2-04: a subtitle mpv fetches itself gets a short network timeout, for that fetch alone. */
class MpvSubtitleFetchTimeoutTest {

    private var timeout: Double? = 60.0
    private val calls = mutableListOf<String>()

    private fun add(url: String, block: () -> Unit = {}) = withMpvSubtitleFetchTimeout(
        url = url,
        read = { timeout },
        write = { timeout = it; calls += "timeout=$it" },
        add = { calls += "add"; block() }
    )

    @Test
    fun `a URL is fetched under the short timeout, and the old value is back after it`() {
        timeout = 25.0
        add("https://subs.example/a.srt")
        assertEquals(listOf("timeout=4.0", "add", "timeout=25.0"), calls)
    }

    @Test
    fun `a failed fetch puts the old value back too`() {
        val failure = runCatching { add("http://subs.example/a.srt") { error("loading failed") } }
        assertTrue(failure.isFailure)
        assertEquals(60.0, timeout)
    }

    @Test
    fun `an unreadable value goes back to mpv's default`() {
        timeout = null
        add("https://subs.example/a.srt")
        assertEquals(60.0, timeout)
    }

    @Test
    fun `a downloaded file leaves the timeout alone`() {
        add("/data/user/0/com.nuvio.tv.ke/cache/subtitles/mpv_1.srt")
        assertEquals(listOf("add"), calls)
    }
}
