package com.nuvio.tv.core.artwork

import android.content.Context
import android.util.Log
import coil3.ImageLoader
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.core.posters.RatingPosterFailure
import com.nuvio.tv.core.posters.ratingPosterFailureOf
import com.nuvio.tv.core.tmdb.TmdbApiKeySource
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbArtwork
import com.nuvio.tv.data.remote.api.TmdbArtworkResponse
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.address
import com.nuvio.tv.domain.artwork.canonicalLanguage
import com.nuvio.tv.domain.artwork.isImdbId
import com.nuvio.tv.domain.artwork.metaHubKind
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.ResponseBody
import okio.Buffer
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the sources are asked about. [imdbId] and [tmdbId] are any the caller knows, not only the title's own; [kind]
 * is null for plain `anime`. [automatic] and [own] are addresses by type: what the app draws by itself (a rating
 * poster included) and what the title's addon sent. [appLanguage] is any language tag of the app.
 * An [imdbId] of another form reads as none: an addon may send anything there.
 */
class ArtworkRequest(
    val kind: TitleKind?,
    imdbId: String?,
    val tmdbId: Int?,
    val automatic: Map<ArtworkType, String>,
    val own: Map<ArtworkType, String>,
    val appLanguage: String
) {
    val imdbId: String? = imdbId?.takeIf(::isImdbId)
}

/** [sources]: those that can answer for this title. [needsTmdbKey]: TMDB could too, if a key were set (D17). */
data class ArtworkSourceList(val sources: List<ArtworkSource>, val needsTmdbKey: Boolean)

/** A source's answer: its [images] by type, best first, and the types it did not answer for (offer a retry). */
data class ArtworkAnswer(
    val images: Map<ArtworkType, List<ArtworkImage>>,
    val unanswered: Set<ArtworkType> = emptySet()
)

internal enum class PictureCheck { LOADED, MISSING, NO_ANSWER }

/** Loads a picture to learn whether it exists; MetaHub has no other way to say. */
internal fun interface ArtworkPictureLoader {
    suspend fun check(address: String): PictureCheck
}

/** Asks the picture sources (Spec 211 P8). Keeps nothing: the caller holds the answers while Details is open. */
@Singleton
class ArtworkSources internal constructor(
    private val tmdbApi: TmdbApi,
    private val apiKeys: TmdbApiKeySource,
    private val json: Json,
    private val pictures: ArtworkPictureLoader,
    private val ioDispatcher: CoroutineDispatcher
) {
    @Inject
    constructor(
        tmdbApi: TmdbApi,
        apiKeys: TmdbApiKeySource,
        json: Json,
        @ApplicationContext context: Context,
        imageLoader: Lazy<ImageLoader>
    ) : this(tmdbApi, apiKeys, json, CoilPictureLoader(context, imageLoader), Dispatchers.IO)

    suspend fun sourcesFor(request: ArtworkRequest): ArtworkSourceList {
        val onTmdb = request.imdbId != null || (request.tmdbId != null && request.kind != null)
        val hasKey = onTmdb && apiKeys.key().isNotBlank()
        return ArtworkSourceList(
            sources = buildList {
                if (hasKey) add(ArtworkSource.TMDB)
                if (request.metaHubPick() != null) add(ArtworkSource.METAHUB)
                if (ownImages(request).isNotEmpty()) add(ArtworkSource.OWN)
            },
            needsTmdbKey = onTmdb && !hasKey
        )
    }

    /** Asking again after a missing answer is the same call. */
    suspend fun ask(source: ArtworkSource, request: ArtworkRequest): ArtworkAnswer = when (source) {
        ArtworkSource.TMDB -> askTmdb(request)
        ArtworkSource.METAHUB -> askMetaHub(request)
        ArtworkSource.OWN -> ArtworkAnswer(ownImages(request))
    }

    private suspend fun askTmdb(request: ArtworkRequest): ArtworkAnswer = withContext(ioDispatcher) {
        try {
            val key = apiKeys.key()
            val title = tmdbTitle(request, key) ?: return@withContext NOTHING
            val response = when (title.kind) {
                TitleKind.MOVIE -> tmdbApi.getMovieArtwork(title.id, key)
                TitleKind.TV -> tmdbApi.getTvArtwork(title.id, key)
            }
            response.errorBody()?.close()
            if (response.code() == 404) return@withContext NOTHING
            val text = response.body()?.use(::readCapped) ?: return@withContext NO_ANSWER
            tmdbImages(json.decodeFromString<TmdbArtworkResponse>(text), request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            noTmdbAnswer(e)
        } catch (e: SerializationException) {
            noTmdbAnswer(e)
        }
    }

    /** The class name only: a decoder's message quotes the body, a network one can hold the address with its key. */
    private fun noTmdbAnswer(e: Exception): ArtworkAnswer {
        Log.w(TAG, "TMDB artwork not read: ${e.javaClass.simpleName}")
        return NO_ANSWER
    }

    private class TmdbTitle(val kind: TitleKind, val id: Int)

    /**
     * Null = TMDB does not know the title. Asked here and not through TmdbService, whose null can also mean that TMDB
     * did not answer. An IMDb id names one title, so when TMDB lists it under the other kind that is still the title.
     */
    private suspend fun tmdbTitle(request: ArtworkRequest, key: String): TmdbTitle? {
        if (request.tmdbId != null && request.kind != null) return TmdbTitle(request.kind, request.tmdbId)
        val response = tmdbApi.findByExternalId(request.imdbId ?: return null, key)
        if (response.code() == 404) return null
        val found = response.body() ?: throw IOException("find answered ${response.code()}")
        val movie = found.movieResults?.firstOrNull()?.let { TmdbTitle(TitleKind.MOVIE, it.id) }
        val tv = found.tvResults?.firstOrNull()?.let { TmdbTitle(TitleKind.TV, it.id) }
        return if (request.kind == TitleKind.TV) tv ?: movie else movie ?: tv
    }

    private suspend fun askMetaHub(request: ArtworkRequest): ArtworkAnswer = coroutineScope {
        val pick = request.metaHubPick() ?: return@coroutineScope NOTHING
        val checks = ArtworkType.entries
            .filter { metaHubKind(it) != null && pick.imageKey !in request.shownKeys(it) }
            .map { type -> async { type to pictures.check(checkNotNull(pick.address(type, ArtworkSize.TILE))) } }
            .awaitAll()
        ArtworkAnswer(
            images = checks.filter { it.second == PictureCheck.LOADED }
                .associate { (type, _) -> type to listOf(ArtworkImage(pick, ArtworkLanguage.Unknown)) },
            unanswered = checks.filter { it.second == PictureCheck.NO_ANSWER }.mapTo(HashSet()) { it.first }
        )
    }

    private companion object {
        const val TAG = "ArtworkSources"
        val NOTHING = ArtworkAnswer(emptyMap())
        val NO_ANSWER = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
    }
}

private fun ArtworkRequest.metaHubPick(): ArtworkPick.MetaHub? = imdbId?.let(ArtworkPick::metaHub)

/** The addon's image, only where the app draws something else by itself. */
private fun ownImages(request: ArtworkRequest): Map<ArtworkType, List<ArtworkImage>> =
    request.own
        .filter { (type, address) ->
            val automatic = request.automatic[type]
            // The same picture can come in another size.
            val key = pictureOf(address, type)?.imageKey
            address.isNotBlank() && address != automatic &&
                (key == null || automatic == null || key != pictureOf(automatic, type)?.imageKey)
        }
        .mapValues { (_, address) -> listOf(ArtworkImage(ArtworkPick.Own, ArtworkLanguage.Unknown, ownAddress = address)) }

/** The TMDB and MetaHub pictures Automatic and the addon's tile already show, in whatever size. */
private fun ArtworkRequest.shownKeys(type: ArtworkType): Set<String> =
    listOfNotNull(automatic[type], own[type]).mapNotNullTo(HashSet()) { pictureOf(it, type)?.imageKey }

/** The picture a TMDB or MetaHub address of a [type] picture shows, its language not known; null for any other address. */
internal fun pictureOf(address: String, type: ArtworkType): ArtworkPick? {
    val url = address.toHttpUrlOrNull() ?: return null
    val parts = url.pathSegments
    return when (url.host) {
        // /t/p/<size>/<file>
        "image.tmdb.org" -> parts.getOrNull(3)?.let { ArtworkPick.tmdb("/$it", null) }
        // /<kind>/<size>/<tt id>/img; the first host redirects to the second.
        "images.metahub.space", "live.metahub.space" ->
            parts.getOrNull(2)?.takeIf { parts[0] == metaHubKind(type) }?.let(ArtworkPick::metaHub)
        else -> null
    }
}

private fun tmdbImages(response: TmdbArtworkResponse, request: ArtworkRequest): ArtworkAnswer {
    val backdrops = response.backdrops.orEmpty().mapNotNull(::checkedImage)
    val byType = mapOf(
        ArtworkType.BACKDROP to backdrops,
        // TMDB has no landscape posters: a backdrop with a language tag is one, its title is drawn on it.
        ArtworkType.LANDSCAPE to backdrops.filter { it.language is ArtworkLanguage.Tagged },
        ArtworkType.POSTER to response.posters.orEmpty().mapNotNull(::checkedImage),
        ArtworkType.LOGO to response.logos.orEmpty().mapNotNull(::checkedImage)
    )
    val language = canonicalLanguage(request.appLanguage)
    return ArtworkAnswer(
        byType.mapValues { (type, images) ->
            val shown = request.shownKeys(type)
            val offered = images.distinctBy { it.pick.imageKey }.filterNot { it.pick.imageKey in shown }
            // Sorted before the cut, so the cut drops the least wanted ones.
            sortArtwork(offered, type, ArtworkSort.BEST_MATCH, language).take(MAX_IMAGES_PER_TYPE)
        }
    )
}

/** Null for anything not in TMDB's own form (P5); such an entry is dropped alone. */
private fun checkedImage(image: TmdbArtwork): ArtworkImage? {
    // TMDB writes "no language" as null; `xx` is its code for the same.
    val tag = image.iso6391?.takeUnless { it.isBlank() || it == "xx" }
    val language = tag?.let { canonicalLanguage(it) ?: return null }
    val pick = ArtworkPick.tmdb(image.filePath ?: return null, language) ?: return null
    if (image.width !in SIDES || image.height !in SIDES) return null
    return ArtworkImage(
        pick = pick,
        language = language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText,
        width = image.width,
        height = image.height,
        likes = likes(image)
    )
}

/** The average, pulled down while few voted: TMDB lists single 10.0 votes next to pictures 38 people rated. */
private fun likes(image: TmdbArtwork): Double {
    val votes = (image.voteCount ?: 0).coerceAtLeast(0)
    val average = image.voteAverage?.takeIf { it.isFinite() }?.coerceIn(0.0, 10.0) ?: 0.0
    return average * votes / (votes + VOTES_FOR_HALF_WEIGHT)
}

/** [body] as text when it is at most [TMDB_ARTWORK_MAX_BYTES]; never reads past the cap (KT-JSON-03). */
private fun readCapped(body: ResponseBody): String {
    val buffer = Buffer()
    while (buffer.size <= TMDB_ARTWORK_MAX_BYTES) {
        if (body.source().read(buffer, TMDB_ARTWORK_MAX_BYTES + 1 - buffer.size) == -1L) return buffer.readUtf8()
    }
    throw IOException("TMDB artwork answer over the cap")
}

/** Through the app's own loader, so the tile then draws from its disk cache. */
private class CoilPictureLoader(
    private val context: Context,
    private val imageLoader: Lazy<ImageLoader>
) : ArtworkPictureLoader {
    override suspend fun check(address: String): PictureCheck = pictureCheckOf(
        imageLoader.get().execute(
            ImageRequest.Builder(context).data(address).memoryCachePolicy(CachePolicy.DISABLED).build()
        )
    )
}

/** "No such picture" and bytes that are no picture are an answer; everything else is none. */
internal fun pictureCheckOf(result: ImageResult): PictureCheck = when {
    result !is ErrorResult -> PictureCheck.LOADED
    ratingPosterFailureOf(result.throwable) == RatingPosterFailure.TERMINAL -> PictureCheck.MISSING
    else -> PictureCheck.NO_ANSWER
}

private val SIDES = 1..20_000
private const val MAX_IMAGES_PER_TYPE = 300
private const val VOTES_FOR_HALF_WEIGHT = 5
/** The largest measured answer (834 pictures) is 139 KB. */
private const val TMDB_ARTWORK_MAX_BYTES = 4L * 1024 * 1024
