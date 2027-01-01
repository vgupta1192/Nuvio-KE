package com.nuvio.tv.core.player

import android.app.Application
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.ui.SubtitleView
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 222 X3-11: a second subtitle at the top beside the main one. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecondSubtitleTest {

    private val scheduler = TestCoroutineScheduler()
    private val controllerScope = CoroutineScope(Job() + StandardTestDispatcher(scheduler))
    private val state = MutableStateFlow(PlayerUiState(isPlaying = true))
    private val selection = TrackSelectionState()
    private val exo = mockk<ExoPlayer>(relaxed = true) { every { currentPosition } returns 5_000L }
    private val store = mockk<TrackPreferenceDataStore>(relaxed = true)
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
        every { mpvView } returns null
        every { requestedUseLibassByUser } returns false
        every { activePlayerUsesLibass } returns false
        every { currentStreamUrl } answers { url }
        every { contentId } returns "tt1"
        every { currentVideoId } returns "tt1:1:1"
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
        clearMocks(controller, exo, store)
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

    private fun choice(subtitle: Subtitle) = RememberedSecondSubtitle(subtitle.lang, subtitle.id, subtitle.addonName)

    // The two holders.

    @Test
    fun `starting, restarting or stopping one leaves the other alone`() {
        pick(urdu)
        assertEquals(addonSubtitleKey(english), main.key)
        assertEquals(addonSubtitleKey(urdu), second.key)
        assertTrue(main.job!!.isActive && second.job!!.isActive)

        val generation = second.generation
        controller.startSidecarAddonSubtitle(english)
        assertEquals(generation, second.generation)
        controller.startSidecarAddonSubtitle(dutch, sidecar = second)
        assertEquals(addonSubtitleKey(english), main.key)

        state.value = state.value.copy(autoSyncedSubtitleKey = addonSubtitleKey(english))
        pick(null)
        assertNull(second.key)
        assertTrue(main.job!!.isActive)
        assertEquals("the main one's fit", addonSubtitleKey(english), state.value.autoSyncedSubtitleKey)

        pick(urdu)
        controller.stopSidecarAddonSubtitle()
        assertNull(main.key)
        assertEquals(addonSubtitleKey(urdu), second.key)
        assertTrue(second.job!!.isActive)
    }

    // What is remembered.

    @Test
    fun `a pick is saved without its address, Off erases it, and the main choice stays`() {
        controller.rememberAddonSubtitleSelection(english)
        pick(urdu)
        assertEquals(urdu, shown)
        assertEquals(listOf("ur", "ur-1", "Subs"), record!!.run { listOf(secondSubtitleLanguage, secondSubtitleAddonId, secondSubtitleAddonName) })
        assertEquals("ADDON", record?.subtitleType)
        pick(null)
        assertNull(shown)
        assertNull(record?.secondSubtitleLanguage)
        assertEquals("ADDON", record?.subtitleType)
    }

    @Test
    fun `a pick of an audio track before the record was read keeps the saved second one`() {
        record = saved(urdu)
        state.value = state.value.copy(audioTracks = listOf(TrackInfo(0, "French", "fre")))
        controller.rememberAudioSelection(0)
        scheduler.runCurrent()
        assertEquals("ur", record?.secondSubtitleLanguage)
        assertEquals("fre", record?.audioLanguage)
    }

    private fun saved(subtitle: Subtitle) = PersistedTrackPreference(
        subtitleType = null, subtitleLanguage = null, subtitleName = null, subtitleTrackId = null, addonSubtitleId = null,
        addonSubtitleUrl = null, addonSubtitleAddonName = null, audioLanguage = null, audioName = null, audioTrackId = null,
        secondSubtitleLanguage = subtitle.lang, secondSubtitleAddonId = subtitle.id, secondSubtitleAddonName = subtitle.addonName
    )

    @Test
    fun `a session's own pick outranks a record read later`() {
        selection.secondSubtitlePicked(null)
        selection.preferenceLoaded("tt1", TrackPreference(), choice(urdu))
        assertNull(selection.secondSubtitle)
    }

    // What a start finds.

    @Test
    fun `a start takes the same file as soon as it is listed, else its language once the list is whole, else none`() {
        controller.observeSecondSubtitle()
        selection.preferenceLoaded("tt1", null, choice(urdu))
        list(urduOther, loading = true)
        scheduler.runCurrent()
        assertNull("another file only once the whole list is here", shown)
        list(urduOther, urdu, loading = true)
        scheduler.runCurrent()
        assertEquals(urdu, shown)

        controller.stopSecondSubtitle()
        list(urduOther, dutch)
        scheduler.runCurrent()
        assertEquals(urduOther, shown)

        controller.stopSecondSubtitle()
        list(english, dutch)
        scheduler.runCurrent()
        assertNull(shown)
        assertEquals("the next episode looks again", choice(urdu), selection.secondSubtitle)
    }

    @Test
    fun `an id another title uses for another language is not the same file`() {
        selection.preferenceLoaded("tt1", null, choice(urdu))
        list(addon("ur-1", "nl"), urduOther)
        controller.updateSecondSubtitle()
        assertEquals(urduOther, shown)
    }

    @Test
    fun `it is never the main one - an automatic main takes the file, the second finds another`() {
        controller.observeSecondSubtitle()
        pick(urdu)
        mainOn(urdu)
        scheduler.runCurrent()
        assertEquals(urduOther, shown)
        assertEquals(choice(urdu), selection.secondSubtitle)

        pick(urdu)
        assertEquals("not offered, not taken", urduOther, shown)
    }

    @Test
    fun `picking the second one as the main turns the second off for good`() {
        controller.observeSecondSubtitle()
        pick(urdu)
        controller.onEvent(PlayerEvent.OnSelectAddonSubtitle(urdu))
        scheduler.runCurrent()
        assertEquals(urdu, state.value.selectedAddonSubtitle)
        assertNull(shown)
        assertNull(second.key)
        assertNull(selection.secondSubtitle)
        assertNull(record?.secondSubtitleLanguage)
    }

    @Test
    fun `mpv shows none and keeps the choice`() {
        controller.observeSecondSubtitle()
        pick(urdu)
        engine = InternalPlayerEngine.MVP_PLAYER
        state.value = state.value.copy(internalPlayerEngine = engine)
        scheduler.runCurrent()
        assertNull(shown)
        assertNull(second.key)
        assertEquals(choice(urdu), selection.secondSubtitle)
        assertFalse(controller.canBeSecondSubtitle(urdu))
        engine = InternalPlayerEngine.EXOPLAYER
        state.value = state.value.copy(internalPlayerEngine = engine)
        scheduler.runCurrent()
        assertEquals(urdu, shown)
    }

    /** Red team r2, minor: nothing shows there, so the choice has to be asked. */
    @Test
    fun `on mpv picking the remembered second one as the main turns the second off too`() {
        selection.preferenceLoaded("tt1", null, choice(urdu))
        engine = InternalPlayerEngine.MVP_PLAYER
        controller.onEvent(PlayerEvent.OnSelectAddonSubtitle(urduOther))
        assertEquals("another file", choice(urdu), selection.secondSubtitle)
        controller.onEvent(PlayerEvent.OnSelectAddonSubtitle(urdu))
        assertNull(selection.secondSubtitle)
    }

    // None and the hold.

    @Test
    fun `None turns both off, a hold brings both back without a download`() {
        downloads[english.url] = srt("One")
        downloads[urdu.url] = srt("Two")
        mainOn(english)
        pick(urdu)
        awaitCues()
        val cues = second.timedCues

        controller.onEvent(PlayerEvent.OnDisableSubtitles)
        scheduler.runCurrent()
        assertNull(shown)
        assertNull(second.key)
        assertNull(record?.secondSubtitleLanguage)

        hold()
        assertEquals(english, state.value.selectedAddonSubtitle)
        assertEquals(urdu, shown)
        assertSame(cues, second.timedCues)
        assertEquals("ur", record?.secondSubtitleLanguage)
        coVerify(exactly = 1) { controller.downloadSubtitleBody(urdu.url, any(), any()) }
    }

    @Test
    fun `on another source a hold finds the second one in that source's list`() {
        pick(urdu)
        hold()
        url = "https://cdn.example/other.mkv"
        list(english, urduOther)
        hold()
        assertEquals(urduOther, shown)
    }

    @Test
    fun `the next episode keeps the choice and forgets what a hold would bring back`() {
        pick(urdu)
        selection.newContent()
        assertEquals(choice(urdu), selection.secondSubtitle)
        hold()
        selection.newContent()
        assertNull(selection.keptSecondSubtitle)
    }

    // What is drawn.

    private fun awaitCues() {
        val until = System.currentTimeMillis() + 5_000
        while ((second.timedCues.isEmpty() || main.timedCues.isEmpty()) && System.currentTimeMillis() < until) {
            scheduler.runCurrent() // the parse itself runs on a real thread
            Thread.sleep(5)
        }
        scheduler.runCurrent()
    }

    private val drawn = mutableListOf<List<Cue>>()

    private fun view() = mockk<SubtitleView>(relaxed = true) {
        var tag: Any? = null
        every { setTag(any(), any()) } answers { tag = secondArg() }
        every { getTag(any()) } answers { tag }
        every { setCues(any()) } answers { drawn += firstArg<List<Cue>>() }
    }

    /** Red team r1, critical: the screen makes the view only once the pick is in the state. */
    @Test
    fun `a view bound after the pick draws, and so does the next one with the same line on`() {
        downloads[english.url] = srt("One")
        downloads[urdu.url] = srt("Two")
        mainOn(english)
        pick(urdu)
        awaitCues()
        assertTrue("a render with no view yet", second.lastCueSignature != null)
        repeat(2) {
            drawn.clear()
            controller.bindExoSubtitleView(view(), second)
            assertEquals("Two", drawn.last().single().text.toString())
            controller.bindExoSubtitleView(null, second)
        }
    }

    /** Red team r1, minor. */
    @Test
    fun `OK again on the one that shows loads nothing, after a failed download it tries again`() {
        pick(urdu)
        val generation = second.generation
        pick(urdu)
        assertEquals(generation, second.generation)
        controller.stopSidecarAddonSubtitle(sidecar = second) // as a failed one leaves it
        pick(urdu)
        assertEquals(addonSubtitleKey(urdu), second.key)
    }

    /** Red team r1, minor. */
    @Test
    fun `None forgets a saved second one that could not be read before`() {
        record = saved(urdu)
        controller.onEvent(PlayerEvent.OnDisableSubtitles)
        scheduler.runCurrent()
        assertEquals("DISABLED", record?.subtitleType)
        assertNull(record?.secondSubtitleLanguage)
        assertNull(selection.secondSubtitle)
    }

    @Test
    fun `it draws at the top, without the main one's delay, only while a chosen main one is on`() {
        val key = addonSubtitleKey(urdu)
        pick(urdu)
        controller.bindExoSubtitleView(view(), second)
        // On from 4 s to 6 s; playback is at 5 s and the main one is 3 s late.
        second.timedCues = listOf(
            CuesWithTiming(
                listOf(Cue.Builder().setText("One").setLine(0.9f, Cue.LINE_TYPE_FRACTION).build(), Cue.Builder().setText("Two").build()),
                4_000_000L, 2_000_000L
            )
        )
        assertEquals(key, second.key)
        controller.renderSidecarCuesAtCurrentPosition(second)
        val cue = drawn.last().single()
        assertEquals("One\nTwo", cue.text.toString())
        assertEquals(0f, cue.line)
        assertEquals(Cue.ANCHOR_TYPE_START, cue.lineAnchor)

        state.value = state.value.copy(selectedAddonSubtitle = null)
        controller.renderSidecarCuesAtCurrentPosition(second)
        assertTrue("no main one", drawn.last().isEmpty())

        state.value = state.value.copy(selectedSubtitleTrackIndex = 0)
        controller.renderSidecarCuesAtCurrentPosition(second)
        assertEquals("beside a built-in one", 1, drawn.last().size)

        selection.rewindSubtitles.shownKey = "0"
        controller.renderSidecarCuesAtCurrentPosition(second)
        assertTrue("a rewind's subtitle comes alone", drawn.last().isEmpty())
    }

    private companion object {
        const val SUBTITLE_FILE = "com.nuvio.tv.core.player.PlayerRuntimeControllerSubtitleTimingKt"
    }
}
