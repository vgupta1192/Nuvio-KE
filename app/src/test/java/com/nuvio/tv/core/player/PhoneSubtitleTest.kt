package com.nuvio.tv.core.player

import android.app.Application
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PersistedTrackPreference
import com.nuvio.tv.data.local.TrackPreferenceDataStore
import com.nuvio.tv.data.local.toTrackPreference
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 222 X3-09: the file sent from a phone, picked, played and remembered. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneSubtitleTest {

    private val scheduler = TestCoroutineScheduler()
    private val controllerScope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
    private val state = MutableStateFlow(PlayerUiState(isPlaying = true))
    private val selection = TrackSelectionState()
    private val exo = mockk<ExoPlayer>(relaxed = true) { every { currentPosition } returns 5_000L }
    private val store = mockk<TrackPreferenceDataStore>(relaxed = true)
    private val mpv = mockk<NuvioMpvSurfaceView>(relaxed = true)
    private var libass = false
    private var videoId = "tt1:1:1"
    private val main = SidecarSubtitle()
    private val second = SidecarSubtitle()
    private var record: PersistedTrackPreference? = null
    private var engine = InternalPlayerEngine.EXOPLAYER
    private var url = "https://cdn.example/title.mkv"
    private val downloads = mutableMapOf<String, String>()

    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { scope } returns controllerScope
        every { _uiState } returns state
        every { trackSelection } returns selection
        every { trackPreferenceDataStore } returns store
        every { currentInternalPlayerEngine } answers { engine }
        every { _exoPlayer } returns exo
        every { mpvView } answers { mpv.takeIf { engine == InternalPlayerEngine.MVP_PLAYER } }
        every { requestedUseLibassByUser } answers { libass }
        every { activePlayerUsesLibass } answers { libass }
        every { currentStreamUrl } answers { url }
        every { contentId } returns "tt1"
        every { currentVideoId } answers { this@PhoneSubtitleTest.videoId }
        every { currentFilename } returns null
        every { hasScannedTextTracksOnce } returns true
        every { subtitleDelayUs } returns AtomicLong(3_000_000L)
        every { audioDelayUs } returns AtomicLong()
        every { mpvAddonSubtitleSelectJob } returns null
        every { mpvAddonSubtitleSelectKey } returns null
        every { deferredAutoAddonSubtitle } returns null
        every { currentPlayerSettings } returns com.nuvio.tv.data.local.PlayerSettings(subtitleAutoSyncEnabled = false)
        every { mainSidecar } returns main
        every { secondSidecar } returns second
        every { activeSidecarSubtitleKey } answers { main.key }
        every { sidecarTimedCues } answers { main.timedCues }
    }

    private val english = addon("en-1", "en")
    private val urdu = addon("ur-1", "ur")
    private val urduOther = addon("ur-2", "ur", name = "Other")
    private val dutch = addon("nl-1", "nl")

    private fun addon(id: String, lang: String, name: String = "Subs") =
        Subtitle(id = id, url = "https://subs.example/$name/$id.srt", lang = lang, addonName = name, addonLogo = null)

    private fun srt(text: String, from: Int = 4, to: Int = 6) = "1\n00:00:0$from,000 --> 00:00:0$to,000\n$text\n"

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkStatic(SUBTITLE_FILE)
        coEvery { controller.downloadSubtitleBody(any(), any(), any()) } coAnswers {
            downloads[secondArg()] ?: awaitCancellation()
        }
        coEvery { store.load(any()) } answers { record }
        coEvery { store.save(any(), any()) } answers { record = secondArg() }
        list(english, urdu, urduOther, dutch)
        mainOn(english)
    }

    @After
    fun tearDown() {
        controllerScope.cancel()
        clearMocks(controller, exo, mpv, store)
        unmockkStatic(SUBTITLE_FILE)
    }

    private fun list(vararg subtitles: Subtitle, loading: Boolean = false) {
        state.value = state.value.copy(addonSubtitles = subtitles.toList(), isLoadingAddonSubtitles = loading)
    }

    private fun mainOn(subtitle: Subtitle) {
        controller.startSidecarAddonSubtitle(subtitle)
        state.value = state.value.copy(selectedAddonSubtitle = subtitle, selectedSubtitleTrackIndex = -1)
    }

    private fun pick(subtitle: Subtitle?) {
        controller.onEvent(PlayerEvent.OnSelectSecondSubtitle(subtitle))
        scheduler.runCurrent()
    }

    private fun hold() {
        controller.onEvent(PlayerEvent.OnHoldSubtitles)
        scheduler.runCurrent()
    }

    private val shown get() = state.value.secondSubtitle

    /** A stored file as PhoneSubtitleStore gives it, with real text behind it. */
    private fun sent(text: String, name: String = "Film.ur.srt", millis: Int = 1): Subtitle {
        val file = folder.newFile("p1-abc-$millis-$name").apply { writeText(text) }
        return Subtitle(
            id = "phone", url = "phone-subtitle:/abc-$millis.${name.substringAfterLast('.')}", lang = "", addonName = "",
            addonLogo = null, releaseName = name, localFile = file.absolutePath
        )
    }

    private fun arrive(subtitle: Subtitle, forVideo: String = videoId) {
        controller.phoneSubtitleArrived(forVideo, subtitle)
        scheduler.runCurrent()
    }

    /** The file is read and parsed on real threads. */
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            scheduler.runCurrent()
            Thread.sleep(5)
        }
        assertTrue(condition())
    }

    private fun firstLine(sidecar: SidecarSubtitle) = sidecar.timedCues.first().cues.first().text.toString().trim('\u202B', '\u202C', '\u200F')

    @Test
    fun `a file is picked as it arrives, drawn from its own text and saved without path or name`() {
        val file = sent(srt("سلام"))
        arrive(file)
        assertEquals(file, state.value.selectedAddonSubtitle)
        assertEquals(file, state.value.phoneSubtitle)
        assertEquals(1, state.value.phoneSubtitleArrivals)
        waitUntil { main.timedCues.isNotEmpty() }
        assertTrue(firstLine(main).contains("سلام"))
        coVerify(exactly = 0) { controller.downloadSubtitleBody(file.url, any(), any()) }
        assertEquals("PHONE", record?.subtitleType)
        assertEquals(listOf(null, null, null, null, null), record!!.run {
            listOf(subtitleLanguage, subtitleName, addonSubtitleId, addonSubtitleUrl, addonSubtitleLabel)
        })
        assertEquals(PlayerRuntimeController.RememberedSubtitleSelection.Phone, record?.toTrackPreference()?.subtitle)
    }

    @Test
    fun `a file for a video that is no longer playing changes nothing`() {
        arrive(sent(srt("Hi")), forVideo = "tt1:1:9")
        assertEquals(english, state.value.selectedAddonSubtitle)
        assertNull(state.value.phoneSubtitle)
        assertNull(record)
    }

    @Test
    fun `an ass file is drawn by the app also with libass on, an addon's is not`() {
        libass = true
        val ass = "[Script Info]\nScriptType: v4.00+\n\n[V4+ Styles]\nFormat: Name, Fontname, Fontsize\nStyle: Default,Arial,20\n\n" +
            "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,Hello\n"
        val file = sent(ass, name = "Film.ass")
        assertFalse(controller.canAttachAddonSubtitleViaSidecar(english.copy(url = "https://subs.example/x.ass")))
        arrive(file)
        assertEquals(addonSubtitleKey(file), main.key)
        waitUntil { main.timedCues.isNotEmpty() }
        assertEquals("Hello", firstLine(main))
    }

    @Test
    fun `mpv gets the file itself`() {
        engine = InternalPlayerEngine.MVP_PLAYER
        every { mpv.addAndSelectExternalSubtitle(any(), any(), any()) } returns true
        val file = sent(srt("Hi"))
        arrive(file)
        verify { mpv.addAndSelectExternalSubtitle(file.localFile!!, controller.buildAddonSubtitleTrackId(file), "") }
        coVerify(exactly = 0) { controller.downloadSubtitleBody(file.url, any(), any()) }
        assertEquals(file, state.value.selectedAddonSubtitle)
    }

    @Test
    fun `as the second subtitle it lasts for this video only and is not saved`() {
        controller.observeSecondSubtitle()
        val file = sent(srt("Hi"))
        state.value = state.value.copy(phoneSubtitle = file)
        pick(file)
        assertEquals(file, shown)
        waitUntil { second.timedCues.isNotEmpty() }
        assertNull(record?.secondSubtitleLanguage)
        assertNull(record?.secondSubtitleAddonId)

        // A rebuild, with no addon list to wake it.
        list()
        controller.resetAddonSubtitleStateForNewStream()
        assertEquals("back on the new player", file, shown)
        assertEquals(addonSubtitleKey(file), second.key)
        mainOn(english)

        engine = InternalPlayerEngine.MVP_PLAYER
        state.value = state.value.copy(internalPlayerEngine = engine)
        scheduler.runCurrent()
        assertNull(shown)
        engine = InternalPlayerEngine.EXOPLAYER
        state.value = state.value.copy(internalPlayerEngine = engine)
        scheduler.runCurrent()
        assertEquals(file, shown)

        selection.newContent()
        assertNull(selection.secondSubtitle)
    }

    @Test
    fun `picked as the main one, or replaced by a new file, it is no longer the second`() {
        controller.observeSecondSubtitle()
        val file = sent(srt("Hi"))
        for (step in listOf<() -> Unit>(
            { controller.onEvent(PlayerEvent.OnSelectAddonSubtitle(file)) },
            { arrive(sent(srt("New"), millis = 2)) }
        )) {
            mainOn(english)
            state.value = state.value.copy(phoneSubtitle = file)
            pick(file)
            assertEquals(file, shown)
            step()
            scheduler.runCurrent()
            assertNull(shown)
            assertNull(selection.secondSubtitle)
            assertTrue(state.value.selectedAddonSubtitle!!.isFromPhone)
        }
    }

    @Test
    fun `a hold turns it off and on again, and the message can name it`() {
        val file = sent(srt("Hi"))
        arrive(file)
        waitUntil { main.timedCues.isNotEmpty() }
        hold()
        assertNull(state.value.selectedAddonSubtitle)
        hold()
        assertEquals(file, state.value.selectedAddonSubtitle)
        assertEquals(SubtitleHoldNotice.On(addon = file), state.value.subtitleHoldNotice)
        assertEquals("PHONE", record?.subtitleType)
    }

    private companion object {
        const val SUBTITLE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerSubtitleTimingKt"
    }
}
