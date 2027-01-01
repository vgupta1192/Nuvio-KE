package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.WatchCountDataStore
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 204 L4-08, L4-10, L4-13: progress belongs to the title, the episode and the one viewing it came from. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeSwitchProgressTest {

    private val state = MutableStateFlow(PlayerUiState())
    private val saved = mutableListOf<WatchProgress>()
    private val completed = mutableListOf<WatchProgress>()
    private val repository = mockk<WatchProgressRepository>(relaxed = true) {
        coEvery { saveProgress(capture(saved), any()) } returns Unit
        coEvery { markAsCompleted(capture(completed), any()) } returns Unit
    }
    private val watchCounts = mockk<WatchCountDataStore>(relaxed = true)
    private val watchedItems = mockk<WatchedItemsPreferences>(relaxed = true)
    private val player = mockk<ExoPlayer>(relaxed = true) {
        every { duration } returns DURATION_MS
    }
    private var episodeNow: Int? = 1
    private var seekSaveJob: Job? = null
    private var completedFlag = false
    private var firstFrame = true

    @Before
    fun setUp() = mockkStatic(Log::class)

    @After
    fun tearDown() {
        PlaybackConnectionEvents.stepClock = null
        unmockkStatic(Log::class)
    }

    private fun TestScope.controller(id: String, type: String): PlayerRuntimeController {
        val testScope = this
        return mockk(relaxed = true) {
            every { scope } returns testScope
            every { _uiState } returns state
            every { _exoPlayer } returns player
            every { currentInternalPlayerEngine } returns InternalPlayerEngine.EXOPLAYER
            every { watchProgressRepository } returns repository
            every { watchCountDataStore } returns watchCounts
            every { watchedItemsPreferences } returns watchedItems
            every { contentId } returns id
            every { contentType } returns type
            every { currentVideoId } answers { "$id:1:$episodeNow" }
            every { currentSeason } returns 1
            every { currentEpisode } answers { episodeNow }
            every { hasRenderedFirstFrame } answers { firstFrame }
            every { hasRenderedFirstFrame = any() } answers { firstFrame = firstArg() }
            every { placeholderRejectedForStream } returns false
            every { startPrimeTargetMs } returns null
            every { episodeStreamsScope } returns null
            every { mainSidecar } returns SidecarSubtitle()
            every { seekProgressSyncDebounceMs } returns 700L
            every { seekProgressSyncJob } answers { seekSaveJob }
            every { seekProgressSyncJob = any() } answers { seekSaveJob = firstArg() }
            every { hasMarkedCurrentEpisodeCompleted } answers { completedFlag }
            every { hasMarkedCurrentEpisodeCompleted = any() } answers { completedFlag = firstArg() }
        }
    }

    @Test
    fun `the episodes panel reads a prefixed id whole`() = runTest {
        val progress = mapOf((1 to 1) to mockk<WatchProgress>())
        every { repository.getAllEpisodeProgress("kitsu:12345") } returns flowOf(progress)
        every { watchedItems.getWatchedEpisodesForContent("kitsu:12345") } returns flowOf(setOf(1 to 2))

        controller("kitsu:12345", "series").observeEpisodeWatchProgress()
        runCurrent()

        assertEquals(progress, state.value.episodeWatchProgressMap)
        assertEquals(setOf(1 to 2), state.value.watchedEpisodeKeys)
    }

    @Test
    fun `a save waiting after a seek never lands on the next episode`() = runTest {
        every { player.currentPosition } returns DURATION_MS / 2
        val controller = controller("tt1", "series")
        controller.scheduleProgressSyncAfterSeek()
        runCurrent()

        controller.beginEpisodeSwitch()
        // The stopped player still reports the old episode's position while the new one's settings are read.
        episodeNow = 2
        advanceTimeBy(2_000L)

        assertEquals("the switch itself saves the old episode, once", listOf<Int?>(1), saved.map { it.episode })
    }

    @Test
    fun `a rebuild in the credits does not count a second viewing`() = runTest {
        every { player.currentPosition } returns DURATION_MS * 95 / 100
        val controller = controller("tt1", "movie")
        controller.saveWatchProgress()
        runCurrent()

        controller.resetLoadingOverlayForNewStream("https://example.com/other.mkv")
        firstFrame = true
        controller.saveWatchProgress()
        // A later save with a bad position does not overwrite the finished film either.
        every { player.currentPosition } returns DURATION_MS / 10
        controller.saveWatchProgress()
        runCurrent()

        coVerify(exactly = 1) { watchCounts.recordCompletedPlay("tt1", "movie") }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `the next episode saves nothing before its first frame and starts not yet marked`() = runTest {
        every { player.currentPosition } returns DURATION_MS * 95 / 100
        val controller = controller("tt1", "series")
        controller.saveWatchProgress()
        runCurrent()

        val next = mockk<Stream>(relaxed = true)
        controller.applyEpisodeSwitchState(next, forcedTargetVideo = null, playbackUrl = "", isTorrent = false)
        episodeNow = 2
        // Leaving now: the stopped player still reports the end of episode 1.
        controller.flushPlaybackSnapshotForSwitchOrExit()
        runCurrent()
        assertEquals(listOf<Int?>(1), completed.map { it.episode })

        firstFrame = true
        controller.saveWatchProgress()
        runCurrent()
        assertEquals(listOf<Int?>(1, 2), completed.map { it.episode })
    }

    @Test
    fun `a finished episode's save still queued at the switch does not mark the next one`() = runTest {
        every { player.currentPosition } returns DURATION_MS * 95 / 100
        val controller = controller("tt1", "series")
        controller.beginEpisodeSwitch()
        controller.applyEpisodeSwitchState(
            mockk<Stream>(relaxed = true), forcedTargetVideo = null, playbackUrl = "", isTorrent = false
        )
        episodeNow = 2
        // Only now does episode 1's save run (Main.immediate queues it inside another coroutine's resume).
        runCurrent()

        firstFrame = true
        every { player.currentPosition } returns DURATION_MS / 2
        controller.saveWatchProgress()
        runCurrent()

        assertEquals(listOf<Int?>(1), completed.map { it.episode })
        assertEquals(listOf<Int?>(2), saved.map { it.episode })
    }

    private companion object {
        const val DURATION_MS = 2_700_000L
    }
}
