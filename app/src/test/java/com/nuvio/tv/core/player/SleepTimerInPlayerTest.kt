package com.nuvio.tv.core.player

import android.app.Application
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 222 X3-01: what the sleep timer finds and does in the player (libmpv's reads stand in for both engines). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SleepTimerInPlayerTest {

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
    private val timer = SleepTimer(scope) { scheduler.currentTime }
    private val next = NextEpisodeInfo("e2", 1, 2, "Two", null, null, null, hasAired = true, unairedMessage = null)
    private val state = MutableStateFlow(PlayerUiState(isPlaying = true, nextEpisode = next, currentStreamUrl = "https://example.org/a.mkv"))
    private var positionMs = 0L
    private var paused = false
    private var nextJob: Job? = null
    private var stillJob: Job? = null
    private var byViewer = false
    private var openingPick: Job? = null
    private val view = mockk<NuvioMpvSurfaceView>(relaxed = true) {
        every { currentPositionMs() } answers { positionMs }
        every { durationMs() } returns DURATION
        every { isPlayingNow() } answers { !paused }
    }
    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { this@mockk.scope } returns this@SleepTimerInPlayerTest.scope
        every { _uiState } returns state
        every { sleepTimer } returns timer
        every { currentInternalPlayerEngine } returns InternalPlayerEngine.MVP_PLAYER
        every { mpvView } returns view
        every { hasRenderedFirstFrame } returns true
        every { lastKnownDuration } returns DURATION
        every { placeholderRejectedForStream } returns true // saves nothing
        every { releaseVideo } returns false
        every { nextEpisodeVideo } returns mockk<Video>(relaxed = true)
        every { streamAutoPlayNextEpisodeEnabledSetting } returns false
        every { nextEpisodeThresholdModeSetting } returns com.nuvio.tv.data.local.NextEpisodeThresholdMode.PERCENTAGE
        every { nextEpisodeThresholdPercentSetting } returns 90f
        every { nextEpisodeAutoPlayJob } answers { nextJob }
        every { nextEpisodeAutoPlayJob = any() } answers { nextJob = firstArg() }
        every { sourceStreamsScope } returns null
        every { episodeStreamsScope } returns null
        every { nextEpisodeByViewer } answers { byViewer }
        every { nextEpisodeByViewer = any() } answers { byViewer = firstArg() }
        every { contentType } returns "series"
        every { usenetResolveJob } answers { openingPick }
        every { stillWatchingPromptJob } answers { stillJob }
        every { stillWatchingPromptJob = any() } answers { stillJob = firstArg() }
    }
    private val target = object : SleepTarget {
        override fun sleepPlay() = controller.sleepPlay()
        override fun onSleepCard(shown: Boolean) = controller.onSleepCard(shown)
        override fun sleepStop() = controller.stopForSleep()
    }

    init {
        every { controller.sleepTarget } returns target
        timer.attach(target)
    }

    @After
    fun tearDown() {
        scope.cancel()
        clearMocks(controller, view)
    }

    private fun pass(seconds: Long) {
        scheduler.advanceTimeBy(seconds * 1_000)
        scheduler.runCurrent()
    }

    private fun tick() = controller.evaluatePostPlayOverlayVisibility(positionMs, DURATION)

    @Test
    fun `what plays is measured at its speed, anything else must be stopped`() {
        positionMs = DURATION - 20 * MINUTE
        assertEquals(SleepPlay.EndsIn(20 * MINUTE), controller.sleepPlay())
        state.value = state.value.copy(playbackSpeed = 2f)
        assertEquals(SleepPlay.EndsIn(10 * MINUTE), controller.sleepPlay())
        // A rebuffer is still playing: isPlaying is not asked.
        state.value = state.value.copy(isPlaying = false, isBuffering = true)
        assertEquals(SleepPlay.EndsIn(10 * MINUTE), controller.sleepPlay())
        paused = true
        assertEquals(SleepPlay.MustStop, controller.sleepPlay())
        paused = false
        every { controller.hasRenderedFirstFrame } returns false
        assertEquals(SleepPlay.MustStop, controller.sleepPlay())
        every { controller.hasRenderedFirstFrame } returns true
        state.value = state.value.copy(playbackEnded = true)
        assertEquals("the end's own question is up", SleepPlay.MustStop, controller.sleepPlay())
        state.value = state.value.copy(playbackEnded = false)
        nextJob = scope.launch { awaitCancellation() }
        assertEquals("its own next is dropped", SleepPlay.EndsIn(10 * MINUTE), controller.sleepPlay())
        byViewer = true
        assertEquals(SleepPlay.MustStop, controller.sleepPlay())
        state.value = state.value.copy(error = mockk())
        assertEquals(SleepPlay.Nothing, controller.sleepPlay())
    }

    @Test
    fun `the card closes what is open, and at zero the player leaves with its place saved`() {
        state.value = state.value.copy(
            showSubtitleOverlay = true, showSourcesPanel = true, showEpisodesPanel = true, showSpeedPanel = true,
            showSleepPanel = true, showMoreDialog = true, showSubtitleDelayOverlay = true, showControls = true
        )
        timer.setMinutes(15)
        pass(14 * 60)
        assertEquals(60, timer.card.value?.secondsLeft)
        val open = with(state.value) {
            listOf(
                showSubtitleOverlay, showSourcesPanel, showEpisodesPanel, showSpeedPanel, showSleepPanel, showMoreDialog,
                showSubtitleDelayOverlay, showControls
            )
        }
        assertEquals(List(open.size) { false }, open)
        assertNull(state.value.pendingExitReason)
        pass(60)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    @Test
    fun `without a stream the Sources panel stays`() {
        state.value = state.value.copy(currentStreamUrl = "", showSourcesPanel = true)
        controller.onSleepCard(true)
        assertTrue(state.value.showSourcesPanel)
    }

    @Test
    fun `End of this episode drops the Next card, keeps it away, and leaves at the end, once`() {
        positionMs = DURATION - MINUTE
        tick()
        assertTrue(state.value.postPlayMode is PostPlayMode.AutoPlay)
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        assertNull(state.value.postPlayMode)
        tick()
        assertNull(state.value.postPlayMode)
        positionMs = DURATION
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
        assertEquals("the next film ends as ever", SleepTimerState.Off, timer.state.value)
        state.value = state.value.copy(pendingExitReason = null, nextEpisode = next)
        controller.handleNaturalPlaybackEnded()
        assertNull(state.value.pendingExitReason)
        tick()
        assertTrue(state.value.postPlayMode is PostPlayMode.AutoPlay)
    }

    @Test
    fun `an automatic next on its way goes, the viewer's own does not`() {
        val searching = PostPlayMode.AutoPlay(next, searching = true)
        state.value = state.value.copy(postPlayMode = searching)
        nextJob = scope.launch { awaitCancellation() }
        byViewer = true
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        tick()
        assertEquals(searching, state.value.postPlayMode)
        assertTrue(nextJob!!.isActive)
        byViewer = false
        val own = nextJob!!
        tick()
        assertNull(state.value.postPlayMode)
        assertTrue(own.isCancelled)
    }

    @Test
    fun `the end does not cancel the viewer's own Next or Previous on its way`() {
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        val press = scope.launch { awaitCancellation() }
        nextJob = press
        byViewer = true
        controller.handleNaturalPlaybackEnded()
        byViewer = false
        state.value = state.value.copy(previousEpisodeSearch = next)
        controller.handleNaturalPlaybackEnded()
        assertTrue(press.isActive)
        assertNull(state.value.pendingExitReason)
        assertEquals("kept for the episode that starts", SleepTimerState.EndOfTitle(target), timer.state.value)
    }

    /** The viewer pressed Next, and the episode ended while its search ran. */
    private fun heldEnd() {
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        nextJob = scope.launch { awaitCancellation() }
        byViewer = true
        state.value = state.value.copy(
            postPlayMode = PostPlayMode.AutoPlay(next, searching = true), playbackEnded = true, pendingExitReason = null
        )
        controller.handleNaturalPlaybackEnded()
        assertNull(state.value.pendingExitReason)
    }

    /** Spec 222 DF3. */
    @Test
    fun `a held end leaves when the viewer cancels the search`() {
        heldEnd()
        controller.onEvent(PlayerEvent.OnDismissNextEpisodeCard)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
        assertEquals(SleepTimerState.Off, timer.state.value)
    }

    @Test
    fun `a held end leaves when the panel its search opened is left without a pick`() {
        heldEnd()
        nextJob = null
        state.value = state.value.copy(postPlayMode = null, showEpisodesPanel = true, showEpisodeStreams = true)
        controller.onEvent(PlayerEvent.OnBackFromEpisodeStreams)
        assertNull("the list is still open", state.value.pendingExitReason)
        controller.onEvent(PlayerEvent.OnDismissEpisodesPanel)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)

        heldEnd()
        nextJob = null
        state.value = state.value.copy(postPlayMode = null, showSourcesPanel = true)
        controller.onEvent(PlayerEvent.OnDismissSourcesPanel)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    @Test
    fun `a held end waits for a pick still opening, and leaves when that is refused`() {
        heldEnd()
        nextJob = null
        state.value = state.value.copy(postPlayMode = null, showEpisodesPanel = true)
        openingPick = scope.launch { awaitCancellation() }
        controller.onEvent(PlayerEvent.OnDismissEpisodesPanel)
        assertNull(state.value.pendingExitReason)
        openingPick = null
        controller.leaveHeldEndForSleep()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    /** Next pressed, no source found by itself: its panel is open while the episode still plays. */
    private fun nextOpenedItsPanel(byViewer: Boolean = true) {
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        nextJob = null
        controller.showEpisodeStreamPicker(video = mockk(relaxed = true), forceRefresh = false, byViewer = byViewer)
        state.value = state.value.copy(playbackEnded = true, pendingExitReason = null, postPlayDismissedForCurrentEpisode = true)
    }

    /** Spec 232 F51. */
    @Test
    fun `the end waits while the panel the viewer's Next opened is open, and nothing starts by itself`() {
        every { controller.streamAutoPlayNextEpisodeEnabledSetting } returns true
        nextOpenedItsPanel()
        controller.handleNaturalPlaybackEnded()
        assertNull(state.value.pendingExitReason)
        assertTrue(state.value.showEpisodesPanel)
        assertNull("no automatic next under it", nextJob)
        assertTrue(controller.sleepHeldByPicker())
        assertEquals(SleepTimerState.EndOfTitle(target), timer.state.value)
        controller.onEvent(PlayerEvent.OnBackFromEpisodeStreams)
        assertNull("the list is still open", state.value.pendingExitReason)
        controller.onEvent(PlayerEvent.OnDismissEpisodesPanel)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    @Test
    fun `the end does not wait for a panel an automatic next or the Episodes button opened, or for one closed before it`() {
        nextOpenedItsPanel(byViewer = false)
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)

        nextOpenedItsPanel()
        controller.showEpisodesPanel()
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)

        nextOpenedItsPanel()
        controller.dismissEpisodesPanel()
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    /** Red team 7a784168: held here, the card would close the panel and its answer leave the ended picture for good. */
    @Test
    fun `an episode that ends in the last of a timer's minutes leaves at once, panel or not`() {
        timer.setMinutes(15)
        positionMs = DURATION - 30_000
        pass(14 * 60 + 10)
        assertNull("it plays out within the timer", timer.card.value)
        controller.showEpisodeStreamPicker(video = mockk(relaxed = true), forceRefresh = false, byViewer = true)
        state.value = state.value.copy(playbackEnded = true)
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
        assertEquals(SleepTimerState.Off, timer.state.value)
    }

    @Test
    fun `the panel counts as the viewer's when his own Next or Previous opened it`() {
        fun panelAfter(press: () -> Unit): Boolean {
            state.value = state.value.copy(
                postPlayMode = null, previousEpisodeSearch = null, showEpisodesPanel = false, showEpisodeStreams = false
            )
            press()
            scheduler.runCurrent()
            assertTrue("a search that finds nothing opens it", state.value.showEpisodeStreams)
            return state.value.viewerSwitchPickerOpen
        }
        assertTrue(panelAfter { controller.playNextEpisode(userInitiated = true) })
        assertFalse(panelAfter { controller.playNextEpisode() })
        every { controller.previousEpisodeVideo } returns mockk<Video>(relaxed = true) { every { id } returns next.videoId }
        state.value = state.value.copy(previousEpisode = next)
        assertTrue(panelAfter { controller.playPreviousEpisode() })
    }

    /** Red team 768f0a3d. */
    @Test
    fun `a held end leaves when the panel's pick opens in another app`() {
        heldEnd()
        nextJob = null
        state.value = state.value.copy(postPlayMode = null, showSourcesPanel = true)
        val link = mockk<Stream>(relaxed = true) {
            every { isExternal() } returns true
            every { getStreamUrl() } returns "https://example.org/watch"
            every { usenet } returns null
        }
        every { controller.context } returns org.robolectric.RuntimeEnvironment.getApplication()
        controller.onEvent(PlayerEvent.OnSourceStreamSelected(link))
        assertFalse(state.value.showSourcesPanel)
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    @Test
    fun `while the title still plays, or without the timer, a closed panel or search leaves nothing`() {
        controller.setSleepTimer(SleepChoice.EndOfEpisode)
        controller.onEvent(PlayerEvent.OnDismissNextEpisodeCard)
        controller.onEvent(PlayerEvent.OnDismissEpisodesPanel)
        assertNull(state.value.pendingExitReason)
        controller.setSleepTimer(SleepChoice.Off)
        state.value = state.value.copy(playbackEnded = true)
        controller.onEvent(PlayerEvent.OnDismissNextEpisodeCard)
        assertNull(state.value.pendingExitReason)
    }

    @Test
    fun `a Next press counts as the viewer's, the automatic one does not`() {
        controller.playNextEpisode(userInitiated = true)
        assertTrue(nextJob!!.isActive && controller.viewerSwitchUnderWay())
        nextJob!!.cancel()
        state.value = state.value.copy(postPlayMode = null)
        controller.playNextEpisode()
        assertTrue(nextJob!!.isActive)
        assertFalse(controller.viewerSwitchUnderWay())
    }

    @Test
    fun `OK on the running choice keeps its time`() {
        controller.setSleepTimer(SleepChoice.Minutes(30))
        val running = timer.state.value
        pass(600)
        controller.setSleepTimer(SleepChoice.Minutes(30))
        assertEquals(running, timer.state.value)
        controller.setSleepTimer(SleepChoice.Minutes(15))
        assertEquals(SleepTimerState.At(25 * MINUTE, 15), timer.state.value)
    }

    @Test
    fun `the last ten minutes play out, then nothing follows`() {
        positionMs = DURATION - 5 * MINUTE
        timer.setMinutes(15)
        pass(14 * 60)
        assertNull(timer.card.value)
        positionMs = DURATION - MINUTE
        tick()
        assertNull("no Next card in the timer's last minute", state.value.postPlayMode)
        pass(60)
        assertEquals(SleepTimerState.EndOfTitle(target), timer.state.value)
        controller.handleNaturalPlaybackEnded()
        assertEquals(PlayerExitReason.SleepTimer, state.value.pendingExitReason)
    }

    @Test
    fun `Are you still watching waits under the card and starts its minute afresh`() {
        controller.enterStillWatchingPromptMode()
        paused = true
        pass(30)
        assertEquals(30, (state.value.postPlayMode as PostPlayMode.StillWatching).countdownSec)
        timer.setMinutes(15)
        controller.onSleepCard(true)
        pass(300)
        assertNull(state.value.pendingExitReason)
        controller.onSleepCard(false)
        pass(59)
        assertNull(state.value.pendingExitReason)
        pass(1)
        assertEquals(PlayerExitReason.StillWatchingPrompt, state.value.pendingExitReason)
    }

    private companion object {
        const val MINUTE = 60_000L
        const val DURATION = 45 * MINUTE
    }
}
