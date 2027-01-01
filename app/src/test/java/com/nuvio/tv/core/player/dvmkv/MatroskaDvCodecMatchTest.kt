package com.nuvio.tv.core.player.dvmkv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A8 Y1-10 (ysosrs d14c13cbc): a DV config is kept only when its profile fits the track's codec. */
class MatroskaDvCodecMatchTest {

    @Test
    fun `AV1 takes only profile 10 and H264 only profile 9`() {
        assertTrue(MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_AV1", 10))
        assertTrue(MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_MPEG4/ISO/AVC", 9))
        for (profile in intArrayOf(5, 7, 8, 9)) {
            assertFalse("AV1 $profile", MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_AV1", profile))
        }
        for (profile in intArrayOf(5, 7, 8, 10)) {
            assertFalse("H264 $profile", MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_MPEG4/ISO/AVC", profile))
        }
    }

    @Test
    fun `HEVC keeps every profile but the AV1 and H264 ones`() {
        for (profile in intArrayOf(4, 5, 7, 8)) {
            assertTrue("HEVC $profile", MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_MPEGH/ISO/HEVC", profile))
        }
        for (profile in intArrayOf(9, 10)) {
            assertFalse("HEVC $profile", MatroskaExtractor.dolbyVisionProfileMatchesCodec("V_MPEGH/ISO/HEVC", profile))
        }
    }
}
