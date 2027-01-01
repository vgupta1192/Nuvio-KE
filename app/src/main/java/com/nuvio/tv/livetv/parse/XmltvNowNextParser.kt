package com.nuvio.tv.livetv.parse

import kotlinx.serialization.Serializable
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

@Serializable
data class EpgChannel(val id: String, val displayNames: List<String>, val icon: String?)

/**
 * One retained programme. `desc` is not kept (Spec 38 S1): nothing shows it, and on i.mjh.nz's
 * Pluto guide it dominated the cached snapshot (see Spec 38 S1 for the measured sizes). Caches
 * written before still decode (`localStoreJson` ignores unknown keys).
 */
@Serializable
data class EpgProgramme(
    val startMs: Long,
    val stopMs: Long,
    val title: String,
    /** The first `<category>`: the full-screen OSD eyebrow shows it. */
    val category: String? = null,
    /** XMLTV `<live/>`: broadcast live (D16 LIVE badge on the row). */
    val live: Boolean = false
)

/**
 * What one XMLTV file leaves after a parse: every channel, and per channel the programmes
 * overlapping [windowStartMs, windowEndMs) plus the first one starting at or after the window end,
 * sorted by start (Spec 34 D14 look-ahead retention: the last in-window programme still has a next;
 * not kept when the per-channel cap dropped part of the window).
 * [complete] is false when the file was cut short (malformed XML, size cap): what was read is kept.
 * [dayStartMs] is the local midnight the window is "today" from; [windowStartMs] is earlier when the parse kept
 * look-back hours for a positive `tvg-shift` (Spec 92 W2). Equal for older caches and a parse without look-back.
 */
@Serializable
data class EpgSnapshot(
    val channels: Map<String, EpgChannel>,
    val programmes: Map<String, List<EpgProgramme>>,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val complete: Boolean,
    val dayStartMs: Long = windowStartMs
) {
    /**
     * Whether [channelId] has a programme today or tomorrow in guide time (one not ended by [dayStartMs]): the
     * matcher's live test. Look-back programmes alone (yesterday evening) do not count.
     */
    fun isLive(channelId: String): Boolean = programmes[channelId].orEmpty().any { it.stopMs > dayStartMs }

    /**
     * Current and next programme of [channelId] at [nowMs], re-derived from the retained window, with
     * times moved by [shiftMs] (the channel's `tvg-shift`, Spec 94 T2).
     */
    fun nowNext(channelId: String, nowMs: Long, shiftMs: Long = 0L): Pair<EpgProgramme?, EpgProgramme?> {
        val list = programmes[channelId].orEmpty()
        val at = nowMs - shiftMs
        val now = list.lastOrNull { it.startMs <= at && at < it.stopMs }
        val next = list.firstOrNull { it.startMs >= (now?.stopMs ?: at) && it !== now }
        return now?.shifted(shiftMs) to next?.shifted(shiftMs)
    }

    /** [channelId]'s retained programmes with times moved by [shiftMs]; null when it has none. */
    fun programmesOf(channelId: String, shiftMs: Long = 0L): List<EpgProgramme>? {
        val list = programmes[channelId] ?: return null
        return if (shiftMs == 0L) list else list.map { it.shifted(shiftMs) }
    }
}

/** free-epg.de's "No Data" filler title: a gap in the guide, never a programme (Specs 67, 220 L13-04). */
fun isNoDataTitle(title: String): Boolean = title.trim().equals("No Data", ignoreCase = true)

private fun EpgProgramme.shifted(ms: Long): EpgProgramme =
    if (ms == 0L) this else copy(startMs = startMs + ms, stopMs = stopMs + ms)

/**
 * Streaming XMLTV parser (Spec 34 D10/D14). Input is untrusted: gzip is detected by magic bytes
 * (not URL or headers); [GuardedInputStream] caps the (inflated) size and any text run and rejects
 * entity declarations before the platform parser sees them, so no parser's DOCTYPE handling is
 * relied on; only programmes inside the look-ahead window are kept, so memory follows the window,
 * not the file. Subset read: `channel{id, display-name, icon}`,
 * `programme{start, stop, channel, title, category, live}`. Programmes without `stop` are dropped
 * (both D5 sources carry it), and so is "No Data" filler ([isNoDataTitle]). A bare `&` is read as text
 * ([BareAmpersandInputStream]); any other malformed XML ends the parse, incomplete.
 *
 * [newParser] is `android.util.Xml::newPullParser` in the app; JVM tests pass kxml2's parser.
 * [maxProgrammesPerChannel] bounds each channel's in-window list: the default fits the now/next
 * look-ahead; a day window (Spec 67 guide grid) passes a larger one.
 */
class XmltvNowNextParser(
    private val newParser: () -> XmlPullParser,
    private val maxInputBytes: Long = MAX_INPUT_BYTES,
    private val maxProgrammesPerChannel: Int = MAX_PROGRAMMES_PER_CHANNEL
) {
    init {
        require(maxProgrammesPerChannel > 0) { "maxProgrammesPerChannel must be positive" }
    }

    private class Slot {
        val inWindow = ArrayList<EpgProgramme>()
        var afterWindow: EpgProgramme? = null
        /** The cap dropped an in-window programme: the window's tail is missing. */
        var capped = false
    }

    /**
     * Parses [input] keeping the window [windowStartMs, windowStartMs + lookAheadMs) (the app passes a day window),
     * at most [maxPerChannel] in-window programmes per channel (a longer window passes a larger cap).
     */
    fun parse(
        input: InputStream,
        windowStartMs: Long,
        lookAheadMs: Long = DEFAULT_LOOK_AHEAD_MS,
        maxPerChannel: Int = maxProgrammesPerChannel,
        keepChannel: (String) -> Boolean = { true }
    ): EpgSnapshot {
        require(maxPerChannel > 0) { "maxPerChannel must be positive" }
        val windowEnd = windowStartMs + lookAheadMs
        val channels = LinkedHashMap<String, EpgChannel>()
        val slots = HashMap<String, Slot>()
        // Spec 143: equal titles and categories share one String (series repeat all day), so `LiveCompact.guide`
        // keeps every programme and programme list of a fresh parse (it still rebuilds the two maps).
        val texts = HashMap<String, String>()
        // kxml reaches END_DOCUMENT on a truncated file without an error: complete only once </tv> closes.
        var rootClosed = false
        var failed = false
        try {
            val parser = newParser()
            runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
            parser.setInput(BareAmpersandInputStream(openGuarded(input, maxInputBytes)), null)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && parser.depth == 1) rootClosed = true
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "channel" -> readChannel(parser)?.let { ch ->
                            if (channels.size < MAX_CHANNELS || ch.id in channels) channels[ch.id] = ch
                        }
                        "programme" -> readProgramme(parser, windowStartMs, windowEnd, maxPerChannel, keepChannel, slots, texts)
                    }
                }
                event = parser.next()
            }
        } catch (e: XmlPullParserException) {
            failed = true
        } catch (e: IOException) {
            failed = true
        } catch (e: RuntimeException) {
            // Trust boundary: whatever a platform parser throws on hostile input keeps the partial snapshot.
            failed = true
        }
        val programmes = slots
            // A capped channel's first-after-window programme would read as the next of its last kept
            // one and hide where its data ends (day schedule), so it goes.
            .mapValues { (_, slot) ->
                slot.inWindow.sortedBy { it.startMs } + listOfNotNull(slot.afterWindow.takeUnless { slot.capped })
            }
            .filterValues { it.isNotEmpty() }
        return EpgSnapshot(channels, programmes, windowStartMs, windowEnd, complete = rootClosed && !failed)
    }

    private fun readChannel(parser: XmlPullParser): EpgChannel? {
        val id = parser.getAttributeValue(null, "id")?.trim().orEmpty()
        val names = ArrayList<String>()
        var icon: String? = null
        val depth = parser.depth
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.depth == depth) break
            if (event != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "display-name" -> readText(parser).takeIf { it.isNotEmpty() }?.let { names += it }
                "icon" -> if (icon == null) icon = parser.getAttributeValue(null, "src")?.trim()?.ifEmpty { null }
            }
        }
        return if (id.isEmpty()) null else EpgChannel(id, names, icon)
    }

    /** Files a wanted programme under its channel's slot; anything else is skipped unread. */
    private fun readProgramme(
        parser: XmlPullParser,
        windowStart: Long,
        windowEnd: Long,
        maxPerChannel: Int,
        keepChannel: (String) -> Boolean,
        slots: MutableMap<String, Slot>,
        texts: MutableMap<String, String>
    ) {
        // Cheap checks before time parsing; distinct channel keys are capped like channels.
        val channel = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
        val slot = when {
            channel.isEmpty() || !keepChannel(channel) -> null
            else -> slots[channel] ?: if (slots.size < MAX_CHANNELS) Slot().also { slots[channel] = it } else null
        }
        val start = slot?.let { parseXmltvTime(parser.getAttributeValue(null, "start")) }
        // A later after-window programme is never kept whatever its stop (Spec 179 P205): skip before parsing it.
        val unwantedLater = slot != null && start != null && start >= windowEnd && (slot.afterWindow?.startMs ?: Long.MAX_VALUE) <= start
        val stop = start?.takeUnless { unwantedLater }?.let { parseXmltvTime(parser.getAttributeValue(null, "stop")) }
        if (slot == null || start == null || stop == null || stop <= start || stop <= windowStart) {
            skipElement(parser)
            return
        }
        // Where it goes: in-window list (earliest-starting MAX kept, files are not always sorted)
        // or the single first-after-window slot. -1 = append; null = not wanted.
        val list = slot.inWindow
        val replaceAt: Int? = when {
            start >= windowEnd -> -1 // earlier than the slot's after-window one: [unwantedLater] skipped the rest
            list.size < maxPerChannel -> -1
            else -> list.indices.maxBy { list[it].startMs }.takeIf { list[it].startMs > start }
        }
        if (replaceAt == null) {
            // Dropping filler is no loss; once capped, the title is not worth reading.
            if (slot.capped) skipElement(parser) else slot.capped = !isNoDataTitle(readTitle(parser))
            return
        }
        var title: String? = null
        var category: String? = null
        var live = false
        val depth = parser.depth
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.depth == depth) break
            if (event != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "title" -> if (title == null) title = readText(parser) else skipElement(parser)
                "category" -> if (category == null) category = readText(parser) else skipElement(parser)
                "live" -> live = true
                else -> skipElement(parser)
            }
        }
        if (title != null && isNoDataTitle(title)) return
        val p = EpgProgramme(
            start, stop, title.orEmpty().let { t -> texts.getOrPut(t) { t } },
            category?.ifEmpty { null }?.let { c -> texts.getOrPut(c) { c } }, live
        )
        when {
            start >= windowEnd -> slot.afterWindow = p
            replaceAt == -1 -> list += p
            else -> {
                list[replaceAt] = p
                slot.capped = true
            }
        }
    }

    /** Consumes the current programme; its first title, or empty. */
    private fun readTitle(parser: XmlPullParser): String {
        var title: String? = null
        val depth = parser.depth
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.depth == depth) break
            if (event != XmlPullParser.START_TAG) continue
            if (title == null && parser.name == "title") title = readText(parser) else skipElement(parser)
        }
        return title.orEmpty()
    }

    /**
     * Text of the current element up to its end tag with child elements skipped (mixed content
     * must not abort the file the way `nextText()` would), trimmed and cut to [MAX_TEXT_CHARS].
     */
    private fun readText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        val depth = parser.depth
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            if (event == XmlPullParser.END_TAG && parser.depth == depth) break
            if (event == XmlPullParser.TEXT && sb.length < MAX_TEXT_CHARS * 2) sb.append(parser.text)
        }
        return sb.trim().take(MAX_TEXT_CHARS).toString()
    }

    private fun skipElement(parser: XmlPullParser) {
        val depth = parser.depth
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) return
            if (event == XmlPullParser.END_TAG && parser.depth == depth) return
        }
    }

    companion object {
        const val DEFAULT_LOOK_AHEAD_MS = 6L * 60 * 60 * 1000
        /** D10 cap on the bytes handed to the XML parser (inflated for gzip; plain XML too). */
        const val MAX_INPUT_BYTES = 500L * 1024 * 1024
        /** Longest run of bytes without a `<` (one text node or attribute); real files stay far below. */
        const val MAX_TEXT_RUN_BYTES = 1024 * 1024
        const val MAX_CHANNELS = 50_000
        const val MAX_PROGRAMMES_PER_CHANNEL = 48
        private const val MAX_TEXT_CHARS = 500

        /**
         * Inflates [input] when it starts with the gzip magic (1f 8b), then wraps either form in a
         * [GuardedInputStream] capped at [maxBytes].
         */
        fun openGuarded(input: InputStream, maxBytes: Long = MAX_INPUT_BYTES): InputStream {
            val buffered = if (input.markSupported()) input else BufferedInputStream(input)
            buffered.mark(2)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val gzip = b0 == 0x1f && b1 == 0x8b
            val plain = if (gzip) GZIPInputStream(buffered, 64 * 1024) else buffered
            return GuardedInputStream(plain, maxBytes, MAX_TEXT_RUN_BYTES)
        }

        /**
         * XMLTV time: `yyyyMMddHHmmss` (seconds, then minutes, may be missing; digits past 14 ignored) and an
         * optional `+HHMM` / `-HHMM` / `+HH:MM` offset (UTC without a readable one; at most ±18 h). Null when
         * unreadable or out of range.
         *
         * Hand-rolled (Spec 179 P205): it runs twice per programme of multi-day files, where Regex + substrings +
         * java.time dominated parse time. `XmltvTimeTest` pins it to the previous java.time form.
         */
        fun parseXmltvTime(raw: String?): Long? {
            if (raw == null) return null
            var i = 0
            var end = raw.length
            while (i < end && raw[i].isWhitespace()) i++
            while (end > i && raw[end - 1].isWhitespace()) end--
            var digitsEnd = i
            while (digitsEnd < end && raw[digitsEnd].isDigit()) digitsEnd++
            val n = digitsEnd - i
            if (n < 10) return null
            // isDigit admits any Unicode decimal digit; Character.digit reads each the way String.toInt did.
            fun field(at: Int, len: Int): Int {
                var v = 0
                for (k in i + at until i + at + len) v = v * 10 + Character.digit(raw[k], 10)
                return v
            }
            val year = field(0, 4)
            val month = field(4, 2)
            val day = field(6, 2)
            val hour = field(8, 2)
            val minute = if (n >= 12) field(10, 2) else 0
            val second = if (n >= 14) field(12, 2) else 0
            if (month !in 1..12 || day < 1 || day > daysInMonth(year, month) ||
                hour > 23 || minute > 59 || second > 59
            ) return null
            val offsetMinutes = readOffsetMinutes(raw, digitsEnd, end)
            if (offsetMinutes !in -MAX_OFFSET_MINUTES..MAX_OFFSET_MINUTES) return null
            val seconds = epochDay(year, month, day) * 86_400L + hour * 3_600L + minute * 60L + second -
                offsetMinutes * 60L
            return seconds * 1000
        }

        /** java.time's ZoneOffset limit. */
        private const val MAX_OFFSET_MINUTES = 18 * 60

        /**
         * `[+-]HH:?MM` after optional whitespace from [from], minutes unchecked; 0 when absent or unreadable (the
         * former `^([+-])(\d{2}):?(\d{2})` on the trimmed rest). Any Unicode decimal digit counts, as `\d` does in
         * Android's ICU regex (the desktop JVM's `\d` is ASCII only).
         */
        private fun readOffsetMinutes(s: String, from: Int, end: Int): Int {
            var j = from
            while (j < end && s[j].isWhitespace()) j++
            if (j >= end || (s[j] != '+' && s[j] != '-')) return 0
            val sign = if (s[j] == '-') -1 else 1
            fun two(at: Int): Int =
                if (at + 1 < end && s[at].isDigit() && s[at + 1].isDigit()) {
                    Character.digit(s[at], 10) * 10 + Character.digit(s[at + 1], 10)
                } else -1
            val hh = two(j + 1)
            if (hh < 0) return 0
            val mmAt = if (j + 3 < end && s[j + 3] == ':') j + 4 else j + 3
            val mm = two(mmAt)
            if (mm < 0) return 0
            return sign * (hh * 60 + mm)
        }

        private fun isLeap(y: Int) = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0

        private fun daysInMonth(y: Int, m: Int): Int = when (m) {
            2 -> if (isLeap(y)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        /** Days since 1970-01-01 of a proleptic Gregorian date (H. Hinnant's days_from_civil). */
        private fun epochDay(year: Int, month: Int, day: Int): Long {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = Math.floorDiv(y, 400L)
            val yoe = y - era * 400
            val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146_097 + doe - 719_468
        }
    }
}

/**
 * Throws [IOException] once more than [max] bytes were read (gzip bomb, endless body), when
 * [maxRun] bytes pass without a `<` (the pull parser materialises a text node whole before any
 * truncation), or at an `<!ENTITY` declaration (XMLTV never needs one; this blocks entity
 * expansion whatever the platform parser does with an internal DTD subset).
 */
internal class GuardedInputStream(
    input: InputStream,
    private val max: Long,
    private val maxRun: Int
) : FilterInputStream(input) {
    private var count = 0L
    private var run = 0
    private var entityMatched = 0

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) {
            if (++count > max) throw IOException("EPG larger than $max bytes")
            inspect(b.toByte())
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) {
            count += n
            if (count > max) throw IOException("EPG larger than $max bytes")
            for (i in off until off + n) inspect(b[i])
        }
        return n
    }

    private fun inspect(b: Byte) {
        if (b == LT) {
            run = 0
            entityMatched = 1
            return
        }
        if (++run > maxRun) throw IOException("EPG text run over $maxRun bytes")
        entityMatched = if (entityMatched in 1 until ENTITY.size && b == ENTITY[entityMatched]) entityMatched + 1 else 0
        if (entityMatched == ENTITY.size) throw IOException("EPG declares an entity")
    }

    private companion object {
        const val LT = '<'.code.toByte()
        val ENTITY = "<!ENTITY".toByteArray(Charsets.US_ASCII)
    }
}
