package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.NewznabIndexer
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import java.text.Normalizer
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/*
 * Spec 163 U2: the Newznab protocol, ported from NuvioMedia `core/usenet/NewznabProtocol.kt` (dev `b3f8f6d03`) and cut to
 * what KE lacks (F3, F7): ranking, sorting, quality labels and the namesake heuristics are left to KE's stream pipeline,
 * which applies to every row. Pure functions, no Android; no error here carries a URL, a key or a response body.
 */

/** What to search for. A series needs [season] and [episode]; [title] (and [year]) is the fallback when no id fits. */
data class UsenetSearchRequest(
    val imdbId: String? = null,
    val tmdbId: String? = null,
    val tvdbId: String? = null,
    val title: String? = null,
    /** Set when it differs from [title]: releases of foreign titles are often posted under it. */
    val originalTitle: String? = null,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val series: Boolean = false,
)

/** An indexer's search parameters (`t=caps`); the defaults are what a caps-less indexer is assumed to take. */
@Serializable
data class NewznabCapabilities(
    val movieParams: Set<String> = setOf("imdbid"),
    val tvParams: Set<String> = setOf("imdbid", "season", "ep"),
    val searchAvailable: Boolean = true,
    val limit: Int = 100,
)

/** One search result. [nzbUrl] may carry the indexer's key: [toString] leaves it out, never log it. */
data class UsenetRelease(
    val title: String,
    val nzbUrl: String,
    val size: Long = 0,
    /** Epoch ms; 0 when the indexer gave no date. */
    val publishedAt: Long = 0,
    val indexerName: String = "",
    /** Flagged as passworded by the indexer: never offered (F3). */
    val passworded: Boolean = false,
) {
    /** The seasons of a whole-season release (S01, Season 2, S01-S03); empty for an episode or a movie. */
    val packSeasons: List<Int> = NewznabProtocol.packSeasons(title)

    /**
     * One episode's share of a season pack, given each season's episode count; the release size otherwise, and when a
     * season of the pack has no count. For display and filters only: the real size is known once the NZB is read.
     */
    fun episodeSize(seasonEpisodes: Map<Int, Int>?): Long {
        if (packSeasons.isEmpty() || seasonEpisodes == null || size <= 0) return size
        val episodes = packSeasons.sumOf { seasonEpisodes[it]?.takeIf { count -> count > 0 } ?: return size }
        return size / episodes
    }

    override fun toString(): String = "UsenetRelease(title=$title, size=$size, indexer=$indexerName)"
}

/** [items] counts the page's items, usable or not; [total] is null when the indexer reports none. */
data class NewznabPage(val releases: List<UsenetRelease>, val total: Int? = null, val items: Int = releases.size)

/** The indexer reported its request or download quota as spent (Newznab 429/500/501). */
class NewznabQuotaException : IllegalStateException("Indexer rate limit reached")

/** The indexer accepted the request but not its search parameters (Newznab 200-203). */
class NewznabUnsupportedSearchException : IllegalStateException("Indexer does not support this search")

/** The indexer rejected the API key or account (Newznab 100-102, HTTP 401/403). */
class NewznabAuthException : IllegalStateException("Indexer authentication failed")

/** An answer that is no Newznab document this code reads (a login page, a broken body). */
class NewznabResponseException : IllegalStateException("Invalid indexer response")

object NewznabProtocol {
    /** The endpoint with the key, the action and XML output. */
    fun apiUrl(endpoint: HttpUrl, apiKey: String, action: String): HttpUrl.Builder = endpoint.newBuilder()
        .setQueryParameter("apikey", apiKey).setQueryParameter("t", action).setQueryParameter("o", "xml")

    /**
     * The search for [request] at [offset], or null when this indexer can't search it. An id search takes the first id
     * its caps accept (IMDb, then TVDB for a series, then TMDB); otherwise the title, spelled as releases are. A series
     * is always one episode, or with [wholeSeason] one season by id (season packs; never by title, too broad).
     */
    fun searchUrl(
        endpoint: HttpUrl,
        apiKey: String,
        request: UsenetSearchRequest,
        caps: NewznabCapabilities,
        offset: Int = 0,
        wholeSeason: Boolean = false,
    ): HttpUrl? {
        val params = if (request.series) caps.tvParams else caps.movieParams
        val builder = apiUrl(endpoint, apiKey, if (request.series) "tvsearch" else "movie")
        val idParam = when {
            request.series && !("season" in params && "ep" in params) -> null
            request.imdbId != null && "imdbid" in params -> "imdbid" to request.imdbId.removePrefix("tt")
            request.series && request.tvdbId != null && "tvdbid" in params -> "tvdbid" to request.tvdbId
            request.tmdbId != null && "tmdbid" in params -> "tmdbid" to request.tmdbId
            else -> null
        }
        if (wholeSeason && (!request.series || idParam == null)) return null
        if (idParam != null) {
            builder.setQueryParameter(idParam.first, idParam.second)
        } else {
            // "Amélie" and "Marvel's" are posted as Amelie and Marvels.
            val title = request.title?.let { releaseSpelling(it).replace(NON_WORD, " ").trim() }
                ?.takeIf { it.isNotBlank() } ?: return null
            if ("q" !in params) {
                if (!caps.searchAvailable) return null
                builder.setQueryParameter("t", "search")
            }
            val query = if (request.series && request.season != null && request.episode != null) {
                title + " S%02dE%02d".format(Locale.ROOT, request.season, request.episode)
            } else {
                title
            }
            builder.setQueryParameter("q", query)
            if (!request.series && request.year != null && "year" in params) builder.setQueryParameter("year", request.year.toString())
        }
        if (request.series) {
            // Never an unbounded whole-series lookup.
            if (request.season == null || request.episode == null) return null
            if ("season" in params) builder.setQueryParameter("season", request.season.toString())
            if ("ep" in params && !wholeSeason) builder.setQueryParameter("ep", request.episode.toString())
        }
        return builder.setQueryParameter("cat", if (request.series) "5000" else "2000")
            .setQueryParameter("limit", caps.limit.coerceIn(1, MAX_PAGE).toString())
            .setQueryParameter("offset", offset.toString()).build()
    }

    /** Whether [url] names the content by id rather than by title. */
    fun isIdSearch(url: HttpUrl): Boolean = ID_PARAMS.any { url.queryParameter(it) != null }

    fun capabilities(xml: String): NewznabCapabilities {
        val root = document(xml)
        if (root.name != "caps") throw NewznabResponseException()
        fun params(tag: String): Set<String> {
            val element = root.first(tag) ?: return emptySet()
            if (element.attr("available") != "yes") return emptySet()
            return element.attr("supportedParams").split(',').map { it.trim().lowercase(Locale.ROOT) }.toSet()
        }
        return NewznabCapabilities(
            params("movie-search"),
            params("tv-search"),
            root.first("search")?.attr("available") == "yes",
            root.first("limits")?.attr("max")?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: MAX_PAGE,
        )
    }

    /** A search page; download links resolve against [endpoint] (relative ones are common). */
    fun releases(xml: String, endpoint: HttpUrl, indexerName: String): NewznabPage {
        val root = document(xml)
        if (root.name != "rss") throw NewznabResponseException()
        val items = root.all("item")
        val results = items.mapNotNull { item ->
            fun text(tag: String) = item.first(tag)?.text?.trim().orEmpty()
            val attributes = item.all("attr").associate { it.attr("name").lowercase(Locale.ROOT) to it.attr("value") }
            val enclosures = item.all("enclosure")
            val enclosure = enclosures.firstOrNull { it.attr("type").contains("nzb", ignoreCase = true) }
            val download = enclosure?.attr("url")?.takeIf { it.isNotBlank() }
                ?: text("link").takeIf { it.isNotBlank() && enclosures.isEmpty() } ?: return@mapNotNull null
            val url = endpoint.resolve(download) ?: return@mapNotNull null
            val title = text("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val published = listOfNotNull(attributes["usenetdate"], text("pubDate")).firstNotNullOfOrNull(::epochMs) ?: 0
            UsenetRelease(
                title,
                url.toString(),
                (attributes["size"]?.toLongOrNull() ?: enclosure?.attr("length")?.toLongOrNull() ?: 0).coerceAtLeast(0),
                published,
                indexerName,
                attributes["password"]?.lowercase(Locale.ROOT) in PASSWORDED,
            )
        }
        return NewznabPage(results, root.first("response")?.attr("total")?.toIntOrNull(), items.size)
    }

    /** RFC 1123, ISO 8601, or epoch seconds/ms; null when it is none of them. */
    private fun epochMs(date: String): Long? =
        runCatching { ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(date).toEpochMilli() }.getOrNull()
            ?: date.toLongOrNull()?.takeIf { it > 0 && it < Long.MAX_VALUE / 1000 }?.let { if (it < 100_000_000_000L) it * 1000 else it }

    /**
     * Whether [release] can be what [request] asks for. Aggregators fall back to text search and mis-tag ids, so a
     * name that contradicts the request is dropped: a title search needs the release named after the title (The Science
     * of Interstellar is not Interstellar); a movie's name must not give only years more than one from its year; a
     * series' name must number this episode (S01E02, 1x02, E01-E03) or be a pack holding its season. An unnumbered
     * series release passes an id search only (the engine picks the file), never with [requireNumbering].
     */
    fun matches(release: UsenetRelease, request: UsenetSearchRequest, idSearch: Boolean, requireNumbering: Boolean = false): Boolean {
        // Umlauts are posted both ways: König as Koenig or Konig.
        val titles = listOfNotNull(request.title, request.originalTitle)
            .flatMap { listOf(words(it), words(it, umlauts = false)) }
            .filter { it.isNotEmpty() }.distinct().map { it.split(' ') }
        if (!idSearch) {
            val name = words(release.title).split(' ')
            val title = titles.firstOrNull { isNamedAs(name, it, request.series) } ?: return false
            if (!request.series && request.year != null && contradictsYear(release.title, request.year, title)) return false
        } else if (!request.series && request.year != null && contradictsYear(release.title, request.year, titles.flatten())) {
            return false
        }
        if (request.series) {
            val episodes = EPISODES.flatMap { it.findAll(release.title).toList() }
            if (episodes.isNotEmpty()) {
                return episodes.any {
                    it.groupValues[1].toInt() == request.season && request.episode != null && names(request.episode, it, release.title)
                }
            }
            val seasons = release.packSeasons
            if (seasons.isNotEmpty()) return request.season in seasons
            return idSearch && !requireNumbering
        }
        return true
    }

    /** Whether [release] names only years more than one from [year]; year-like title words (1917, 2049) don't count. */
    private fun contradictsYear(release: String, year: Int, titleWords: Collection<String>): Boolean {
        val years = RELEASE_YEAR.findAll(release).map { it.groupValues[1] }.toList()
        return years.none { it.toInt() in year - 1..year + 1 } && years.any { it !in titleWords }
    }

    /**
     * Whether release [name] is named after [title], not after a longer title holding it. Before it only articles (a
     * series: anything but an episode number, though not an article before a one-word title: The Batman is not Batman);
     * after it the year (movies), the episode or a release tag.
     */
    private fun isNamedAs(name: List<String>, title: List<String>, series: Boolean): Boolean =
        (0..name.size - title.size).any { i ->
            if (name.subList(i, i + title.size) != title) return@any false
            val before = name.subList(0, i)
            val leading = if (series) {
                before.none { EPISODE_NUMBER.matches(it) } && (title.size > 1 || before.isEmpty() || before.any { it !in ARTICLES })
            } else {
                before.all { it in ARTICLES }
            }
            val after = name.subList(i + title.size, name.size)
            val marker = after.indexOfFirst { it in RELEASE_TAGS || RELEASE_MARKER.matches(it) }
            val trailing = marker == 0 || after.isEmpty() || (!series && marker > 0 && YEAR.matches(after[marker]))
            leading && trailing
        }

    /** The seasons a release title names without naming an episode: a season pack (S01-S03 spans the ones between). */
    fun packSeasons(title: String): List<Int> {
        if (EPISODES.any { it.containsMatchIn(title) }) return emptyList()
        val spanned = SEASON_RANGE.findAll(title).flatMap {
            val first = it.groupValues[1].toInt()
            val last = it.groupValues[2].toInt()
            if (last > first && last - first < MAX_SEASON_SPAN) (first..last).asSequence() else sequenceOf(first, last)
        }
        return (spanned + SEASON.findAll(title).map { it.groupValues[1].toInt() }).distinct().toList()
    }

    /** Whether a release numbered by [match] holds [episode]: E01E02E03 lists, only a hyphen spans (E01-E03). */
    private fun names(episode: Int, match: MatchResult, title: String): Boolean {
        var previous = match.groupValues[2].toInt()
        if (episode == previous) return true
        for ((number, ranged) in moreEpisodes(match, title)) {
            if (episode == number || ranged && episode in previous..number) return true
            previous = number
        }
        return false
    }

    /**
     * The episodes [match] numbers after its first, and whether a hyphen spans to each. Each must follow the one before;
     * one without an E has at least the first's digits. A time-of-day name (S01E04-10-00.A.M) numbers no other episode.
     */
    private fun moreEpisodes(match: MatchResult, title: String): List<Pair<Int, Boolean>> {
        val first = match.groupValues[2]
        if (CLOCK_NAME.containsMatchIn(title.substring(match.groups[2]!!.range.last + 1))) return emptyList()
        var previous = first.toInt()
        val episodes = mutableListOf<Pair<Int, Boolean>>()
        for (next in NEXT_EPISODE.findAll(match.groupValues[3])) {
            val separator = next.groupValues[1]
            val number = next.groupValues[2].toInt()
            val marked = separator.contains('E', ignoreCase = true)
            if (number <= previous || !marked && next.groupValues[2].length < first.length) break
            episodes += number to ('-' in separator)
            previous = number
        }
        return episodes
    }

    /**
     * [value] as release names spell it: Latin letters without accents, no apostrophes. [umlauts] writes ä ö ü ø as
     * ae oe ue oe, otherwise as a o u o (the other common spelling).
     */
    fun releaseSpelling(value: String, umlauts: Boolean = true): String {
        val letters = buildString {
            for (c in value) {
                val lower = c.lowercaseChar()
                val spelled = (if (umlauts) UMLAUTS[lower] else null) ?: LETTERS[lower]
                if (spelled == null) append(c) else append(if (c.isUpperCase()) spelled.replaceFirstChar { it.uppercaseChar() } else spelled)
            }
        }
        return Normalizer.normalize(withoutLatinMarks(Normalizer.normalize(letters, Normalizer.Form.NFD)), Normalizer.Form.NFC)
            .replace(APOSTROPHES, "")
    }

    /** Drops combining marks after a Latin letter only (in other scripts they are part of the letter); no regex script names on Android. */
    private fun withoutLatinMarks(decomposed: String): String = buildString {
        var afterLatin = false
        for (c in decomposed) {
            if (c.isCombiningMark()) {
                if (!afterLatin) append(c)
            } else {
                afterLatin = c.isLetter() && Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN
                append(c)
            }
        }
    }

    private fun Char.isCombiningMark() =
        category.let { it == CharCategory.NON_SPACING_MARK || it == CharCategory.COMBINING_SPACING_MARK || it == CharCategory.ENCLOSING_MARK }

    /** Lowercase words of a title or release name, for comparing one with the other. */
    private fun words(value: String, umlauts: Boolean = true) =
        releaseSpelling(value, umlauts).lowercase(Locale.ROOT).replace("&", " and ").replace(NON_WORD, " ").trim()

    /**
     * The document's root, read by a streaming SAX parse into a small [XmlNode] tree (no DOM: Android's DOM builder and
     * its walks recurse per level, so a deep body could overflow the stack). DOCTYPE and ENTITY are refused before
     * parsing (XXE, entity expansion); nesting past [MAX_DEPTH] or more than [MAX_ELEMENTS] elements stops the parse. A
     * Newznab `<error>` becomes its typed exception; anything else unreadable is [NewznabResponseException].
     */
    private fun document(xml: String): XmlNode {
        if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true)) throw NewznabResponseException()
        val handler = TreeHandler()
        try {
            val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
            factory.newSAXParser().parse(InputSource(StringReader(xml)), handler)
        } catch (_: Exception) {
            throw NewznabResponseException()
        }
        val root = handler.root ?: throw NewznabResponseException()
        if (root.name == "error") {
            when (root.attr("code")) {
                "429", "500", "501" -> throw NewznabQuotaException()
                "100", "101", "102" -> throw NewznabAuthException()
                "200", "201", "202", "203" -> throw NewznabUnsupportedSearchException()
                else -> throw NewznabResponseException()
            }
        }
        return root
    }

    /** One element: its local name, attributes by local name, its own text, its children. */
    private class XmlNode(val name: String, private val attributes: Map<String, String>) {
        val children = ArrayList<XmlNode>()
        val textBuilder = StringBuilder()
        val text: String get() = textBuilder.toString()

        fun attr(name: String): String = attributes[name].orEmpty()

        /** Every descendant named [name], in document order; iterative (depth is capped, but no walk recurses). */
        fun all(name: String): List<XmlNode> {
            val found = ArrayList<XmlNode>()
            val stack = ArrayDeque<XmlNode>()
            for (i in children.indices.reversed()) stack.addLast(children[i])
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                if (node.name == name) found += node
                for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
            }
            return found
        }

        fun first(name: String): XmlNode? = all(name).firstOrNull()
    }

    /** Builds the [XmlNode] tree with an explicit stack; past a cap it throws, which ends the parse. */
    private class TreeHandler : DefaultHandler() {
        var root: XmlNode? = null
        private val open = ArrayDeque<XmlNode>()
        private var elements = 0

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            // Attributes count too: each is a map entry and two strings, so the cap bounds the tree's memory.
            elements += 1 + attributes.length
            if (open.size >= MAX_DEPTH || elements > MAX_ELEMENTS) throw SAXException("limit")
            val attrs = HashMap<String, String>()
            for (i in 0 until attributes.length) {
                val name = attributes.getLocalName(i)?.takeIf { it.isNotEmpty() } ?: attributes.getQName(i).substringAfter(':')
                attrs[name] = attributes.getValue(i)
            }
            val node = XmlNode(localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty().substringAfter(':'), attrs)
            open.lastOrNull()?.children?.add(node) ?: run { root = node }
            open.addLast(node)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            open.removeLastOrNull()
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            open.lastOrNull()?.textBuilder?.appendRange(ch, start, start + length)
        }
    }

    /** A key check's search answer: results, or a search refused only for its parameters (200-203), accept the key. */
    fun requireSearchAnswer(xml: String) {
        val root = try {
            document(xml)
        } catch (_: NewznabUnsupportedSearchException) {
            return
        }
        if (root.name != "rss") throw NewznabResponseException()
    }

    /** Some indexers pair an HTTP error with a Newznab quota or auth document: throws those, ignores anything else. */
    fun throwIfKnownError(xml: String) {
        try {
            document(xml)
        } catch (e: NewznabQuotaException) {
            throw e
        } catch (e: NewznabAuthException) {
            throw e
        } catch (_: Exception) {
            // Not a Newznab error document: the HTTP status speaks.
        }
    }

    const val MAX_PAGE = 100
    /** A Newznab answer nests 4-5 deep. */
    const val MAX_DEPTH = 32
    /** Elements plus attributes: a full page (100 items, ~25 elements and ~45 attributes each) is ~7,000. Bounds memory. */
    const val MAX_ELEMENTS = 20_000
    private val ID_PARAMS = listOf("imdbid", "tvdbid", "tmdbid")
    private val PASSWORDED = setOf("1", "2", "true", "yes")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val APOSTROPHES = Regex("['’‘`´ʼ]")
    private val RELEASE_YEAR = Regex("(?<![\\p{L}\\p{N}])((?:19|20)\\d{2})(?![\\p{L}\\p{N}])")
    /** The episodes after the first: E02E03 lists them, -E03 or -03 spans a range. */
    private const val MORE_EPISODES = "((?:(?:[ ._]*E|[ ._]*-[ ._]*E?)\\d{1,3})+(?=$|[ ._-]))?"
    private val EPISODES = listOf(
        Regex("(?i)S(\\d{1,3})[ ._-]*E(\\d{1,3})(?!\\d)$MORE_EPISODES"),
        Regex("(?i)(?<!\\d)(\\d{1,2})x(\\d{1,3})(?!\\d)$MORE_EPISODES"),
    )
    private val NEXT_EPISODE = Regex("(?i)([ ._]*-[ ._]*E?|[ ._]*E)(\\d{1,3})")
    private val CLOCK_NAME = Regex("(?i)^[ ._-]*\\d{1,2}[ ._:-]\\d{2}[ ._-]*[AP]\\.?M(?![A-Z])")
    // The separator after the number is not consumed, so S01-S03 names both seasons.
    private val SEASON = Regex("(?i)(?:^|[ ._-])(?:S|Season[ ._-]*)(\\d{1,3})(?=$|[ ._-])")
    private val SEASON_RANGE = Regex("(?i)(?:^|[ ._-])(?:S|Season[ ._-]*)(\\d{1,3})[ ._]*-[ ._]*(?:S|Season[ ._-]*)?(\\d{1,3})(?=$|[ ._-])")
    private const val MAX_SEASON_SPAN = 50
    private val ARTICLES = setOf("the", "a", "an")
    private val YEAR = Regex("(?:19|20)\\d{2}")
    private val EPISODE_NUMBER = Regex("s\\d{1,3}(?:e\\d{1,4})*|e\\d{1,4}|ep\\d{1,4}|\\d{1,2}x\\d{1,3}")
    private val RELEASE_MARKER = Regex(
        "(?:19|20)\\d{2}|s\\d{1,3}(?:e\\d{1,4})*|e\\d{1,4}|\\d{1,2}x\\d{1,3}|\\d{3,4}[pi]|[48]k|\\d{1,2}bit|season|complete",
    )
    /** Words that start the tags of a release name: language, edition, source, codec, country. */
    private val RELEASE_TAGS = setOf(
        "german", "french", "truefrench", "vostfr", "ita", "italian", "spanish", "castellano", "latino", "multi", "dl", "dual",
        "dubbed", "subbed", "nordic", "dutch", "polish", "russian", "hindi", "korean", "japanese", "bluray", "bdrip", "brrip",
        "webrip", "web", "webdl", "hdtv", "hdrip", "dvdrip", "dvd", "remux", "uhd", "hdr", "hdr10", "dv", "dovi", "sdr", "x264",
        "x265", "h264", "h265", "hevc", "avc", "xvid", "av1", "imax", "extended", "unrated", "remastered", "proper", "repack",
        "internal", "limited", "directors", "uncut", "theatrical", "cam", "ts", "telesync", "hdcam", "dvdscr", "screener", "3d",
        "amzn", "nf", "dsnp", "hmax", "atvp", "us", "uk", "au", "ca", "nz",
    )
    private val UMLAUTS = mapOf('ä' to "ae", 'ö' to "oe", 'ü' to "ue", 'ø' to "oe")
    private val LETTERS = mapOf(
        'ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'ł' to "l", 'þ' to "th", 'ı' to "i",
    )
}
