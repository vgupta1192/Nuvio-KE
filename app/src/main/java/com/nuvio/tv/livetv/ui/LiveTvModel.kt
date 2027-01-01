package com.nuvio.tv.livetv.ui

import com.nuvio.tv.livetv.data.ChannelEnricher
import com.nuvio.tv.livetv.data.ChannelIdentity
import com.nuvio.tv.livetv.data.EpgMatcher
import com.nuvio.tv.livetv.data.EpgSource
import com.nuvio.tv.livetv.data.GuideShift
import com.nuvio.tv.livetv.data.IptvMetadata
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgOverride
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import com.nuvio.tv.livetv.source.LiveSource
import com.nuvio.tv.livetv.source.LiveSourceManager
import com.nuvio.tv.livetv.source.SourceKind
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/**
 * A Live TV list filter (Spec 34 D16, Spec 38 Q1). [id] is persisted (the last filter, L8-D3): an
 * id never changes meaning, and the retired pills' ids open as [Browse] values ([fromId]).
 */
sealed interface LiveTvFilter {
    val id: String

    /** The profile's favorites, lost channels included (L8-D4/D5). */
    data object Favorites : LiveTvFilter {
        override val id: String get() = "favorites"
    }

    /** The profile's recently watched channels, newest first, lost channels included (L8-D2/D4). */
    data object Recents : LiveTvFilter {
        override val id: String get() = "recents"
    }

    /**
     * The Country, Category and Language pickers combined (AND); null = All. Values are
     * [ChannelTags] keys: a lower-case country code or [NO_COUNTRY], a lower-case category or
     * [OTHER], an ISO 639-3 language code.
     */
    data class Browse(val country: String? = null, val category: String? = null, val language: String? = null) : LiveTvFilter {
        override val id: String
            get() = if (country == null && category == null && language == null) {
                ALL_ID
            } else {
                BROWSE_PREFIX + listOf(country, category, language).joinToString(SEPARATOR) { v ->
                    v?.let { URLEncoder.encode(it, UTF_8) }.orEmpty()
                }
            }
    }

    companion object {
        /** The Country value of channels without one ("No country", listed last). */
        const val NO_COUNTRY = "none"

        /** The Category value of channels without one (blank or "Undefined" groups; "Other", listed last). */
        const val OTHER = "other"

        /** Every listable channel (the retired All countries pill's id). */
        val ALL = Browse()

        /** All channels (Spec 49 D27 F6; was English): [opening]'s fallback and the filter shown while loading. */
        val initial: Browse = ALL

        private const val ALL_ID = "all"
        private const val BROWSE_PREFIX = "browse:"
        private const val SEPARATOR = "|"
        private const val UTF_8 = "UTF-8"

        /** The fixed pills Spec 38 retired, as the picker values they open as. */
        private val RETIRED = mapOf(
            "sports" to Browse(category = "sports"),
            "english" to Browse(language = "eng"),
            "bengali" to Browse(language = "ben"),
            "canada" to Browse(country = "ca")
        )

        fun fromId(id: String?): LiveTvFilter? = when {
            id == null -> null
            id == Favorites.id -> Favorites
            id == Recents.id -> Recents
            id == ALL_ID -> ALL
            id.startsWith(BROWSE_PREFIX) -> parseBrowse(id.removePrefix(BROWSE_PREFIX))
            else -> RETIRED[id]
        }

        private fun parseBrowse(body: String): Browse? {
            val parts = body.split(SEPARATOR)
            if (parts.size != 3) return null
            val values = parts.map { part ->
                if (part.isEmpty()) null else runCatching { URLDecoder.decode(part, UTF_8) }.getOrNull() ?: return null
            }
            return Browse(values[0], values[1], values[2])
        }

        /** The full-screen list's chips (Spec 38 stage 7): Favorites, Recents, the pickers' [browse]. */
        fun chips(browse: Browse): List<LiveTvFilter> = listOf(Favorites, Recents, browse)

        /** Q1 (L8-D3): the saved filter, else Favorites when one is listed, else [initial] (All). */
        fun opening(savedId: String?, hasFavorites: Boolean): LiveTvFilter =
            fromId(savedId) ?: if (hasFavorites) Favorites else initial
    }
}

/**
 * How Live TV lays out the shown filter (Spec 67 D7 Q1, Q8): the channel list with the preview, or the
 * guide grid at 44 dp ([GUIDE]) or 32 dp rows ([COMPACT]). [id] is persisted per profile and never
 * changes meaning; an unknown or missing id opens [LIST].
 */
enum class LiveTvView(val id: String) {
    LIST("list"),
    GUIDE("guide"),
    COMPACT("compact");

    val isGrid: Boolean get() = this != LIST

    companion object {
        fun fromId(id: String?): LiveTvView = entries.firstOrNull { it.id == id } ?: LIST
    }
}

/**
 * A channel's picker values (Spec 38 Q1): its [country] ([LiveTvFilter.NO_COUNTRY] when none), its
 * [categories] (iptv-org's, else the playlist's groups; [LiveTvFilter.OTHER] when none), its
 * [languages] (iptv-org's; may be empty: such a channel is listed under All languages only).
 */
data class ChannelTags(val country: String, val categories: Set<String>, val languages: Set<String>)

/** One picker option: [key] null = All; [count] = the channels it lists under the other pickers. */
data class PickerValue(val key: String?, val count: Int)

/**
 * One picker's options: [pinned] = the values of the profile's Favorites and Recents ("Your
 * channels", first seen first), then [values]: All, the rest by count, the fold value (No country,
 * Other) last. Values with no channel under the other pickers are left out.
 */
data class Picker(val pinned: List<PickerValue>, val values: List<PickerValue>)

data class Pickers(val country: Picker, val category: Picker, val language: Picker)

/**
 * The listable channels in number order ([channels]), the same plus lost channels ([withLost],
 * number order; Favorites and Recents list those, L8-D4), every channel's number (Q6), the picker
 * values of every [withLost] channel by key ([tags]), and each category key's label as first
 * written ([categoryLabels]: an iptv-org id capitalised, a playlist group as written). Only what
 * [limit] allows is in any of them but [numbers] (Spec 220 D10).
 */
data class Lineup(
    val channels: List<Channel>,
    val numbers: Map<String, String>,
    val withLost: List<Channel>,
    val tags: Map<String, ChannelTags>,
    val categoryLabels: Map<String, String>,
    val limit: LiveChannelLimit = LiveChannelLimit.None
) {
    /** Channel [key], listable or lost, if any (linear: per focus move, not per row). */
    fun channel(key: String): Channel? = withLost.firstOrNull { it.key == key }
}

/** The profile's lists resolved against a lineup (L8-D5): Favorites in number order or the viewer's own (Spec 225 D2), Recents newest first. */
data class UserLists(val favorites: List<Channel>, val recents: List<Channel>) {
    val favoriteKeys: Set<String> = favorites.mapTo(HashSet()) { it.key }

    companion object {
        val EMPTY = UserLists(emptyList(), emptyList())
    }
}

/**
 * One list row (D16): [hasGuide] false = "No guide for this channel" ("Loading the guide" while
 * [guideLoading]); now/next null when the guide is silent now. [progress] (0..1) is how far [now] has
 * run. Without a current programme the row reads "[category] · country" ([LiveTvModel.facts] words both).
 */
data class LiveRow(
    val channel: Channel,
    val number: String,
    val now: EpgProgramme?,
    val next: EpgProgramme?,
    val hasGuide: Boolean,
    val progress: Float?,
    val favorite: Boolean = false,
    /** No guide yet because the guides are still being read and matched (Spec 115 D5): "Loading the guide", not "No guide". */
    val guideLoading: Boolean = false,
    /** [channel]'s [shownName], worked out once per row rather than per composition (Spec 179 P212). */
    val shownName: String = channel.shownName
) {
    /** The LIVE badge: the current programme is broadcast live (XMLTV `<live/>`). */
    val live: Boolean get() = now?.live == true

    /** Its source stopped listing it (D16 "Source lost", L8-D4): shown dimmed, never tuned. */
    val lost: Boolean get() = channel.lost

    /**
     * Right opens its day schedule (Spec 67 D3 Q1): a guide covers it and has something on now or
     * next, so the schedule never opens empty. Never on a lost row.
     */
    val hasSchedule: Boolean get() = hasGuide && !lost && (now != null || next != null)

    /** The first category as worded ([LiveTvModel.categoryNames]: iptv-org's, else the playlist's). */
    val category: String? get() = LiveTvModel.categoryNames(channel).firstOrNull()
}

/** The name rows, preview, info and OSD show ([LiveTvModel.displayName]); matching keeps [Channel.name]. */
internal val Channel.shownName: String get() = LiveTvModel.displayName(name)

/**
 * The shown channels with a key -> position index made once per list (Spec 179 P202), so a D-pad move, a
 * focus lookup or the minute tick finds a row without scanning up to 41k of them. A repeated key keeps its
 * first position, as `indexOfFirst` did.
 */
class ShownChannels(val list: List<Channel>) {
    private val positions = HashMap<String, Int>(list.size * 2).apply {
        list.forEachIndexed { i, ch -> putIfAbsent(ch.key, i) }
    }

    fun indexOf(key: String?): Int = key?.let { positions[it] } ?: -1

    operator fun get(key: String): Channel? = positions[key]?.let(list::get)
}

/**
 * Rows for the shown channels at [nowMs], each derived when first read (Spec 179 P207): the minute tick makes a
 * new one in O(1) and only the rows read (those on screen, a zap's neighbours) are worked out, where every
 * shown row (up to 41k) used to be rebuilt each minute. [Base] holds what does not move with the minute, the
 * shown names included (P212). Reads come from the main thread; a racing read at worst derives a row twice.
 *
 * Equality is by inputs, not elements: two [LiveRows] are equal when made from the same [Base] at the same
 * minute, and never equal to other [KeyedRows] (state comparisons then never derive every row); against any
 * other list it compares elements.
 */
class LiveRows internal constructor(private val base: Base, val nowMs: Long) : AbstractList<LiveRow>(), KeyedRows, RandomAccess {

    internal class Base(
        val channels: ShownChannels,
        val numbers: Map<String, String>,
        val refs: Map<String, EpgRef>,
        val guides: Map<String, EpgSnapshot>,
        val favorites: Set<String>,
        val guideLoading: Boolean
    ) {
        val names = arrayOfNulls<String>(channels.list.size)
    }

    private val made = arrayOfNulls<LiveRow>(base.channels.list.size)

    override val size: Int get() = made.size

    override fun get(index: Int): LiveRow {
        made[index]?.let { return it }
        val name = base.names[index] ?: base.channels.list[index].shownName.also { base.names[index] = it }
        return LiveTvModel.row(
            base.channels.list[index], base.numbers, base.refs, base.guides, nowMs, base.favorites, base.guideLoading, name
        ).also { made[index] = it }
    }

    override fun keyAt(index: Int): String = base.channels.list[index].key

    override fun indexOfKey(key: String?): Int = base.channels.indexOf(key)

    override fun equals(other: Any?): Boolean =
        when (other) {
            is LiveRows -> other.base === base && other.nowMs == nowMs
            is KeyedRows -> false
            else -> super.equals(other)
        }

    override fun hashCode(): Int = 31 * System.identityHashCode(base) + nowMs.hashCode()

    override fun toString(): String = "LiveRows(size=$size, nowMs=$nowMs)"
}

/** Rows that know their keys without deriving a row. */
interface KeyedRows {
    /** The key of row [index]. */
    fun keyAt(index: Int): String

    /** The row of [key]'s position; -1 when not shown. */
    fun indexOfKey(key: String?): Int
}

/**
 * Row [index]'s key, for a lazy list: it asks for the keys of some 100 rows around the screen at each change,
 * which must not derive them (Spec 220 L13-07).
 */
fun List<LiveRow>.keyAt(index: Int): String = if (this is KeyedRows) keyAt(index) else this[index].channel.key

/** The position of [key]'s row; -1 when not shown. Without deriving rows on [KeyedRows] (O(1) on [LiveRows], Spec 179 P202), a scan on any other list. */
fun List<LiveRow>.indexOfKey(key: String?): Int =
    if (this is KeyedRows) indexOfKey(key) else indexOfFirst { it.channel.key == key }

/** [key]'s row; null when not shown. */
fun List<LiveRow>.rowOf(key: String?): LiveRow? = indexOfKey(key).takeIf { it >= 0 }?.let(::get)

/** Pure Live TV screen rules (Spec 34 L7a): numbering, filters, guide matching, rows. */
object LiveTvModel {

    /**
     * Q6: a channel's number is its `tvg-chno` when set, else its position over all channels
     * (broadcaster preset first, then each source in source order, the source's own order within),
     * so numbers do not change with the filter, hiding or NSFW. The listable channels (enriched,
     * not lost, not NSFW, not hidden) keep that order, and so do lost ones ([Lineup.withLost]).
     * Each channel carries its guide shift ([Channel.guideShiftMs]: its own `tvg-shift`, else its
     * source's from [headerShifts], by source id). A channel the profile's [limit] does not allow is
     * left out once tagged (Spec 220 D10), so nothing derived from the lineup holds it.
     */
    fun lineup(
        all: List<Channel>,
        sourceIds: List<String>,
        meta: IptvMetadata?,
        hidden: Set<String>,
        headerShifts: Map<String, Long> = emptyMap(),
        limit: LiveChannelLimit = LiveChannelLimit.None
    ): Lineup {
        val sourceOrder = (listOf(LiveSourceManager.PRESET_ID) + sourceIds)
            .distinct()
            .withIndex()
            .associate { it.value to it.index }
        val ordered = all.sortedBy { sourceOrder[it.sourceId] ?: Int.MAX_VALUE }
        val numbers = HashMap<String, String>(ordered.size * 2)
        ordered.forEachIndexed { i, ch ->
            numbers[ch.key] = ch.channelNumber?.trim()?.ifEmpty { null } ?: (i + 1).toString()
        }
        val shifted = ordered.map { ch ->
            val shift = GuideShift.of(ch, headerShifts[ch.sourceId] ?: 0L)
            if (shift == 0L) ch else ch.copy(guideShiftMs = shift)
        }
        val shown = ChannelEnricher.enrich(shifted, meta).filter { !it.nsfw && it.key !in hidden }
        val withLost = ArrayList<Channel>(if (limit.limited) 0 else shown.size)
        val tagsByKey = HashMap<String, ChannelTags>(if (limit.limited) 0 else shown.size * 2)
        // Spec 143 P2: equal tags share one instance (most channels repeat a few country/category/language sets).
        // Keyed in order: Set equality ignores it, and the pickers' "Your channels" read the sets' order.
        val tagPool = HashMap<Triple<String, List<String>, List<String>>, ChannelTags>()
        val labels = HashMap<String, String>()
        for (ch in shown) {
            val names = categoryNames(ch)
            val tags = tags(ch, names)
            if (!limit.allows(ch.key, tickCategories(ch, tags, metaLoaded = meta != null))) continue
            withLost += ch
            tagsByKey[ch.key] = tagPool.getOrPut(Triple(tags.country, tags.categories.toList(), tags.languages.toList())) { tags }
            for (c in names) labels.putIfAbsent(c.lowercase(Locale.ROOT), c)
        }
        return Lineup(ChannelEnricher.listable(withLost), numbers, withLost, tagsByKey, labels, limit)
    }

    /**
     * The category keys of [ch] a channel limit's category tick may go by; null while iptv-org's data, which could
     * still change them, is not loaded (Spec 220 D10). That data never touches a channel without a tvg-id.
     */
    fun tickCategories(ch: Channel, tags: ChannelTags, metaLoaded: Boolean): Set<String>? =
        tags.categories.takeIf { metaLoaded || ChannelIdentity.normalizeTvgId(ch.tvgId) == null }

    /** [ch]'s picker values (enriched input); [names] = its [categoryNames]. */
    fun tags(ch: Channel, names: List<String> = categoryNames(ch)): ChannelTags = ChannelTags(
        country = ChannelIdentity.normalizeCountry(ch.country) ?: LiveTvFilter.NO_COUNTRY,
        categories = names.mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) }
            .ifEmpty { setOf(LiveTvFilter.OTHER) },
        languages = ch.languages.mapTo(LinkedHashSet()) { it.lowercase(Locale.ROOT) }
    )

    /**
     * [ch]'s categories as worded: iptv-org's (`news` -> "News"), else its playlist groups (already
     * split on `;`) minus blank and "Undefined". One home for rows ([LiveRow.category]) and pickers.
     */
    fun categoryNames(ch: Channel): List<String> =
        if (ch.categories.isNotEmpty()) {
            ch.categories.map { c -> c.replaceFirstChar(Char::uppercaseChar) }
        } else {
            ch.groups.map(String::trim).filter { it.isNotEmpty() && !it.equals(UNDEFINED_GROUP, ignoreCase = true) }
        }

    private const val UNDEFINED_GROUP = "Undefined"

    fun matches(browse: LiveTvFilter.Browse, tags: ChannelTags): Boolean =
        (browse.country == null || browse.country == tags.country) &&
            (browse.category == null || browse.category in tags.categories) &&
            (browse.language == null || browse.language in tags.languages)

    /** One picker's dimension: its values on a channel and the [LiveTvFilter.Browse] without it. */
    private enum class Facet(val fold: String?) {
        COUNTRY(LiveTvFilter.NO_COUNTRY), CATEGORY(LiveTvFilter.OTHER), LANGUAGE(null);

        fun values(tags: ChannelTags): Collection<String> = when (this) {
            COUNTRY -> listOf(tags.country)
            CATEGORY -> tags.categories
            LANGUAGE -> tags.languages
        }

        fun without(browse: LiveTvFilter.Browse): LiveTvFilter.Browse = when (this) {
            COUNTRY -> browse.copy(country = null)
            CATEGORY -> browse.copy(category = null)
            LANGUAGE -> browse.copy(language = null)
        }
    }

    /**
     * The three pickers' options for [browse] (Spec 38 Q1): each picker counts the listable channels
     * its two neighbours let through (faceted), so any value it lists gives a non-empty list.
     */
    fun pickers(lineup: Lineup, browse: LiveTvFilter.Browse, user: UserLists): Pickers {
        val listed = lineup.channels.mapNotNull { lineup.tags[it.key] }
        val mine = (user.favorites + user.recents).mapNotNull { lineup.tags[it.key] }
        fun picker(facet: Facet): Picker {
            val scope = facet.without(browse)
            val counts = HashMap<String, Int>()
            var all = 0
            for (t in listed) {
                if (!matches(scope, t)) continue
                all++
                for (v in facet.values(t)) counts.merge(v, 1, Int::plus)
            }
            val pinned = mine.flatMap(facet::values).distinct().filter { it != facet.fold && it in counts }
            val rest = (counts.keys - pinned.toSet()).sortedWith(
                compareBy<String> { it == facet.fold }.thenByDescending { counts.getValue(it) }.thenBy { it }
            )
            return Picker(
                pinned = pinned.map { PickerValue(it, counts.getValue(it)) },
                values = listOf(PickerValue(null, all)) + rest.map { PickerValue(it, counts.getValue(it)) }
            )
        }
        return Pickers(picker(Facet.COUNTRY), picker(Facet.CATEGORY), picker(Facet.LANGUAGE))
    }

    /**
     * The profile's [favorites] and [recents] (keys, newest first) that [lineup] still holds, lost
     * channels included (hidden and pruned ones drop out; L8-D4/D5). [ordered]: [favorites] are in the viewer's
     * own order (Spec 225 D2), else they are listed by number.
     */
    fun userLists(lineup: Lineup, favorites: List<String>, recents: List<String>, ordered: Boolean = false): UserLists {
        val byKey = lineup.withLost.associateBy { it.key }
        val favoriteKeys = favorites.toHashSet()
        return UserLists(
            favorites = if (ordered) favorites.mapNotNull(byKey::get) else lineup.withLost.filter { it.key in favoriteKeys },
            recents = recents.distinct().mapNotNull(byKey::get)
        )
    }

    /**
     * Guide sources in source order, id -> country: all [guideRefs] needs of the source list. An
     * Xtream login's own guide (Spec 109 S2.2) counts, country null: its channels match by tvg-id
     * (`epg_channel_id`) only, never by name.
     */
    fun guideCountries(sources: List<LiveSource>): List<Pair<String, String?>> = sources.mapNotNull {
        when (it.kind) {
            SourceKind.XMLTV -> it.id to it.country
            SourceKind.XTREAM -> it.id to null
            else -> null
        }
    }

    /** The guide each listable channel uses (D9 chain over every cached guide source). */
    fun guideRefs(
        channels: List<Channel>,
        guideCountries: List<Pair<String, String?>>,
        guides: Map<String, EpgSnapshot>,
        overrides: Map<String, EpgOverride>
    ): Map<String, EpgRef> = EpgMatcher.match(channels, epgSources(guideCountries, guides), overrides)

    /** The cached guides as match input, in source order (a guide not cached yet is left out). */
    fun epgSources(guideCountries: List<Pair<String, String?>>, guides: Map<String, EpgSnapshot>): List<EpgSource> =
        guideCountries.mapNotNull { (id, country) -> guides[id]?.let { EpgSource(id, country, it) } }

    fun filtered(lineup: Lineup, filter: LiveTvFilter, user: UserLists): List<Channel> = when (filter) {
        LiveTvFilter.Favorites -> user.favorites
        LiveTvFilter.Recents -> user.recents
        LiveTvFilter.ALL -> lineup.channels
        is LiveTvFilter.Browse -> lineup.channels.filter { ch -> lineup.tags[ch.key]?.let { matches(filter, it) } == true }
    }

    /** The Favorites and Recents pills' counts (the pickers count in [pickers]). */
    fun counts(user: UserLists): Map<LiveTvFilter, Int> =
        mapOf(LiveTvFilter.Favorites to user.favorites.size, LiveTvFilter.Recents to user.recents.size)

    /**
     * A channel name as rows show it (Spec 38 Q2'): without iptv-org's bracketed labels
     * (`[Geo-blocked]`, `[Not 24/7]`) and quality tags (`(720p)`, `(1080i)`, `(HD)`); the raw name
     * stays for matching. A name that is nothing but tags is kept as written.
     */
    fun displayName(name: String): String =
        name.replace(NAME_TAGS, " ").replace(SPACES, " ").trim().ifEmpty { name }

    // Every bracket escaped: Android's ICU regex is stricter than the JVM's (ke34 crash).
    private val NAME_TAGS = Regex("""\[[^\]]*\]|\((?:\d{3,4}[pi]|4K|UHD|FHD|HD|SD)\)""", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("""\s+""")

    /**
     * Zapping (Q3) and Next channel: the row [step] (+1 down the list, -1 up) from [key], wrapping,
     * passing over rows [skip] rejects (D16: unavailable or cooling channels). [key] not listed:
     * the first row going down, the last going up. Null when no other row qualifies.
     */
    fun zapRow(rows: List<LiveRow>, key: String?, step: Int, skip: (Channel) -> Boolean = { false }): LiveRow? {
        val n = rows.size
        val from = rows.indexOfKey(key)
        // Not listed: start just outside the list, so the first step lands on its first (or last) row.
        val start = if (from >= 0) from else if (step > 0) -1 else n
        val candidates = if (from >= 0) n - 1 else n
        for (k in 1..candidates) {
            val row = rows[Math.floorMod(start + step * k, n)]
            if (!skip(row.channel)) return row
        }
        return null
    }

    /** The row's category worded (D16): an iptv-org category id (`news` -> "News"), a playlist group as written. */
    fun categoryLabel(row: LiveRow): String? = row.category

    /** The row's "category · country" facts (D16); the country code as its English name (iptv-org's `uk` = GB). */
    fun facts(row: LiveRow): List<String> = listOfNotNull(categoryLabel(row), row.channel.country?.let(::countryName))

    /**
     * The tile's monogram when there is no logo: the initials of up to three words that start with
     * a letter ("Al Jazeera English" -> "AJE"), else the first three letters of the one word, else
     * (no word starts with a letter) the name's first two characters.
     */
    fun monogram(name: String): String {
        val words = name.split(NON_WORD).filter { it.firstOrNull()?.isLetter() == true }
        val mono = when {
            words.size >= 2 -> words.take(3).joinToString("") { it.take(1) }
            words.size == 1 -> words[0].take(3)
            else -> name.trim().take(2)
        }
        return mono.uppercase(Locale.ROOT)
    }

    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")

    /**
     * An iptv-org country code in the app language ("in" -> "India"; its `uk` is ISO `GB`); unknown codes as given,
     * upper-cased. `Locale.getDefault()` is the app language (`MainActivity.attachBaseContext`), as in
     * `languageCodeToName` (Spec 192 T1b.1).
     */
    fun countryName(code: String): String {
        val display = Locale.getDefault()
        val tag = display.toLanguageTag()
        // An in-app language switch starts the memo over, so it never keeps the old names.
        if (countryNamesTag != tag) {
            countryNames.clear()
            countryNamesTag = tag
        }
        countryNames[code]?.let { return it }
        val name = displayCountry(code, display)
        if (countryNames.size < MAX_COUNTRY_NAMES) countryNames[code] = name
        return name
    }

    /** [code]'s country in English, for names stored in `sources.json` (stored data stays language-free). */
    fun englishCountryName(code: String): String = displayCountry(code, Locale.ENGLISH)

    private fun displayCountry(code: String, display: Locale): String {
        val iso = if (code.equals("uk", ignoreCase = true)) "GB" else code.uppercase(Locale.ROOT)
        val locale = runCatching { Locale.Builder().setRegion(iso).build() }.getOrNull()
        return locale?.getDisplayCountry(display)?.ifBlank { iso } ?: iso
    }

    // Spec 179 P212: guide-less rows ask on every recomposition. Codes come from playlists, so the memo is bounded.
    private val countryNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var countryNamesTag: String? = null
    private const val MAX_COUNTRY_NAMES = 1024

    /**
     * An ISO 639-3 code in the app language ("ben" -> "Bengali", "fra" -> "French" in English); unknown codes as
     * given. Goes through the two-letter code where one exists: the JVM names `fra` or `zho` only that way.
     */
    fun languageName(code: String): String {
        val lower = code.lowercase(Locale.ROOT)
        val tag = ISO3_TO_ISO2[lower] ?: lower
        val display = Locale.getDefault()
        if (display.language == Locale.ENGLISH.language) ENGLISH_OVERRIDES[tag]?.let { return it }
        val locale = runCatching { Locale.Builder().setLanguage(tag).build() }.getOrNull() ?: return code
        return locale.getDisplayLanguage(display).takeIf { it.isNotBlank() && it != tag } ?: code
    }

    // English only: CLDR says "Bangla"; the approved mockup and the retired pill say Bengali.
    private val ENGLISH_OVERRIDES = mapOf("bn" to "Bengali")

    private val ISO3_TO_ISO2: Map<String, String> by lazy {
        Locale.getISOLanguages().mapNotNull { two ->
            runCatching { Locale.Builder().setLanguage(two).build().isO3Language }.getOrNull()?.let { it to two }
        }.toMap()
    }

    /**
     * Rows for [channels] at [nowMs]; a ref to a guide no longer cached reads as no guide. Lost
     * channels are never matched ([guideRefs] takes the listable ones), so they carry no programme.
     * [guideLoading]: the first match is still pending, so a guide-less row says so (Spec 115 D5).
     */
    fun rows(
        channels: List<Channel>,
        numbers: Map<String, String>,
        refs: Map<String, EpgRef>,
        guides: Map<String, EpgSnapshot>,
        nowMs: Long,
        favorites: Set<String> = emptySet(),
        guideLoading: Boolean = false
    ): LiveRows = LiveRows(LiveRows.Base(ShownChannels(channels), numbers, refs, guides, favorites, guideLoading), nowMs)

    /** One of [rows]' rows: [listed] at [nowMs]; [shownName] is [listed]'s. */
    internal fun row(
        listed: Channel,
        numbers: Map<String, String>,
        refs: Map<String, EpgRef>,
        guides: Map<String, EpgSnapshot>,
        nowMs: Long,
        favorites: Set<String>,
        guideLoading: Boolean,
        shownName: String
    ): LiveRow {
        val ref = refs[listed.key]
        val ch = withGuideLogo(listed, ref, guides)
        val snapshot = ref?.let { guides[it.epgSourceId] }
        val (now, next) = snapshot?.nowNext(ref.epgChannelId, nowMs, GuideShift.forGuide(ch, snapshot, ref.epgChannelId))
            ?: (null to null)
        val progress = now?.let { p ->
            ((nowMs - p.startMs).toFloat() / (p.stopMs - p.startMs).coerceAtLeast(1)).coerceIn(0f, 1f)
        }
        return LiveRow(
            ch, numbers[ch.key].orEmpty(), now, next,
            hasGuide = snapshot != null, progress = progress, favorite = ch.key in favorites,
            // Lost channels are never matched: they never wait for a guide.
            guideLoading = guideLoading && snapshot == null && !ch.lost,
            shownName = shownName
        )
    }

    /**
     * [ch] with its guide channel's XMLTV `<icon>` as the logo when the playlist gave none (Spec 94
     * T1; the playlist's logo always wins). Only an http(s) URL is taken from the untrusted guide.
     */
    fun withGuideLogo(ch: Channel, ref: EpgRef?, guides: Map<String, EpgSnapshot>): Channel {
        if (!ch.logo.isNullOrBlank() || ref == null) return ch
        val icon = guides[ref.epgSourceId]?.channels?.get(ref.epgChannelId)?.icon
            ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
            ?: return ch
        return ch.copy(logo = icon)
    }
}
