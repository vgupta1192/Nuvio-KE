package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.util.UnstableApi
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Spec 215 L1-02: which stripped samples of a profile 8 stream get the rebuilt HDR10 metadata. */
@UnstableApi
class DolbyVisionHdr10SeiInjectionTest {

    private val profile8 = ByteArray(24).also {
        it[0] = 0x01
        it[2] = 0x10
        it[3] = 0x30
    }
    private val transformer = DolbyVisionMatroskaTransformer(
        config = DolbyVisionConversionConfig(active = false, manualDv81 = false),
        stripRpuOnly = true,
        injectHdr10Sei = true,
        nativePipeline = null
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        mockkObject(DoviBridge)
        every { DoviBridge.isAvailable() } returns true
        every { DoviBridge.getRpuStaticMetadata(any(), any(), any()) } returns
            DoviBridge.RpuStaticMetadata(62, 3079, null, null, 617, 496)
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `a base layer with its own metadata on keyframes is never overridden`() {
        val ownSei = Hdr10SeiInjector.buildMdcvSeiNal(62, 3079)

        assertEquals(listOf(SEI, IDR), transform(ownSei, nal(IDR), nal(RPU)))
        assertEquals(listOf(SLICE), transform(nal(SLICE), nal(RPU)))
        // A later keyframe without it (an open-GOP cue) is still the film's own.
        assertEquals(listOf(CRA), transform(nal(CRA), nal(RPU)))
    }

    @Test
    fun `a base layer without metadata gets it on keyframes only`() {
        assertEquals(listOf(SEI, SEI, IDR), transform(nal(IDR), nal(RPU)))
        assertEquals(listOf(SLICE), transform(nal(SLICE), nal(RPU)))
        assertEquals(listOf(SEI, SEI, CRA), transform(nal(CRA), nal(RPU)))
    }

    private fun transform(vararg nals: ByteArray): List<Int> {
        val sample = nals.fold(ByteArray(0)) { acc, n -> acc + byteArrayOf(0, 0, 0, n.size.toByte()) + n }
        val out = checkNotNull(transformer.transformHevcSample(sample, sample.size, 4, profile8))
        val length = transformer.lastTransformedSampleLength()
        val types = mutableListOf<Int>()
        var pos = 0
        while (pos < length) {
            types += (out[pos + 4].toInt() ushr 1) and 0x3F
            pos += 4 + out[pos + 3]
        }
        return types
    }

    private fun nal(type: Int) = ByteArray(20) { 0x55 }.also {
        it[0] = (type shl 1).toByte()
        it[1] = 0x01
    }

    private companion object {
        const val SLICE = 1
        const val IDR = 19
        const val CRA = 21
        const val SEI = 39
        const val RPU = 62
    }
}
