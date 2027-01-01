package com.nuvio.tv.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.nuvio.tv.domain.model.ContentRatingCap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer

@Serializable
data class CatalogResponseDto(
    @SerialName("metas") val metas: List<MetaPreviewDto?> = emptyList()
)

@Serializable
data class MetaPreviewDto(
    @SerialName("id") val id: String? = null,
    @SerialName("type") val type: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("poster") val poster: String? = null,
    @SerialName("posterShape") val posterShape: String? = null,
    @SerialName("background") val background: String? = null,
    @SerialName("logo") val logo: String? = null,
    @SerialName("description") val description: String? = null,
    @SerialName("releaseInfo") val releaseInfo: String? = null,
    @SerialName("imdbRating") val imdbRating: String? = null,
    @SerialName("genres") val genres: List<String>? = null,
    @SerialName("runtime") val runtime: String? = null,
    @SerialName("status") val status: String? = null,
    @SerialName("released") val released: String? = null,
    @SerialName("country") val country: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    /** AIOMetadata's TMDB id for the row (number or string; Spec 168 H2), read by [tmdbIdOrNull]. */
    @SerialName("_tmdbId") val tmdbId: JsonElement? = null,
    /** AIOMetadata's TMDB keyword names for the row (Spec 168 H1), read by [keywordNamesOrNull]. */
    @SerialName("keywords") val keywords: JsonElement? = null,
    @SerialName("slug") val slug: String? = null,
    @SerialName("landscapePoster") val landscapePoster: String? = null,
    @SerialName("_rawPosterUrl") val rawPosterUrl: String? = null,
    @SerialName("director") val director: JsonElement? = null,
    @SerialName("writer") val writer: JsonElement? = null,
    @SerialName("writers") val writers: JsonElement? = null,
    @SerialName("links") val links: List<MetaLinkDto>? = null,
    @SerialName("trailers") val trailers: List<MetaTrailerDto>? = null,
    @SerialName("behaviorHints") val behaviorHints: MetaBehaviorHintsDto? = null,
    @SerialName("trailerStreams") val trailerStreams: List<TrailerStreamDto>? = null,
    @SerialName("app_extras")
    @Serializable(with = CatalogAppExtrasSerializer::class)
    val appExtras: CatalogAppExtrasDto? = null
)

/**
 * The `app_extras` fields a catalog item needs (Spec 64 K1a, Spec 102). Deliberately not [AppExtrasDto]:
 * catalog items also carry the full cast/directors/writers lists (K0: ~2 MB across the household
 * Home pool vs 39 KB for certification alone), which would be decoded for every item and
 * re-encoded into the catalog disk cache. Unknown keys are dropped by the wire Json.
 * [certifications] is dropped beside a known US [certification] it does not overrule (see [readCertifications]).
 */
@Serializable
data class CatalogAppExtrasDto(
    @SerialName("certification") val certification: String? = null,
    @SerialName("certifications") val certifications: Map<String, String>? = null
)

/**
 * Untrusted addon input: keeps only a string `certification` and the [readCertifications] map, and
 * turns any other shape (a non-object app_extras, a numeric or array certification) into an empty
 * object, so one odd item never fails the whole catalog decode. Runs on disk-cache decodes too.
 */
internal object CatalogAppExtrasSerializer :
    JsonTransformingSerializer<CatalogAppExtrasDto>(CatalogAppExtrasDto.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val extras = element as? JsonObject ?: return JsonObject(emptyMap())
        val certification = (extras["certification"] as? JsonPrimitive)?.takeIf { it.isString }
        val certifications = readCertifications(extras["certifications"], certification?.content)
        return JsonObject(
            buildMap {
                certification?.let { put("certification", it) }
                certifications?.let { map -> put("certifications", JsonObject(map.mapValues { JsonPrimitive(it.value) })) }
            }
        )
    }
}

/**
 * The addon's `app_extras.certifications` (country -> code, Spec 102) as a map, or null when:
 * - [certification] is a known US code the boards do not overrule (R1 + Spec 167 A): the map would
 *   change nothing, so it costs no memory or disk cache. A map whose own US entry decides is kept, as
 *   that entry is the only copy of the code;
 * - the value is not an object, any entry is not a string, a code or key is over
 *   [MAX_CERTIFICATION_LENGTH] chars, or the map has over [MAX_CERTIFICATIONS] entries: dropping one
 *   entry could drop the strictest board, so a bad entry costs the whole map. With no known US code the
 *   title is then unknown (fail closed); beside one, the US code decides unchecked.
 * A JSON-null entry is dropped. Shared by catalog items and metas.
 */
internal fun readCertifications(element: JsonElement?, certification: String?): Map<String, String>? {
    val us = ContentRatingCap.tierOf(certification)
    if (us != null && !ContentRatingCap.canBeOverruled(us)) return null
    val entries = element as? JsonObject ?: return null
    if (entries.size > MAX_CERTIFICATIONS) return null
    val map = LinkedHashMap<String, String>()
    for ((country, value) in entries) {
        if (value is JsonNull) continue
        val code = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (code.length > MAX_CERTIFICATION_LENGTH || country.length > MAX_CERTIFICATION_LENGTH) return null
        map[country] = code
    }
    return map.takeIf { it.isNotEmpty() && (us == null || ContentRatingCap.boardsOverrule(us, it) != null) }
}

/** [MetaPreviewDto.tmdbId] as a positive id, or null for any other shape (untrusted addon input). */
internal fun MetaPreviewDto.tmdbIdOrNull(): Int? =
    (tmdbId as? JsonPrimitive)?.content?.trim()?.toIntOrNull()?.takeIf { it > 0 }

/**
 * [MetaPreviewDto.keywords] as names, or null (the title then waits for its TMDB tags): null also for any
 * other shape, an entry that is not a string, a name over [MAX_KEYWORD_LENGTH] chars or over [MAX_KEYWORDS]
 * entries, since a list missing an entry could let a title through on less than its tags (fail closed).
 * Blank names are dropped; an empty list is null (no tags is not "clean").
 */
internal fun MetaPreviewDto.keywordNamesOrNull(): List<String>? {
    val entries = keywords as? JsonArray ?: return null
    if (entries.size > MAX_KEYWORDS) return null
    val names = ArrayList<String>(entries.size)
    for (entry in entries) {
        val name = (entry as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (name.length > MAX_KEYWORD_LENGTH) return null
        name.trim().takeIf { it.isNotEmpty() }?.let(names::add)
    }
    return names.takeIf { it.isNotEmpty() }
}

private const val MAX_KEYWORDS = 200
private const val MAX_KEYWORD_LENGTH = 100
private const val MAX_CERTIFICATIONS = 80
private const val MAX_CERTIFICATION_LENGTH = 32
