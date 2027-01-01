package com.nuvio.tv.livetv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 225 D3: what a channel offers, and how long a pick lasts. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LiveTracksTest {

    private val picks = LiveTrackPicks()
    private var groupId = 0

    private fun group(vararg formats: Format, supported: Boolean = true, selected: Boolean = false) = Tracks.Group(
        // A new id each time, as a reloaded stream's groups are never the old ones.
        TrackGroup("g${groupId++}", *formats),
        /* adaptiveSupported= */ false,
        IntArray(formats.size) { if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE },
        BooleanArray(formats.size) { selected && it == 0 }
    )

    private fun text(label: String?, language: String?, flags: Int = 0) =
        Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).setLabel(label).setLanguage(language).setSelectionFlags(flags).build()

    private fun sound(label: String?, language: String?, bitrate: Int = Format.NO_VALUE) =
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setLabel(label).setLanguage(language).setAverageBitrate(bitrate).build()

    private fun stream() = Tracks(
        listOf(
            group(sound("English", "en"), selected = true),
            group(sound(null, "fra")),
            group(text("English", "en", C.SELECTION_FLAG_DEFAULT)),
            group(text(null, "ara"))
        )
    )

    private fun parameters(tracks: Tracks) = picks.parameters(TrackSelectionParameters.DEFAULT, tracks)

    private fun TrackSelectionParameters.textOff() = C.TRACK_TYPE_TEXT in disabledTrackTypes

    /** The label or language of the one overridden track of [type]; null without one. */
    private fun TrackSelectionParameters.forced(type: Int): String? = overrides.values.singleOrNull { it.type == type }
        ?.let { it.mediaTrackGroup.getFormat(it.trackIndices.single()) }?.let { it.label ?: it.language }

    @Test
    fun `the stream's tracks by label and language, text off whatever it marks default`() {
        val tracks = stream()
        picks.onTune("a")
        picks.onTracks(tracks)
        val shown = picks.shown.value
        assertEquals(listOf(LiveTrackId("English", "en"), LiveTrackId(null, "ar")), shown.subtitles)
        assertEquals(listOf(LiveTrackId("English", "en"), LiveTrackId(null, "fr")), shown.audios)
        assertNull(shown.subtitle)
        assertEquals(LiveTrackId("English", "en"), shown.audio)
        assertTrue(parameters(tracks).textOff())
        assertTrue(parameters(tracks).overrides.isEmpty())
    }

    @Test
    fun `tracks this TV cannot play are left out, and bitrates of one track are one choice`() {
        val low = sound("English", "en", 64_000)
        val high = sound("English", "en", 128_000)
        val tracks = Tracks(
            listOf(group(low, high, selected = true), group(sound("Commentary", "en"), supported = false), group(text("x", "en"), supported = false))
        )
        picks.onTracks(tracks)
        assertEquals(listOf(LiveTrackId("English", "en")), picks.shown.value.audios)
        assertTrue(picks.shown.value.subtitles.isEmpty())
        picks.pickAudio(picks.shown.value.audios.single())
        val override = parameters(tracks).overrides.values.single()
        assertEquals(128_000, override.mediaTrackGroup.getFormat(override.trackIndices.single()).averageBitrate)
    }

    @Test
    fun `tracks without a name or language, and twins, stay apart`() {
        val tracks = Tracks(listOf(group(sound(" ", "und")), group(sound(null, null)), group(sound("Stereo", "en")), group(sound("Stereo", "en"))))
        picks.onTracks(tracks)
        assertEquals(
            listOf(LiveTrackId(null, null), LiveTrackId(null, null, 1), LiveTrackId("Stereo", "en"), LiveTrackId("Stereo", "en", 1)),
            picks.shown.value.audios
        )
    }

    @Test
    fun `sound formats in the film player's words, none where the stream tells nothing`() {
        fun format(mime: String?, channels: Int) =
            Format.Builder().setSampleMimeType(mime).setLabel("English").setLanguage("en").setChannelCount(channels).build()
        val tracks = Tracks(
            listOf(
                group(format(MimeTypes.AUDIO_AAC, 2)),
                group(format(MimeTypes.AUDIO_AC3, 6)),
                group(format(MimeTypes.AUDIO_AAC, Format.NO_VALUE)),
                group(format("audio/x-unheard-of", Format.NO_VALUE))
            )
        )
        picks.onTracks(tracks)
        val shown = picks.shown.value
        assertEquals(listOf("AAC Stereo", "AC-3 5.1", "AAC", null), shown.audios.map { shown.audioFormats[it] })
    }

    @Test
    fun `a pick shows at once and lasts over a reload, a retry and a stream without it`() {
        picks.onTune("a")
        picks.onTracks(stream())
        val (_, arabic) = picks.shown.value.subtitles
        val (_, french) = picks.shown.value.audios
        picks.pickSubtitle(arabic)
        picks.pickAudio(french)
        assertEquals(arabic, picks.shown.value.subtitle)
        assertEquals(french, picks.shown.value.audio)

        // The same channel again (Retry, the network back).
        picks.hide()
        picks.onTune("a")
        val reloaded = stream()
        picks.onTracks(reloaded)
        assertEquals(arabic, picks.shown.value.subtitle)
        assertFalse(parameters(reloaded).textOff())
        assertEquals("ar", parameters(reloaded).forced(C.TRACK_TYPE_TEXT))
        assertEquals("fr", parameters(reloaded).forced(C.TRACK_TYPE_AUDIO))

        val without = Tracks(listOf(group(sound("English", "en"), selected = true), group(text("English", "en"))))
        picks.onTracks(without)
        assertNull(picks.shown.value.subtitle)
        assertEquals("English", picks.shown.value.audio?.label)
        assertTrue(parameters(without).textOff())
        assertTrue(parameters(without).overrides.isEmpty())

        picks.onTracks(stream())
        assertEquals(arabic, picks.shown.value.subtitle)
    }

    @Test
    fun `another channel, and a stop, start with subtitles off and the usual sound`() {
        listOf<() -> Unit>({ picks.onTune("b") }, { picks.onStop(); picks.onTune("a") }).forEach { leave ->
            picks.onTune("a")
            picks.onTracks(stream())
            picks.pickSubtitle(picks.shown.value.subtitles.first())
            picks.pickAudio(picks.shown.value.audios.last())
            leave()
            val next = stream()
            picks.onTracks(next)
            assertNull(picks.shown.value.subtitle)
            assertEquals("English", picks.shown.value.audio?.label)
            assertTrue(parameters(next).textOff())
            assertTrue(parameters(next).overrides.isEmpty())
        }
    }

    @Test
    fun `Off drops the pick, and a track no longer offered is not picked`() {
        val tracks = stream()
        picks.onTracks(tracks)
        val english = picks.shown.value.subtitles.first()
        picks.pickSubtitle(english)
        picks.pickSubtitle(null)
        assertTrue(parameters(tracks).textOff())
        picks.onStop()
        picks.pickSubtitle(english)
        assertTrue(parameters(tracks).textOff())
    }

    @Test
    fun `nothing plays between loads, so nothing is forced`() {
        picks.onTracks(stream())
        picks.pickSubtitle(picks.shown.value.subtitles.first())
        assertTrue(parameters(Tracks.EMPTY).textOff())
        assertTrue(parameters(Tracks.EMPTY).overrides.isEmpty())
    }

    @Test
    fun `an HLS stream that declares no captions reports none`() {
        val field = LiveMediaSources.hlsExtractors().javaClass.getDeclaredField("exposeCea608WhenMissingDeclarations")
        field.isAccessible = true
        assertFalse(field.getBoolean(LiveMediaSources.hlsExtractors()))
    }
}
