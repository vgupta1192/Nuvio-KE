package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.server.SubtitleFileServer
import com.nuvio.tv.data.local.PhoneSubtitleAddResult
import com.nuvio.tv.domain.model.Subtitle
import io.mockk.mockk
import io.mockk.verify
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 222 X3-09: when the phone's page runs, and what a sent file does to it. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneSubtitlePageTest {

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
    private val servers = mutableListOf<SubtitleFileServer>()
    private val adds = mutableListOf<AddPhoneSubtitle>()
    private val events = mutableListOf<String>()
    private var network = true
    private var video = PhoneSubtitleVideo("tt1:1:3", "Tears of Steel", 1, 3)
    private var result: PhoneSubtitleAddResult = PhoneSubtitleAddResult.Added(
        Subtitle(id = "phone", url = "phone-subtitle:/a-1.srt", lang = "", addonName = "", addonLogo = null, localFile = "/a")
    )

    private val page = PhoneSubtitlePage(
        scope = scope,
        video = { video },
        startServer = { _, add ->
            if (!network) null else {
                adds += add
                servers += mockk<SubtitleFileServer>(relaxed = true)
                StartedSubtitleServer(servers.last(), "http://192.0.2.119:8220/s/${servers.size}/")
            }
        },
        add = { videoId, name, _ -> result.also { events += "stored $name for $videoId" } },
        arrived = { videoId, _ -> events += "arrived for $videoId" }
    )

    @After
    fun tearDown() = scope.cancel()

    private fun send() = runBlocking { adds.last()("a.srt", ByteArray(1)) }.also { scheduler.runCurrent() }

    @Test
    fun `the server runs only while the page is open, and answers for a moment after it closes`() {
        page.start()
        assertTrue("nothing before it opens", servers.isEmpty())
        page.open()
        page.start()
        assertEquals("http://192.0.2.119:8220/s/1/", page.url.value)
        assertEquals(1, servers.size)

        page.close()
        assertFalse(page.open.value)
        assertNull(page.url.value)
        verify { servers.single().expire() }
        scheduler.advanceTimeBy(2.seconds.inWholeMilliseconds)
        scheduler.runCurrent()
        verify(exactly = 0) { servers.single().stop() }
        scheduler.advanceTimeBy(2.seconds.inWholeMilliseconds)
        scheduler.runCurrent()
        verify(exactly = 1) { servers.single().stop() }
    }

    @Test
    fun `a stored file goes to the video the page was opened for and closes the page, a refused one leaves it open`() {
        page.open()
        result = PhoneSubtitleAddResult.Unreadable
        send()
        assertTrue(page.open.value)
        assertEquals(listOf("stored a.srt for tt1:1:3"), events)

        result = PhoneSubtitleAddResult.Added(mockk())
        video = video.copy(id = "tt1:1:4", episode = 4)
        send()
        assertFalse(page.open.value)
        assertEquals("arrived for tt1:1:3", events.last())
        verify { servers.single().expire() }
    }

    @Test
    fun `off screen it stops, back on screen it runs at a new address, and leaving the player stops all at once`() {
        page.open()
        page.stop()
        assertTrue("the page stays", page.open.value)
        page.start()
        assertEquals("http://192.0.2.119:8220/s/2/", page.url.value)
        page.release()
        servers.forEach { verify(exactly = 1) { it.stop() } }
        assertNull(page.url.value)
        scheduler.advanceUntilIdle()
        servers.forEach { verify(exactly = 1) { it.stop() } }
    }

    @Test
    fun `with no network the page opens without an address`() {
        network = false
        page.open()
        assertTrue(page.open.value)
        assertNull(page.url.value)
    }
}
