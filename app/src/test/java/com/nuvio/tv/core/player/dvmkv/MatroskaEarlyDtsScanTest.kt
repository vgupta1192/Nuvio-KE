package com.nuvio.tv.core.player.dvmkv

import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Spec 215 L1-01: the DTS format published at endTracks (what track selection reads) already says
 * DTS-HD when the first block does, for every lacing, and what the scan cannot read is left to the
 * first sample.
 */
class MatroskaEarlyDtsScanTest {

    @Test
    fun `an unlaced DTS-HD block is recognised before the tracks are published`() {
        assertEquals(MimeTypes.AUDIO_DTS_HD, formatAtEndTracks(block(NO_LACING, byteArrayOf(), HD_FRAME)))
    }

    @Test
    fun `EBML lacing skips every frame size`() {
        // Four frames: three sizes, the first absolute (2 bytes), the others signed differences of 0.
        val sizes = byteArrayOf(3) + varint2(HD_FRAME.size) + byteArrayOf(0xBF.toByte(), 0xBF.toByte())
        assertEquals(
            MimeTypes.AUDIO_DTS_HD,
            formatAtEndTracks(block(EBML_LACING, sizes, HD_FRAME + HD_FRAME + HD_FRAME + HD_FRAME))
        )
    }

    @Test
    fun `fixed-size lacing has only a frame count`() {
        assertEquals(
            MimeTypes.AUDIO_DTS_HD,
            formatAtEndTracks(block(FIXED_LACING, byteArrayOf(1), HD_FRAME + HD_FRAME))
        )
    }

    @Test
    fun `Xiph lacing skips the 255 runs`() {
        val size = HD_FRAME.size
        val sizes = byteArrayOf(1) + ByteArray(size / 255) { 0xFF.toByte() } + (size % 255).toByte()
        assertEquals(MimeTypes.AUDIO_DTS_HD, formatAtEndTracks(block(XIPH_LACING, sizes, HD_FRAME + HD_FRAME)))
    }

    @Test
    fun `a DTS core track stays DTS`() {
        assertEquals(MimeTypes.AUDIO_DTS, formatAtEndTracks(block(NO_LACING, byteArrayOf(), CORE_FRAME)))
        assertEquals(
            MimeTypes.AUDIO_DTS,
            formatAtEndTracks(block(FIXED_LACING, byteArrayOf(1), CORE_FRAME + CORE_FRAME))
        )
    }

    @Test
    fun `a block behind another track's data is found`() {
        val other = element(0xA3, byteArrayOf(0x82.toByte(), 0, 0, 0x80.toByte()) + ByteArray(200_000) { 0x11 })
        assertEquals(
            MimeTypes.AUDIO_DTS_HD,
            formatAtEndTracks(other + block(NO_LACING, byteArrayOf(), HD_FRAME))
        )
    }

    @Test
    fun `header-stripped frames wait for the first sample, not a wrong answer`() {
        val stripped = byteArrayOf(0x7F, 0xFE.toByte())
        val encodings = element(
            0x6D80,
            element(0x6240, element(0x5034, uint(0x4254, 3) + element(0x4255, stripped)))
        )
        val output = extract(block(NO_LACING, byteArrayOf(), HD_FRAME.copyOfRange(2, HD_FRAME.size)), encodings)
        assertEquals(MimeTypes.AUDIO_DTS, output.formatAtEndTracks?.sampleMimeType)
        assertEquals(1, output.samples)
    }

    @Test
    fun `a block cut by the scan budget waits for the first sample`() {
        // The budget ends inside the frame, after its core and before its extension substream.
        val dts = block(NO_LACING, byteArrayOf(), HD_FRAME)
        val filler = SCAN_BUDGET - BYTES_BEFORE_FRAME - CORE_SIZE - 50
        val output = extract(element(0xEC, ByteArray(filler)) + dts)
        assertEquals(MimeTypes.AUDIO_DTS, output.formatAtEndTracks?.sampleMimeType)
        assertEquals(MimeTypes.AUDIO_DTS_HD, output.format?.sampleMimeType)
    }

    @Test
    fun `groups nested without end do not overflow the stack`() {
        val nested = ByteArray(400_000) { if (it % 2 == 0) 0xA0.toByte() else 0xFF.toByte() }
        val output = Output()
        runCatching { extract(nested, output = output) }
            .exceptionOrNull()
            ?.let { if (it is StackOverflowError) throw it }
        assertEquals(MimeTypes.AUDIO_DTS, output.formatAtEndTracks?.sampleMimeType)
    }

    // --- Extraction ------------------------------------------------------------------------------

    private fun formatAtEndTracks(blocks: ByteArray): String? = extract(blocks).formatAtEndTracks?.sampleMimeType

    private fun extract(
        blocks: ByteArray,
        trackExtras: ByteArray = byteArrayOf(),
        output: Output = Output()
    ): Output {
        val header = element(0x1A45DFA3, uint(0x42F7, 1) + element(0x4282, "matroska".toByteArray()))
        val info = element(0x1549A966, uint(0x2AD7B1, 1_000_000))
        val tracks = element(
            0x1654AE6B,
            element(
                0xAE,
                uint(0xD7, 1) + uint(0x73C5, 1) + uint(0x83, 2) + element(0x86, "A_DTS".toByteArray()) + trackExtras
            )
        )
        val cluster = element(0x1F43B675, uint(0xE7, 0) + blocks)
        val bytes = header + element(0x18538067, info + tracks + cluster)

        val extractor = MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, 0)
        extractor.init(output)
        var position = 0
        val reader = DataReader { target, offset, length ->
            if (position >= bytes.size) {
                -1
            } else {
                // Short reads, as a network source gives them.
                val n = minOf(length, bytes.size - position, 1_000)
                bytes.copyInto(target, offset, position, position + n)
                position += n
                n
            }
        }
        val input = DefaultExtractorInput(reader, 0, bytes.size.toLong())
        val seek = PositionHolder()
        repeat(MAX_READS) {
            if (extractor.read(input, seek) != Extractor.RESULT_CONTINUE) return output
        }
        error("no end of input after $MAX_READS reads")
    }

    private class Output : ExtractorOutput {
        var formatAtEndTracks: Format? = null
        var samples = 0
        var format: Format? = null
            private set
        private val scratch = ByteArray(4096)

        override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
            override fun format(format: Format) {
                this@Output.format = format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
                input.read(scratch, 0, minOf(length, scratch.size))

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)

            override fun sampleMetadata(
                timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?
            ) {
                samples++
            }
        }

        override fun endTracks() {
            formatAtEndTracks = format
        }

        override fun seekMap(seekMap: SeekMap) = Unit
    }

    // --- Bytes -----------------------------------------------------------------------------------

    private fun block(lacing: Int, sizes: ByteArray, frames: ByteArray): ByteArray =
        element(0xA3, byteArrayOf(0x81.toByte(), 0, 0, (0x80 or (lacing shl 1)).toByte()) + sizes + frames)

    private fun uint(id: Int, value: Int): ByteArray =
        element(id, ByteArray(4) { i -> (value ushr (8 * (3 - i))).toByte() })

    private fun varint2(value: Int) = byteArrayOf((0x40 or (value ushr 8)).toByte(), value.toByte())

    private fun element(id: Int, content: ByteArray): ByteArray {
        val idLength = (32 - Integer.numberOfLeadingZeros(id) + 7) / 8
        val idBytes = ByteArray(idLength) { i -> (id ushr (8 * (idLength - 1 - i))).toByte() }
        val size = ByteArray(8) { i -> (content.size.toLong() ushr (8 * (7 - i))).toByte() }
        size[0] = 0x01
        return idBytes + size + content
    }

    private companion object {
        const val NO_LACING = 0
        const val XIPH_LACING = 1
        const val FIXED_LACING = 2
        const val EBML_LACING = 3
        const val MAX_READS = 10_000
        const val CORE_SIZE = 512
        const val SCAN_BUDGET = 4 * 1024 * 1024
        /** Headers from the cluster to the frame: cluster 12, timecode 13, filler 9, block 9 + 4. */
        const val BYTES_BEFORE_FRAME = 47

        /** A DTS core frame: its sync word and the 14-bit frame size (minus 1) from bit 46. */
        val CORE_FRAME = ByteArray(CORE_SIZE).also {
            it[0] = 0x7F
            it[1] = 0xFE.toByte()
            it[2] = 0x80.toByte()
            it[3] = 0x01
            val size = CORE_SIZE - 1
            it[5] = ((size ushr 12) and 0x03).toByte()
            it[6] = ((size ushr 4) and 0xFF).toByte()
            it[7] = ((size and 0x0F) shl 4).toByte()
        }

        /** The core followed by an extension substream, as DTS-HD MA frames are. */
        val HD_FRAME = CORE_FRAME + byteArrayOf(0x64, 0x58, 0x20, 0x25) + ByteArray(300)
    }
}
