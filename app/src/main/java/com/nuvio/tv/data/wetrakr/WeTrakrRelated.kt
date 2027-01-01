package com.nuvio.tv.data.wetrakr

import android.util.Log
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.mdblist.mdbListImageUrl
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private const val TAG = "WeTrakrRelated"

/** TMDB's More like this count (`TmdbMetadataService.fetchMoreLikeThis`), as Simkl's. */
internal const val WETRAKR_RELATED_MAX_ITEMS = 12
private const val CACHE_TITLES = 64
private const val BACKDROP_SIZE = "w780"
private const val POSTER_SIZE = "w500"

/**
 * WeTrakr's similar titles for a detail page (Spec 166 W3b, mockups A6/F7; API Movies/Shows pages read 2026-12-03):
 * the title's WeTrakr id from `GET /media/external/{imdb|tmdb|tvdb}/{id}?type=movie|show`, then `GET
 * /{movies|shows}/{id}/similar?limit=`. Both are app-key reads (no sign-in sent), counted on the app key's allowance
 * ([quota], so a paused or turned-off key sends nothing), on [client], a [WeTrakrClient] of their own so a running sync
 * never delays the page. Titles are named as the projection names them (IMDb > `tmdb:` > `tvdb:`); one with none is
 * left out. Any failure gives an empty list, never cached (the caller then shows TMDB's list); a title WeTrakr does not
 * know (404) is cached empty. Cancellation is rethrown.
 */
class WeTrakrRelated(
    private val client: WeTrakrClient,
    private val quota: WeTrakrQuota,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val cache = object : LinkedHashMap<String, List<MetaPreview>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MetaPreview>>?) = size > CACHE_TITLES
    }

    /** Up to [maxItems] titles similar to [itemId] (a Nuvio content id: `tt...`, `tmdb:N`, `tvdb:N`) of [itemType]. */
    suspend fun related(itemId: String, itemType: String, maxItems: Int = WETRAKR_RELATED_MAX_ITEMS): List<MetaPreview> =
        withContext(dispatcher) {
            val type = if (isWeTrakrMovieType(itemType)) WeTrakrMediaType.MOVIE else WeTrakrMediaType.SHOW
            val lookup = weTrakrLookup(itemId) ?: return@withContext emptyList()
            val key = "${type.name}|${lookup.first}|${lookup.second}|$maxItems"
            synchronized(cache) { cache[key] }?.let { return@withContext it }
            val items = try {
                fetch(type, lookup, maxItems)
            } catch (failure: IOException) {
                // Not set up, paused, unreachable, refused or an unreadable reply. The body is never logged (KT-JSON-04).
                Log.w(TAG, "WeTrakr similar titles not loaded: ${failure.javaClass.simpleName}")
                return@withContext emptyList()
            }
            synchronized(cache) { cache[key] = items }
            items
        }

    private suspend fun fetch(type: WeTrakrMediaType, lookup: Pair<String, String>, maxItems: Int): List<MetaPreview> {
        val found = call(
            WeTrakrRequest(WeTrakrHttpMethod.GET, "/media/external/${lookup.first}/${lookup.second}", mapOf("type" to type.lookupType))
        ) ?: return emptyList()
        val id = weTrakrMediaId(found.body) ?: return emptyList()
        val similar = call(
            WeTrakrRequest(WeTrakrHttpMethod.GET, "/${type.section}/$id/similar", mapOf("limit" to maxItems.toString()))
        ) ?: return emptyList()
        return weTrakrSimilarTitles(similar.body, type, maxItems)
    }

    /** The answer, or null for a 404 (WeTrakr does not know the title); anything else refused throws. */
    private suspend fun call(request: WeTrakrRequest): WeTrakrResponse? = try {
        client.execute(
            request,
            accessToken = null,
            beforeSend = { quota.checkAvailable(null) },
            onAnswer = { response, failure ->
                response?.let { quota.record(null, it.headers) }
                failure?.let { quota.recordFailure(null, it) }
            }
        )
    } catch (failure: WeTrakrApiException) {
        if (failure.status == 404) null else throw failure
    }
}

private val WeTrakrMediaType.lookupType: String get() = if (this == WeTrakrMediaType.MOVIE) "movie" else "show"

/** The id WeTrakr can look up for a Nuvio content id: IMDb, else TMDB, else TVDB; null for anything else. */
internal fun weTrakrLookup(itemId: String): Pair<String, String>? {
    val ids = parseTrackingExternalIds(itemId)
    return ids.imdb?.takeIf(WETRAKR_IMDB_ID::matches)?.let { "imdb" to it }
        ?: ids.tmdb?.takeIf { it > 0 }?.let { "tmdb" to it.toString() }
        ?: ids.tvdb?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { "tvdb" to it.toString() }
}

/** The lookup's media object id; null when the reply carries none (a changed shape reads as "not known"). */
internal fun weTrakrMediaId(body: String): Long? {
    val root = try {
        weTrakrJson.parseToJsonElement(body) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    return (root["id"] as? JsonPrimitive)?.takeIf { it !is JsonNull }
        ?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }?.takeIf { it > 0 }
}

/**
 * The similar list's media objects as More like this cards (TMDB's card shape: a landscape backdrop, else the poster).
 * A row of the other type, or one Nuvio cannot name or title, is skipped; an unreadable reply throws.
 */
internal fun weTrakrSimilarTitles(body: String, type: WeTrakrMediaType, maxItems: Int): List<MetaPreview> {
    val rows = weTrakrRows(body)
    val entries = decodeWeTrakrListEntries(rows, type)
    // Keyed by the id read as the entries read it (a number or a numeric string).
    val backdrops = rows.associate { row ->
        val id = (row["id"] as? JsonPrimitive)?.takeIf { it !is JsonNull }
            ?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }?.takeIf { it > 0 }
        id to ((row["backdrop_path"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull)
    }
    return entries.mapNotNull { entry ->
        val id = entry.ids.contentId() ?: return@mapNotNull null
        val name = entry.title?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val backdrop = mdbListImageUrl(backdrops[entry.ids.wetrakr], BACKDROP_SIZE)
        val poster = mdbListImageUrl(entry.posterPath, POSTER_SIZE)
        MetaPreview(
            id = id,
            type = if (type == WeTrakrMediaType.MOVIE) ContentType.MOVIE else ContentType.SERIES,
            name = name,
            poster = backdrop ?: poster,
            posterShape = PosterShape.LANDSCAPE,
            background = backdrop,
            logo = null,
            description = null,
            releaseInfo = entry.year?.toString(),
            imdbRating = null,
            genres = emptyList(),
            imdbId = entry.ids.imdb,
            landscapePoster = backdrop,
            rawPosterUrl = poster
        )
    }.distinctBy { it.id }.take(maxItems)
}
