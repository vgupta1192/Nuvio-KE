package com.nuvio.tv.livetv.data

import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.LiveStream
import com.nuvio.tv.livetv.parse.M3uPlaylist
import java.text.Normalizer
import java.util.Locale

/**
 * Channel identity rules (Spec 34 D9): stable keys and the normalisers the EPG match chain uses.
 * The name normaliser is the one the 2026-10-17 derisk match study measured (`match.py`):
 * NFKC, lower case, bracketed parts dropped, `&`/`+` spelled out, quality tokens dropped, then
 * every non-letter/digit removed (spaces too: "Star Jalsha HD" and "STAR JALSHA" both give
 * "starjalsha").
 *
 * No `java.util.regex` here (Spec 115 S8, D7): on Android every `Regex` match allocates an ICU
 * matcher whose native memory only a GC plus the cleaner thread frees, and these functions run for
 * every channel and guide id on every match pass; at 41k channels that churn got the app killed on
 * a 1 GB TV. The hand-written scans keep the old patterns' Android (ICU) behaviour: `.` and `$`
 * honour ICU's line terminators (U+000A-000D, U+0085, U+2028, U+2029, CR LF) and `\d` any
 * decimal digit. ICU's quality-token `\b` is approximated by whole words (see [nameWords]); it
 * differs only when an exotic character touches a token: a combining mark or format character
 * before it, a connector other than `_`, a surviving No number, or an Alphabetic symbol.
 */
object ChannelIdentity {

    /** tvg-id normalised for matching and keys: trimmed, `@feed` dropped, lower case; null when blank. */
    fun normalizeTvgId(raw: String?): String? =
        raw?.trim()?.substringBefore('@')?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { null }

    /**
     * The ids a tvg-id matches guide ids by, most specific first (Spec 55 S3): the stem joined to
     * its feed when it has a country tag and a letters-or-digits feed (`9Gem.au@Sydney` ->
     * `9gemsydney.au`, open-epg / epgshare01 key regional feeds that way), then [normalizeTvgId].
     */
    fun tvgIdKeys(raw: String?): List<String> {
        val plain = normalizeTvgId(raw) ?: return emptyList()
        val feed = raw.orEmpty().substringAfter('@', "").trim()
        val (stem, country) = countryTagged(plain, digit = false) ?: return listOf(plain)
        if (!isFeed(feed)) return listOf(plain)
        return listOf("$stem${feed.lowercase(Locale.ROOT)}.$country", plain)
    }

    /**
     * An id's loose form (Spec 55 S3; guide ids and tvg-id keys alike): the name-normalised stem,
     * a dot, then the country tag with a trailing digit dropped, so epgshare01's `BBC.Two.HD.uk` /
     * `CNN.HD.us2` meet iptv-org's `BBCTwo.uk` / `CNN.us`. Bracketed words stay (only the brackets
     * go), so `HBO.(Pacific).us2` keys as `hbopacific.us`, apart from `HBO.us2`. Null without a
     * country tag or when the stem normalises to nothing. The country stays in the key, so `NTV.bd`
     * never meets `NTV.in`.
     */
    fun looseId(raw: String?): String? {
        val (stem, country) = countryTagged(normalizeTvgId(raw) ?: return null, digit = true) ?: return null
        val name = normalizeName(blankBrackets(stem)).ifEmpty { return null }
        return "$name.$country"
    }

    fun normalizeName(raw: String?): String = nameWords(raw).joinToString("")

    /**
     * [normalizeName]'s words before they are joined ("Al Jazeera English" -> al, jazeera, english):
     * a closed `[..]`, `(..)` or `{..}` span is dropped (its neighbours join), `&`/`+` become the
     * words "and"/"plus", words are runs of letters, numbers, marks and `_`, and a word that is a
     * quality token (`hd`, `4k`, `1080p`...) is dropped.
     */
    fun nameWords(raw: String?): List<String> {
        val s = Normalizer.normalize(raw.orEmpty(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val words = ArrayList<String>()
        val word = StringBuilder()
        fun endWord() {
            if (word.isEmpty()) return
            val w = word.toString()
            if (w !in QUALITY) words += w
            word.setLength(0)
        }
        var i = 0
        while (i < s.length) {
            val close = when (s[i]) { '[' -> ']'; '(' -> ')'; '{' -> '}'; else -> null }
            val closeAt = if (close != null) s.indexOf(close, i + 1) else -1
            if (closeAt >= 0) {
                i = closeAt + 1
                continue
            }
            val cp = s.codePointAt(i)
            when {
                cp == '&'.code -> { endWord(); words += "and" }
                cp == '+'.code -> { endWord(); words += "plus" }
                isWordChar(cp) -> word.appendCodePoint(cp)
                else -> endWord()
            }
            i += Character.charCount(cp)
        }
        endWord()
        return words
    }

    /**
     * Whether [ch] is a "+1" timeshift channel (Spec 161 L3): its name or an alt name ends in a `+1` ([plusOneStart]),
     * its tvg-id's stem does (`Dave+1.uk`), or its tvg-id feed is `Plus1` (`Dave.uk@Plus1`).
     */
    fun isPlusOne(ch: Channel): Boolean {
        if (plusOneStart(ch.name) >= 0 || ch.altNames.any { plusOneStart(it) >= 0 }) return true
        val raw = ch.tvgId ?: return false
        // Rows ask per channel each minute: most tvg-ids have neither, so skip the allocating checks.
        if (raw.indexOf('+') < 0 && raw.indexOf('@') < 0) return false
        if (raw.substringAfter('@', "").trim().equals("plus1", ignoreCase = true)) return true
        return plusOneStart(stripCountrySuffix(raw.substringBefore('@').trim())) >= 0
    }

    /**
     * Whether a guide channel's own name or id reads as a "+1" one: [plusOneStart], or (looser, as a wrong yes only
     * withholds a shift) a normalised name ending in `plus1` (`DavePlus1.uk`).
     */
    fun isPlusOneGuide(displayNames: List<String>, id: String): Boolean =
        (displayNames + id).any { raw ->
            val name = stripCountrySuffix(raw)
            plusOneStart(name) >= 0 || normalizeName(name).endsWith("plus1")
        }

    /** [raw] without its trailing "+1" ([plusOneStart]; `Dave +1 HD` -> `Dave `), null when it has none. */
    fun withoutPlusOne(raw: String?): String? {
        val s = raw ?: return null
        val at = plusOneStart(s)
        return if (at >= 0) s.substring(0, at) else null
    }

    /**
     * A tvg-id's main-channel key when its stem ends in a "+1" (`Dave+1.uk`, `Dave.+1.uk` -> `dave.uk`): the stem
     * without it and its trailing separators, then the country tag. Null otherwise or without a country tag.
     */
    fun plusOneBaseTvgId(raw: String?): String? {
        if (raw == null || raw.indexOf('+') < 0) return null
        val plain = normalizeTvgId(raw) ?: return null
        val (stem, country) = countryTagged(plain, digit = false) ?: return null
        val base = withoutPlusOne(stem)?.trimEnd('.', ' ', '-', '_')?.ifEmpty { null } ?: return null
        return "$base.$country"
    }

    /**
     * Where [s]'s "+1" starts: a literal `+`, optional spaces, `1`, then nothing but quality tokens and bracketed
     * parts ("Dave +1 HD", "E4+1", "Dave +1 (backup)"), with a letter before it; -1 otherwise. "1+1" (Ukraine's
     * channel) and "1+1 International" are not: no letter before, words after. A spelled "Plus 1" never counts
     * ("Canal Plus 1"), nor a `+` glued to the word before with a space after: a brand ("Canal+ 1", "ESPN+ 1"),
     * where "ITV2 + 1" and "E4+1" count. A cheap `indexOf` first: most names have no `+`.
     */
    private fun plusOneStart(s: String): Int {
        var i = s.indexOf('+')
        while (i >= 0) {
            var j = i + 1
            while (j < s.length && s[j] == ' ') j++
            val brand = j > i + 1 && i > 0 && s[i - 1] != ' '
            if (!brand && j < s.length && s[j] == '1' &&
                nameWords(s.substring(j + 1)).isEmpty() &&
                nameWords(s.substring(0, i)).any { word -> word.any(Char::isLetter) }
            ) {
                return i
            }
            i = s.indexOf('+', i + 1)
        }
        return -1
    }

    /** Country code from an iptv-org style tvg-id (`StarJalsha.in@SD` -> `in`); null otherwise. */
    fun countryOfTvgId(raw: String?): String? =
        normalizeCountry(normalizeTvgId(raw)?.substringAfterLast('.', ""))

    /** The one country form compared anywhere: two lower-case letters (`IN` -> `in`); null otherwise. */
    fun normalizeCountry(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.length == 2 && it[0] in 'a'..'z' && it[1] in 'a'..'z' }

    /** `Star Jalsha HD.in` -> `Star Jalsha HD`, `CNN.HD.us2` -> `CNN.HD` (guide ids double as names). */
    fun stripCountrySuffix(raw: String): String {
        // The suffix ends at the end, or before one final line terminator (regex `$`).
        val end = raw.length - finalTerminatorLength(raw)
        val dot = countryTagStart(raw, end, digit = true, lowerOnly = false) ?: return raw
        return raw.removeRange(dot, end)
    }

    /**
     * The provider channel ids in [ch]'s stream URLs, lower case, in stream order, then the ones learned
     * from its resolved streams ([Channel.learnedProviderIds], Spec 176 G1): the jmp2.uk redirector carries
     * the id that i.mjh.nz's per-service XMLTV uses as its channel id (Pluto, Spec 38 S1; Plex and Samsung
     * TV Plus, Spec 55 S2), and a Pluto TV stitch URL carries that same Pluto id. The shapes cannot collide
     * across services.
     */
    fun providerIds(ch: Channel): List<String> = tokens(ch).mapNotNull { tokenRef(it)?.second }.distinct()

    /** The services whose ids [ch]'s stream URLs carry, the learned ones included. */
    fun services(ch: Channel): Set<GuideService> = tokens(ch).mapNotNullTo(HashSet()) { tokenRef(it)?.first }

    /** The provider tokens [streams]' URLs carry, in order (what a tune keeps for the channel's next match). */
    fun providerTokens(streams: List<LiveStream>): List<String> = streams.mapNotNull { providerToken(it.url) }

    /** [ch]'s stream URLs' provider tokens, then the ones learned at play time (Spec 176 G1). */
    private fun tokens(ch: Channel): List<String> {
        val own = providerTokens(ch.streams)
        return ch.learnedProviderIds?.let { own + it } ?: own
    }

    /**
     * The provider-id token a stream URL carries, or null: a service and the guide id it keys its channels by
     * in one lower-case string (see [tokenRef]). One is the jmp2.uk redirector's path segment; a Pluto TV
     * `…/channel/<24 hex>/` path on a `pluto.tv` host is the same Pluto id (Spec 176 G1). Null for anything
     * else: playlist URLs are untrusted, so only these anchored, bounded shapes count.
     */
    internal fun providerToken(url: String): String? {
        val p = when {
            url.startsWith("http://jmp2.uk/", ignoreCase = true) -> 15
            url.startsWith("https://jmp2.uk/", ignoreCase = true) -> 16
            else -> null
        }
        return if (p == null) plutoToken(url) else jmp2Token(url, p)
    }

    /**
     * [providerToken] for a jmp2.uk redirector URL whose path starts at [p]: `plu-<24 hex>`,
     * `plex-<24 hex>-<24 hex>`, or `sam-`/`stvp-<id>` (Samsung: 2 letters then 6-14 letters or digits);
     * the id must end the path segment.
     */
    private fun jmp2Token(url: String, p: Int): String? {
        fun at(prefix: String) = url.startsWith(prefix, p, ignoreCase = true)
        fun id(start: Int, length: Int) = url.substring(start, start + length).lowercase(Locale.ROOT)
        return when {
            at(PLUTO_PREFIX) ->
                if (isHex(url, p + 4, 24) && endsSegment(url, p + 28)) PLUTO_PREFIX + id(p + 4, 24) else null
            at(PLEX_PREFIX) ->
                if (isHex(url, p + 5, 24) && url.getOrNull(p + 29) == '-' && isHex(url, p + 30, 24) &&
                    endsSegment(url, p + 54)
                ) {
                    PLEX_PREFIX + id(p + 5, 49)
                } else {
                    null
                }
            at(SAMSUNG_PREFIX) || at(SAMSUNG_LEGACY_PREFIX) -> {
                val start = p + if (at(SAMSUNG_PREFIX)) 4 else 5
                if (!isAsciiLetter(url.getOrNull(start)) || !isAsciiLetter(url.getOrNull(start + 1))) return null
                var run = 0
                while (isAsciiLetterOrDigit(url.getOrNull(start + 2 + run))) run++
                if (run in 6..14 && endsSegment(url, start + 2 + run)) SAMSUNG_PREFIX + id(start, 2 + run) else null
            }
            else -> null
        }
    }

    /**
     * [providerToken] for a Pluto TV stitch URL: a `pluto.tv` host with a `channel` path segment, then the
     * 24-hex id that i.mjh.nz's Pluto guide keys the channel by (`…/stitch/hls/channel/<id>/master.m3u8`).
     * Playlist URLs are untrusted, so only anchored, bounded shapes count, and userinfo (`@`) or an authority
     * `\` are rejected.
     */
    private fun plutoToken(url: String): String? {
        val start = when {
            url.startsWith("https://", ignoreCase = true) -> 8
            url.startsWith("http://", ignoreCase = true) -> 7
            else -> return null
        }
        var authorityEnd = start
        var hostEnd = -1
        while (authorityEnd < url.length) {
            val c = url[authorityEnd]
            if (c == '/' || c == '?' || c == '#') break
            if (c == '@' || c == '\\') return null
            if (c == ':' && hostEnd < 0) hostEnd = authorityEnd
            authorityEnd++
        }
        if (hostEnd < 0) hostEnd = authorityEnd
        val hostLen = hostEnd - start
        val plutoLen = PLUTO_HOST.length
        val isPlutoHost = when {
            hostLen == plutoLen -> url.regionMatches(start, PLUTO_HOST, 0, plutoLen, ignoreCase = true)
            hostLen > plutoLen + 1 ->
                url[hostEnd - plutoLen - 1] == '.' &&
                    url.regionMatches(hostEnd - plutoLen, PLUTO_HOST, 0, plutoLen, ignoreCase = true)
            else -> false
        }
        if (!isPlutoHost) return null
        var at = authorityEnd
        var afterChannel = false
        while (at < url.length && url[at] != '?' && url[at] != '#') {
            if (url[at] != '/') {
                at++
                continue
            }
            val segStart = at + 1
            var segEnd = segStart
            while (segEnd < url.length && url[segEnd] !in "/?#") segEnd++
            if (afterChannel && segEnd - segStart == 24 && isHex(url, segStart, 24)) {
                return PLUTO_PREFIX + url.substring(segStart, segEnd).lowercase(Locale.ROOT)
            }
            afterChannel = segEnd - segStart == CHANNEL_SEGMENT.length &&
                url.regionMatches(segStart, CHANNEL_SEGMENT, 0, CHANNEL_SEGMENT.length, ignoreCase = true)
            at = segEnd
        }
        return null
    }

    /** The service [token] names and the id its guide keys the channel by; null for a token this build did not write. */
    internal fun tokenRef(token: String): Pair<GuideService, String>? = when {
        token.startsWith(PLUTO_PREFIX) -> GuideService.PLUTO to token.substring(PLUTO_PREFIX.length)
        token.startsWith(PLEX_PREFIX) -> GuideService.PLEX to token.substring(PLEX_PREFIX.length)
        token.startsWith(SAMSUNG_PREFIX) -> GuideService.SAMSUNG to token.substring(SAMSUNG_PREFIX.length)
        else -> null
    }

    /**
     * Stable key of an M3U item: the normalised tvg-id when it has one (feeds of one channel share
     * it), else a hash of the stream URL ([addressFreeKey], as every key here). Scoped by [sourceId]
     * so two lists never collide.
     */
    internal fun m3uKey(sourceId: String, tvgId: String?, url: String, hash: AddressHash = AddressHash()): String =
        addressFreeKey(normalizeTvgId(tvgId)?.let { "$sourceId#id:$it" } ?: "$sourceId#url:$url", hash)

    /**
     * Stable key of an Xtream live stream (Spec 109 S1): its `stream_id`, never its URL, which
     * carries the account's password, so a password change keeps favourites and recents.
     */
    internal fun xtreamKey(sourceId: String, streamId: String, hash: AddressHash = AddressHash()): String =
        addressFreeKey("$sourceId#xt:$streamId", hash)

    /** Stable key of a Stremio `tv` meta: id plus name, since addons reuse ids (RTVE `tve:RNE.TV`). */
    internal fun stremioKey(sourceId: String, id: String, name: String, hash: AddressHash = AddressHash()): String =
        addressFreeKey("$sourceId#st:$id|${name.trim()}", hash)

    /**
     * The channels of one playlist: items sharing a key become one channel whose streams keep
     * file order (duplicate URLs dropped); name, logo, groups, number and attributes come from the
     * first item. Empty maps are stored as null (no cache bytes for plain lists).
     */
    fun channelsFromM3u(sourceId: String, playlist: M3uPlaylist): List<Channel> {
        val byKey = LinkedHashMap<String, Channel>()
        val hash = AddressHash()
        for (e in playlist.entries) {
            val key = m3uKey(sourceId, e.tvgId, e.url, hash)
            val stream = LiveStream(e.url, e.headers, e.drm, e.kodiProps.ifEmpty { null }, e.tags.ifEmpty { null })
            val existing = byKey[key]
            byKey[key] = when {
                existing == null -> Channel(
                    key = key,
                    sourceId = sourceId,
                    name = e.title,
                    tvgId = e.tvgId,
                    country = countryOfTvgId(e.tvgId),
                    logo = e.tvgLogo,
                    groups = e.groups,
                    channelNumber = e.channelNumber,
                    altNames = listOfNotNull(e.tvgName?.takeIf { it != e.title }),
                    streams = listOf(stream),
                    attrs = e.attrs.ifEmpty { null }
                )
                existing.streams.any { it.url == e.url } -> existing
                else -> existing.copy(streams = existing.streams + stream)
            }
        }
        return byKey.values.toList()
    }

    /**
     * `(.+)\.([a-z]{2})` matched against the whole of [s] (`\d?` after it when [digit]): the stem
     * (no line terminator) and the country tag, or null.
     */
    private fun countryTagged(s: String, digit: Boolean): Pair<String, String>? {
        val dot = countryTagStart(s, s.length, digit, lowerOnly = true) ?: return null
        if (dot == 0 || (0 until dot).any { isLineTerminator(s[it]) }) return null
        return s.substring(0, dot) to s.substring(dot + 1, dot + 3)
    }

    /**
     * Where `\.[a-z]{2}` (`[a-zA-Z]` unless [lowerOnly]; then `\d?` when [digit]) ending at [end]
     * starts in [s], or null. A trailing decimal digit must be the `\d`: letters cannot take it.
     */
    private fun countryTagStart(s: String, end: Int, digit: Boolean, lowerOnly: Boolean): Int? {
        var e = end
        if (digit && e > 0) {
            val cp = s.codePointBefore(e)
            if (Character.isDigit(cp)) e -= Character.charCount(cp)
        }
        if (e < 3 || s[e - 3] != '.') return null
        val ok = if (lowerOnly) {
            s[e - 2] in 'a'..'z' && s[e - 1] in 'a'..'z'
        } else {
            isAsciiLetter(s[e - 2]) && isAsciiLetter(s[e - 1])
        }
        return if (ok) e - 3 else null
    }

    /** `[A-Za-z0-9]{1,32}`. */
    private fun isFeed(s: String): Boolean = s.length in 1..32 && s.all { isAsciiLetterOrDigit(it) }

    private fun blankBrackets(s: String): String {
        val chars = s.toCharArray()
        for (i in chars.indices) if (chars[i] in "()[]{}") chars[i] = ' '
        return String(chars)
    }

    /** `[\p{L}\p{N}\p{M}_]`. */
    private fun isWordChar(cp: Int): Boolean = cp == '_'.code || when (Character.getType(cp).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
        Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }

    /** A provider id ends its path segment: end of the URL (or a final line terminator), or `.`, `/`, `?`, `#`. */
    private fun endsSegment(s: String, i: Int): Boolean =
        i == s.length || s[i] in "./?#" || finalTerminatorLength(s) == s.length - i

    private fun isHex(s: String, start: Int, length: Int): Boolean =
        start + length <= s.length &&
            (start until start + length).all { s[it] in '0'..'9' || s[it] in 'a'..'f' || s[it] in 'A'..'F' }

    private fun isAsciiLetter(c: Char?): Boolean = c != null && (c in 'a'..'z' || c in 'A'..'Z')

    private fun isAsciiLetterOrDigit(c: Char?): Boolean = isAsciiLetter(c) || (c != null && c in '0'..'9')

    private fun isLineTerminator(c: Char): Boolean = c in '\n'..'\r' || c == '\u0085' || c == '\u2028' || c == '\u2029'

    /** Length of [s]'s final line terminator (CR LF counts as one): 0, 1 or 2. */
    private fun finalTerminatorLength(s: String): Int = when {
        s.endsWith("\r\n") -> 2
        s.isNotEmpty() && isLineTerminator(s.last()) -> 1
        else -> 0
    }

    private val QUALITY = setOf(
        "uhd", "fhd", "hd", "sd", "4k", "8k", "hevc", "h265", "1080p", "720p", "576p", "480p", "360p"
    )

    // Provider-id token prefixes: one per service ([tokenRef]), so a written token always reads back.
    private const val PLUTO_PREFIX = "plu-"
    private const val PLEX_PREFIX = "plex-"
    private const val SAMSUNG_PREFIX = "sam-"

    /** jmp2.uk's older Samsung prefix: the same service and the same id shape. */
    private const val SAMSUNG_LEGACY_PREFIX = "stvp-"
    private const val PLUTO_HOST = "pluto.tv"
    private const val CHANNEL_SEGMENT = "channel"
}

/** A FAST service whose i.mjh.nz guide keys channels by the id in its jmp2.uk stream URL. */
enum class GuideService { PLUTO, PLEX, SAMSUNG }
