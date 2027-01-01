package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.parse.EpgSnapshot
import kotlin.math.roundToLong

/**
 * M3U `tvg-shift` (Spec 94 T2), as Kodi's IPTV Simple reads it: on `#EXTINF` the channel's guide
 * shift in hours (fractional and negative allowed), on `#EXTM3U` the default for channels without
 * one; programme times move by +shift. Playlist values are untrusted: only a plain decimal within
 * [MAX_HOURS] counts, anything else reads as no shift.
 */
object GuideShift {
    const val ATTR = "tvg-shift"
    private const val MAX_HOURS = 24
    // Kodi reads the value with atof: `.5` and `2.` count too.
    private val DECIMAL = Regex("""[+-]?(\d{1,2}(\.\d{0,6})?|\.\d{1,6})""")

    /** [raw] hours as milliseconds (whole seconds); null when blank, malformed or out of range. */
    fun parseMs(raw: String?): Long? {
        val s = raw?.trim()?.takeIf { DECIMAL.matches(it) } ?: return null
        val hours = s.toDouble()
        if (hours < -MAX_HOURS || hours > MAX_HOURS) return null
        return (hours * 3600).roundToLong() * 1000
    }

    /** [ch]'s shift: its own `tvg-shift` (an explicit 0 included), else [headerShiftMs], its playlist's. */
    fun of(ch: Channel, headerShiftMs: Long): Long = parseMs(ch.attrs?.get(ATTR)) ?: headerShiftMs

    /** How much later a "+1" channel airs its main channel's guide (Spec 161 L3). */
    const val PLUS_ONE_MS = 3_600_000L

    /**
     * The shift [ch]'s guide channel [epgChannelId] in [guide] is read with: [Channel.guideShiftMs], plus
     * [PLUS_ONE_MS] when [ch] takes the "+1" hour ([takesPlusOneHour]) and that guide channel is not "+1" (its main
     * channel's guide, matched or chosen; Spec 161 L3). A guide channel not in [guide] reads as not "+1".
     */
    fun forGuide(ch: Channel, guide: EpgSnapshot, epgChannelId: String): Long {
        if (!takesPlusOneHour(ch)) return ch.guideShiftMs
        val epg = guide.channels[epgChannelId]
        val ownGuide = epg != null && ChannelIdentity.isPlusOneGuide(epg.displayNames, epg.id)
        return if (ownGuide) ch.guideShiftMs else ch.guideShiftMs + PLUS_ONE_MS
    }

    /**
     * The most [ch]'s guide can be shifted by, for a guide parse's look-back (Spec 92 W2): [of], plus [PLUS_ONE_MS]
     * when [ch] takes the "+1" hour ([takesPlusOneHour]): it may read its main channel's guide.
     */
    fun lookBackOf(ch: Channel, headerShiftMs: Long): Long =
        of(ch, headerShiftMs) + if (takesPlusOneHour(ch)) PLUS_ONE_MS else 0L

    /**
     * A "+1" channel ([ChannelIdentity.isPlusOne]) without a non-zero `tvg-shift` of its own: a playlist that shifts
     * the channel itself (`tvg-shift="1"` on "Dave +1") already gave it the hour. A header shift (playlist-wide, a
     * time zone) and an explicit 0 (boilerplate in some playlists) do not count.
     */
    private fun takesPlusOneHour(ch: Channel): Boolean =
        ChannelIdentity.isPlusOne(ch) && (parseMs(ch.attrs?.get(ATTR)) ?: 0L) == 0L

    /** The header shift of each source whose `#EXTM3U` attributes carry a non-zero one ([attrs] by source id). */
    fun headerShifts(attrs: Map<String, Map<String, String>?>): Map<String, Long> =
        attrs.mapNotNull { (id, a) -> parseMs(a?.get(ATTR))?.takeIf { it != 0L }?.let { id to it } }.toMap()
}
