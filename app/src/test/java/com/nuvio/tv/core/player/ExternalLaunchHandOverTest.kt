package com.nuvio.tv.core.player

import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.torrent.TorrentService
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.repository.SkipIntroRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Spec 215 L6-01 / L1-03: the caller hands its playback over only once an external player took the
 * stream, and only then does the keep-alive service start.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ExternalLaunchHandOverTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val context = mockk<Context>(relaxed = true)
    private val torrentService = mockk<TorrentService>(relaxed = true)
    private val watchProgressRepository =
        mockk<WatchProgressRepository> { every { getProgress(any()) } returns flowOf(null) }
    private val tracker = ExternalPlaybackTracker(
        appContext = context,
        watchProgressRepository = watchProgressRepository,
        metaRepository = mockk<MetaRepository>(),
        playerSettingsDataStore = mockk<PlayerSettingsDataStore> {
            every { playerSettings } returns flowOf(mockk<PlayerSettings>(relaxed = true))
        },
        skipIntroRepository = mockk<SkipIntroRepository>(),
        torrentService = torrentService,
        watchCountDataStore = mockk(relaxed = true),
        profileManager = mockk { every { storedActiveProfileId } returns MutableStateFlow(1) }
    )
    private val metadata = ExternalPlaybackMetadata(
        contentId = "tt0000001", contentType = "movie", contentName = "Movie",
        poster = null, backdrop = null, logo = null, videoId = "tt0000001",
        season = null, episode = null, episodeTitle = null, year = null
    )
    private val events = mutableListOf<String>()

    @Before
    fun setUp() {
        mockkObject(ExternalPlaybackKeepAliveService.Companion, ExternalPlayerLauncher)
        every { ExternalPlaybackKeepAliveService.start(any()) } answers { events += "keep-alive" }
        every { ExternalPlaybackKeepAliveService.stop(any()) } answers { }
        every { ExternalPlayerLauncher.launch(any(), any()) } returns false
    }

    @After
    fun tearDown() {
        unmockkObject(ExternalPlaybackKeepAliveService.Companion, ExternalPlayerLauncher)
    }

    private fun launch(launcher: ActivityResultLauncher<ExternalPlayerInput>): Boolean = runBlocking {
        tracker.activityLauncher = launcher
        tracker.launchPlayer(
            metadata = metadata,
            url = "http://127.0.0.1:8091/stream?link=x&index=1&play",
            title = "Movie",
            headers = null,
            torrentSession = SESSION,
            context = context,
            onLaunched = { events += "handed over" }
        )
    }

    @Test
    fun `no player app - the caller keeps its playback and torrent, and no service starts`() {
        val launched = launch(mockk { every { launch(any()) } throws IllegalStateException("no activity") })

        assertFalse(launched)
        assertEquals(emptyList<String>(), events)
        assertFalse(tracker.isTracking)
        verify(exactly = 0) { torrentService.shutdown(any()) }
    }

    @Test
    fun `a player app took the stream - service, then hand-over, after the launch`() {
        val launched = launch(mockk { every { launch(any()) } answers { events += "launch" } })

        assertTrue(launched)
        assertEquals(listOf("launch", "keep-alive", "handed over"), events)
        assertTrue(tracker.isTracking)
    }

    @Test
    fun `the screen closed before the launch - nothing stays tracked and the caller keeps its torrent`() {
        every { watchProgressRepository.getProgress(any()) } returns flow { throw CancellationException("closed") }
        val launcher = mockk<ActivityResultLauncher<ExternalPlayerInput>>(relaxed = true)

        assertThrows(CancellationException::class.java) { launch(launcher) }

        assertFalse(tracker.isTracking)
        assertEquals(emptyList<String>(), events)
        verify(exactly = 0) { launcher.launch(any()) }
        verify(exactly = 0) { torrentService.shutdown(any()) }
    }

    private companion object {
        const val SESSION = 9L
    }
}
