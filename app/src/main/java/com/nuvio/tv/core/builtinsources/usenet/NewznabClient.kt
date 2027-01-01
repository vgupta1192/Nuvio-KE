package com.nuvio.tv.core.builtinsources.usenet

import android.content.Context
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.di.identityHeadersInterceptor
import com.nuvio.tv.core.network.access.AccessHeaderInterceptor
import com.nuvio.tv.core.network.dns.AppDns
import com.nuvio.tv.core.network.executeCancellable
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Requests to the indexer are paused until [until] (epoch ms) because it reported a limit. */
class IndexerCooldownException(val until: Long) : IllegalStateException("Indexer limit reached")

/** An indexer's last passed check and its pause, epoch ms (0 = none): [NewznabClient.status]. */
data class IndexerStatus(val checkedAt: Long, val pausedUntil: Long)

/** The indexer answered an HTTP error with no Newznab error that says more. */
class IndexerHttpException(val code: Int) : IllegalStateException("Indexer HTTP $code")

/**
 * True when the indexer refused the search itself (Newznab 200-203, an HTTP 4xx), which asking again would not change;
 * not a timeout, an unreachable indexer, a server error, a pause, an auth failure, 408 or 429.
 */
internal fun isSearchRejection(e: Exception): Boolean = e is NewznabUnsupportedSearchException ||
    (e is IndexerHttpException && e.code in 400..499 && e.code !in setOf(401, 403, 408, 429))

/**
 * Spec 163 U2: asks the user's Newznab indexers (NM `NewznabClient`, dev `b3f8f6d03`). Keys ride query strings, so its
 * own client: no logging, no disk cache, built on first use (Z4). Every failure is a typed category ([IOException] for
 * an unreachable indexer, the Newznab and indexer exceptions); no message holds a URL, key or body. Searches never
 * download an NZB. Episode and season-pack searches are separate calls: the caller runs them side by side (U3).
 */
@Singleton
class NewznabClient internal constructor(
    httpClient: () -> OkHttpClient,
    private val states: NewznabIndexerStates,
    private val now: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        httpClient = ::newznabHttpClient,
        states = NewznabIndexerStates({ File(context.cacheDir, STATE_FILE) }, System::currentTimeMillis),
        now = System::currentTimeMillis,
    )

    private val client by lazy(httpClient)

    /** Season results by search URL, memory only (the URLs hold the key): one season search serves its episodes. */
    private val seasons = object : LinkedHashMap<String, Pair<Long, List<UsenetRelease>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<UsenetRelease>>>) = size > MAX_SEASONS
    }

    /** Caps rarely change and cost an API hit: cached [CAPS_TTL_MS]; [live] skips the cache and any pause. */
    suspend fun capabilities(indexer: NewznabIndexer, live: Boolean = false): NewznabCapabilities = withContext(io) {
        val endpoint = endpointOf(indexer)
        val key = NewznabIndexerStates.keyOf(indexer)
        val cached = states.get(key)?.caps
        val fetchedAt = states.get(key)?.capsFetchedAt ?: 0
        if (!live && cached != null && now() - fetchedAt < CAPS_TTL_MS) return@withContext cached
        val caps = try {
            request(key, NewznabProtocol.apiUrl(endpoint, indexer.apiKey, "caps").build(), ignoreCooldown = live, parse = NewznabProtocol::capabilities)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An expired copy still describes the indexer better than a failed search.
            if (!live && cached != null) return@withContext cached else throw e
        }
        states.update(key) { it.copy(caps = caps, capsFetchedAt = now()) }
        caps
    }

    /**
     * The movie, or the series episode, of [request]: up to [results] items, checked against the
     * request ([NewznabProtocol.matches]), passworded ones dropped. Null when this indexer can't search it (no id its caps
     * take and no title). Throws on a failed first page.
     */
    suspend fun search(
        indexer: NewznabIndexer,
        request: UsenetSearchRequest,
        caps: NewznabCapabilities,
        results: Int = DEFAULT_RESULTS,
    ): List<UsenetRelease>? = withContext(io) {
        val url = NewznabProtocol.searchUrl(endpointOf(indexer), indexer.apiKey, request, caps) ?: return@withContext null
        val idSearch = NewznabProtocol.isIdSearch(url)
        pages(indexer, request, caps, results, wholeSeason = false).filter { NewznabProtocol.matches(it, request, idSearch) }
    }

    /**
     * A series episode's season search by id: the season packs and the episode's numbered releases an indexer filed
     * without the episode, which an episode search never returns. Null when the indexer can't search a season by id.
     * Cached [SEASON_TTL_MS]; an indexer that rejects season searches is remembered as empty for that time.
     */
    suspend fun seasonPacks(
        indexer: NewznabIndexer,
        request: UsenetSearchRequest,
        caps: NewznabCapabilities,
        results: Int = DEFAULT_RESULTS,
    ): List<UsenetRelease>? = withContext(io) {
        val url = NewznabProtocol.searchUrl(endpointOf(indexer), indexer.apiKey, request, caps, wholeSeason = true) ?: return@withContext null
        val cacheKey = "$url#$results"
        val cached = synchronized(seasons) { seasons[cacheKey] }?.takeIf { now() - it.first < SEASON_TTL_MS }?.second
        val releases = cached?.map { it.copy(indexerName = indexer.name) } ?: run {
            val read = try {
                pages(indexer, request, caps, results, wholeSeason = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isSearchRejection(e)) emptyList() else throw e
            }
            synchronized(seasons) { seasons[cacheKey] = now() to read }
            read
        }
        releases.filter { NewznabProtocol.matches(it, request, idSearch = true, requireNumbering = true) }
    }

    /**
     * Checks the endpoint and the key with live requests (U4's Test). Caps alone prove nothing about the key (often
     * public); a one-result search uses it. A search refused for its parameters still means the key was taken. A pass
     * lifts the pause that was there before it (the user just saw the indexer answer), never one its own answers set:
     * the old pause is lifted first, so only theirs can stand; a failed check puts the old one back. A pass records its
     * time ([status]).
     */
    suspend fun verify(indexer: NewznabIndexer): Unit = withContext(io) {
        val key = NewznabIndexerStates.keyOf(indexer)
        val pausedBefore = states.get(key)?.blockedUntil ?: 0
        if (pausedBefore != 0L) states.update(key) { it.copy(blockedUntil = 0) }
        try {
            capabilities(indexer, live = true)
            val endpoint = endpointOf(indexer)
            val latest = NewznabProtocol.apiUrl(endpoint, indexer.apiKey, "search").setQueryParameter("limit", "1").build()
            request(key, latest, ignoreCooldown = true, parse = NewznabProtocol::requireSearchAnswer)
            states.update(key) { it.copy(checkedAt = now()) }
        } catch (e: Throwable) {
            if (pausedBefore != 0L) states.update(key) { it.copy(blockedUntil = maxOf(it.blockedUntil, pausedBefore)) }
            throw e
        }
    }

    /**
     * What the TV's list shows for [indexer] (U4): when [verify] last passed and until when it is paused, both epoch ms,
     * 0 = never / not paused. Reads the state file; sends no request.
     */
    suspend fun status(indexer: NewznabIndexer): IndexerStatus = withContext(io) {
        val state = states.get(NewznabIndexerStates.keyOf(indexer))
        IndexerStatus(
            checkedAt = state?.checkedAt ?: 0,
            pausedUntil = state?.blockedUntil?.takeIf { it > now() } ?: 0,
        )
    }

    /**
     * Reads up to [results] items (1 to [MAX_RESULTS]) in at most [MAX_PAGES] pages, each an API hit. The reported total
     * says whether to ask for the next page; without one, a full page does. The offset moves by the items received, so a
     * short page skips nothing. An empty page, a page seen before or one with nothing new ends it (some indexers ignore
     * offsets). A failed first page throws; a later one keeps what was read.
     */
    private suspend fun pages(
        indexer: NewznabIndexer,
        request: UsenetSearchRequest,
        caps: NewznabCapabilities,
        results: Int,
        wholeSeason: Boolean,
    ): List<UsenetRelease> {
        require(results in 1..MAX_RESULTS) { "Invalid fetch limit" }
        val endpoint = endpointOf(indexer)
        val key = NewznabIndexerStates.keyOf(indexer)
        val limit = caps.limit.coerceIn(1, NewznabProtocol.MAX_PAGE)
        val releases = mutableListOf<UsenetRelease>()
        val seenUrls = hashSetOf<String>()
        val seenPages = hashSetOf<String>()
        var offset = 0
        var asked = 0
        while (offset < results && asked++ < MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            val pageSize = minOf(limit, results - offset)
            val url = NewznabProtocol.searchUrl(endpoint, indexer.apiKey, request, caps, offset, wholeSeason) ?: break
            val page = try {
                request(key, url.newBuilder().setQueryParameter("limit", pageSize.toString()).build()) { xml ->
                    NewznabProtocol.releases(xml, endpoint, indexer.name) to sha256(xml)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (offset == 0) throw e else break
            }
            val (found, fingerprint) = page
            if (found.items == 0 || !seenPages.add(fingerprint)) break
            val fresh = found.releases.filter { seenUrls.add(it.nzbUrl) }
            if (found.releases.isNotEmpty() && fresh.isEmpty()) break
            releases += fresh.take(pageSize).filterNot { it.passworded }
            val shortPage = found.items < pageSize
            offset += found.items.coerceAtMost(pageSize)
            if (found.total?.let { offset >= it } ?: shortPage) break
        }
        return releases
    }

    /**
     * One GET. A paused indexer is skipped without a request; a 429, a spent quota or a "0 left" header pauses it
     * ([cooldown]) so later searches don't spend requests that can only fail.
     */
    private suspend fun <T> request(key: String, url: HttpUrl, ignoreCooldown: Boolean = false, parse: (String) -> T): T {
        val blockedUntil = states.get(key)?.blockedUntil ?: 0
        if (!ignoreCooldown && blockedUntil > now()) throw IndexerCooldownException(blockedUntil)
        val response = get(url)
        val retryAfter = retryAfterMs(response.headers["Retry-After"])
        if (response.code == 429) throw cooldown(key, retryAfter?.coerceAtMost(MAX_THROTTLE_MS) ?: THROTTLE_MS)
        try {
            if (response.code !in 200..299) {
                NewznabProtocol.throwIfKnownError(response.body)
                if (response.code == 401 || response.code == 403) throw NewznabAuthException()
                throw IndexerHttpException(response.code)
            }
            val parsed = parse(response.body)
            // Indexers announce a spent daily quota before they start refusing.
            if (left(response.headers, API_LEFT_HEADERS) == 0 || left(response.headers, GRABS_LEFT_HEADERS) == 0) cooldown(key, EXHAUSTED_MS)
            return parsed
        } catch (_: NewznabQuotaException) {
            throw cooldown(key, retryAfter?.coerceAtMost(MAX_QUOTA_MS) ?: QUOTA_MS)
        }
    }

    private class IndexerResponse(val code: Int, val headers: Headers, val body: String)

    /** On [io] (every public call is). Body capped at [MAX_XML_BYTES]; OkHttp's failure text (it names the host) stays here. */
    private suspend fun get(url: HttpUrl): IndexerResponse {
        val call = client.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
        return try {
            call.executeCancellable { response ->
                val source = response.body.source()
                source.request(MAX_XML_BYTES + 1)
                if (source.buffer.size > MAX_XML_BYTES) throw NewznabResponseException()
                IndexerResponse(response.code, response.headers, source.readByteArray().toString(Charsets.UTF_8))
            }
        } catch (_: IOException) {
            throw IOException("Could not reach indexer")
        }
    }

    private fun left(headers: Headers, names: List<String>): Int? =
        names.firstNotNullOfOrNull { headers[it]?.trim()?.toIntOrNull() }?.coerceAtLeast(0)

    /** Extends, never shortens, a pause: concurrent refusals must not undercut each other. */
    private fun cooldown(key: String, durationMs: Long): IndexerCooldownException {
        states.update(key) { it.copy(blockedUntil = maxOf(it.blockedUntil, now() + durationMs)) }
        return IndexerCooldownException(states.get(key)?.blockedUntil ?: (now() + durationMs))
    }

    private fun retryAfterMs(value: String?): Long? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        text.toLongOrNull()?.let { return if (it > 0) it.coerceAtMost(MAX_QUOTA_MS / 1000) * 1000 else null }
        return runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now() }
            .getOrNull()?.takeIf { it > 0 }
    }

    private fun endpointOf(indexer: NewznabIndexer): HttpUrl = indexer.endpoint() ?: throw IllegalArgumentException("Invalid indexer URL")

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    internal companion object {
        /** F3: 200 results per search by default, 100 per page. */
        const val DEFAULT_RESULTS = 200
        const val MAX_XML_BYTES = 4L * 1024 * 1024
        const val CAPS_TTL_MS = 7L * 24 * 3600 * 1000
        const val THROTTLE_MS = 60_000L
        const val MAX_THROTTLE_MS = 15 * 60_000L
        const val QUOTA_MS = 30 * 60_000L
        /** No pause an indexer asks for lasts past a day. */
        const val MAX_QUOTA_MS = 24 * 3600_000L
        /** Results and pages per search: each page is an API hit against a daily quota. */
        const val MAX_RESULTS = 1000
        const val MAX_PAGES = 10
        const val EXHAUSTED_MS = 15 * 60_000L
        const val SEASON_TTL_MS = 2 * 3600_000L
        const val MAX_SEASONS = 50
        /** In `cacheDir`: caps and pauses, no secret. */
        const val STATE_FILE = "usenet_indexers.json"
        val API_LEFT_HEADERS = listOf("X-RateLimit-Daily-Remaining", "x-api-remaining")
        val GRABS_LEFT_HEADERS = listOf("X-DNZBLimit-Daily-Remaining", "x-grab-remaining")
    }
}

/**
 * The indexers' client: private DNS (AppDns), KE's identity headers and a saved site's access headers (Spec 97, for an
 * indexer behind an access gate); no cache and no logging interceptor (keys in query strings). F3: 25 s per call.
 */
internal fun newznabHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .dns(AppDns)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .callTimeout(25, TimeUnit.SECONDS)
    .addInterceptor(identityHeadersInterceptor())
    .addNetworkInterceptor(AccessHeaderInterceptor)
    .build()
