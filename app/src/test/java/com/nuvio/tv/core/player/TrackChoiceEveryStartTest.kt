package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.Player
import com.nuvio.tv.core.player.PlayerRuntimeController.PendingAudioSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.TrackPreference
import com.nuvio.tv.core.player.autosync.AutoSyncResolvedTimeline
import com.nuvio.tv.core.player.autosync.AutoSyncTimelineRetimeResult
import com.nuvio.tv.core.player.autosync.AutomaticSubtitleSync
import com.nuvio.tv.core.stream.FailureCause
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PersistedTrackPreference
import com.nuvio.tv.data.local.TrackPreferenceDataStore
import com.nuvio.tv.data.local.toTrackPreference
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.UsenetRow
import com.nuvio.tv.domain.model.Video
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Spec 216 § Every start: whichever way a player starts, it gets the title's choice. The switches, reopens and rebuilds
 * are the real ones; [PlayerRuntimeController.initializePlayer] is stubbed to its one call to
 * [prepareTrackChoiceForStart], ExoPlayer's own reset and the addon fetch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackChoiceEveryStartTest {

    private val exo = InternalPlayerEngine.EXOPLAYER
    private val mpvEngine = InternalPlayerEngine.MVP_PLAYER
    private val french = RememberedTrackSelection("fre", "French", "12")
    private val arabic = RememberedSubtitleSelection.Internal(RememberedTrackSelection("ara", "Arabic", "2"))
    private val off = RememberedSubtitleSelection.Disabled
    private val arabicAddon = addon("ar")
    private val addonChoice = RememberedSubtitleSelection.Addon(arabicAddon.id, arabicAddon.url, "ar", "Subs")

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkObject(AutomaticSubtitleSync)
        mockkStatic(Log::class)
        mockkStatic(INIT_FILE, LIFECYCLE_FILE, TORRENT_FILE, SUBTITLE_FILE)
    }

    @After
    fun tearDown() {
        unmockkStatic(INIT_FILE, LIFECYCLE_FILE, TORRENT_FILE, SUBTITLE_FILE)
        unmockkStatic(Log::class)
        unmockkObject(AutomaticSubtitleSync)
        PlaybackConnectionEvents.stepClock = null
    }

    private fun addon(lang: String) =
        Subtitle(id = "sub-$lang", url = "https://subs.example/$lang.srt", lang = lang, addonName = "Subs", addonLogo = null)

    private fun stream(url: String?, infoHash: String? = null, usenet: UsenetRow? = null) = Stream(
        name = "Source", title = null, description = null, url = url, ytId = null, infoHash = infoHash, fileIdx = null,
        externalUrl = null, behaviorHints = null, addonName = "Addon", addonLogo = null, usenet = usenet
    )

    private val direct = stream("https://cdn.example/other.mkv")
    private val torrent = stream(url = null, infoHash = "a".repeat(40))
    private val usenet = stream(url = null, usenet = UsenetRow("h1", 0L, "Indexer"))
    private val episode2 = Video(
        id = "tt1:1:2", title = "Two", released = null, thumbnail = null, season = 1, episode = 2, overview = null
    )

    /** One player session on [engine] over [saved]; its jobs end with [end]. */
    private inner class Session(var engine: InternalPlayerEngine, saved: TrackPreference? = null) {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
        val state = MutableStateFlow(
            PlayerUiState().let { it.copy(subtitleStyle = it.subtitleStyle.copy(preferredLanguage = "en", useForcedSubtitles = false)) }
        )
        val selection = TrackSelectionState()
        val view = mockk<NuvioMpvSurfaceView>(relaxed = true)
        val delays = mutableMapOf<String, Int>()
        var record: PersistedTrackPreference? = saved?.persisted()
        var readGate: CompletableDeferred<Unit>? = null
        var readFails = false
        var url = "https://cdn.example/first.mkv"
        var videoId = "tt1:1:1"
        var attachedView: NuvioMpvSurfaceView? = view
        var rendered = false
        var starts = 0
        private var initJob: Job? = null
        private var fetchJob: Job? = null
        private var usenetJob: Job? = null
        private var usenetUrl: String? = null
        private var usenetHandle: String? = null
        private var openedSession: UsenetSession? = null
        private var startupClaim: Pair<String, String>? = null
        private var pendingAudio: PendingAudioSelection? = null
        private var addonsOn = false
        /** The phone's files by video id (Spec 222 X3-09). */
        val phoneFiles = mutableMapOf<String, Subtitle>()

        val store = mockk<TrackPreferenceDataStore>(relaxed = true) {
            coEvery { load(any()) } coAnswers {
                readGate?.await()
                if (readFails) throw IOException("no disk")
                record
            }
            coEvery { save(any(), any()) } coAnswers { record = secondArg() }
            coEvery { loadSubtitleDelayMs(any()) } coAnswers {
                val savedDelay = delays[firstArg()]
                readGate?.await()
                savedDelay
            }
            coEvery { saveSubtitleDelayMs(any(), any()) } coAnswers {
                val delayMs = secondArg<Int?>()
                if (delayMs == null) delays.remove(firstArg<String>()) else delays[firstArg()] = delayMs
            }
        }

        val controller: PlayerRuntimeController = mockk(relaxed = true) {
            every { this@mockk.scope } returns this@Session.scope
            every { _uiState } returns state
            every { trackSelection } returns selection
            every { trackPreferenceDataStore } returns store
            coEvery { phoneSubtitleStore.find(any()) } answers { phoneFiles[firstArg()] }
            every { currentInternalPlayerEngine } answers { engine }
            every { sessionPlayerEngine } answers { engine }
            every { runtimeInternalPlayerEngineOverride } returns null
            every { mpvView } answers { attachedView.takeIf { engine == mpvEngine } }
            every { mpvView = any() } answers { attachedView = firstArg() }
            every { _exoPlayer } returns null
            every { mpvBarredForStream } returns false
            every { mpvInitializationInProgress } returns false
            every { streamOnSavedAccessSite } returns false
            every { p2pEnabled } returns true
            every { placeholderRejectedForStream } returns true // no live position to carry
            every { startFromBeginningPending } returns true // no saved progress to read
            every { contentId } returns "tt1"
            every { contentType } returns "series"
            every { currentVideoId } answers { this@Session.videoId }
            every { currentVideoId = any() } answers { this@Session.videoId = firstArg() }
            every { currentStreamUrl } answers { url }
            every { currentStreamUrl = any() } answers { url = firstArg() }
            every { currentHeaders } returns emptyMap()
            every { currentStreamSubtitles } returns emptyList()
            every { currentFilename } returns null
            every { hasScannedTextTracksOnce } returns true
            every { hasRenderedFirstFrame } answers { rendered }
            every { hasRenderedFirstFrame = any() } answers { rendered = firstArg() }
            every { playbackTimeline } returns MutableStateFlow(PlaybackTimelineState(currentPosition = 90_000L))
            every { subtitleDelayUs } returns AtomicLong()
            every { mainSidecar } returns SidecarSubtitle()
            every { sidecarTimedCues } returns emptyList()
            every { activeSidecarSubtitleKey } returns null
            every { sourceStreamsScope } returns null
            every { episodeStreamsScope } returns null
            every { lastAppliedPlayerSettings } returns null
            every { errorRetryJob } returns null
            every { usenetResolveJob } returns null
            every { autoSyncStartupClaim } answers { startupClaim }
            every { autoSyncStartupClaim = any() } answers { startupClaim = firstArg() }
            every { pendingAudioSelectionAfterSubtitleRefresh } answers { pendingAudio }
            every { pendingAudioSelectionAfterSubtitleRefresh = any() } answers { pendingAudio = firstArg() }
            every { addonSubtitleFetchJob } answers { fetchJob }
            every { addonSubtitleFetchJob = any() } answers { fetchJob = firstArg() }
            every { addonSubtitlesEnabled } answers { addonsOn }
            every { playerSettingsDataStore.playerSettings } returns emptyFlow()
            every { addonRepository.getInstalledAddons() } returns MutableSharedFlow() // still loading
            every { usenetStreamJob } answers { usenetJob }
            every { usenetStreamJob = any() } answers { usenetJob = firstArg() }
            every { usenetSessionUrl } answers { usenetUrl }
            every { usenetSessionUrl = any() } answers { usenetUrl = firstArg() }
            every { currentUsenetHandle } answers { usenetHandle }
            every { currentUsenetHandle = any() } answers { usenetHandle = firstArg() }
            every { resolvedUsenetSession } answers { openedSession }
            every { resolvedUsenetSession = any() } answers { openedSession = firstArg() }
            every { usenetPlayback.isLive(any()) } returns false
            coEvery { usenetPlayback.open(any(), any(), any()) } coAnswers {
                UsenetSession(url = "http://127.0.0.1/usenet/${starts + 1}", filename = "film.mkv", size = 0L)
            }
        }

        init {
            every { controller.initializePlayer(any(), any(), any(), any(), any()) } answers {
                initJob?.cancel()
                arg<InternalPlayerEngine?>(3)?.let { engine = it }
                rendered = false
                initJob = scope.launch {
                    controller.prepareTrackChoiceForStart()
                    if (engine == exo) controller.resetAddonSubtitleStateForNewStream()
                    starts++
                    controller.fetchAddonSubtitles()
                }
            }
            every { controller.releasePlayer(any()) } answers { initJob?.cancel() }
            every { controller.launchTorrentSourceStream(any(), any(), any()) } answers {
                url = "http://127.0.0.1/torrent"
                controller.preparePlaybackBeforeStart(url, emptyMap(), loadSavedProgress = false)
            }
            coEvery { controller.downloadSubtitleBody(any(), any(), any()) } coAnswers { awaitCancellation() }
        }

        fun run() = scheduler.runCurrent()

        fun firstStart() {
            controller.preparePlaybackBeforeStart(url, emptyMap(), loadSavedProgress = false)
            run()
        }

        /** The player lists its tracks with its own first ones on, then confirms what the restore selected. */
        fun listTracks(
            audio: List<String> = listOf("English", "French"),
            subtitles: List<String> = listOf("English", "Arabic"),
            addons: List<Subtitle>? = null
        ) {
            if (addons != null) state.value = state.value.copy(addonSubtitles = addons, isLoadingAddonSubtitles = false)
            update(audio, subtitles, audioOn = 0, subtitleOn = 0)
            update(audio, subtitles, state.value.selectedAudioTrackIndex, state.value.selectedSubtitleTrackIndex)
            rendered = true
        }

        private fun update(audio: List<String>, subtitles: List<String>, audioOn: Int, subtitleOn: Int) {
            state.value = state.value.copy(
                audioTracks = audio.mapIndexed { i, name -> track(i, name, 11 + i, on = i == audioOn) },
                subtitleTracks = subtitles.mapIndexed { i, name -> track(i, name, 1 + i, on = i == subtitleOn) },
                selectedAudioTrackIndex = audioOn,
                selectedSubtitleTrackIndex = subtitleOn
            )
            controller.applyPersistedTrackPreference(state.value.audioTracks, state.value.subtitleTracks)
            controller.tryAutoSelectPreferredSubtitleFromAvailableTracks()
        }

        fun withAddons() = apply { addonsOn = true }

        fun playing() = apply {
            firstStart()
            listTracks()
        }

        fun saved(): TrackPreference? = record?.toTrackPreference()

        fun assertChosen(what: String, subtitleIndex: Int) {
            assertEquals("$what: audio", 1, state.value.selectedAudioTrackIndex)
            assertEquals("$what: subtitle", subtitleIndex, state.value.selectedSubtitleTrackIndex)
            assertNull("$what: addon", state.value.selectedAddonSubtitle)
        }

        /** Clears the mocks too: MockK keeps each one's recorded calls for the whole test run. */
        fun end() {
            scope.cancel()
            clearMocks(controller, view, store)
        }
    }

    private fun track(index: Int, name: String, id: Int, on: Boolean) = TrackInfo(
        index = index, name = name, language = LANGUAGES.getValue(name), trackId = "$id", isSelected = on
    )

    private fun TrackPreference.persisted(): PersistedTrackPreference {
        val builtIn = (subtitle as? RememberedSubtitleSelection.Internal)?.track
        val fromAddon = subtitle as? RememberedSubtitleSelection.Addon
        return PersistedTrackPreference(
            subtitleType = when (subtitle) {
                is RememberedSubtitleSelection.Internal -> "INTERNAL"
                is RememberedSubtitleSelection.Addon -> "ADDON"
                RememberedSubtitleSelection.Disabled -> "DISABLED"
                RememberedSubtitleSelection.Phone -> "PHONE"
                null -> null
            },
            subtitleLanguage = builtIn?.language ?: fromAddon?.language,
            subtitleName = builtIn?.name,
            subtitleTrackId = builtIn?.trackId,
            subtitleIsForced = null,
            addonSubtitleId = fromAddon?.id,
            addonSubtitleUrl = fromAddon?.url,
            addonSubtitleAddonName = fromAddon?.addonName,
            addonSubtitleLabel = null,
            audioLanguage = audio?.language,
            audioName = audio?.name,
            audioTrackId = audio?.trackId
        )
    }

    private fun session(engine: InternalPlayerEngine, saved: TrackPreference? = null, body: Session.() -> Unit) {
        val session = Session(engine, saved)
        try {
            session.body()
        } finally {
            session.end()
        }
    }

    /** [start] leaves a new player waiting for its tracks: it must end on saved French audio with Off, then Arabic. */
    private fun everyChoice(what: String, start: Session.() -> Unit) {
        for (engine in listOf(exo, mpvEngine)) for ((subtitle, index) in listOf(off to -1, arabic to 1)) {
            session(engine, TrackPreference(french, subtitle)) {
                start()
                run()
                listTracks()
                assertChosen("$what, $engine, $subtitle", index)
                assertEquals(TrackPreference(french, subtitle), saved())
            }
        }
    }

    private fun Session.switchTo(stream: Stream, fromPanel: Boolean = false) {
        controller.switchToSourceStream(stream, handPicked = true, fromPanel = fromPanel)
        run()
    }

    private fun Session.rebuild(engine: InternalPlayerEngine? = null) {
        controller.rebuildCurrentStream("test", positionMs = 0L, paused = false, engine = engine)
        run()
    }

    // Rows 1 to 3.
    @Test
    fun `a first start restores the saved choice`() = everyChoice("first start") { firstStart() }

    // Rows 4, 7, 8 and 11 (a link refresh takes the same switch).
    @Test
    fun `another source of any kind restores the saved choice`() {
        for (target in listOf(direct, torrent, usenet)) everyChoice("to ${target.url ?: target.infoHash ?: "usenet"}") {
            playing()
            switchTo(target)
        }
        everyChoice("a usenet row from the panel") {
            playing()
            switchTo(usenet, fromPanel = true)
        }
    }

    // Row 5.
    @Test
    fun `failing over from a source that never opened reads the choice and the delay`() = everyChoice("never opened") {
        delays[videoId] = 700
        switchTo(direct)
        assertEquals(700, state.value.subtitleDelayMs)
    }

    // Row 6.
    @Test
    fun `failing over while the first start still reads the choice reads it again`() = everyChoice("read cancelled") {
        readGate = CompletableDeferred()
        firstStart()
        readGate = null
        switchTo(direct)
    }

    // Row 9.
    @Test
    fun `the next episode restores the saved choice`() = everyChoice("next episode") {
        playing()
        controller.switchToEpisodeStream(direct, episode2, isAutoPlay = false, handPicked = true, fromPanel = false)
    }

    // Row 10.
    @Test
    fun `an episode whose source never opened gets its own delay from the next source, and so does the one before`() {
        for (engine in listOf(exo, mpvEngine)) session(engine) {
            delays["tt1:1:1"] = 500
            delays["tt1:1:2"] = -900
            playing()
            assertEquals(500, state.value.subtitleDelayMs)
            controller.applyEpisodeSwitchState(torrent, episode2, playbackUrl = "", isTorrent = true)
            assertEquals(0, state.value.subtitleDelayMs)
            val first = episode2.copy(id = "tt1:1:1", episode = 1)
            controller.applyEpisodeSwitchState(torrent, first, playbackUrl = "", isTorrent = true)
            switchTo(direct)
            assertEquals(500, state.value.subtitleDelayMs)

            controller.applyEpisodeSwitchState(torrent, episode2, playbackUrl = "", isTorrent = true)
            switchTo(direct)
            assertEquals(-900, state.value.subtitleDelayMs)
        }
    }

    // Row 12.
    @Test
    fun `a usenet release opened again under a new url keeps the choice and what played`() {
        val reopen: Session.() -> Unit = {
            controller.currentUsenetHandle = "h1"
            controller.usenetSessionUrl = url
            controller.reopenUsenetAfterBackground()
            run()
        }
        everyChoice("reopened") {
            playing()
            reopen()
        }
        for (engine in listOf(exo, mpvEngine)) session(engine) {
            playing()
            state.value = state.value.copy(selectedAudioTrackIndex = 1) // the lossless default's pick
            reopen()
            listTracks()
            assertEquals("$engine", 1, state.value.selectedAudioTrackIndex)
        }
    }

    // Rows 13 and 14.
    @Test
    fun `an engine switch and back restores the saved choice`() = everyChoice("engine switch") {
        playing()
        val target = if (engine == exo) mpvEngine else exo
        controller.switchInternalPlayerEngineManually()
        run()
        assertEquals(target, engine)
        listTracks()
        controller.switchInternalPlayerEngineManually()
    }

    @Test
    fun `an mpv start that fails before it lists tracks hands the choice and the carry on`() {
        everyChoice("mpv failed") {
            engine = mpvEngine
            firstStart()
            controller.switchInternalPlayerEngineManually()
        }
        session(exo) {
            playing()
            state.value = state.value.copy(selectedAudioTrackIndex = 1)
            rebuild() // carries the automatic French; the next player never lists its tracks
            rebuild()
            listTracks()
            assertEquals(1, state.value.selectedAudioTrackIndex)
        }
    }

    // Rows 15 and 16. F4: the first rebuild uses up the audio half of its carry.
    @Test
    fun `a second rebuild keeps what the first one restored`() {
        everyChoice("two rebuilds") {
            playing()
            rebuild()
            listTracks()
            rebuild()
        }
        for (engine in listOf(exo, mpvEngine)) session(engine) {
            playing()
            state.value = state.value.copy(selectedAudioTrackIndex = 1, selectedSubtitleTrackIndex = 1)
            repeat(2) {
                rebuild()
                listTracks()
                assertEquals("$engine $it", 1, state.value.selectedAudioTrackIndex)
                assertEquals("$engine $it", 1, state.value.selectedSubtitleTrackIndex)
            }
        }
    }

    /** F7: with addon subtitles off the fetch ends at once, before the new player lists its tracks. */
    @Test
    fun `an addon fetch that ends before the tracks uses nothing up`() {
        for (engine in listOf(exo, mpvEngine)) session(engine, TrackPreference(french, off)) {
            playing()
            rebuild()
            assertEquals(emptyList<TrackInfo>(), state.value.audioTracks)
            assertEquals(french.language, selection.pendingEngineSwitchTrackPreference?.preference?.audio?.language)
            assertEquals(off, selection.persistedTrackPreference?.subtitle)
        }
    }

    // Row 17.
    @Test
    fun `a new mpv view on a running film rebuilds it where it was`() {
        val next = mockk<NuvioMpvSurfaceView>(relaxed = true)
        session(mpvEngine, TrackPreference(french, arabic)) {
            playing()
            controller.attachMpvView(null)
            controller.attachMpvView(next)
            run()
            verify(exactly = 0) { next.setMedia(any(), any(), any()) }
            assertEquals(90_000L, state.value.pendingSeekPosition)
            assertEquals(2, starts)
            listTracks()
            assertChosen("new view", 1)
        }
        session(mpvEngine) {
            playing()
            state.value = state.value.copy(error = PlaybackFailure(FailureCause.ENGINE, "box"))
            controller.attachMpvView(next)
            run()
            assertEquals("the box's Retry starts it", 1, starts)
        }
    }

    // Row 19.
    @Test
    fun `an addon subtitle matched before mpv has a view waits for it`() = session(mpvEngine, TrackPreference(french, addonChoice)) {
        withAddons()
        attachedView = null
        firstStart()
        state.value = state.value.copy(addonSubtitles = listOf(arabicAddon), isLoadingAddonSubtitles = false)
        controller.applyPersistedTrackPreference(emptyList(), emptyList())
        assertEquals(addonChoice, selection.persistedTrackPreference?.subtitle)

        attachedView = view
        listTracks()
        assertEquals(arabicAddon, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `a view attached while the choice is read starts nothing`() = session(mpvEngine) {
        every { controller.streamOnSavedAccessSite } returns null // set after the read
        attachedView = null
        readGate = CompletableDeferred()
        firstStart()
        controller.attachMpvView(view)
        verify(exactly = 0) { view.setMedia(any(), any(), any()) }
    }

    // Row 18.
    @Test
    fun `a pick before the player exists or lists its tracks is the one restored`() {
        for (engine in listOf(exo, mpvEngine)) for (beforeStart in listOf(true, false)) {
            session(engine, TrackPreference(french, arabic)) {
                if (beforeStart) readGate = CompletableDeferred()
                firstStart()
                controller.rememberSubtitleDisabled()
                readGate?.complete(Unit)
                run()
                listTracks()
                assertChosen("$engine beforeStart=$beforeStart", -1)
                assertEquals(TrackPreference(french, off), saved())
            }
        }
    }

    @Test
    fun `a hand-picked addon subtitle restored on this stream is only checked by AutoSync`() = session(mpvEngine) {
        withAddons()
        every { controller.currentPlayerSettings.subtitleAutoSyncEnabled } returns true
        every { controller.currentPlayerSettings.addonSubtitlesEnabled } returns true
        firstStart()
        controller.rememberAddonSubtitleSelection(arabicAddon)
        listTracks(addons = listOf(arabicAddon))
        verify { controller.mpvAutoSyncRunKey = match { it.endsWith("|SELECTED_ONLY") } }
        verify(exactly = 0) { controller.mpvAutoSyncRunKey = match { it.endsWith("|SELECTED_THEN_SEARCH") } }
    }

    @Test
    fun `a saved addon subtitle survives a source switch and two rebuilds`() {
        for (engine in listOf(exo, mpvEngine)) session(engine, TrackPreference(french, addonChoice)) {
            withAddons()
            firstStart()
            listTracks(addons = listOf(addon("en"), arabicAddon))
            for (again in listOf<Session.() -> Unit>({ switchTo(direct) }, { rebuild() }, { rebuild() })) {
                again()
                listTracks() // the addon list is still loading
                listTracks(addons = listOf(addon("en"), arabicAddon))
                assertEquals("$engine", arabicAddon, state.value.selectedAddonSubtitle)
            }
        }
    }

    /** F3: the last source's hand pick neither blocks the automatic pick nor shows as selected. */
    @Test
    fun `a new source without the picked subtitle gets the automatic one`() {
        for (engine in listOf(exo, mpvEngine)) session(engine) {
            playing()
            controller.rememberAddonSubtitleSelection(arabicAddon)
            state.value = state.value.copy(selectedAddonSubtitle = arabicAddon)
            switchTo(direct)
            assertNull("$engine", state.value.selectedAddonSubtitle)
            listTracks(subtitles = listOf("English"))
            assertEquals("$engine", 0, state.value.selectedSubtitleTrackIndex)
            run()
            assertEquals("$engine", addonChoice, saved()?.subtitle)
        }
    }

    /** G2. */
    @Test
    fun `an automatic addon subtitle is loaded again on the new mpv core`() = session(exo, TrackPreference(subtitle = arabic)) {
        withAddons()
        firstStart()
        val english = addon("en")
        listTracks(subtitles = emptyList(), addons = listOf(english))
        state.value = state.value.copy(selectedAddonSubtitle = english)
        rebuild(engine = mpvEngine)
        assertNull(state.value.selectedAddonSubtitle)
        listTracks(subtitles = emptyList(), addons = listOf(english))
        verify { controller.mpvAddonSubtitleSelectKey = addonSubtitleKey(english) }
    }

    @Test
    fun `a pick never erases the half this session has not read`() {
        // The read was cancelled, or none was made.
        for (cancelled in listOf(true, false)) session(mpvEngine, TrackPreference(french, arabic)) {
            if (cancelled) {
                readGate = CompletableDeferred()
                firstStart()
                controller.releasePlayer(flushPlaybackState = false)
                readGate = null
            }
            controller.rememberSubtitleDisabled()
            run()
            assertEquals(TrackPreference(french, off), saved())
        }
        session(mpvEngine, TrackPreference(french, off)) {
            state.value = state.value.copy(audioTracks = listOf(track(0, "English", 11, on = true)))
            controller.rememberAudioSelection(0)
            run()
            assertEquals("English", saved()?.audio?.name)
            assertEquals(off, saved()?.subtitle)
        }
    }

    @Test
    fun `a failed read saves nothing until a later pick can read`() = session(mpvEngine, TrackPreference(french, arabic)) {
        readFails = true
        playing()
        assertEquals("the start went on", 1, starts)
        controller.rememberSubtitleDisabled()
        run()
        assertEquals(TrackPreference(french, arabic), saved())
        coVerify(exactly = 0) { store.save(any(), any()) }

        readFails = false
        controller.rememberSubtitleDisabled()
        run()
        assertEquals(TrackPreference(french, off), saved())
    }

    @Test
    fun `a delay set by hand while the saved one is read stays`() = session(mpvEngine) {
        delays[videoId] = 700
        readGate = CompletableDeferred()
        selection.preferenceLoaded("tt1", null) // only the delay is still read
        firstStart()
        controller.setSubtitleDelayMs(targetMs = 200, showOverlay = false)
        readGate?.complete(Unit)
        run()
        assertEquals(1, starts)
        assertEquals(200, state.value.subtitleDelayMs)
    }

    /** G3. */
    @Test
    fun `AutoSync's delay reset leaves the saved delay`() = session(mpvEngine) {
        delays[videoId] = 700
        playing()
        controller.setSubtitleDelayMs(targetMs = 0, showOverlay = false, remember = false)
        scheduler.advanceTimeBy(1_000L)
        run()
        assertEquals(0, state.value.subtitleDelayMs)
        assertEquals(700, delays[videoId])
    }

    /** F9 and G1. */
    @Test
    fun `an AutoSync swap leaves another choice of the viewer saved`() {
        val english = addon("en")
        val englishSdh = RememberedSubtitleSelection.Internal(RememberedTrackSelection("eng", "English SDH", "3"))
        for (chosen in listOf(arabic, englishSdh)) session(mpvEngine, TrackPreference(french, chosen)) {
            withAddons()
            firstStart()
            listTracks(subtitles = emptyList(), addons = listOf(english))
            controller.rememberAutoSyncSwap(english)
            run()
            assertEquals(TrackPreference(french, chosen), saved())
            switchTo(direct)
            assertEquals("pending for the next source", chosen, selection.persistedTrackPreference?.subtitle)
        }
        session(mpvEngine) {
            playing()
            controller.rememberAutoSyncSwap(english)
            run()
            assertEquals("nothing chosen: remembered", "sub-en", (saved()?.subtitle as? RememberedSubtitleSelection.Addon)?.id)
        }
    }

    /** F8, row 20. */
    @Test
    fun `the second of two audio tracks with one name comes back after a reload`() = session(mpvEngine) {
        fun pending() = PendingAudioSelection(language = "eng", name = "English", streamUrl = url, index = 1)
        val twins = listOf(track(0, "English", 11, on = true), track(1, "English", 12, on = false))
        controller.pendingAudioSelectionAfterSubtitleRefresh = pending()
        assertEquals(1, controller.maybeRestorePendingAudioSelectionAfterSubtitleRefresh(twins))
        controller.pendingAudioSelectionAfterSubtitleRefresh = pending()
        assertEquals("a shorter list", 0, controller.maybeRestorePendingAudioSelectionAfterSubtitleRefresh(twins.take(1)))
    }

    private fun fit(subtitle: Subtitle, reused: Boolean) = AutoSyncResolvedTimeline(
        subtitleUrl = subtitle.url,
        subtitleHeaders = emptyMap(),
        subtitleBody = "1\n00:00:01,000 --> 00:00:02,000\nHi\n",
        timeline = AutoSyncTimelineRetimeResult(
            cues = emptyList(), groups = emptyList(), targetCoverage = 1.0, referenceCoverage = 1.0,
            skippedTargetCues = 0, skippedReferenceCues = 0, longestTargetSkipRun = 0, averageGroupCost = 0.0,
            oneToOneGroups = 1, oneToTwoGroups = 0, twoToOneGroups = 0, oneToThreeGroups = 0, threeToOneGroups = 0,
            twoToTwoGroups = 0, confident = true, alignmentInterceptMs = 500.0
        ),
        reused = reused
    )

    /** AutoSync's real mpv run on the subtitle that is on screen; only the search's [result] is given. */
    private fun Session.autoSync(onScreen: Subtitle, result: AutoSyncResolvedTimeline) {
        coEvery { AutomaticSubtitleSync.findTimelineRetime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns result
        every { controller.currentPlayerSettings.subtitleAutoSyncEnabled } returns true
        every { controller.currentPlayerSettings.addonSubtitlesEnabled } returns true
        every { controller.context.cacheDir } returns folder.root
        every { controller.mpvAddonSubtitleSelectJob } returns null
        every { view.addAndSelectExternalSubtitle(any(), any(), any()) } returns true
        coEvery { view.refreshTrackSnapshot() } returns null
        state.value = state.value.copy(selectedAddonSubtitle = onScreen, selectedSubtitleTrackIndex = -1, autoSyncedSubtitleKey = null)
        controller.runSelectedAutomaticSubtitleSync(onScreen)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (state.value.autoSyncedSubtitleKey == null && System.nanoTime() < deadline) {
            run() // the copy is written on real threads
            Thread.sleep(5)
        }
        run()
        assertEquals(result.subtitleUrl, state.value.selectedAddonSubtitle?.url)
        assertNotNull("AutoSync applied", state.value.autoSyncedSubtitleKey)
    }

    /** G3 and round 5's M1, through AutoSync's own run: each block is the title opened again in the same app run. */
    @Test
    fun `a reused fit keeps only a delay this viewer set on this video since the fit`() {
        val profile = MutableStateFlow(1)
        val memory = TrackPreferenceDataStore(mockk(), mockk { every { activeProfileId } returns profile })
        val saved = mutableMapOf(1 to mutableMapOf<String, Int>(), 2 to mutableMapOf())
        fun opened(asProfile: Int, video: String, body: Session.() -> Unit) = session(mpvEngine) {
            profile.value = asProfile
            every { store.subtitleDelaySetByViewer(any()) } answers { memory.subtitleDelaySetByViewer(firstArg()) }
            every { store.subtitleFitted(any()) } answers { memory.subtitleFitted(firstArg()) }
            every { store.isSubtitleDelaySetSinceFit(any()) } answers { memory.isSubtitleDelaySetSinceFit(firstArg()) }
            videoId = video
            delays.putAll(saved.getValue(asProfile))
            playing()
            body()
            scheduler.advanceTimeBy(1_000L)
            run()
            saved.getValue(asProfile).run { clear(); putAll(delays) }
        }
        saved.getValue(2)["tt1:1:1"] = -700

        opened(1, "tt1:1:1") {
            controller.setSubtitleDelayMs(targetMs = 2_000, showOverlay = false)
            autoSync(arabicAddon, fit(arabicAddon, reused = false))
            assertEquals("a new fit", 0, state.value.subtitleDelayMs)
        }
        assertEquals("the viewer's delay stays saved", 2_000, saved.getValue(1)["tt1:1:1"])
        opened(1, "tt1:1:1") {
            assertEquals(2_000, state.value.subtitleDelayMs)
            autoSync(arabicAddon, fit(arabicAddon, reused = true))
            assertEquals("set before the fit", 0, state.value.subtitleDelayMs)
            controller.setSubtitleDelayMs(targetMs = 300, showOverlay = false)
        }
        opened(1, "tt1:1:1") {
            autoSync(arabicAddon, fit(arabicAddon, reused = true))
            assertEquals("set after the fit", 300, state.value.subtitleDelayMs)
        }
        opened(2, "tt1:1:1") {
            assertEquals(-700, state.value.subtitleDelayMs)
            autoSync(arabicAddon, fit(arabicAddon, reused = true))
            assertEquals("another profile, saved before the fit", 0, state.value.subtitleDelayMs)
        }
        opened(2, "tt1:1:1") { autoSync(addon("fr"), fit(addon("fr"), reused = false)) }
        opened(1, "tt1:1:1") {
            autoSync(arabicAddon, fit(arabicAddon, reused = true))
            assertEquals("another profile's new fit", 300, state.value.subtitleDelayMs)
        }
        saved.getValue(1)["tt1:1:2"] = 900
        opened(1, "tt1:1:2") {
            autoSync(arabicAddon, fit(arabicAddon, reused = true))
            assertEquals("another episode", 0, state.value.subtitleDelayMs)
        }
    }

    /** F9 through AutoSync's own run. */
    @Test
    fun `AutoSync's own swap leaves the viewer's saved choice`() = session(mpvEngine, TrackPreference(french, arabic)) {
        val worse = addon("en")
        val better = worse.copy(id = "sub-en-2", url = "https://subs.example/en-2.srt")
        withAddons()
        firstStart()
        listTracks(subtitles = emptyList(), addons = listOf(worse, better))
        autoSync(worse, fit(better, reused = false))
        assertEquals(TrackPreference(french, arabic), saved())
    }

    /** Round 5's m1. */
    @Test
    fun `an addon list without the picked subtitle does not cancel its download`() {
        for (others in listOf(listOf(addon("en")), emptyList())) session(mpvEngine) {
            if (others.isNotEmpty()) withAddons()
            firstStart()
            controller.rememberAddonSubtitleSelection(arabicAddon)
            var job: Job? = null
            every { controller.mpvAddonSubtitleSelectJob } answers { job }
            every { controller.mpvAddonSubtitleSelectJob = any() } answers { job = firstArg() }
            every { controller.mpvAddonSubtitleSelectKey } returns addonSubtitleKey(arabicAddon)
            controller.selectAddonSubtitle(arabicAddon)
            run()
            state.value = state.value.copy(addonSubtitles = others, isLoadingAddonSubtitles = false)
            if (others.isEmpty()) {
                controller.fetchAddonSubtitles() // off: ends at once with an empty list
                run()
            }
            listTracks()
            assertEquals("still loading", true, job?.isActive)
            assertEquals(true, selection.isUserExplicitSubtitleSelection)
        }
    }

    /** S3's red team: the track refresh picks it again twice a second. */
    @Test
    fun `an addon subtitle over the size cap is downloaded once on mpv`() = session(mpvEngine) {
        everyAddonFileIsTooLarge()
        repeat(2) {
            controller.selectAddonSubtitle(arabicAddon)
            run()
        }
        coVerify(exactly = 1) { controller.downloadSubtitleBody(arabicAddon.url, any(), any()) }
        assertEquals(null, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `picking the over-cap subtitle again still drops another one's download`() = session(mpvEngine) {
        everyAddonFileIsTooLarge()
        controller.selectAddonSubtitle(arabicAddon)
        run()
        coEvery { controller.downloadSubtitleBody(any(), any(), any()) } coAnswers { awaitCancellation() }
        var job: Job? = null
        every { controller.mpvAddonSubtitleSelectJob } answers { job }
        every { controller.mpvAddonSubtitleSelectJob = any() } answers { job = firstArg() }
        controller.selectAddonSubtitle(addon("en"))
        run()
        assertEquals(true, job?.isActive)
        controller.selectAddonSubtitle(arabicAddon)
        assertEquals(false, job?.isActive)
    }

    @Test
    fun `an over-cap subtitle carried to mpv does not start AutoSync at every track refresh`() = session(exo) {
        withAddons()
        every { controller.currentPlayerSettings.subtitleAutoSyncEnabled } returns true
        every { controller.currentPlayerSettings.addonSubtitlesEnabled } returns true
        firstStart()
        controller.rememberAddonSubtitleSelection(arabicAddon)
        listTracks(addons = listOf(arabicAddon))
        state.value = state.value.copy(selectedAddonSubtitle = arabicAddon, selectedSubtitleTrackIndex = -1)
        everyAddonFileIsTooLarge()
        controller.switchInternalPlayerEngineManually()
        run()
        assertEquals(mpvEngine, engine)
        listTracks(addons = listOf(arabicAddon))
        verify { controller.mpvAutoSyncRunKey = match { it.endsWith("|SELECTED_ONLY") } }
        run() // the download ends over the cap
        listTracks()
        clearMocks(controller, answers = false, childMocks = false)
        repeat(3) { listTracks() }
        verify(exactly = 0) { controller.mpvAutoSyncRunKey = match { it.isNotEmpty() } }
    }

    private fun Session.everyAddonFileIsTooLarge() {
        var tooLarge: String? = null
        every { controller.mpvTooLargeAddonSubtitleKey } answers { tooLarge }
        every { controller.mpvTooLargeAddonSubtitleKey = any() } answers { tooLarge = firstArg() }
        every { controller.mpvAddonSubtitleSelectKey } returns null
        coEvery { controller.downloadSubtitleBody(any(), any(), any()) } throws SubtitleTooLargeException()
    }

    /** F8 through the real capture. */
    @Test
    fun `the capture before a reload remembers which of two same-name tracks plays`() = session(exo) {
        val twins = listOf(track(0, "English", 11, on = false), track(1, "English", 12, on = true))
        state.value = state.value.copy(audioTracks = twins, selectedAudioTrackIndex = 1)
        controller.pendingAudioSelectionAfterSubtitleRefresh =
            controller.captureCurrentAudioSelectionForSubtitleRefresh(mockk<Player>(relaxed = true))
        assertEquals(1, controller.maybeRestorePendingAudioSelectionAfterSubtitleRefresh(twins))
    }

    /** Step 8. */
    @Test
    fun `a new mpv view starts nothing while a usenet release reopens`() = session(mpvEngine) {
        playing()
        controller.usenetStreamJob = scope.launch { awaitCancellation() }
        controller.attachMpvView(mockk(relaxed = true))
        run()
        assertEquals(1, starts)
    }

    // Spec 222 X3-09: the file sent from a phone.

    private val phoneFile = Subtitle(
        id = "phone", url = "phone-subtitle:/abc-1.srt", lang = "", addonName = "", addonLogo = null,
        releaseName = "Film.ur.srt", localFile = "/data/p1-abc-1-Film.ur.srt"
    )
    private val phoneChoice = TrackPreference(french, RememberedSubtitleSelection.Phone)

    @Test
    fun `the phone's file comes back at every start of its video, whatever the addon list holds`() {
        for (engine in listOf(exo, mpvEngine)) session(engine, phoneChoice) {
            phoneFiles[videoId] = phoneFile
            withAddons()
            val session = this
            fun check(what: String) {
                // mpv's first read, straight after it was handed the film.
                controller.applyPersistedTrackPreference(emptyList(), emptyList())
                if (session.engine == mpvEngine) {
                    assertNull("$what: too early for mpv", state.value.selectedAddonSubtitle)
                    controller.tryAutoSelectPreferredSubtitleFromAvailableTracks()
                }
                listTracks(addons = listOf(addon("en"), arabicAddon))
                assertEquals("$what, $engine", phoneFile, state.value.selectedAddonSubtitle)
                assertEquals("$what, $engine", phoneFile, state.value.phoneSubtitle)
                assertNull("$what: the list's end must not swap it", selection.pendingRestoredAddonSubtitle)
                assertEquals("$what, $engine", phoneChoice, saved())
            }
            firstStart()
            check("first start")
            rebuild()
            check("rebuild")
            switchTo(direct)
            check("another source")
            controller.switchInternalPlayerEngineManually()
            run()
            check("engine switch")
            controller.switchInternalPlayerEngineManually()
            run()
            check("and back")
        }
    }

    @Test
    fun `a silent film with no tracks at all gets it once mpv draws`() = session(mpvEngine, phoneChoice) {
        phoneFiles[videoId] = phoneFile
        firstStart()
        controller.applyPersistedTrackPreference(emptyList(), emptyList())
        assertNull(state.value.selectedAddonSubtitle)
        rendered = true
        controller.applyPersistedTrackPreference(emptyList(), emptyList())
        assertEquals(phoneFile, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `an episode without a phone file picks as if nothing was chosen, and the choice stays for the one that has it`() {
        for (engine in listOf(exo, mpvEngine)) session(engine, phoneChoice) {
            phoneFiles[videoId] = phoneFile
            playing()
            state.value = state.value.copy(showSubtitleOverlay = true)
            controller.applyEpisodeSwitchState(torrent, episode2, playbackUrl = "", isTorrent = true)
            assertNull("the old episode's file", state.value.phoneSubtitle)
            assertEquals("the panel of the old episode", false, state.value.showSubtitleOverlay)
            switchTo(direct)
            assertEquals("no wait for an addon list", false, selection.persistedTrackPreference?.subtitle != null)
            listTracks()
            assertNull(state.value.selectedAddonSubtitle)
            assertEquals("the automatic pick", 0, state.value.selectedSubtitleTrackIndex)

            controller.rememberAutoSyncSwap(addon("en"))
            controller.rememberAudioSelection(1)
            run()
            assertEquals("an automatic swap does not erase it", phoneChoice, saved())

            controller.applyEpisodeSwitchState(torrent, episode2.copy(id = "tt1:1:1", episode = 1), playbackUrl = "", isTorrent = true)
            switchTo(direct)
            listTracks()
            assertEquals(phoneFile, state.value.selectedAddonSubtitle)
        }
    }

    @Test
    fun `on mpv AutoSync reads the phone's own text and fits it, without a search for another`() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nسلام\n"
        val file = folder.newFile("sent.srt").apply { writeText(text) }
        val sent = phoneFile.copy(localFile = file.absolutePath)
        session(mpvEngine) {
            playing()
            val bodies = mutableListOf<String?>()
            autoSync(sent, fit(sent, reused = false))
            coVerify {
                AutomaticSubtitleSync.findTimelineRetime(
                    any(), sent.url, any(), match { bodies += runBlocking { it.await() }; true }, any(), emptyList(), null,
                    any(), any(), any(), any(), any(), any()
                )
            }
            assertEquals(text, bodies.first())
            coVerify(exactly = 0) { controller.downloadSubtitleBody(any(), any(), any()) }
        }
    }

    /** Steps 1 and 4, and G2's claim. */
    @Test
    fun `a rebuild and a start each end the old addon fetch`() = session(mpvEngine) {
        withAddons().playing()
        val first = controller.addonSubtitleFetchJob
        assertEquals(true, first?.isActive)
        controller.seedTrackPreferenceCarryForPlayerRebuild()
        assertEquals("rebuild", true, first?.isCancelled)

        val second = scope.launch { awaitCancellation() }
        controller.addonSubtitleFetchJob = second
        controller.autoSyncStartupClaim = url to "key"
        scope.launch { controller.prepareTrackChoiceForStart() }
        run()
        assertEquals("start", true, second.isCancelled)
        assertNull(controller.autoSyncStartupClaim)
    }

    private companion object {
        val LANGUAGES = mapOf("English" to "eng", "French" to "fre", "Arabic" to "ara")
        const val INIT_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerInitializationKt"
        const val LIFECYCLE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerLifecycleKt"
        const val TORRENT_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerTorrentKt"
        const val SUBTITLE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerSubtitleTimingKt"
    }
}
