package com.nuvio.tv.core.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 215 L2-03: back at 1x, bitstream audio is offered again whatever speed the sink was built at. */
class PlaybackSpeedAwareAudioSinkSpeedReturnTest {

    private val listener = mockk<AudioSink.Listener>(relaxed = true)
    private val trueHd = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).build()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.isLoggable(any(), any()) } returns false
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 10_000L
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
        unmockkStatic(Log::class)
    }

    private fun sink(
        forcePcm: Boolean = false,
        bluetooth: Boolean = false,
        source: Format? = trueHd,
        policy: AudioPassthroughPolicy = AudioPassthroughPolicy.ALLOW_ALL,
        outputTakesIt: Boolean = true
    ) = PlaybackSpeedAwareAudioSink(
        mockk<AudioSink>(relaxed = true) {
            every { getFormatSupport(any()) } returns
                if (outputTakesIt) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
        },
        initialForcePcm = forcePcm,
        passthroughPolicy = policy,
        forcePcmForBluetooth = bluetooth
    ).apply {
        setListener(listener)
        setInitialPlaybackSpeed(1.25f)
        sourceFormat = source
    }

    @Test
    fun `a sink built at another speed offers bitstream again at 1x`() {
        val sink = sink()
        assertTrue(sink.shouldForcePcmForFormat(trueHd))

        sink.setPlaybackParameters(PlaybackParameters(1f))

        assertFalse(sink.shouldForcePcmForFormat(trueHd))
        verify(exactly = 1) { listener.onAudioCapabilitiesChanged() }
    }

    /** Each reset sets the speed again while the device's own decoder has not delivered PCM yet: that asked for the next one. */
    @Test
    fun `Bluetooth on at 1x - the resets that follow ask for no more, and off again offers bitstream`() {
        val sink = sink()
        sink.setPlaybackParameters(PlaybackParameters(1f))
        sink.configure(trueHd, 0, null)
        sink.setBluetoothForcePcm(true)
        clearMocks(listener)
        repeat(3) { sink.setPlaybackParameters(PlaybackParameters(1f)) }
        verify(exactly = 0) { listener.onAudioCapabilitiesChanged() }
        assertTrue(sink.shouldForcePcmForFormat(trueHd))
        sink.setBluetoothForcePcm(false)
        assertFalse(sink.shouldForcePcmForFormat(trueHd))
    }

    @Test
    fun `Bluetooth on and off at another speed, then 1x - bitstream again`() {
        val sink = sink()
        sink.setPlaybackParameters(PlaybackParameters(1f))
        sink.configure(trueHd, 0, null)
        sink.setPlaybackParameters(PlaybackParameters(1.5f))
        sink.setBluetoothForcePcm(true)
        sink.setBluetoothForcePcm(false)
        assertTrue(sink.shouldForcePcmForFormat(trueHd))
        sink.setPlaybackParameters(PlaybackParameters(1f))
        assertFalse(sink.shouldForcePcmForFormat(trueHd))
    }

    @Test
    fun `another non-1x speed, or 1x again, asks for nothing`() {
        val sink = sink()
        sink.setPlaybackParameters(PlaybackParameters(1.5f))
        verify(exactly = 0) { listener.onAudioCapabilitiesChanged() }

        sink.setPlaybackParameters(PlaybackParameters(1f))
        sink.setPlaybackParameters(PlaybackParameters(1f))
        verify(exactly = 1) { listener.onAudioCapabilitiesChanged() }
    }

    @Test
    fun `a track bitstream cannot help is not reset`() {
        val denyTrueHd = AudioPassthroughPolicy(allowTrueHd = false)
        val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
        listOf(sink(source = aac), sink(source = null), sink(policy = denyTrueHd), sink(outputTakesIt = false)).forEach {
            it.setPlaybackParameters(PlaybackParameters(1f))
        }
        verify(exactly = 0) { listener.onAudioCapabilitiesChanged() }
    }

    @Test
    fun `forced PCM (error recovery or bluetooth) stays decoded at 1x`() {
        listOf(sink(forcePcm = true), sink(bluetooth = true)).forEach { sink ->
            sink.setPlaybackParameters(PlaybackParameters(1f))
            assertTrue(sink.shouldForcePcmForFormat(trueHd))
        }
        verify(exactly = 0) { listener.onAudioCapabilitiesChanged() }
    }
}
