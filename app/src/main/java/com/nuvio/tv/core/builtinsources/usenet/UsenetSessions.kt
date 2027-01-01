package com.nuvio.tv.core.builtinsources.usenet

import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.di.appUserAgent
import com.nuvio.tv.core.player.UsenetLiveStats
import com.nuvio.tv.core.player.UsenetServerStats
import com.nuvio.tv.core.player.UsenetSession
import com.nuvio.tv.core.player.UsenetSessionException
import com.nuvio.tv.core.player.UsenetSessionException.Reason
import com.nuvio.tv.core.player.UsenetSubtitle
import com.nuvio.tv.core.network.executeCancellable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Spec 163 U3b (NM `UsenetSidecar.openLocked`/`releaseSessionLocked`): opens a listed release in the engine and hands back
 * the player's URL. One session plays at a time: a new open keeps the playing one until it succeeds, then the engine
 * drops it, so a failed source switch leaves the old source playing. The engine runs only while a session is open or
 * opening: a failed open with nothing playing, and the release of the playing session, stop it at once (no idle engine).
 * Leaving the app stops it too, a playing session included (the engine's foreground watcher, F5): U3c opens again on
 * return.
 *
 * Dial policy (the engine checks every dial it makes, `network.go`): private addresses are allowed only for a release
 * whose indexer is itself on this network or this TV and whose download link is on the indexer's own host (NZBHydra2 and
 * Prowlarr serve their downloads themselves) (`allowPrivateNetwork`). News servers stay public: beside such an indexer
 * each one must resolve to public addresses only, and one that resolves only to private addresses is refused up front
 * beside a public indexer (the engine would refuse its dials as an unplayable release). A public indexer's download link on
 * a private address is refused here, before the engine starts. Lookups use this TV's DNS, as the engine (built with cgo)
 * does (Spec 97 D22).
 *
 * Builds nothing until the first open (Z4): the loopback client is lazy, no `init`, no scope.
 */
@Singleton
class UsenetSessions internal constructor(
    private val accounts: suspend (profileId: Int) -> AccountRead?,
    private val releases: UsenetReleases,
    private val engine: UsenetEngine,
    httpClient: () -> OkHttpClient,
    private val resolve: (String) -> Array<InetAddress>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(sources: BuiltInSources, releases: UsenetReleases, engine: UsenetEngine) :
        this(sources::usenetAccounts, releases, engine, ::loopbackHttpClient, InetAddress::getAllByName)

    private val client by lazy(httpClient)

    /**
     * [servers]: the open's news servers in request order (the diagnostics' `providers[].server` indexes them), host and
     * role only (no login kept past the open).
     */
    internal class Open(
        val id: String,
        val endpoint: UsenetEngineEndpoint,
        val session: UsenetSession,
        val servers: List<ServerLabel> = emptyList(),
    )

    /** A session's news server as the stats panel names it; [backup] = above the lowest priority among the open's. */
    internal class ServerLabel(val host: String, val backup: Boolean)

    /** One open at a time: the engine refuses a second concurrent open (409). */
    private val opens = Mutex()

    /** Guards [current] and [opening]; never held across a suspension or the engine's lock. */
    private val state = Any()
    private var current: Open? = null
    private var opening = false

    /**
     * Opens [handle] (a row's `usenet://` target) for [profileId]; [season] and [episode] pick the file in a series release.
     * Throws [UsenetSessionException]. Cancelling it cancels the engine request; a session the engine made all the same is
     * deleted (and the engine stopped when nothing plays).
     */
    suspend fun open(profileId: Int, handle: String, season: Int?, episode: Int?): UsenetSession = opens.withLock {
        // Set before anything suspends: a release just before this open must not stop the engine it is about to use.
        synchronized(state) { opening = true }
        var started = false
        var endpoint: UsenetEngineEndpoint? = null
        var made: Open? = null
        try {
            val release = releases.get(handle)?.takeIf { it.profileId == profileId } ?: throw refused(Reason.NOT_FOUND)
            val setup = when (val read = accounts(profileId)) {
                null -> throw refused(Reason.DISABLED)
                is AccountRead.Ready -> read.accounts
                else -> throw refused(Reason.SETUP)
            }
            val indexer = setup.indexers.firstOrNull { NewznabIndexerStates.keyOf(it) == release.indexerKey }
                ?: throw refused(Reason.NOT_FOUND)
            if (setup.servers.isEmpty()) throw refused(Reason.SETUP)
            val allowPrivate = dialPolicy(indexer, release.nzbUrl, setup.servers)
            started = true
            endpoint = try {
                engine.start(profileId)
            } catch (e: UsenetEngineException) {
                throw refused(
                    when (e.reason) {
                        UsenetEngineException.Reason.DISABLED -> Reason.DISABLED
                        UsenetEngineException.Reason.MISSING -> Reason.ENGINE_MISSING
                        UsenetEngineException.Reason.START_FAILED -> Reason.ENGINE_FAILED
                        UsenetEngineException.Reason.BACKGROUND -> Reason.BACKGROUND
                    },
                )
            }
            val previous = synchronized(state) { current }?.takeIf { it.endpoint === endpoint }
            val body = openRequest(previous?.id, release, setup.servers, season, episode, endpoint.lowMemory, allowPrivate)
            val opened = withContext(io) {
                post(endpoint, body).let { Open(it.id, it.endpoint, it.session, labelsOf(setup.servers)) }.also { made = it }
            }
            // Nothing suspends from here on: once recorded, the session reaches the caller (a result dropped at a
            // dispatch would leave a session no one releases).
            currentCoroutineContext().ensureActive()
            synchronized(state) {
                current = opened
                opening = false
            }
            // The engine already dropped every session but the one playing (keepSessionId); this ends that one.
            previous?.let { delete(it) }
            opened.session
        } catch (e: Throwable) {
            // A session the engine made but no caller got (a cancel after its answer): end it.
            made?.let { delete(it) }
            // Refused before the engine was asked: the playing session is untouched (a release meanwhile left the stop to
            // us). Else only a session on this very engine still plays: one on an engine that died or was stopped is gone.
            val idle = synchronized(state) {
                opening = false
                val playing = if (started) endpoint != null && current?.endpoint === endpoint else current != null
                if (!playing) current = null
                !playing
            }
            if (idle) withContext(NonCancellable) { engine.stop() }
            throw if (e is Exception && e !is CancellationException && e !is UsenetSessionException) refused(Reason.ENGINE_FAILED) else e
        }
    }

    /**
     * The player that played [url] is done with it (U3c: `onCleared`, a switch away from Usenet). Only the session [url]
     * names: an older player leaving after a newer one opened ends nothing. Returns at once; the engine stops on a thread
     * of its own unless a session opened meanwhile.
     */
    fun release(url: String) {
        synchronized(state) {
            if (current?.session?.url != url) return
            current = null
        }
        engine.stopWhenIdle { synchronized(state) { current == null && !opening } }
    }

    /**
     * Whether [url] names the session open now on a running engine (U3c): false once the engine stopped (leaving the app
     * stops it, F5) or another session replaced it, so the player opens its release again.
     */
    fun isLive(url: String): Boolean =
        synchronized(state) { current?.session?.url == url } && engine.isRunning()

    /**
     * Spec 163 U5: the live session's counters for the stats panel (`GET /sessions/<id>/diagnostics`, the engine token;
     * [STATS_TIMEOUT_MS] so a busy engine never holds a poll). Null for any URL but the live session's, a stopped engine,
     * a failed or malformed answer. Never throws but a cancel.
     */
    suspend fun liveStats(url: String): UsenetLiveStats? {
        val open = synchronized(state) { current?.takeIf { it.session.url == url } } ?: return null
        if (!engine.isRunning()) return null
        val request = Request.Builder().url("${open.endpoint.baseUrl}/sessions/${open.id}/diagnostics")
            .header("Authorization", "Bearer ${open.endpoint.token}")
            .get()
            .build()
        val answer = try {
            withContext(io) {
                client.newCall(request).apply { timeout().timeout(STATS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                    .executeCancellable { response ->
                        if (response.isSuccessful) response.body?.let { readBounded(it.byteStream()) } else null
                    }
            }
        } catch (e: IOException) {
            null
        } ?: return null
        return parseStats(answer, open.servers)
    }

    private suspend fun dialPolicy(indexer: NewznabIndexer, nzbUrl: String, servers: List<NewsServer>): Boolean {
        val indexerHost = indexer.endpoint()?.host ?: throw refused(Reason.SETUP)
        val nzbHost = nzbUrl.toHttpUrlOrNull()?.host ?: throw refused(Reason.UNPLAYABLE)
        return withContext(io) {
            val local = nzbHost.equals(indexerHost, ignoreCase = true) &&
                addresses(indexerHost)?.let { all -> all.isNotEmpty() && all.all(::isPrivate) } == true
            servers.forEach { server ->
                val all = addresses(server.host.removePrefix("[").removeSuffix("]"))
                val refuse = if (local) {
                    // The engine would allow private dials to the news servers too: each must be shown public.
                    all.isNullOrEmpty() || all.any { !NntpServerTester.allowed(it, allowPrivate = false) }
                } else {
                    !all.isNullOrEmpty() && all.none { NntpServerTester.allowed(it, allowPrivate = false) }
                }
                if (refuse) throw refused(Reason.PRIVATE_NETWORK)
            }
            // Unresolvable: the engine's own dial check stands.
            if (!local && addresses(nzbHost)?.any { !NntpServerTester.allowed(it, allowPrivate = false) } == true) {
                throw refused(Reason.PRIVATE_NETWORK)
            }
            local
        }
    }

    /** Null when the name does not resolve now. */
    private suspend fun addresses(host: String): List<InetAddress>? =
        try {
            runInterruptible { resolve(host).toList() }
        } catch (e: IOException) {
            null
        }

    private suspend fun post(endpoint: UsenetEngineEndpoint, body: JsonObject): Open {
        val request = Request.Builder().url("${endpoint.baseUrl}/sessions")
            .header("Authorization", "Bearer ${endpoint.token}")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return client.newCall(request).executeCancellable { response ->
            if (!response.isSuccessful) throw refused(failureOf(response.code, response.header("X-Usenet-Failure")))
            val answer = response.body?.let { readBounded(it.byteStream()) } ?: throw refused(Reason.ENGINE_FAILED)
            parseOpen(answer, endpoint) ?: throw refused(Reason.ENGINE_FAILED)
        }
    }

    /** Fire and forget, never suspends: the engine also drops it at the next open (keepSessionId) or when it stops. */
    private fun delete(open: Open) {
        val request = Request.Builder().url("${open.endpoint.baseUrl}/sessions/${open.id}")
            .header("Authorization", "Bearer ${open.endpoint.token}")
            .delete()
            .build()
        client.newCall(request).apply { timeout().timeout(DELETE_TIMEOUT_S, TimeUnit.SECONDS) }.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    internal companion object {
        private val JSON = "application/json".toMediaType()
        private val SESSION_ID = Regex("[0-9a-f]{48}")
        private const val ANSWER_MAX = 256 * 1024
        private const val DELETE_TIMEOUT_S = 2L
        private const val SUBTITLES_MAX = 128
        private const val STATS_TIMEOUT_MS = 800L
        private const val COUNT_MAX = 1L shl 40
        private const val FAILURE_MAX = 64

        private fun refused(reason: Reason) = UsenetSessionException(reason)

        /** The engine's answer to a failed open (`server.go`): its message is never read. */
        fun failureOf(code: Int, failure: String?): Reason = when {
            failure == "provider" || failure?.startsWith("provider-") == true -> Reason.PROVIDER
            code == 409 -> Reason.BUSY
            code == 422 -> Reason.UNPLAYABLE
            else -> Reason.ENGINE_FAILED
        }

        /** The open request (engine `server.go` `OpenRequest`). NZB fetch settings follow NM's defaults. */
        fun openRequest(
            keepSessionId: String?,
            release: ListedRelease,
            servers: List<NewsServer>,
            season: Int?,
            episode: Int?,
            lowMemory: Boolean,
            allowPrivateNetwork: Boolean,
        ): JsonObject = buildJsonObject {
            // Present and empty: the engine keeps no other session; else only the playing one survives this open.
            put("keepSessionId", keepSessionId.orEmpty())
            // The link holds the indexer's key, so profiles of one account share a cached NZB (NM: some indexers refuse
            // a repeat download for 24 h).
            put("cacheScope", "unscoped")
            put("nzbUrl", release.nzbUrl)
            putJsonArray("servers") { servers.forEach { add(JsonPrimitive(serverUrl(it))) } }
            if (season != null && episode != null) {
                put("season", season)
                put("episode", episode)
            }
            putJsonObject("headers") { put("User-Agent", appUserAgent()) }
            putJsonObject("config") {
                put("profile", if (lowMemory) "low-memory" else "balanced")
                put("allowPrivateNetwork", allowPrivateNetwork)
                put("cacheNzb", true)
                put("fastNzbFetch", true)
                put("fastMkvStartup", true)
            }
        }

        /** `nntp(s)://user:pass@host:port/<connections>?priority=N` (engine `config.go`), the login percent-encoded. */
        fun serverUrl(server: NewsServer): String {
            val host = server.host.let { if (':' in it && !it.startsWith("[")) "[$it]" else it }
            val login = server.username?.takeIf { it.isNotEmpty() }?.let { user ->
                encode(user) + (server.password?.takeIf { it.isNotEmpty() }?.let { ":" + encode(it) } ?: "") + "@"
            }.orEmpty()
            val scheme = if (server.tls) "nntps" else "nntp"
            return "$scheme://$login$host:${server.port}/${server.connections}?priority=${server.priority}"
        }

        /** The engine's answer to an open, checked whole before it replaces anything; null when malformed. */
        fun parseOpen(answer: String, endpoint: UsenetEngineEndpoint): Open? {
            val json = runCatching { Json.parseToJsonElement(answer).jsonObject }.getOrNull() ?: return null
            val id = json["id"]?.jsonPrimitive?.contentOrNull?.takeIf(SESSION_ID::matches) ?: return null
            val path = json["path"]?.jsonPrimitive?.contentOrNull ?: return null
            val name = path.removePrefix("/stream/$id/").takeIf { it != path && it.isNotEmpty() } ?: return null
            val filename = json["filename"]?.jsonPrimitive?.contentOrNull ?: return null
            val size = json["size"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 } ?: return null
            // A disc clip keeps its BDMV/STREAM folders, so the player finds CLIPINF beside it.
            val url = "${endpoint.baseUrl}/stream/$id/" + name.split('/').joinToString("/", transform = ::encode)
            return Open(id, endpoint, UsenetSession(url, filename, size, subtitlesOf(json["subtitles"], id, endpoint)))
        }

        /**
         * The release's subtitle files (engine `subtitleManifest`: id = index, filename, lang, at most 128): served at
         * `/subtitle/<session>/<index>/<name>` with no token, like the stream. An entry that doesn't fit is left out;
         * subtitles never fail an open.
         */
        private fun subtitlesOf(element: kotlinx.serialization.json.JsonElement?, id: String, endpoint: UsenetEngineEndpoint): List<UsenetSubtitle> =
            (element as? JsonArray).orEmpty().take(SUBTITLES_MAX).mapNotNull { item ->
                val entry = item as? JsonObject ?: return@mapNotNull null
                val index = entry["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
                val filename = entry["filename"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotEmpty() && '/' !in it } ?: return@mapNotNull null
                val lang = entry["lang"]?.jsonPrimitive?.contentOrNull?.takeIf { it.length in 2..3 && it.all(Char::isLetter) } ?: "und"
                UsenetSubtitle("${endpoint.baseUrl}/subtitle/$id/$index/${encode(filename)}", filename, lang.lowercase())
            }

        /**
         * The diagnostics answer (engine `diagnostics.go`): `providers[]` {server (index into [servers]), articles, bytes,
         * missing, errors, ttfbMs (absent until it answered)} and `streamFailure` ("" until the engine gives up). A server
         * index out of range is left out; a malformed answer is null.
         */
        fun parseStats(answer: String, servers: List<ServerLabel>): UsenetLiveStats? {
            val json = runCatching { Json.parseToJsonElement(answer).jsonObject }.getOrNull() ?: return null
            val stats = (json["providers"] as? JsonArray).orEmpty().mapNotNull { item ->
                val entry = item as? JsonObject ?: return@mapNotNull null
                // Capped, so the panel's sums and percentages can't overflow on a hostile answer.
                fun count(key: String) =
                    (entry[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }?.coerceAtMost(COUNT_MAX) ?: 0L
                val index = (entry["server"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 0L until servers.size }
                    ?: return@mapNotNull null
                val server = servers[index.toInt()]
                UsenetServerStats(
                    host = server.host,
                    backup = server.backup,
                    articles = count("articles"),
                    bytes = count("bytes"),
                    missing = count("missing"),
                    errors = count("errors"),
                    ttfbMs = count("ttfbMs").takeIf { it > 0 },
                )
            }
            val failure = (json["streamFailure"] as? JsonPrimitive)?.contentOrNull?.trim()?.take(FAILURE_MAX)
                ?.takeIf { it.isNotEmpty() }
            return UsenetLiveStats(stats, failure)
        }

        fun labelsOf(servers: List<NewsServer>): List<ServerLabel> {
            val main = servers.minOfOrNull { it.priority }
            return servers.map { ServerLabel(it.host, it.priority != main) }
        }

        /** Percent-encodes all but RFC 3986 unreserved characters (a path segment, a URL login). */
        fun encode(value: String): String = buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xFF
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "-._~")) {
                    append(c.toChar())
                } else {
                    append('%').append(HEX[c shr 4]).append(HEX[c and 15])
                }
            }
        }

        private const val HEX = "0123456789ABCDEF"

        /** On this network or this TV: what `allowPrivateNetwork` admits beyond public addresses. */
        private fun isPrivate(address: InetAddress): Boolean =
            NntpServerTester.allowed(address, allowPrivate = true) && !NntpServerTester.allowed(address, allowPrivate = false)

        /** At most [ANSWER_MAX] bytes (API 24 has no `readNBytes`); null past it. */
        private fun readBounded(input: InputStream): String? = input.use {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= ANSWER_MAX) {
                val n = it.read(buffer)
                if (n < 0) return out.toString(Charsets.UTF_8.name())
                out.write(buffer, 0, n)
            }
            null
        }
    }
}

/** The engine's control client: loopback only (no proxy), no cache, no logging; an open may take the engine 2 min. */
internal fun loopbackHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .retryOnConnectionFailure(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .callTimeout(150, TimeUnit.SECONDS)
    .build()
