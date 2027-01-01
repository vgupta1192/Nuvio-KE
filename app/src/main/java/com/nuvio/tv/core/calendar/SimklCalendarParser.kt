package com.nuvio.tv.core.calendar

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale

/** Simkl's two episode feeds. A `has_time: false` date is midnight of the air day in [homeZone]. */
internal enum class SimklCalendarFeed(val homeZone: ZoneId) {
    TV(ZoneId.of("America/New_York")),

    /** Its episodes carry no season: the number is the one Simkl gives within that title (Spec 203 L5-11). */
    ANIME(ZoneId.of("Asia/Tokyo"))
}

/**
 * Streaming parser for Simkl's `https://data.simkl.in/calendar/v2/tv.json` and `anime.json` feeds.
 *
 * The live payload is a wrapper `{"calendar": [...], "metadata": {"<simkl_id>": {...}}}` (~2.2 MB
 * uncompressed). Decoding via [decodeFromStream] avoids materializing the raw JSON string in RAM
 * alongside the decoded objects.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object SimklCalendarParser {

    const val HORIZON_PAST_DAYS: Long = 1L
    const val HORIZON_FUTURE_DAYS: Long = 33L

    /**
     * Bumped whenever a parse rule changes what an entry means, so caches from the old rule stop
     * counting as fresh ([CalendarCacheSnapshot.parseVersion]). 1: exact UTC midnight is a real
     * air time (Spec 193 D1). 2: `has_time: false` is a day with no time (Spec 203 L5-02).
     * 3: the anime feed is read too (Spec 203 L5-11).
     */
    const val PARSE_VERSION: Int = 3

    private const val BUFFER_BYTES: Int = 64 * 1024
    private const val ANIME_TYPE_MOVIE = "movie"

    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        coerceInputValues = true
    }

    /**
     * Streams and filters [input] into normalized [SimklCalendarEntry] items within the
     * `[yesterday, +33 days]` UTC horizon relative to [nowEpochMs]. Specials are dropped, and so are
     * the films the anime feed lists as an episode 1.
     *
     * Throws [kotlinx.serialization.SerializationException] or [java.io.IOException] on malformed
     * or unreadable input so callers can apply backoff without overwriting a good cached snapshot.
     */
    fun parse(input: InputStream, nowEpochMs: Long, feed: SimklCalendarFeed): List<SimklCalendarEntry> {
        val payload = json.decodeFromStream(
            RawSimklCalendarPayload.serializer(),
            input.buffered(BUFFER_BYTES)
        )

        val todayUtc = Instant.ofEpochMilli(nowEpochMs).atZone(ZoneOffset.UTC).toLocalDate()
        val minDate = todayUtc.minusDays(HORIZON_PAST_DAYS)
        val maxDate = todayUtc.plusDays(HORIZON_FUTURE_DAYS)

        val result = ArrayList<SimklCalendarEntry>(payload.calendar.size)
        for (raw in payload.calendar) {
            val simklId = raw.simklId ?: continue
            val meta = payload.metadata[simklId.toString()] ?: continue
            if (meta.animeType == ANIME_TYPE_MOVIE) continue
            val showTitle = meta.title?.trim()?.takeIf { it.isNotEmpty() } ?: continue

            val imdbId = normalizeImdbId(meta.ids?.imdb)
            val tmdbId = parseTmdbId(meta.ids?.tmdb)
            if (imdbId == null && tmdbId == null) continue

            val rawEpisode = raw.episode ?: continue
            if (rawEpisode.season == null && feed == SimklCalendarFeed.TV) continue
            if (rawEpisode.season != null && rawEpisode.season <= 0) continue
            val episode = rawEpisode.episode?.takeIf { it > 0 } ?: continue

            val parsedDate = parseAirDate(raw.date, raw.hasTime, feed.homeZone) ?: continue
            if (parsedDate.airDate.isBefore(minDate) || parsedDate.airDate.isAfter(maxDate)) {
                continue
            }

            result += SimklCalendarEntry(
                simklId = simklId,
                imdbId = imdbId,
                tmdbId = tmdbId,
                showTitle = showTitle,
                posterPath = meta.poster?.trim()?.takeIf { it.isNotEmpty() },
                fanartPath = meta.fanart?.trim()?.takeIf { it.isNotEmpty() },
                season = rawEpisode.season.takeIf { feed == SimklCalendarFeed.TV },
                episode = episode,
                episodeTitle = rawEpisode.title?.trim()?.takeIf { it.isNotEmpty() },
                airInstantEpochMs = parsedDate.airInstantEpochMs,
                airDateIso = parsedDate.airDate.toString(),
                hasAirTime = parsedDate.airInstantEpochMs != null
            )
        }
        return result
    }

    private fun normalizeImdbId(raw: String?): String? {
        val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (normalized.length <= 2 || !normalized.startsWith("tt")) return null
        for (i in 2 until normalized.length) {
            if (!normalized[i].isDigit()) return null
        }
        return normalized
    }

    private fun parseTmdbId(raw: JsonPrimitive?): Long? {
        if (raw == null || raw is JsonNull) return null
        return raw.contentOrNull?.trim()?.toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Parses Simkl's ISO-8601 `date` string.
     *
     * Simkl documents `date` as an air instant, always UTC ("convert to the user's local timezone
     * for display"), so every timestamp, exact UTC midnight included, is a real air time: Jeopardy!
     * at 7 pm ET is `T00:00:00Z` of the next UTC day (Spec 193 D1). The exception is
     * [hasTime] `false`: the timestamp is then a placeholder, midnight of the air day in
     * [homeZone], and only that day is real. A bare `YYYY-MM-DD` (never seen in the feed;
     * parsed defensively) has no air time either.
     */
    private fun parseAirDate(raw: String?, hasTime: Boolean?, homeZone: ZoneId): ParsedAirDate? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            when {
                trimmed.contains('T') || trimmed.contains('t') -> {
                    val instant = OffsetDateTime.parse(trimmed).toInstant()
                    if (hasTime == false) {
                        ParsedAirDate(airDate = instant.atZone(homeZone).toLocalDate(), airInstantEpochMs = null)
                    } else {
                        ParsedAirDate(
                            airDate = instant.atOffset(ZoneOffset.UTC).toLocalDate(),
                            airInstantEpochMs = instant.toEpochMilli()
                        )
                    }
                }

                else -> ParsedAirDate(airDate = LocalDate.parse(trimmed), airInstantEpochMs = null)
            }
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** [airInstantEpochMs] is `null` when only the day is known. */
    private data class ParsedAirDate(
        val airDate: LocalDate,
        val airInstantEpochMs: Long?
    )

    @Serializable
    private data class RawSimklCalendarPayload(
        val calendar: List<RawCalendarEntry>,
        val metadata: Map<String, RawShowMetadata>
    )

    @Serializable
    private data class RawCalendarEntry(
        @SerialName("simkl_id")
        val simklId: Long? = null,
        val date: String? = null,
        @SerialName("has_time")
        val hasTime: Boolean? = null,
        @SerialName("finale_type")
        val finaleType: Int? = null,
        val episode: RawEpisode? = null
    )

    @Serializable
    private data class RawEpisode(
        val season: Int? = null,
        val episode: Int? = null,
        val title: String? = null,
        val runtime: Int? = null,
        val url: String? = null
    )

    @Serializable
    private data class RawShowMetadata(
        val title: String? = null,
        val poster: String? = null,
        val fanart: String? = null,
        @SerialName("anime_type")
        val animeType: String? = null,
        val ids: RawShowIds? = null
    )

    @Serializable
    private data class RawShowIds(
        @SerialName("simkl_id")
        val simklId: Long? = null,
        val imdb: String? = null,
        val tmdb: JsonPrimitive? = null,
        val tvdb: JsonPrimitive? = null
    )
}
