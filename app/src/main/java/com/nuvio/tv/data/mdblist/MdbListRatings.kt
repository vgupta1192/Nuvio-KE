package com.nuvio.tv.data.mdblist

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The detail page's MDBList scores (Spec 105 S4, D1/D3/D7; mockup v3 B2, C1): one `GET /{imdb|tmdb}/{movie|show}/{id}/`
 * per title with the profile's one key, through [MdbListSession] (the daily pause refuses it unsent, D5). Scores are the
 * same for every user, so answers are kept app-wide in [MdbListRatingsCache] for [MdbListRatingsCache.TTL_MS], with the
 * same reply's `age_rating` (Spec 190). Every answer is kept, one with no score or age too, so a title MDBList knows
 * little about costs one call per [MdbListRatingsCache.TTL_MS]. A title with no IMDb or TMDB id, or a failure, gives
 * null and nothing is kept.
 */
class MdbListRatings(private val session: MdbListSession, private val cache: MdbListRatingsCache) {

    /** Cached scores (served while paused too), else one call. Throws what the session throws (signed out, paused, unreachable). */
    suspend fun scores(profileId: Int, itemId: String, itemType: String): MdbListScores? =
        title(profileId, itemId, itemType)?.scores?.takeIf { it.values.isNotEmpty() }

    /**
     * Spec 190: the title's `age_rating`, only for a profile with its own key (D4): without one nothing is read, the
     * app-wide cache included. Throws what the session throws.
     */
    suspend fun ageRating(profileId: Int, itemId: String, itemType: String): Int? {
        if (!ageTyped(itemType) || session.currentKey(profileId) == null) return null
        return title(profileId, itemId, itemType)?.ageRating
    }

    /** One title's answer in [cachedAgeRatings]: a fresh cached reply's age (null = none), nothing fresh cached, or never askable. */
    sealed interface CachedAge {
        data class Known(val age: Int?) : CachedAge
        data object Miss : CachedAge
        /** An id or type MDBList cannot look up: a call would not help. */
        data object Unavailable : CachedAge
    }

    /**
     * Spec 190 D5: [ageRating] of each of [titles] (id to type) from the cache only, never a call. The key is read once
     * for all of them (Spec 217 X1-05) and again at the end: null when the profile has none (D4) or it changed meanwhile.
     */
    suspend fun cachedAgeRatings(
        profileId: Int,
        titles: Collection<Pair<String, String>>
    ): Map<Pair<String, String>, CachedAge>? {
        val key = session.currentKey(profileId) ?: return null
        val ages = titles.associateWith { (itemId, itemType) -> cachedAge(itemId, itemType) }
        return ages.takeIf { session.currentKey(profileId) == key }
    }

    private suspend fun cachedAge(itemId: String, itemType: String): CachedAge {
        if (!ageTyped(itemType)) return CachedAge.Unavailable
        val title = lookup(itemId, itemType) ?: return CachedAge.Unavailable
        return cache.get(title.cacheKey)?.let { CachedAge.Known(it.ageRating) } ?: CachedAge.Miss
    }

    private suspend fun title(profileId: Int, itemId: String, itemType: String): MdbListTitleRatings? {
        val title = lookup(itemId, itemType) ?: return null
        cache.get(title.cacheKey)?.let { return it }
        val reply = try {
            session.call(profileId, MdbListRequest(MdbListHttpMethod.GET, title.path)).body
        } catch (e: MdbListApiException) {
            // A title MDBList does not know is an answer too (no score, no age): kept, so it costs one call per TTL.
            if (e.status != 404) throw e
            cache.put(title.cacheKey, NOT_FOUND)
            return NOT_FOUND
        }
        val parsed = parseMdbListTitle(reply) ?: return null
        cache.put(title.cacheKey, parsed)
        return parsed
    }

    private companion object {
        val NOT_FOUND = MdbListTitleRatings(MdbListScores(emptyMap()))

        /**
         * Ages decide visibility, so only a plain `movie` or `series` asks: [lookup] sends any other type (`anime`, `tv`)
         * to `/show/`, and a `tmdb:` id there may name a different title (TMDB film and TV ids are separate).
         */
        fun ageTyped(itemType: String): Boolean = itemType.trim().lowercase() in setOf("movie", "series")
    }

    /** A title's cache key (`movie:tt...` / `show:tmdb:...`) and request path: by IMDb id, else TMDB id, else none. */
    private class Lookup(val cacheKey: String, val path: String)

    private fun lookup(itemId: String, itemType: String): Lookup? {
        if (isMdbListUnmatchable(itemId)) return null
        val target = MdbListLibraryTarget.of(itemId, itemType)
        val type = if (target.isMovie) "movie" else "show"
        val imdb = target.ids.imdb?.takeIf(MDBLIST_IMDB_ID::matches)
        if (imdb != null) return Lookup("$type:$imdb", "/imdb/$type/$imdb/")
        val tmdb = target.ids.tmdb ?: return null
        return Lookup("$type:tmdb:$tmdb", "/tmdb/$type/$tmdb/")
    }
}

/**
 * B2's eight sources in its default order; [max] bounds a plausible value (anything outside is dropped). Brand names,
 * not translated: [panelName] in B2's panel, [lineLabel] on C1's line.
 */
enum class MdbListRatingSource(val max: Double, val panelName: String, val lineLabel: String) {
    IMDB(10.0, "IMDb", "IMDb"),
    TOMATOES(100.0, "Rotten Tomatoes", "Tomatoes"),
    POPCORN(100.0, "Popcornmeter", "Popcorn"),
    METACRITIC(100.0, "Metacritic", "Metacritic"),
    LETTERBOXD(5.0, "Letterboxd", "Letterboxd"),
    TMDB(100.0, "TMDB", "TMDB"),
    TRAKT(100.0, "Trakt", "Trakt"),
    MAL(10.0, "MyAnimeList", "MAL")
}

/** One title's scores by source (only those MDBList has). */
@Serializable
data class MdbListScores(val values: Map<MdbListRatingSource, Double>)

/** One title's MDBList answer as cached: its [scores] (possibly none) and its `age_rating` (Spec 190; null = none). */
@Serializable
data class MdbListTitleRatings(val scores: MdbListScores, val ageRating: Int? = null)

/**
 * `ratings[]` {source, value, score} as upstream NuvioTV reads it (`MDBListRatingDtos.toRatings`): popcorn/audience is
 * the Popcornmeter, myanimelist/mal MyAnimeList; Letterboxd from `score` / 20 when present (its 0-100 form), else
 * `value`. The first row per source wins; an unknown source or an out-of-range value is left out; no `ratings` array
 * is no score. `age_rating` only as a JSON integer (a string, fraction or null is none). Null for a reply that is not
 * an object.
 */
internal fun parseMdbListTitle(reply: String): MdbListTitleRatings? {
    val root = try {
        mdbListJson.parseToJsonElement(reply) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null
    val age = (root["age_rating"] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.intOrNull
    return MdbListTitleRatings(parseScores(root["ratings"] as? JsonArray), age)
}

private fun parseScores(rows: JsonArray?): MdbListScores {
    rows ?: return MdbListScores(emptyMap())
    val values = linkedMapOf<MdbListRatingSource, Double>()
    rows.forEach { element ->
        val row = element as? JsonObject ?: return@forEach
        val source = when ((row["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()) {
            "imdb" -> MdbListRatingSource.IMDB
            "tomatoes" -> MdbListRatingSource.TOMATOES
            "popcorn", "audience", "tomatoesaudience" -> MdbListRatingSource.POPCORN
            "metacritic" -> MdbListRatingSource.METACRITIC
            "letterboxd" -> MdbListRatingSource.LETTERBOXD
            "tmdb" -> MdbListRatingSource.TMDB
            "trakt" -> MdbListRatingSource.TRAKT
            "myanimelist", "mal" -> MdbListRatingSource.MAL
            else -> return@forEach
        }
        if (source in values) return@forEach
        val raw = row["value"].number()
        val value = if (source == MdbListRatingSource.LETTERBOXD) row["score"].number()?.div(20.0) ?: raw else raw
        if (value != null && value.isFinite() && value >= 0.0 && value <= source.max) values[source] = value
    }
    return MdbListScores(values)
}

private fun JsonElement?.number(): Double? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

/**
 * App-wide disk cache of scores (`filesDir/mdblist_sync/ratings.json`; excluded from backups with its folder), loaded
 * once, kept in memory, saved at most every [SAVE_DELAY_MS]. Entries older than [TTL_MS] are not served and are
 * dropped on save; at most [MAX_ENTRIES] are kept (newest first). An unreadable file starts empty, a pre-Spec 190 file
 * (entries without `title`) included, and is replaced on the next save.
 */
class MdbListRatingsCache(
    private val file: File,
    private val io: CoroutineDispatcher,
    scope: CoroutineScope,
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    @Serializable
    internal data class Entry(val title: MdbListTitleRatings, val storedAt: Long)

    private val lock = Mutex()
    private var entries: MutableMap<String, Entry>? = null
    private val saves = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in saves) {
                delay(SAVE_DELAY_MS)
                // Memory is trimmed with the file, so both stay within TTL_MS and MAX_ENTRIES.
                val snapshot = lock.withLock { entries?.let(::fresh)?.also { entries = it.toMutableMap() } } ?: continue
                withContext(io) { write(snapshot) }
            }
        }
    }

    suspend fun get(key: String): MdbListTitleRatings? = lock.withLock {
        val entry = loaded()[key] ?: return@withLock null
        entry.title.takeIf { entry.isFresh(nowEpochMs()) }
    }

    suspend fun put(key: String, title: MdbListTitleRatings) {
        lock.withLock { loaded()[key] = Entry(title, nowEpochMs()) }
        saves.trySend(Unit)
    }

    private suspend fun loaded(): MutableMap<String, Entry> =
        entries ?: (withContext(io) { read() } ?: mutableMapOf()).also { entries = it }

    private fun fresh(all: Map<String, Entry>): Map<String, Entry> {
        val now = nowEpochMs()
        return all.entries.filter { it.value.isFresh(now) }
            .sortedByDescending { it.value.storedAt }
            .take(MAX_ENTRIES)
            .associate { it.key to it.value }
    }

    private fun Entry.isFresh(now: Long): Boolean = now - storedAt in 0 until TTL_MS

    private fun read(): MutableMap<String, Entry>? {
        if (!file.isFile) return null
        return try {
            mdbListJson.decodeFromString(CACHE_SERIALIZER, file.readText()).toMutableMap()
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            // SerializationException included.
            null
        }
    }

    private fun write(snapshot: Map<String, Entry>) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(mdbListJson.encodeToString(CACHE_SERIALIZER, snapshot))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: IOException) {
            // A cache: the next save tries again; a missing file only costs calls.
        }
    }

    internal companion object {
        /** Upstream's 12 h (scores move slowly; a day's browsing stays within the free allowance). */
        const val TTL_MS = 12L * 60 * 60 * 1_000
        const val SAVE_DELAY_MS = 5_000L
        const val MAX_ENTRIES = 2_000
        private val CACHE_SERIALIZER = MapSerializer(String.serializer(), Entry.serializer())
    }
}
