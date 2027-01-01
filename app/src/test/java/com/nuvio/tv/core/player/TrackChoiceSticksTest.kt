package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.core.player.PlayerRuntimeController.PendingEngineSwitchTrackPreference
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.TrackPreference
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.TrackPreferenceDataStore
import com.nuvio.tv.domain.model.Subtitle
import io.mockk.clearMocks
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 216 S1: the viewer's audio and subtitle choice outlives addon loads, source switches and the other engine. */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackChoiceSticksTest {

    private val url = "https://cdn.example/title.mkv"
    private val titleId = "tt0000001"
    private val state = MutableStateFlow(PlayerUiState())
    private val selection = TrackSelectionState()
    private val mpv = mockk<NuvioMpvSurfaceView>(relaxed = true)
    private val exo = mockk<ExoPlayer>(relaxed = true) { every { currentTracks } answers { exoTracks() } }
    private var engine = InternalPlayerEngine.MVP_PLAYER
    private val store = mockk<TrackPreferenceDataStore>(relaxed = true)
    private val controllerScope = CoroutineScope(Job() + StandardTestDispatcher())
    private val sidecar = SidecarSubtitle()
    private var firstFrame = true

    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { scope } returns controllerScope
        every { _uiState } returns state
        every { trackSelection } returns selection
        every { trackPreferenceDataStore } returns store
        every { currentInternalPlayerEngine } answers { engine }
        every { mpvView } returns mpv
        every { _exoPlayer } answers { exo.takeIf { engine == InternalPlayerEngine.EXOPLAYER } }
        every { requestedUseLibassByUser } returns false
        every { activePlayerUsesLibass } returns false
        every { mpvBarredForStream } returns false
        every { placeholderRejectedForStream } returns true // no live position to carry
        every { currentStreamUrl } returns url
        every { contentId } returns titleId
        every { currentVideoId } returns "tt0000001:1:1"
        every { currentFilename } returns null
        every { currentStreamSubtitles } returns emptyList()
        every { hasScannedTextTracksOnce } returns true
        every { hasRenderedFirstFrame } answers { firstFrame }
        every { subtitleDelayUs } returns AtomicLong()
        every { mainSidecar } returns sidecar
        every { sidecarTimedCues } returns emptyList()
        every { activeSidecarSubtitleKey } answers { sidecar.key }
    }

    private val english = TrackInfo(index = 0, name = "English", language = "eng", trackId = "1")
    private val arabic = TrackInfo(index = 1, name = "Arabic", language = "ara", trackId = "2")
    private val french = TrackInfo(index = 0, name = "French", language = "fre", trackId = "1")
    private val englishAddon = addon("en")

    private fun addon(lang: String) =
        Subtitle(id = "sub-$lang", url = "https://subs.example/$lang.srt", lang = lang, addonName = "Subs", addonLogo = null)

    private fun internal(track: TrackInfo) =
        RememberedSubtitleSelection.Internal(RememberedTrackSelection(track.language, track.name, track.trackId))

    private fun show(
        subtitles: List<TrackInfo> = listOf(english, arabic),
        addons: List<Subtitle> = emptyList(),
        loading: Boolean = false,
        preferred: String = "en",
        secondary: String? = null
    ) {
        state.value = state.value.copy(
            subtitleTracks = subtitles,
            addonSubtitles = addons,
            isLoadingAddonSubtitles = loading,
            subtitleStyle = state.value.subtitleStyle.copy(
                preferredLanguage = preferred,
                secondaryPreferredLanguage = secondary,
                useForcedSubtitles = false
            )
        )
    }

    /** One tracks update or addon-list arrival: the restore, then the automatic pick. */
    private fun restoreThenAutoPick() {
        controller.applyPersistedTrackPreference(state.value.audioTracks, state.value.subtitleTracks)
        controller.tryAutoSelectPreferredSubtitleFromAvailableTracks()
    }

    /** The rebuild itself needs a real player: here it only moves to the new engine with nothing listed yet. */
    @Before
    fun setUp() {
        mockkStatic(Log::class)
        mockkStatic(PLAYER_REBUILD_FILE)
        every { mpv.readTrackSnapshot() } answers { mpvTracks() }
        every { controller.rebuildCurrentStream(any(), any(), any(), any(), any()) } answers {
            engine = arg(4)
            state.value = state.value.copy(
                subtitleTracks = emptyList(), selectedSubtitleTrackIndex = -1,
                selectedAddonSubtitle = null, addonSubtitles = emptyList()
            )
            startPlayer()
        }
    }

    /** What every player start does to the choice; only ExoPlayer's also resets the stream's subtitle state. */
    private fun startPlayer() {
        selection.playerStarting(url, titleId)
        if (engine == InternalPlayerEngine.EXOPLAYER) selection.streamStartSubtitlesReset()
    }

    private fun startWithSaved(saved: TrackPreference) {
        selection.preferenceLoaded(titleId, saved)
        startPlayer()
    }

    @After
    fun tearDown() {
        controllerScope.cancel()
        unmockkStatic(Log::class)
        unmockkStatic(PLAYER_REBUILD_FILE)
        clearMocks(controller, mpv, exo, store) // MockK keeps recorded calls for the whole test run
    }

    @Test
    fun `subtitles turned off stay off when addon subtitles load`() {
        startWithSaved(TrackPreference(subtitle = RememberedSubtitleSelection.Disabled))
        show(loading = true)
        restoreThenAutoPick()

        show(addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
        verify(exactly = 0) { controller.mpvAddonSubtitleSelectKey = any() }
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
    }

    @Test
    fun `a remembered built-in subtitle is not swapped for the preferred language`() {
        startWithSaved(TrackPreference(subtitle = internal(arabic)))
        show(loading = true)
        restoreThenAutoPick()

        show(addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify(exactly = 1) { mpv.selectSubtitleTrackById(2) }
        verify(exactly = 0) { mpv.selectSubtitleTrackById(1) }
        verify(exactly = 0) { controller.mpvAddonSubtitleSelectKey = any() }
        assertEquals(1, state.value.selectedSubtitleTrackIndex)
    }

    @Test
    fun `a remembered addon subtitle waits for its addon while others answer first`() {
        val arabicAddon = addon("ar")
        startWithSaved(
            TrackPreference(subtitle = RememberedSubtitleSelection.Addon(arabicAddon.id, arabicAddon.url, "ar", "Subs"))
        )
        show(addons = listOf(englishAddon), loading = true)
        restoreThenAutoPick()
        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
        verify(exactly = 0) { controller.mpvAddonSubtitleSelectKey = any() }

        show(addons = listOf(englishAddon, arabicAddon))
        restoreThenAutoPick()
        assertEquals(arabicAddon, state.value.selectedAddonSubtitle)
        verify(exactly = 0) { controller.mpvAddonSubtitleSelectKey = addonSubtitleKey(englishAddon) }
    }

    @Test
    fun `an automatic pick in the second language still gives way to the preferred one`() {
        // The saved Arabic was not on this source; the player's own English track is carried through a rebuild.
        selection.preferenceLoaded(titleId, TrackPreference(subtitle = internal(arabic)))
        selection.persistedTrackPreference = null
        selection.carrySeeded(
            PendingEngineSwitchTrackPreference(
                url, TrackPreference(subtitle = internal(english)), InternalPlayerEngine.MVP_PLAYER
            )
        )
        show(subtitles = listOf(english), loading = true, preferred = "tr", secondary = "en")
        restoreThenAutoPick()

        val turkish = addon("tr")
        show(subtitles = listOf(english), addons = listOf(turkish), preferred = "tr", secondary = "en")
        restoreThenAutoPick()

        verify { controller.mpvAddonSubtitleSelectKey = addonSubtitleKey(turkish) }
    }

    @Test
    fun `a pick made by hand survives a player rebuild`() {
        show(loading = true)
        selection.explicitSubtitlePicked(internal(arabic), url, titleId)
        state.value = state.value.copy(selectedSubtitleTrackIndex = 1)
        controller.seedTrackPreferenceCarryForPlayerRebuild()
        startPlayer()
        restoreThenAutoPick()

        show(addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify(exactly = 0) { controller.mpvAddonSubtitleSelectKey = any() }
        assertEquals(1, state.value.selectedSubtitleTrackIndex)
    }

    private val commentary = TrackInfo(index = 1, name = "English Commentary", language = "eng", trackId = "2")
    private val forced = TrackInfo(index = 1, name = "English Forced", language = "eng", trackId = "2", isForced = true)

    private fun rebuild() {
        controller.seedTrackPreferenceCarryForPlayerRebuild()
        startPlayer()
    }

    /** The real manual switch with its real capture; only the player rebuild is stubbed ([setUp]). */
    private fun switchEngine(to: InternalPlayerEngine) {
        controller.switchInternalPlayerEngineManually()
        assertEquals(to, engine)
    }

    private fun other(from: InternalPlayerEngine) =
        if (from == InternalPlayerEngine.EXOPLAYER) InternalPlayerEngine.MVP_PLAYER else InternalPlayerEngine.EXOPLAYER

    /** What ExoPlayer reports: its text tracks, one selected only when a built-in subtitle plays. */
    private fun exoTracks() = Tracks(
        state.value.subtitleTracks.map { track ->
            val format = Format.Builder().setId(track.trackId).setLabel(track.name).setLanguage(track.language)
                .setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()
            Tracks.Group(
                TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED),
                booleanArrayOf(track.index == state.value.selectedSubtitleTrackIndex)
            )
        }
    )

    private fun mpvTracks() = MpvTrackSnapshot(
        audioTracks = emptyList(),
        subtitleTracks = state.value.subtitleTracks.map { track ->
            mpvSubtitle(track.trackId!!.toInt(), track.name, track.language, track.index == state.value.selectedSubtitleTrackIndex)
        } + listOfNotNull(
            state.value.selectedAddonSubtitle?.let { mpvSubtitle(99, it.id, it.lang, selected = true, external = true) }
        )
    )

    private fun mpvSubtitle(id: Int, name: String, language: String?, selected: Boolean, external: Boolean = false) = MpvTrack(
        id = id, type = "sub", name = name, language = language, codec = "subrip", channelCount = null,
        isSelected = selected, isForced = false, isExternal = external
    )

    private fun playAddon(subtitle: Subtitle, builtIn: List<TrackInfo> = listOf(english)) {
        show(subtitles = builtIn, addons = listOf(addon("fr"), subtitle))
        selection.explicitSubtitlePicked(
            RememberedSubtitleSelection.Addon(subtitle.id, subtitle.url, subtitle.lang, subtitle.addonName), url, titleId
        )
        state.value = state.value.copy(selectedAddonSubtitle = subtitle, selectedSubtitleTrackIndex = -1)
    }

    /** Spec 222 DF1: nothing matched the preferred language, so ExoPlayer plays without; the switch named a built-in one. */
    @Test
    fun `subtitles off without a choice stay off through a switch to mpv`() {
        engine = InternalPlayerEngine.EXOPLAYER
        show(preferred = "tr")
        restoreThenAutoPick()
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
        switchEngine(InternalPlayerEngine.MVP_PLAYER)
        assertEquals(RememberedSubtitleSelection.Disabled, selection.pendingEngineSwitchTrackPreference?.preference?.subtitle)
        show(subtitles = listOf(english.copy(isSelected = true), arabic), preferred = "tr")
        state.value = state.value.copy(selectedSubtitleTrackIndex = 0) // mpv's own pick
        restoreThenAutoPick()
        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
        verify { mpv.disableSubtitles() }
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
        assertNull("a carry is no choice", selection.rememberedTrackPreference?.subtitle)
    }

    /** Red team 768f0a3d: a carried Off would keep the addon in the second language away. */
    @Test
    fun `a switch while the automatic pick waits leaves the pick to the new engine`() {
        val frenchFile = { addons: List<Subtitle>, loading: Boolean ->
            show(subtitles = listOf(french), addons = addons, loading = loading, preferred = "tr", secondary = "en")
        }
        for (start in listOf(InternalPlayerEngine.EXOPLAYER, InternalPlayerEngine.MVP_PLAYER)) for (loading in listOf(true, false)) {
            engine = start
            firstFrame = loading // the addons are here, but the film has not started
            selection.newStream()
            selection.autoSubtitleSelected = false
            selection.awaitingTracks = false // else the last carry is kept, whatever is captured
            frenchFile(if (loading) emptyList() else listOf(englishAddon), loading)
            state.value = state.value.copy(selectedSubtitleTrackIndex = -1, selectedAddonSubtitle = null)
            switchEngine(other(start))
            assertNull("$start loading=$loading", selection.pendingEngineSwitchTrackPreference?.preference?.subtitle)
            firstFrame = true
            // Nothing waits any more, and nothing matched: that is Off.
            frenchFile(emptyList(), false)
            restoreThenAutoPick()
            switchEngine(start)
            assertEquals(
                "$start loading=$loading", RememberedSubtitleSelection.Disabled,
                selection.pendingEngineSwitchTrackPreference?.preference?.subtitle
            )
        }
    }

    /** Round 3, major 2: ExoPlayer has no text track selected under an addon subtitle. */
    @Test
    fun `an addon subtitle survives a switch though the file has a built-in track`() {
        for (language in listOf("ar", "en")) for (start in listOf(InternalPlayerEngine.EXOPLAYER, InternalPlayerEngine.MVP_PLAYER)) {
            engine = start
            val chosen = addon(language)
            playAddon(chosen)
            switchEngine(other(start))
            show(subtitles = listOf(english), loading = true)
            restoreThenAutoPick()
            show(subtitles = listOf(english), addons = listOf(addon("fr"), chosen))
            restoreThenAutoPick()

            assertEquals("$language from $start", chosen, state.value.selectedAddonSubtitle)
            assertEquals("$language from $start", -1, state.value.selectedSubtitleTrackIndex)
        }
        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
    }

    /** Round 3, major 3: the choice waits inside the carry when the second switch comes. */
    @Test
    fun `an addon subtitle survives a switch back before its list loads`() {
        for (start in listOf(InternalPlayerEngine.EXOPLAYER, InternalPlayerEngine.MVP_PLAYER)) {
            engine = start
            val chosen = addon("ar")
            playAddon(chosen)
            switchEngine(other(start))
            show(subtitles = listOf(english), loading = true)
            state.value = state.value.copy(selectedSubtitleTrackIndex = 0) // the engine's own pick
            restoreThenAutoPick()
            switchEngine(start)
            show(subtitles = listOf(english), loading = true)
            restoreThenAutoPick()
            show(subtitles = listOf(english), addons = listOf(addon("fr"), chosen))
            restoreThenAutoPick()

            assertEquals("from $start", chosen, state.value.selectedAddonSubtitle)
        }
    }

    @Test
    fun `an addon choice missing after a switch leaves the automatic pick`() {
        for ((round, others) in listOf(listOf(addon("fr")), emptyList()).withIndex()) {
            engine = InternalPlayerEngine.EXOPLAYER
            playAddon(addon("ar"))
            switchEngine(InternalPlayerEngine.MVP_PLAYER)
            show(subtitles = listOf(english), loading = true)
            restoreThenAutoPick()
            verify(exactly = round) { mpv.selectSubtitleTrackById(1) }

            show(subtitles = listOf(english), addons = others)
            if (others.isEmpty()) selection.addonListEmpty() // the fetch's end
            restoreThenAutoPick()
            verify(exactly = round + 1) { mpv.selectSubtitleTrackById(1) }
        }
    }

    /** Round 3, major 1. */
    @Test
    fun `saved off waits for the track list and then turns the engine's own pick off`() {
        startWithSaved(TrackPreference(subtitle = RememberedSubtitleSelection.Disabled))
        show(subtitles = emptyList(), addons = listOf(englishAddon))
        restoreThenAutoPick()
        verify(exactly = 0) { mpv.disableSubtitles() }

        show(subtitles = listOf(english.copy(isSelected = true)), addons = listOf(englishAddon))
        state.value = state.value.copy(selectedSubtitleTrackIndex = 0)
        restoreThenAutoPick()

        verify(exactly = 1) { mpv.disableSubtitles() }
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
        assertEquals(null, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `an addon choice stops waiting when addon subtitles are off or their fetch fails`() {
        for (enabled in listOf(false, true)) runTest {
            val fetchScope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
            every { controller.scope } returns fetchScope
            every { controller.contentType } returns "movie"
            every { controller.addonSubtitlesEnabled } returns enabled
            every { controller.playerSettingsDataStore.playerSettings } returns emptyFlow()
            every { controller.addonRepository.getInstalledAddons() } throws IllegalStateException("no addons")
            startWithSaved(
                TrackPreference(subtitle = RememberedSubtitleSelection.Addon("gone", "https://subs.example/gone.srt", "ar", "Subs"))
            )
            show(subtitles = listOf(english), loading = true)
            state.value = state.value.copy(selectedSubtitleTrackIndex = -1) // the first round picked a track
            restoreThenAutoPick()
            verify(exactly = if (enabled) 1 else 0) { mpv.selectSubtitleTrackById(1) }

            controller.fetchAddonSubtitles()
            advanceUntilIdle()

            verify(exactly = if (enabled) 2 else 1) { mpv.selectSubtitleTrackById(1) }
            fetchScope.cancel()
        }
    }

    /** Round 2, major 1. */
    @Test
    fun `a rebuild while the saved addon subtitle loads does not lock in the player's own track`() {
        val arabicAddon = addon("ar")
        startWithSaved(
            TrackPreference(subtitle = RememberedSubtitleSelection.Addon(arabicAddon.id, arabicAddon.url, "ar", "Subs"))
        )
        show(subtitles = listOf(english), loading = true)
        state.value = state.value.copy(selectedSubtitleTrackIndex = 0)
        restoreThenAutoPick()
        rebuild()
        restoreThenAutoPick()

        show(subtitles = listOf(english), addons = listOf(englishAddon, arabicAddon))
        restoreThenAutoPick()

        assertEquals(arabicAddon, state.value.selectedAddonSubtitle)
    }

    /** Round 2, major 2, in both directions. */
    @Test
    fun `off survives two engine switches with no tracks between them`() {
        for (start in listOf(InternalPlayerEngine.EXOPLAYER, InternalPlayerEngine.MVP_PLAYER)) {
            engine = start
            selection.explicitSubtitlePicked(RememberedSubtitleSelection.Disabled, url, titleId)
            switchEngine(other(start))
            switchEngine(start)
            show(loading = true)
            restoreThenAutoPick()
            show(addons = listOf(englishAddon))
            restoreThenAutoPick()

            assertEquals("from $start", -1, state.value.selectedSubtitleTrackIndex)
            assertEquals("from $start", null, state.value.selectedAddonSubtitle)
        }
    }

    @Test
    fun `a hand-picked subtitle survives an engine switch and back`() {
        for (start in listOf(InternalPlayerEngine.EXOPLAYER, InternalPlayerEngine.MVP_PLAYER)) {
            engine = start
            show(loading = true)
            selection.explicitSubtitlePicked(internal(arabic), url, titleId)
            state.value = state.value.copy(selectedSubtitleTrackIndex = 1)
            for (target in listOf(other(start), start)) {
                switchEngine(target)
                show(loading = true)
                restoreThenAutoPick()
                show(addons = listOf(englishAddon))
                restoreThenAutoPick()
                assertEquals("from $start on $target", 1, state.value.selectedSubtitleTrackIndex)
            }
        }
    }

    @Test
    fun `a chosen second track of the same language survives a rebuild`() {
        for (chosen in listOf(commentary, commentary.copy(name = "English SDH"), forced)) {
            startWithSaved(TrackPreference(subtitle = internal(chosen)))
            show(subtitles = listOf(english, chosen), loading = true)
            restoreThenAutoPick()
            rebuild()
            restoreThenAutoPick()
            show(subtitles = listOf(english, chosen), addons = listOf(englishAddon))
            restoreThenAutoPick()

            assertEquals(chosen.name, 1, state.value.selectedSubtitleTrackIndex)
            selection.pendingEngineSwitchTrackPreference = null
        }
    }

    @Test
    fun `off stays off when the file has a forced track`() {
        startWithSaved(TrackPreference(subtitle = RememberedSubtitleSelection.Disabled))
        show(subtitles = listOf(english, forced), loading = true)
        state.value = state.value.copy(subtitleStyle = state.value.subtitleStyle.copy(useForcedSubtitles = true))
        restoreThenAutoPick()
        rebuild()
        restoreThenAutoPick()
        restoreThenAutoPick()

        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
    }

    @Test
    fun `with nothing saved a rebuild leaves the automatic pick free to improve`() {
        val turkish = addon("tr")
        show(subtitles = listOf(english), loading = true, preferred = "tr", secondary = "en")
        state.value = state.value.copy(selectedSubtitleTrackIndex = 0)
        rebuild()
        restoreThenAutoPick()
        show(subtitles = listOf(english), addons = listOf(turkish), preferred = "tr", secondary = "en")
        restoreThenAutoPick()

        verify { controller.mpvAddonSubtitleSelectKey = addonSubtitleKey(turkish) }
    }

    /** Round 2, open minor: the audio-only carry hides the addon choice still waiting behind it. */
    @Test
    fun `an empty addon list ends the wait behind an audio-only carry`() {
        val choice = RememberedSubtitleSelection.Addon("gone", "https://subs.example/gone.srt", "ar", "Subs")
        selection.pendingEngineSwitchTrackPreference = PendingEngineSwitchTrackPreference(
            url, TrackPreference(audio = RememberedTrackSelection("jpn", "Japanese")), InternalPlayerEngine.MVP_PLAYER
        )
        startWithSaved(TrackPreference(subtitle = choice))
        selection.addonListEmpty()

        assertEquals(null, selection.persistedTrackPreference)
        assertEquals("jpn", selection.pendingEngineSwitchTrackPreference?.preference?.audio?.language)
        assertEquals(choice, selection.preferenceForPersistence(titleId).subtitle)
    }

    @Test
    fun `saved off is restored when the player shows a track of its own at a switch`() {
        startWithSaved(TrackPreference(subtitle = RememberedSubtitleSelection.Disabled))
        show(loading = true)
        restoreThenAutoPick()
        // The engine reads its first text track as the one playing when none is selected.
        selection.engineSwitchCaptured(
            PendingEngineSwitchTrackPreference(url, TrackPreference(subtitle = internal(english)), InternalPlayerEngine.EXOPLAYER)
        )
        selection.engineSwitchCaptured(null)
        selection.streamStartSubtitlesReset()
        show(addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
        assertEquals(-1, state.value.selectedSubtitleTrackIndex)
    }

    @Test
    fun `an audio pick while the saved addon subtitle loads leaves it waiting`() {
        val arabicAddon = addon("ar")
        startWithSaved(
            TrackPreference(subtitle = RememberedSubtitleSelection.Addon(arabicAddon.id, arabicAddon.url, "ar", "Subs"))
        )
        show(loading = true)
        restoreThenAutoPick()
        selection.explicitAudioPicked(RememberedTrackSelection("jpn", "Japanese"), titleId)
        show(addons = listOf(englishAddon, arabicAddon))
        restoreThenAutoPick()

        assertEquals(arabicAddon, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `an addon choice stops waiting when the title has no addon subtitles`() {
        val choice = RememberedSubtitleSelection.Addon("gone", "https://subs.example/gone.srt", "ar", "Subs")
        startWithSaved(TrackPreference(subtitle = choice))
        show(subtitles = listOf(english), loading = true)
        restoreThenAutoPick()
        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }

        show(subtitles = listOf(english))
        selection.addonListEmpty()
        restoreThenAutoPick()

        verify { mpv.selectSubtitleTrackById(1) }
        assertEquals(choice, selection.preferenceForPersistence(titleId).subtitle)
    }

    @Test
    fun `an addon choice nobody offers any more leaves the automatic pick free`() {
        startWithSaved(
            TrackPreference(subtitle = RememberedSubtitleSelection.Addon("gone", "https://subs.example/gone.srt", "ar", "Subs"))
        )
        show(subtitles = listOf(english), addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify { mpv.selectSubtitleTrackById(1) }
    }

    @Test
    fun `another source keeps the choice just made`() {
        val japanese = RememberedTrackSelection("jpn", "Japanese", "2")
        selection.explicitAudioPicked(japanese, titleId)
        selection.explicitSubtitlePicked(RememberedSubtitleSelection.Disabled, url, titleId)

        controller.resetForSourceSwitch(resetFailoverBudget = true)
        startPlayer()
        state.value = state.value.copy(
            audioTracks = listOf(
                TrackInfo(index = 0, name = "English", language = "eng", trackId = "1", isSelected = true),
                TrackInfo(index = 1, name = "Japanese", language = "jpn", trackId = "2")
            )
        )
        show(addons = listOf(englishAddon))
        restoreThenAutoPick()

        verify { mpv.selectAudioTrackById(2) }
        verify(exactly = 0) { mpv.selectSubtitleTrackById(any()) }
    }

    @Test
    fun `another source restores the whole saved choice after the first source took part of it`() {
        val saved = TrackPreference(audio = RememberedTrackSelection("jpn", "Japanese"), subtitle = internal(arabic))
        startWithSaved(saved)
        selection.persistedTrackPreference = TrackPreference(subtitle = saved.subtitle)

        controller.resetForSourceSwitch(resetFailoverBudget = false)
        startPlayer()

        assertEquals(saved, selection.persistedTrackPreference)
    }

    @Test
    fun `a new source without the chosen languages falls back to the automatic pick`() {
        startWithSaved(
            TrackPreference(audio = RememberedTrackSelection("jpn", "Japanese"), subtitle = internal(arabic))
        )
        controller.resetForSourceSwitch(resetFailoverBudget = true)
        startPlayer()
        state.value = state.value.copy(
            audioTracks = listOf(TrackInfo(index = 0, name = "English", language = "eng", trackId = "1", isSelected = true))
        )
        show(subtitles = listOf(english))
        restoreThenAutoPick()

        verify(exactly = 0) { mpv.selectAudioTrackById(any()) }
        verify { mpv.selectSubtitleTrackById(1) }
        // The choice itself is kept for a later source that has it.
        assertEquals(internal(arabic), selection.preferenceForPersistence(titleId).subtitle)
    }

    @Test
    fun `a choice saved on ExoPlayer matches the mpv track of that language`() {
        val tracks = listOf(
            TrackInfo(index = 0, name = "English (ac3 6ch)", language = "eng", trackId = "1"),
            TrackInfo(index = 1, name = "Main (aac 2ch)", language = "jpn", trackId = "2")
        )
        val saved = RememberedTrackSelection(language = "ja", name = "Japanese (AAC Stereo)", trackId = "2")
        assertEquals(1, controller.findMatchingTrackIndex(tracks, saved))
        assertEquals(-1, controller.findMatchingTrackIndex(tracks, saved.copy(language = "fr", name = "French")))
    }

    @Test
    fun `an ExoPlayer track number never picks an unrelated mpv track`() {
        val tracks = listOf(
            TrackInfo(index = 0, name = "eng (truehd 8ch)", language = "eng", trackId = "1"),
            TrackInfo(index = 1, name = "Commentary by the director (ac3 2ch)", language = "eng", trackId = "2")
        )
        // ExoPlayer numbers the video 1, so its unlabelled English audio is 2.
        val main = RememberedTrackSelection(language = "en", name = "en", trackId = "2")
        assertEquals(0, controller.findMatchingTrackIndex(tracks, main))
    }

    @Test
    fun `a held delay key saves once the delay has stood`() = runTest {
        every { controller.scope } returns CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        repeat(20) {
            controller.adjustSubtitleDelay(deltaMs = -50, showOverlay = false)
            advanceTimeBy(50)
        }
        coVerify(exactly = 0) { store.saveSubtitleDelayMs(any(), any()) }

        advanceUntilIdle()

        coVerify(exactly = 1) { store.saveSubtitleDelayMs("tt0000001:1:1", -1_000) }
        coVerify(exactly = 1) { store.saveSubtitleDelayMs(any(), any()) }
        coVerify(exactly = 0) { store.save(any(), any()) }
    }

    @Test
    fun `leaving saves the waiting delay at once, before another profile can be chosen`() = runTest {
        val playerScope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        every { controller.scope } returns playerScope
        controller.adjustSubtitleDelay(deltaMs = 1_000, showOverlay = false)

        playerScope.cancel()
        controller.flushPlaybackSnapshotForSwitchOrExit()
        runCurrent()

        coVerify(exactly = 1) { store.saveSubtitleDelayMs("tt0000001:1:1", 1_000) }
        advanceUntilIdle()
        coVerify(exactly = 1) { store.saveSubtitleDelayMs(any(), any()) }
    }

    @Test
    fun `picking a subtitle whose download failed tries it again`() {
        engine = InternalPlayerEngine.EXOPLAYER
        state.value = state.value.copy(selectedAddonSubtitle = englishAddon)

        controller.selectAddonSubtitle(englishAddon)
        assertEquals(addonSubtitleKey(englishAddon), sidecar.key)

        // Attached or still loading: the press starts nothing new.
        controller.selectAddonSubtitle(englishAddon)
        assertEquals(1L, sidecar.generationCounter)
        assertTrue(controller.isSidecarAddonSubtitleActive())
    }

    private companion object {
        /** Holds rebuildCurrentStream. */
        const val PLAYER_REBUILD_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerObserversKt"
    }
}
