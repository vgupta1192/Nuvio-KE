package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import com.nuvio.tv.R
import com.nuvio.tv.core.player.AudioOutputMode
import com.nuvio.tv.core.player.FrameRateSource
import com.nuvio.tv.core.util.RealUiStrings
import com.nuvio.tv.data.local.FrameRateMatchingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Rule
import com.nuvio.tv.DefaultLocaleRule

/** Stats panel rows added in Spec 26/26k + 26k2 (P12 colour, P14 decoder, P15 codec, P16 frame rate, P2P, sections). */
class StatsPanelRowsTest {

    @get:Rule
    val locale = DefaultLocaleRule()

    @Test
    fun `codec strings read as profile and level`() {
        assertEquals("HEVC Main 10 L5.1", videoCodecProfileLabel("hvc1.2.4.L153.B0", RealUiStrings))
        assertEquals("HEVC Main L4", videoCodecProfileLabel("hev1.1.6.L120.90", RealUiStrings))
        assertEquals("H.264 High L4.1", videoCodecProfileLabel("avc1.640029", RealUiStrings))
        assertEquals("dvhe.07.06", videoCodecProfileLabel("dvhe.07.06, hvc1.2.4.L153", RealUiStrings))
        assertEquals("hvc1.x", videoCodecProfileLabel("hvc1.x", RealUiStrings))
        assertNull(videoCodecProfileLabel(" ", RealUiStrings))
        assertNull(videoCodecProfileLabel(null, RealUiStrings))
    }

    @Test
    fun `frame rate row names what AFR did`() {
        fun row(mode: FrameRateMatchingMode = FrameRateMatchingMode.START, probe: Boolean = false,
                fps: Float = 23.976f, source: FrameRateSource? = FrameRateSource.TRACK, applied: Float? = 23.976f) =
            afrStatsRow(mode, probe, fps, source, applied, RealUiStrings).let { it.value to it.dot }
        assertEquals("AFR off" to StatsDot.NONE, row(mode = FrameRateMatchingMode.OFF))
        assertEquals("detecting…" to StatsDot.NONE, row(probe = true))
        assertEquals("not detected" to StatsDot.NONE, row(fps = 0f))
        assertEquals("matched · 23.976 fps · from container" to StatsDot.GOOD, row())
        assertEquals("matched · 23.976 fps · from probe" to StatsDot.GOOD, row(source = FrameRateSource.PROBE, applied = 47.952f))
        assertEquals("60 Hz · 23.976 fps · from container" to StatsDot.WARN, row(applied = 60f))
        assertEquals("no switch · 23.976 fps · from container" to StatsDot.NONE, row(applied = null))
    }

    @Test
    fun `torrent row waits for a size and names the file only in a pack`() {
        val size: (Long) -> String = { "${it / 1_000_000_000} GB" }
        assertNull(torrentStatsValue(0L, 1, 3, 0.5f, size, RealUiStrings))
        assertEquals("57 GB · file 1 of 3 · 12%", torrentStatsValue(57_900_000_000L, 1, 3, 0.125f, size, RealUiStrings))
        assertEquals("57 GB · 12%", torrentStatsValue(57_900_000_000L, 1, 1, 0.125f, size, RealUiStrings))
        assertEquals("57 GB · 12%", torrentStatsValue(57_900_000_000L, 0, 3, 0.125f, size, RealUiStrings))
    }

    @Test
    fun `row group overrides the label's section and sections keep column order`() {
        val sections = buildStatsSections(
            listOf(
                StatsRow(StatsLabel.SPEED, "meas 300 Mbit/s"),
                StatsRow(StatsLabel.SPEED, "↓ 8 MB/s", group = StatsGroup.P2P),
                StatsRow(StatsLabel.OUTPUT, "3840×2160 · 23.98 Hz"),
                StatsRow(StatsLabel.ENGINE, "ExoPlayer"),
                StatsRow(StatsLabel.APP_CPU, "x")
            )
        )
        assertEquals(
            listOf(StatsGroup.VIDEO, StatsGroup.DISPLAY, StatsGroup.NETWORK, StatsGroup.P2P, StatsGroup.SYSTEM),
            sections.map { it.group }
        )
        assertEquals("↓ 8 MB/s", sections.single { it.group == StatsGroup.P2P }.rows.single().value)
        assertEquals(listOf(0, 0, 1, 1, 1), sections.map { it.group.column })
    }

    @Test
    fun `labels and sections keep their English text and sections (Spec 192 T1a_1)`() {
        val golden = mapOf(
            StatsLabel.ADDON to ("Add-on" to StatsGroup.SOURCE), StatsLabel.PROVIDER to ("Provider" to StatsGroup.SOURCE),
            StatsLabel.SERVER to ("Server" to StatsGroup.SOURCE), StatsLabel.FILE to ("File" to StatsGroup.SOURCE),
            StatsLabel.SIZE to ("Size" to StatsGroup.SOURCE), StatsLabel.ENGINE to ("Engine" to StatsGroup.VIDEO),
            StatsLabel.VIDEO to ("Video" to StatsGroup.VIDEO), StatsLabel.CODEC to ("Codec" to StatsGroup.VIDEO),
            StatsLabel.HDR to ("HDR" to StatsGroup.VIDEO), StatsLabel.COLOUR to ("Colour" to StatsGroup.VIDEO),
            StatsLabel.MASTERING to ("Mastering" to StatsGroup.VIDEO),
            StatsLabel.VIDEO_BITRATE to ("V bitrate" to StatsGroup.VIDEO), StatsLabel.DV to ("DV" to StatsGroup.VIDEO),
            StatsLabel.DV_HDR to ("DV HDR" to StatsGroup.VIDEO), StatsLabel.DECODER to ("Decoder" to StatsGroup.VIDEO),
            StatsLabel.DROPPED to ("Dropped" to StatsGroup.VIDEO), StatsLabel.FRAME_LEAD to ("Frame lead" to StatsGroup.VIDEO),
            StatsLabel.OUTPUT to ("Output" to StatsGroup.DISPLAY), StatsLabel.FRAME_RATE to ("Frame rate" to StatsGroup.DISPLAY),
            StatsLabel.AUDIO to ("Audio" to StatsGroup.AUDIO), StatsLabel.AUDIO_BITRATE to ("A bitrate" to StatsGroup.AUDIO),
            StatsLabel.UNDERRUNS to ("Underruns" to StatsGroup.AUDIO), StatsLabel.ROUTE to ("Route" to StatsGroup.AUDIO),
            StatsLabel.AUDIO_JITTER to ("A jitter" to StatsGroup.AUDIO), StatsLabel.BUFFER to ("Buffer" to StatsGroup.NETWORK),
            StatsLabel.SPEED to ("Speed" to StatsGroup.NETWORK), StatsLabel.PING to ("Ping" to StatsGroup.NETWORK),
            StatsLabel.REQUEST to ("Request" to StatsGroup.NETWORK), StatsLabel.RATE_LIMIT to ("Rate limit" to StatsGroup.NETWORK),
            StatsLabel.HEDGE to ("Hedge" to StatsGroup.NETWORK), StatsLabel.LOAD_ERRORS to ("Load errors" to StatsGroup.NETWORK),
            StatsLabel.LOADED to ("Loaded" to StatsGroup.NETWORK), StatsLabel.REBUFFERS to ("Rebuffers" to StatsGroup.NETWORK),
            StatsLabel.POSITION_FREEZE to ("Pos. freeze" to StatsGroup.NETWORK), StatsLabel.PEERS to ("Peers" to StatsGroup.P2P),
            StatsLabel.TORRENT to ("Torrent" to StatsGroup.P2P), StatsLabel.SERVERS to ("Servers" to StatsGroup.USENET),
            StatsLabel.ARTICLES to ("Articles" to StatsGroup.USENET), StatsLabel.FIRST_BYTE to ("First byte" to StatsGroup.USENET),
            StatsLabel.ERRORS to ("Errors" to StatsGroup.USENET), StatsLabel.APP_CPU to ("App CPU" to StatsGroup.SYSTEM),
            StatsLabel.MEMORY to ("Memory" to StatsGroup.SYSTEM), StatsLabel.SOC_TEMP to ("SoC temp" to StatsGroup.SYSTEM),
            StatsLabel.CPU_CLOCK to ("CPU clock" to StatsGroup.SYSTEM)
        )
        assertEquals(StatsLabel.entries.toSet(), golden.keys)
        golden.forEach { (label, expected) ->
            assertEquals(label.name, expected, RealUiStrings.get(label.text) to label.group)
        }
        assertEquals(
            listOf("Source", "Video", "Display", "Audio", "Network", "P2P", "Usenet", "System"),
            StatsGroup.entries.map { RealUiStrings.get(it.header) }
        )
    }

    @Test
    fun `inline value templates format today's English with the production argument types`() {
        val s = RealUiStrings
        assertEquals("This TV · Usenet engine", s.get(R.string.player_stats_server_usenet_engine))
        assertEquals("Unknown", s.get(R.string.player_stats_hdr_unknown))
        assertEquals("avg mux 41.3 Mbit/s", s.get(R.string.player_stats_mux_average, 41_300_000L / 1_000_000.0))
        assertEquals("avg mux 41.3 Mbit/s · meas", s.get(R.string.player_stats_mux_average_measured, 41_300_000L / 1_000_000.0))
        assertEquals("now 38.0 Mbit/s", s.get(R.string.player_stats_mux_now, 38_000_000L / 1_000_000.0))
        assertEquals("avg mux — (no byte data)", s.get(R.string.player_stats_mux_no_data))
        assertEquals("3 · source only (tunnelled)", s.get(R.string.player_stats_dropped_tunnelled, 3))
        assertEquals("1 frames", s.plural(R.plurals.player_stats_dropped_frames, 1, 1))
        assertEquals("12 frames", s.plural(R.plurals.player_stats_dropped_frames, 12, 12))
        assertEquals("tunnelled", s.get(R.string.player_stats_output_note_tunnelled))
        assertEquals("1 mode", s.get(R.string.player_stats_output_note_one_mode))
        assertEquals("12.5 s ahead", s.get(R.string.player_stats_buffer_ahead, 12_500L / 1000.0))
        assertEquals("meas 300.0 Mbit/s", s.get(R.string.player_stats_measured, "300.0 Mbit/s"))
        assertEquals("est 300.0 Mbit/s", s.get(R.string.player_stats_estimated, "300.0 Mbit/s"))
        assertEquals("429 · depth 2/8 · +1 in 4s", s.get(R.string.player_stats_rate_limit_latched, 2, 8, 4L))
        assertEquals("recovered · 3 × 429", s.get(R.string.player_stats_rate_limit_recovered, 3))
        assertEquals("2 restarts", s.plural(R.plurals.player_stats_hedge_restarts, 2, 2))
        assertEquals("1 restarts (cap hit)", s.plural(R.plurals.player_stats_hedge_restarts_cap_hit, 1, 1))
        assertEquals("2 (3.4 s total)", s.get(R.string.player_stats_rebuffers, 2, 3_400L / 1000.0))
        assertEquals("5 (longest 1.2 s)", s.get(R.string.player_stats_position_freeze, 5, 1_200L / 1000.0))
        assertEquals("14 peers", s.plural(R.plurals.player_stats_peers, 14, 14))
        assertEquals("3 seeds", s.plural(R.plurals.player_stats_seeds, 3, 3))
        assertEquals("MAT out (app-packed)", s.get(R.string.player_stats_audio_mode_mat))
        assertEquals("AC-3 transcode", s.get(R.string.player_stats_audio_mode_ac3_transcode))
        assertEquals("passthrough", s.get(R.string.player_stats_audio_mode_passthrough))
        assertEquals("PCM out", s.get(R.string.player_stats_audio_mode_pcm))
        assertEquals("— (VBR)", s.get(R.string.player_stats_audio_bitrate_vbr))
        assertEquals("— (undeclared)", s.get(R.string.player_stats_audio_bitrate_undeclared))
        assertEquals("0 · native 2", s.get(R.string.player_stats_underruns_native, 0, 2))
        assertEquals("HDMI · 1 changes", s.plural(R.plurals.player_stats_route_changes, 1, "HDMI", 1))
        assertEquals("drift avg 4 ms/s · max 31 · 2 ev", s.get(R.string.player_stats_audio_jitter, 4L, 31L, 2))
        assertEquals("heap 120/512 MB · native 88 MB", s.get(R.string.player_stats_memory, 120L, 512L, 88L))
        assertEquals("headroom 0.42 (1.0 = throttle)", s.get(R.string.player_stats_thermal_headroom, 0.42f))
        assertEquals("1.80 GHz · cap 2.01 GHz", s.get(R.string.player_stats_cpu_clock, 1_800_000 / 1_000_000f, 2_010_000 / 1_000_000f))
    }

    @Test
    fun `colour row names space, transfer and range it knows`() {
        assertEquals(
            "BT.2020 · PQ · limited",
            colourLabel(C.COLOR_SPACE_BT2020, C.COLOR_TRANSFER_ST2084, C.COLOR_RANGE_LIMITED)
        )
        assertEquals("HLG", colourLabel(null, C.COLOR_TRANSFER_HLG, -1))
        assertNull(colourLabel(null, -1, null))
    }

    private fun staticInfo(maxNits: Int, cll: Int, fall: Int): ByteArray {
        val buffer = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0.toByte())
        repeat(8) { buffer.putShort(25_000.toShort()) }
        buffer.putShort(maxNits.toShort()).putShort(0).putShort(cll.toShort()).putShort(fall.toShort())
        return buffer.array()
    }

    @Test
    fun `mastering row reads CTA-861 static info and flags the MKV default pair`() {
        assertEquals("1000 nits · CLL 942 · FALL 318", masteringLabel(staticInfo(1000, 942, 318), RealUiStrings))
        assertEquals("4000 nits · CLL/FALL unknown", masteringLabel(staticInfo(4000, 1000, 200), RealUiStrings))
        assertEquals("1000 nits", masteringLabel(staticInfo(1000, 0, 0), RealUiStrings))
        assertEquals("40000 nits · CLL 942 · FALL 318", masteringLabel(staticInfo(40000, 942, 318), RealUiStrings))
        assertNull(masteringLabel(ByteArray(10), RealUiStrings))
        assertNull(masteringLabel(null, RealUiStrings))
    }

    @Test
    fun `decoder row marks software codecs by Media3's name rule`() {
        assertEquals("c2.nvidia.hevc.decoder · HW", decoderLabel("c2.nvidia.hevc.decoder"))
        assertEquals("OMX.amlogic.hevc.decoder.awesome2 · HW", decoderLabel("OMX.amlogic.hevc.decoder.awesome2"))
        assertEquals("c2.android.hevc.decoder · SW", decoderLabel("c2.android.hevc.decoder"))
        assertEquals("ffmpegLib-vc1 · SW", decoderLabel("ffmpegLib-vc1"))
    }

    @Test
    fun `audio decoder row says none under passthrough`() {
        assertEquals("none (passthrough)", audioDecoderValue(AudioOutputMode.BITSTREAM, "c2.android.raw.decoder", RealUiStrings))
        assertEquals("none (passthrough)", audioDecoderValue(AudioOutputMode.MAT, null, RealUiStrings))
        assertEquals("ffmpegLib-truehd", audioDecoderValue(AudioOutputMode.PCM, "ffmpegLib-truehd", RealUiStrings))
        assertNull(audioDecoderValue(null, null, RealUiStrings))
    }
}
