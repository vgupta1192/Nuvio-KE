package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.text.CuesWithTiming
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.TrackPreference
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PersistedTrackPreference
import com.nuvio.tv.data.local.TrackPreferenceDataStore
import com.nuvio.tv.domain.model.Subtitle
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Spec 222: a hold of the player's Subtitles button switches subtitles off and back on (X3-08), and a short rewind
 * with subtitles off shows them for a moment (X3-06; its timing: [RewindSubtitlesTest]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HoldSubtitlesTest {

    private val exoEngine = InternalPlayerEngine.EXOPLAYER
    private val mpvEngine = InternalPlayerEngine.MVP_PLAYER
    private val scheduler = TestCoroutineScheduler()
    private val controllerScope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
    private val state = MutableStateFlow(PlayerUiState(isPlaying = true, showControls = false))
    private val selection = TrackSelectionState()
    private val exo = mockk<ExoPlayer>(relaxed = true) { every { playbackState } returns Player.STATE_READY }
    private val mpv = mockk<NuvioMpvSurfaceView>(relaxed = true)
    private val store = mockk<TrackPreferenceDataStore>(relaxed = true)
    private var record: PersistedTrackPreference? = null
    private var engine = exoEngine
    private var url = "https://cdn.example/title.mkv"
    private val sidecar = SidecarSubtitle()
    private var deferredAddon: Subtitle? = null
    private var selectJob: Job? = null
    private var selectKey: String? = null
    private var tooLargeKey: String? = null
    private val delayUs = AtomicLong(700_000L)
    private var positionMs = 600_000L
    private var previewMs: Long? = null
    private var afterRewind = true

    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { scope } returns controllerScope
        every { _uiState } returns state
        every { trackSelection } returns selection
        every { trackPreferenceDataStore } returns store
        every { currentInternalPlayerEngine } answers { engine }
        every { mpvView } answers { mpv.takeIf { engine == mpvEngine } }
        every { _exoPlayer } answers { exo.takeIf { engine == exoEngine } }
        every { requestedUseLibassByUser } returns false
        every { activePlayerUsesLibass } returns false
        every { currentStreamUrl } answers { url }
        every { contentId } returns "tt1"
        every { currentVideoId } returns "tt1:1:1"
        every { currentFilename } returns null
        every { hasScannedTextTracksOnce } returns true
        every { subtitleDelayUs } returns delayUs
        every { audioDelayUs } returns AtomicLong()
        every { mpvAddonSubtitleSelectJob } answers { selectJob }
        every { mpvAddonSubtitleSelectJob = any() } answers { selectJob = firstArg() }
        every { mpvAddonSubtitleSelectKey } answers { selectKey }
        every { mpvAddonSubtitleSelectKey = any() } answers { selectKey = firstArg() }
        every { mpvTooLargeAddonSubtitleKey } answers { tooLargeKey }
        every { mpvTrackRefreshInProgress } returns false
        every { currentPlayerSettings.subtitleAutoSyncEnabled } returns false
        every { deferredAutoAddonSubtitle } answers { deferredAddon }
        every { deferredAutoAddonSubtitle = any() } answers { deferredAddon = firstArg() }
        every { mainSidecar } returns sidecar
        every { activeSidecarSubtitleKey } answers { sidecar.key }
        every { sidecarTimedCues } answers { sidecar.timedCues }
        every { currentPlayerSettings.subtitlesAfterRewind } answers { afterRewind }
        every { hasRenderedFirstFrame } returns true
        every { startPrimeTargetMs } returns null
        every { pendingPreviewSeekPosition } answers { previewMs }
        every { pendingPreviewSeekPosition = any() } answers { previewMs = firstArg() }
    }

    private val english = track(0, "English", "eng", "1")
    private val arabic = track(1, "Arabic", "ara", "2")
    private val addon = Subtitle(id = "sub-ar", url = "https://subs.example/ar.srt", lang = "ar", addonName = "Subs", addonLogo = null)
    private val off = RememberedSubtitleSelection.Disabled

    private fun track(index: Int, name: String, language: String, id: String) =
        TrackInfo(index = index, name = name, language = language, trackId = id)

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        mockkStatic(SUBTITLE_FILE, SELECTION_FILE)
        // updatePlaybackTimeline's default arguments read the field itself, which a mock leaves null.
        PlayerRuntimeController::class.java.getDeclaredField("_playbackTimeline")
            .apply { isAccessible = true }
            .set(controller, MutableStateFlow(PlaybackTimelineState()))
        coEvery { controller.downloadSubtitleBody(any(), any(), any()) } coAnswers { awaitCancellation() }
        coEvery { store.load(any()) } answers { record }
        coEvery { store.save(any(), any()) } answers { record = secondArg() }
        // The mocked player lists no track groups; what matters here is which track is asked for.
        every { controller.selectSubtitleTrack(any()) } answers {
            state.value = state.value.copy(selectedSubtitleTrackIndex = secondArg(), selectedAddonSubtitle = null)
        }
        every { exo.duration } returns 5_400_000L
        every { exo.currentPosition } answers { positionMs }
        every { exo.seekTo(any()) } answers { positionMs = firstArg() }
        every { mpv.durationMs() } returns 5_400_000L
        every { mpv.currentPositionMs() } answers { positionMs }
        every { mpv.seekToMs(any(), any(), any()) } answers { positionMs = firstArg() }
        every { mpv.disableSubtitles() } returns true
        every { mpv.selectSubtitleTrackById(any()) } returns true
        every { mpv.readTrackSnapshot() } returns MpvTrackSnapshot(emptyList(), emptyList())
        coEvery { mpv.refreshTrackSnapshot() } returns null
        show()
    }

    @After
    fun tearDown() {
        controllerScope.cancel()
        clearMocks(controller, exo, mpv, store)
        unmockkStatic(SUBTITLE_FILE, SELECTION_FILE)
        unmockkStatic(Log::class)
    }

    private fun show(
        tracks: List<TrackInfo> = listOf(english, arabic),
        addons: List<Subtitle> = emptyList(),
        preferred: String = "en",
        internal: Int = -1,
        selectedAddon: Subtitle? = null
    ) {
        state.value = state.value.copy(
            subtitleTracks = tracks, addonSubtitles = addons, selectedSubtitleTrackIndex = internal,
            selectedAddonSubtitle = selectedAddon, subtitleDelayMs = 700,
            subtitleStyle = state.value.subtitleStyle.copy(preferredLanguage = preferred, useForcedSubtitles = false)
        )
    }

    private fun hold() {
        controller.onEvent(PlayerEvent.OnHoldSubtitles)
        scheduler.runCurrent()
    }

    private fun savedOff() = PersistedTrackPreference(
        subtitleType = "DISABLED", subtitleLanguage = null, subtitleName = null, subtitleTrackId = null,
        subtitleIsForced = null, addonSubtitleId = null, addonSubtitleUrl = null, addonSubtitleAddonName = null,
        addonSubtitleLabel = null, audioLanguage = "fre", audioName = "French", audioTrackId = "12"
    )

    private val saved get() = record?.subtitleType

    @Test
    fun `a hold turns a built-in subtitle off without the panel, and the next one brings it back`() {
        for (on in listOf(exoEngine, mpvEngine)) {
            engine = on
            show(internal = 1) // the preferred language is English: the automatic pick would take the other one
            hold()
            assertEquals(-1, state.value.selectedSubtitleTrackIndex)
            assertEquals(SubtitleHoldNotice.Off, state.value.subtitleHoldNotice)
            assertFalse(state.value.showSubtitleOverlay)
            assertEquals("counts as None, for the next episode too", "DISABLED", saved)

            controller.onEvent(PlayerEvent.OnSubtitleHoldNoticeShown)
            assertNull(state.value.subtitleHoldNotice)
            hold()
            assertEquals(1, state.value.selectedSubtitleTrackIndex)
            assertEquals(SubtitleHoldNotice.On(track = arabic), state.value.subtitleHoldNotice)
            assertFalse(state.value.showSubtitleOverlay)
            assertEquals("INTERNAL", saved)
            assertEquals(700, state.value.subtitleDelayMs)
            assertEquals(700_000L, delayUs.get())
        }
    }

    @Test
    fun `None in the panel keeps the subtitle for a hold too`() {
        show(internal = 1)
        controller.onEvent(PlayerEvent.OnDisableSubtitles)
        assertTrue(state.value.showSubtitleOverlay)
        assertNull(state.value.subtitleHoldNotice)
        hold()
        assertEquals(1, state.value.selectedSubtitleTrackIndex)
    }

    /** Red team r1, major: after a source or engine switch the list may not hold the kept subtitle. */
    @Test
    fun `on mpv a subtitle the addon list does not hold still counts as on`() {
        engine = mpvEngine
        val external = MpvTrack(
            id = 3, type = "sub", name = controller.buildAddonSubtitleTrackId(addon), language = "ar", codec = null,
            channelCount = null, isSelected = true, isForced = false, isExternal = true
        )
        show(addons = emptyList(), selectedAddon = addon)
        coEvery { mpv.refreshTrackSnapshot() } returns MpvTrackSnapshot(emptyList(), listOf(external))
        controller.updateMpvAvailableTracks()
        scheduler.runCurrent()
        assertEquals(addon, state.value.selectedAddonSubtitle)
        coEvery { mpv.refreshTrackSnapshot() } returns null
        hold()
        assertEquals(SubtitleHoldNotice.Off, state.value.subtitleHoldNotice)
        assertNull(state.value.selectedAddonSubtitle)
    }

    /** Red team r1, minor. */
    @Test
    fun `on mpv a hold turns off a subtitle still downloading and keeps it, not the one before`() {
        engine = mpvEngine
        show(addons = listOf(addon), internal = 1)
        hold() // keeps Arabic, built in
        controller.onEvent(PlayerEvent.OnSelectAddonSubtitle(addon))
        scheduler.runCurrent()
        assertNull("not loaded yet", state.value.selectedAddonSubtitle)
        hold()
        assertEquals(SubtitleHoldNotice.Off, state.value.subtitleHoldNotice)
        assertEquals(false, selectJob?.isActive)
        assertEquals("DISABLED", saved)
        hold()
        assertEquals(SubtitleHoldNotice.On(addon = addon), state.value.subtitleHoldNotice)
        assertEquals(true, selectJob?.isActive)
        hold()
        assertEquals("the hold after On is Off", SubtitleHoldNotice.Off, state.value.subtitleHoldNotice)
    }

    /** Red team r2. */
    @Test
    fun `on mpv a kept subtitle over the size cap gives way to the automatic pick`() {
        engine = mpvEngine
        show(addons = listOf(addon), selectedAddon = addon)
        hold()
        tooLargeKey = addonSubtitleKey(addon)
        hold()
        assertEquals(SubtitleHoldNotice.On(track = english), state.value.subtitleHoldNotice)
        assertEquals(0, state.value.selectedSubtitleTrackIndex)
    }

    private fun fittedOnScreen(cues: List<CuesWithTiming>) {
        show(tracks = emptyList(), addons = listOf(addon), selectedAddon = addon)
        state.value = state.value.copy(autoSyncedSubtitleKey = addonSubtitleKey(addon))
        sidecar.key = addonSubtitleKey(addon)
        sidecar.timedCues = cues
        sidecar.rawBody = CompletableDeferred("body")
    }

    @Test
    fun `an addon subtitle AutoSync fitted comes back fitted, with no download`() {
        val cues = listOf(CuesWithTiming(emptyList(), 1_000_000L, 1_000_000L))
        fittedOnScreen(cues)
        hold()
        assertNull(sidecar.key)
        assertTrue(sidecar.timedCues.isEmpty())
        hold()
        assertEquals(addon, state.value.selectedAddonSubtitle)
        assertEquals(addonSubtitleKey(addon), sidecar.key)
        assertSame(cues, sidecar.timedCues)
        assertEquals(addonSubtitleKey(addon), state.value.autoSyncedSubtitleKey)
        assertEquals(SubtitleHoldNotice.On(addon = addon), state.value.subtitleHoldNotice)
        assertEquals("ADDON", saved)
        coVerify(exactly = 0) { controller.downloadSubtitleBody(any(), any(), any()) }
    }

    @Test
    fun `on another source the kept addon subtitle is loaded again, not shown with the old fit`() {
        fittedOnScreen(listOf(CuesWithTiming(emptyList(), 1_000_000L, 1_000_000L)))
        hold()
        url = "https://cdn.example/other.mkv"
        hold()
        assertEquals(addon, state.value.selectedAddonSubtitle)
        assertNull(state.value.autoSyncedSubtitleKey)
        assertTrue(sidecar.timedCues.isEmpty())
        coVerify(exactly = 1) { controller.downloadSubtitleBody(addon.url, any(), any()) }
    }

    @Test
    fun `on mpv the fitted copy comes back by its track id`() {
        engine = mpvEngine
        fun external(id: Int, on: Boolean) = MpvTrack(
            id = id, type = "sub", name = controller.buildAddonSubtitleTrackId(addon), language = "ar", codec = null,
            channelCount = null, isSelected = on, isForced = false, isExternal = true
        )
        fittedOnScreen(emptyList())
        every { mpv.readTrackSnapshot() } returns MpvTrackSnapshot(emptyList(), listOf(external(3, false), external(4, true)))
        hold()
        hold()
        verify(exactly = 1) { mpv.selectSubtitleTrackById(4) }
        assertEquals(addon, state.value.selectedAddonSubtitle)
        assertEquals(addonSubtitleKey(addon), state.value.autoSyncedSubtitleKey)

        // A new core numbers its tracks anew: loaded the normal way.
        hold()
        selection.playerStarting(url, "tt1")
        selection.awaitingTracks = false
        hold()
        verify(exactly = 1) { mpv.selectSubtitleTrackById(any()) }
        coVerify { controller.downloadSubtitleBody(addon.url, any(), any()) }
    }

    @Test
    fun `with nothing kept, a hold takes the automatic pick and Off is no longer the title's choice`() {
        record = savedOff()
        selection.preferenceLoaded("tt1", TrackPreference(RememberedTrackSelection("fre", "French", "12"), off))
        selection.playerStarting(url, "tt1")
        controller.applyPersistedTrackPreference(emptyList(), state.value.subtitleTracks)
        controller.tryAutoSelectPreferredSubtitleFromAvailableTracks()
        assertEquals("the saved Off holds", -1, state.value.selectedSubtitleTrackIndex)

        hold()
        assertEquals(0, state.value.selectedSubtitleTrackIndex)
        assertEquals(SubtitleHoldNotice.On(track = english), state.value.subtitleHoldNotice)
        assertNull(saved)
        assertEquals("the audio choice stays", "French", record?.audioName)
        selection.episodeSwitchSubtitlesReset()
        assertFalse(selection.autoSubtitleSelected)
    }

    @Test
    fun `with nothing to pick either, the panel opens and Off stands`() {
        show(preferred = "none")
        controller.rememberSubtitleDisabled()
        selection.autoSubtitleSelected = true
        hold()
        assertTrue(state.value.showSubtitleOverlay)
        assertNull(state.value.subtitleHoldNotice)
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
        assertTrue(selection.isUserExplicitSubtitleSelection)
        assertEquals("DISABLED", saved)
    }

    @Test
    fun `the next episode forgets the kept subtitle`() {
        show(internal = 1)
        hold()
        selection.newContent()
        hold()
        assertEquals("the automatic pick", 0, state.value.selectedSubtitleTrackIndex)
    }

    @Test
    fun `off drops an addon subtitle parked for the next pause`() {
        show(internal = 1)
        deferredAddon = addon
        hold()
        assertNull(deferredAddon)
    }

    // After a rewind (X3-06).

    private fun left(presses: Int = 1) = repeat(presses) {
        controller.onEvent(PlayerEvent.OnPreviewSeekBy(-10_000L))
        controller.onEvent(PlayerEvent.OnCommitPreviewSeek)
    }

    private fun playTo(ms: Long) {
        positionMs = ms
        controller.updateRewindSubtitlesAt(ms)
    }

    private fun audio(language: String?) {
        state.value = state.value.copy(
            audioTracks = listOf(TrackInfo(index = 0, name = "Audio", language = language)), selectedAudioTrackIndex = 0
        )
    }

    /** The automatic pick has run and left subtitles off: without that, off is not where the player rests. */
    private fun settledOff() { selection.autoSubtitleSelected = true }

    private val on get() = state.value.selectedSubtitleTrackIndex

    @Test
    fun `a rewind shows the preferred language before the seek, until back at the start, and nothing is remembered`() {
        settledOff()
        for (e in listOf(exoEngine, mpvEngine)) {
            engine = e
            show(preferred = "ar")
            val start = positionMs
            var shownAtSeek = -1
            every { exo.seekTo(any()) } answers { shownAtSeek = on; positionMs = firstArg() }
            every { mpv.seekToMs(any(), any(), any()) } answers { shownAtSeek = on; positionMs = firstArg() }
            left()
            assertEquals("$e", 1, shownAtSeek)
            // A tracks update while it shows: not carried to another engine, not saved.
            controller.rememberEffectiveExoSubtitleSelectionForEngineSwitch(state.value.subtitleTracks, 1)
            controller.applyPersistedTrackPreference(emptyList(), state.value.subtitleTracks)
            playTo(start - 5_000L)
            assertEquals(1, on)
            playTo(start)
            assertEquals(-1, on)
            scheduler.runCurrent()
            assertNull(record)
            assertNull(selection.rememberedTrackPreference)
            assertNull(selection.effectiveSubtitleSelectionForEngineSwitch)
            assertNull(selection.keptSubtitle)
            assertFalse(selection.isUserExplicitSubtitleSelection)
        }
    }

    @Test
    fun `going back further than 30 seconds shows nothing, and the fifth press does not either`() {
        settledOff()
        left(3)
        assertEquals(0, on)
        left()
        assertEquals(-1, on)
        left()
        assertEquals(-1, on)
    }

    @Test
    fun `with the controls on screen, the switch off, or subtitles still loading, a rewind shows nothing`() {
        settledOff()
        state.value = state.value.copy(showControls = true)
        left()
        assertEquals(-1, on)
        state.value = state.value.copy(showControls = false, isLoadingAddonSubtitles = true)
        left()
        assertEquals(-1, on)
        state.value = state.value.copy(isLoadingAddonSubtitles = false)
        deferredAddon = addon
        left()
        assertEquals(-1, on)
        assertEquals("still parked for the next pause", addon, deferredAddon)
        deferredAddon = null
        afterRewind = false
        left()
        assertEquals(-1, on)
        afterRewind = true
        left()
        assertEquals(0, on)
    }

    @Test
    fun `with no Preferred Language it is the language being spoken, and never another one or a forced one`() {
        show(preferred = "none")
        audio("ara")
        left()
        assertEquals(1, on)
        controller.onEvent(PlayerEvent.OnSeekTo(positionMs + 60_000L))
        assertEquals("a seek past the start ends it", -1, on)

        audio(null)
        left()
        assertEquals("unknown", -1, on)
        show(preferred = "fr")
        audio("eng")
        left()
        assertEquals("not the spoken language instead", -1, on)
        show(tracks = listOf(track(0, "English", "eng", "1").copy(isForced = true)))
        left()
        assertEquals(-1, on)
        coVerify(exactly = 0) { controller.downloadSubtitleBody(any(), any(), any()) }
    }

    @Test
    fun `an addon subtitle turned off comes back for the rewind without a download, only in the wanted language`() {
        val cues = listOf(CuesWithTiming(emptyList(), 1_000_000L, 1_000_000L))
        fittedOnScreen(cues)
        show(preferred = "ar", selectedAddon = addon)
        controller.onEvent(PlayerEvent.OnDisableSubtitles)
        state.value = state.value.copy(showControls = false)
        scheduler.runCurrent()
        val start = positionMs
        left()
        assertEquals(addon, state.value.selectedAddonSubtitle)
        assertSame(cues, sidecar.timedCues)
        playTo(start - 1L)
        playTo(start)
        assertNull(state.value.selectedAddonSubtitle)
        assertNull(sidecar.key)
        scheduler.runCurrent()
        assertEquals("DISABLED", saved)
        assertTrue("still there for a hold", selection.keptSubtitle is KeptSubtitle.Addon)

        show(preferred = "en")
        left()
        assertNull(state.value.selectedAddonSubtitle)
        assertEquals(0, on)
        coVerify(exactly = 0) { controller.downloadSubtitleBody(any(), any(), any()) }
    }

    @Test
    fun `the built-in subtitle turned off comes before another one in the same language`() {
        show(tracks = listOf(english, track(1, "English commentary", "eng", "2")), internal = 1)
        hold()
        left()
        assertEquals(1, on)
        // A tracks update while it shows: the automatic pick would take the first one.
        selection.releaseAutomaticPick()
        controller.tryAutoSelectPreferredSubtitleFromAvailableTracks()
        assertEquals(1, on)
    }

    /** Red team r1, major: the lists still mark it as selected at the moment of the switch. */
    @Test
    fun `an engine switch while it shows carries Off, not the rewind's subtitle`() {
        for (e in listOf(exoEngine, mpvEngine)) {
            engine = e
            settledOff()
            show(preferred = "ar")
            left()
            assertEquals("$e", 1, on)
            state.value = state.value.copy(subtitleTracks = listOf(english, arabic.copy(isSelected = true)))
            controller.rememberCurrentTrackPreferenceForEngineSwitch()
            assertEquals("$e", off, selection.pendingEngineSwitchTrackPreference?.preference?.subtitle)
            assertEquals(-1, on)
            selection.newStream()
        }
    }

    @Test
    fun `a pick by hand while it shows stays on, None is remembered and keeps the subtitle from before`() {
        val start = positionMs
        left()
        assertTrue(selection.rewindSubtitles.showing)
        controller.onEvent(PlayerEvent.OnSelectSubtitleTrack(0))
        playTo(start - 1L)
        playTo(start + 60_000L)
        assertEquals(0, on)
        scheduler.runCurrent()
        assertEquals("INTERNAL", saved)

        controller.pickInternalSubtitle(1)
        controller.turnSubtitlesOff()
        state.value = state.value.copy(showControls = false)
        left()
        assertEquals(0, on)
        hold()
        assertEquals(SubtitleHoldNotice.Off, state.value.subtitleHoldNotice)
        assertEquals("DISABLED", saved)
        hold()
        assertEquals("Arabic, not the one the rewind showed", 1, on)
    }

    @Test
    fun `another subtitle put on meanwhile is left on`() {
        settledOff()
        val start = positionMs
        left()
        assertEquals(0, on)
        state.value = state.value.copy(selectedSubtitleTrackIndex = 1)
        playTo(start - 1L)
        playTo(start)
        assertEquals(1, on)
        assertFalse(selection.rewindSubtitles.showing)
    }

    @Test
    fun `a rebuild while it shows carries Off, not the rewind's subtitle`() {
        controller.rememberSubtitleDisabled()
        selection.autoSubtitleSelected = true
        left()
        assertEquals(0, on)
        controller.seedTrackPreferenceCarryForPlayerRebuild()
        assertEquals(-1, on)
        assertNull(selection.pendingEngineSwitchTrackPreference?.preference?.subtitle)
        assertEquals("a chosen Off is restored from here", off, selection.persistedTrackPreference?.subtitle)
    }

    /** The saved Off can still be pending when a video lists no built-in subtitle; it must not blank the rewind's. */
    @Test
    fun `a saved Off still pending does not turn it off`() {
        val cues = listOf(CuesWithTiming(emptyList(), 1_000_000L, 1_000_000L))
        fittedOnScreen(cues)
        show(tracks = emptyList(), preferred = "ar", selectedAddon = addon)
        hold()
        selection.persistedTrackPreference = TrackPreference(subtitle = off)
        left()
        controller.applyPersistedTrackPreference(listOf(TrackInfo(0, "Audio", "eng")), emptyList())
        assertEquals(addon, state.value.selectedAddonSubtitle)
    }

    private companion object {
        const val SUBTITLE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerSubtitleTimingKt"
        const val SELECTION_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerTrackSelectionKt"
    }
}
