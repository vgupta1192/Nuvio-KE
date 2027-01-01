package com.nuvio.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.source.chunk.MediaChunk
import android.text.TextUtils
import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import android.media.MediaCodecInfo.CodecCapabilities
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Test

class TrackSelectionInvestigationTest {

    /** A simulated decoder and the ids of the formats it should accept. */
    private data class DecoderCase(
        val name: String,
        val profile: Int,
        val level: Int,
        val supported: Set<String>,
        val functionallySupported: Set<String>
    )

    @Test
    fun testTrackSelectionWithVixsrcManifest() {
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            val seq = firstArg<CharSequence?>()
            seq == null || seq.isEmpty()
        }

        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1000L

        // Create the 3 video formats from the vixsrc playlist:
        // 1080p (4.5 Mbps), 720p (2.15 Mbps), 480p (1.2 Mbps)
        val format1080p = Format.Builder()
            .setId("1")
            .setSampleMimeType("video/avc")
            .setCodecs("avc1.640028")
            .setPeakBitrate(4500000)
            .setWidth(1920)
            .setHeight(1080)
            .build()

        val format720p = Format.Builder()
            .setId("2")
            .setSampleMimeType("video/avc")
            .setCodecs("avc1.640028")
            .setPeakBitrate(2150000)
            .setWidth(1280)
            .setHeight(720)
            .build()

        val format480p = Format.Builder()
            .setId("3")
            .setSampleMimeType("video/avc")
            .setCodecs("avc1.640028")
            .setPeakBitrate(1200000)
            .setWidth(854)
            .setHeight(480)
            .build()

        // TrackGroup formats must be sorted by quality (highest bandwidth/quality first)
        val trackGroup = TrackGroup(format1080p, format720p, format480p)
        val tracks = intArrayOf(0, 1, 2) // Indices in the group

        // Expected height per estimated bandwidth: the best track whose bitrate fits in 0.7 of the
        // estimate (DEFAULT_BANDWIDTH_FRACTION), else the lowest one.
        val expectedHeights = listOf(
            1_000_000L to 480, // 0.7 Mbps: nothing fits
            1_500_000L to 480, // 1.05 Mbps: nothing fits
            2_000_000L to 480, // 1.4 Mbps
            3_500_000L to 720, // 2.45 Mbps
            5_000_000L to 720, // 3.5 Mbps
            7_000_000L to 1080, // 4.9 Mbps
            25_000_000L to 1080 // 17.5 Mbps
        )

        for ((bandwidth, expectedHeight) in expectedHeights) {
            val bandwidthMeter = mockk<BandwidthMeter>(relaxed = true)
            every { bandwidthMeter.bitrateEstimate } returns bandwidth
            every { bandwidthMeter.timeToFirstByteEstimateUs } returns C.TIME_UNSET

            // Instantiate AdaptiveTrackSelection with default values
            val adaptiveSelection = AdaptiveTrackSelection(
                trackGroup,
                tracks,
                bandwidthMeter
            )

            // Update selected track (simulating playback update at start)
            adaptiveSelection.updateSelectedTrack(
                /* playbackPositionUs= */ 0,
                /* bufferedDurationUs= */ 0,
                /* playlistTimelineEngineDelayUs= */ C.TIME_UNSET,
                /* queue= */ emptyList(),
                /* mediaChunkIterators= */ emptyArray()
            )

            assertEquals("Height at $bandwidth bps", expectedHeight, adaptiveSelection.selectedFormat.height)
        }
    }

    @Test
    fun testTrackSelectionWithLatencyPenalty() {
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            val seq = firstArg<CharSequence?>()
            seq == null || seq.isEmpty()
        }

        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1000L

        val format1080p = Format.Builder().setId("1").setSampleMimeType("video/avc").setCodecs("avc1.640028").setPeakBitrate(4500000).setWidth(1920).setHeight(1080).build()
        val format720p = Format.Builder().setId("2").setSampleMimeType("video/avc").setCodecs("avc1.640028").setPeakBitrate(2150000).setWidth(1280).setHeight(720).build()
        val format480p = Format.Builder().setId("3").setSampleMimeType("video/avc").setCodecs("avc1.640028").setPeakBitrate(1200000).setWidth(854).setHeight(480).build()

        val trackGroup = TrackGroup(format1080p, format720p, format480p)
        val tracks = intArrayOf(0, 1, 2)

        // Simulate ongoing playback with a last chunk duration of 4 seconds
        val mockChunk = object : MediaChunk(
            mockk(relaxed = true),
            mockk(relaxed = true),
            format1080p, // trackFormat (non-null)
            C.SELECTION_REASON_UNKNOWN,
            null,
            0L, // startTimeUs
            4_000_000L, // endTimeUs (4 seconds duration)
            0L // chunkIndex
        ) {
            override fun isLoadCompleted(): Boolean = true
            override fun cancelLoad() {}
            override fun load() {}
        }
        val queue = listOf(mockChunk)

        // High raw bandwidth of 25 Mbps
        val rawBandwidth = 25_000_000L

        // Expected height per time to first byte: the 17.5 Mbps budget (0.7 of the estimate) shrinks by
        // the share of the 4 s chunk spent waiting.
        val expectedHeights = listOf(
            0L to 1080, // 17.5 Mbps
            500_000L to 1080, // 15.3 Mbps
            1_000_000L to 1080, // 13.1 Mbps
            2_000_000L to 1080, // 8.75 Mbps
            3_000_000L to 720, // 4.375 Mbps
            3_500_000L to 720, // 2.19 Mbps
            4_000_000L to 480 // 0: nothing fits
        )

        for ((ttfbUs, expectedHeight) in expectedHeights) {
            val bandwidthMeter = mockk<BandwidthMeter>(relaxed = true)
            every { bandwidthMeter.bitrateEstimate } returns rawBandwidth
            every { bandwidthMeter.timeToFirstByteEstimateUs } returns ttfbUs

            val adaptiveSelection = AdaptiveTrackSelection(
                trackGroup,
                tracks,
                bandwidthMeter
            )

            adaptiveSelection.updateSelectedTrack(0, 0, C.TIME_UNSET, queue, emptyArray())

            assertEquals("Height at TTFB $ttfbUs us", expectedHeight, adaptiveSelection.selectedFormat.height)
        }
    }


    @Test
    fun testExoPlayerCodecCapabilitiesEvaluation() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.d(any(), any()) } returns 0
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.w(any(), any<Throwable>()) } returns 0
        every { android.util.Log.w(any(), any(), any()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0
        every { android.util.Log.v(any(), any()) } returns 0
        every { android.util.Log.e(any(), any()) } returns 0
        every { android.util.Log.e(any(), any(), any()) } returns 0

        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            val seq = firstArg<CharSequence?>()
            seq == null || seq.isEmpty()
        }

        // Helper to construct a real android.util.Pair and set its final fields via reflection on JVM
        fun createAndroidPair(first: Int, second: Int): android.util.Pair<Int, Int> {
            val pair = android.util.Pair(first, second)
            val firstField = android.util.Pair::class.java.getField("first")
            firstField.isAccessible = true
            firstField.set(pair, first)

            val secondField = android.util.Pair::class.java.getField("second")
            secondField.isAccessible = true
            secondField.set(pair, second)
            return pair
        }

        // Statically mock CodecSpecificDataUtil (the deprecated MediaCodecUtil.getCodecProfileAndLevel that the
        // MediaCodecInfo capability check calls delegates to it) to return simulated profile/level pairs, bypassing android.util.Pair JVM stub limitations
        mockkStatic(androidx.media3.common.util.CodecSpecificDataUtil::class)
        every { androidx.media3.common.util.CodecSpecificDataUtil.getCodecProfileAndLevel(any()) } answers {
            val format = firstArg<Format>()
            val codecs = format.codecs ?: ""
            val profileLevel = when {
                codecs.contains("640028") -> 100 to 40  // High Profile @ Level 4.0
                codecs.contains("64002a") -> 100 to 42  // High Profile @ Level 4.2
                codecs.contains("4d401f") -> 77 to 31   // Main Profile @ Level 3.1
                else -> null
            }
            if (profileLevel != null) {
                createAndroidPair(profileLevel.first, profileLevel.second)
            } else {
                null
            }
        }

        // Create formats representing the streams we want to check
        val formats = listOf(
            Format.Builder().setId("1080p").setSampleMimeType("video/avc").setCodecs("avc1.640028").setWidth(1920).setHeight(1080).build(), // High Profile @ L4.0 (avc1.640028)
            Format.Builder().setId("720p").setSampleMimeType("video/avc").setCodecs("avc1.640028").setWidth(1280).setHeight(720).build(),   // High Profile @ L4.0 (avc1.640028)
            Format.Builder().setId("480p").setSampleMimeType("video/avc").setCodecs("avc1.640028").setWidth(854).setHeight(480).build(),   // High Profile @ L4.0 (avc1.640028)
            Format.Builder().setId("1080p_L4.2").setSampleMimeType("video/avc").setCodecs("avc1.64002a").setWidth(1920).setHeight(1080).build(), // High Profile @ L4.2 (avc1.64002a)
            Format.Builder().setId("1080p_Main_L3.1").setSampleMimeType("video/avc").setCodecs("avc1.4d401f").setWidth(1920).setHeight(1080).build() // Main Profile @ L3.1 (avc1.4d401f)
        )

        // Define simulated decoder capability profiles:
        // H.264 profiles: AVCProfileMain = 77, AVCProfileHigh = 100
        // H.264 levels: AVCLevel31 = 31, AVCLevel4 = 40, AVCLevel42 = 42
        // Supported = same profile and a high enough level. Functionally supported ignores the level: a decoder
        // may still play a stream above its declared one.
        val decoderCases = listOf(
            DecoderCase(
                name = "High Profile Level 4.0 Decoder",
                profile = 100,
                level = 40,
                supported = setOf("1080p", "720p", "480p"),
                functionallySupported = setOf("1080p", "720p", "480p", "1080p_L4.2")
            ),
            DecoderCase(
                name = "High Profile Level 3.1 Decoder",
                profile = 100,
                level = 31,
                supported = emptySet(),
                functionallySupported = setOf("1080p", "720p", "480p", "1080p_L4.2")
            ),
            DecoderCase(
                name = "Main Profile Level 4.0 Decoder",
                profile = 77,
                level = 40,
                supported = setOf("1080p_Main_L3.1"),
                functionallySupported = setOf("1080p_Main_L3.1")
            )
        )

        for (decoder in decoderCases) {
            val mockProfileLevels = arrayOf(
                androidx.media3.exoplayer.mediacodec.MediaCodecUtil.createCodecProfileLevel(decoder.profile, decoder.level)
            )

            // Mock android.media.MediaCodecInfo capabilities
            val videoCaps = mockk<android.media.MediaCodecInfo.VideoCapabilities>()
            every { videoCaps.isSizeSupported(any(), any()) } returns true
            every { videoCaps.areSizeAndRateSupported(any(), any(), any()) } returns true
            every { videoCaps.getWidthAlignment() } returns 2
            every { videoCaps.getHeightAlignment() } returns 2

            val capabilities = mockk<CodecCapabilities>(relaxed = true)
            every { capabilities.getVideoCapabilities() } returns videoCaps
            
            // Set the profileLevels field of CodecCapabilities using reflection
            val field = CodecCapabilities::class.java.getField("profileLevels")
            field.set(capabilities, mockProfileLevels)

            // Instantiate a real Media3 MediaCodecInfo (not spyk)
            val codecInfo = androidx.media3.exoplayer.mediacodec.MediaCodecInfo.newInstance(
                /* name= */ "test-h264-decoder",
                /* mimeType= */ "video/avc",
                /* codecMimeType= */ "video/avc",
                /* capabilities= */ capabilities,
                /* hardwareAccelerated= */ true,
                /* softwareOnly= */ false,
                /* vendor= */ true,
                /* forceDisableAdaptive= */ false,
                /* forceSecure= */ false
            )

            assertEquals(
                "Supported by ${decoder.name}",
                decoder.supported,
                formats.filter { codecInfo.isFormatSupported(it) }.map { it.id }.toSet()
            )
            assertEquals(
                "Functionally supported by ${decoder.name}",
                decoder.functionallySupported,
                formats.filter { codecInfo.isFormatFunctionallySupported(it) }.map { it.id }.toSet()
            )
        }
        // The capability check must reach the stub through MediaCodecUtil's delegation.
        verify(atLeast = 1) { androidx.media3.common.util.CodecSpecificDataUtil.getCodecProfileAndLevel(any()) }
    }

    @Test
    fun testDolbyVisionExtractorsFactoryFormatRewriting() {
        val mockExtractor = mockk<androidx.media3.extractor.mp4.Mp4Extractor>(relaxed = true)
        val delegateFactory = androidx.media3.extractor.ExtractorsFactory { arrayOf(mockExtractor) }

        val factory = com.nuvio.tv.core.player.DolbyVisionExtractorsFactory(
            delegate = delegateFactory,
            config = com.nuvio.tv.core.player.DolbyVisionConversionConfig(active = false),
            stripDvRpu = true
        )

        val extractors = factory.createExtractors()
        assertEquals(1, extractors.size)
        val wrappedExtractor = extractors[0]

        val mockExtractorOutput = mockk<androidx.media3.extractor.ExtractorOutput>(relaxed = true)
        val mockTrackOutput = mockk<androidx.media3.extractor.TrackOutput>(relaxed = true)
        every { mockExtractorOutput.track(any(), C.TRACK_TYPE_VIDEO) } returns mockTrackOutput

        val extractorOutputSlot = io.mockk.slot<androidx.media3.extractor.ExtractorOutput>()
        every { mockExtractor.init(capture(extractorOutputSlot)) } returns Unit

        wrappedExtractor.init(mockExtractorOutput)

        val wrappedTrackOutput = extractorOutputSlot.captured.track(1, C.TRACK_TYPE_VIDEO)

        val formatSlot = io.mockk.slot<Format>()
        every { mockTrackOutput.format(capture(formatSlot)) } returns Unit

        // 1. Dolby Vision format -> should be rewritten to HEVC (H.265)
        val dvFormat = Format.Builder()
            .setId("1")
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.07.06")
            .build()

        wrappedTrackOutput.format(dvFormat)
        assertEquals(MimeTypes.VIDEO_H265, formatSlot.captured.sampleMimeType)

        // 2. Standard H.264 format -> should NOT be rewritten to HEVC (H.265)
        val avcFormat = Format.Builder()
            .setId("2")
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.64001F")
            .build()

        wrappedTrackOutput.format(avcFormat)
        assertEquals(MimeTypes.VIDEO_H264, formatSlot.captured.sampleMimeType)
    }
}
