package com.nuvio.tv.core.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.core.network.access.AccessHeaderInterceptor
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

internal object PlayerPlaybackNetworking {

    // Warm de-duplication. Since Patch B the warm fires twice per play: once
    // from PrefetchSelectionSupplier when the prefetch resolves, and again
    // from StreamScreen at the press. Each fires a PAIR, so a prefetched play
    // sent four bytes=0-262143 requests where two were useful (nt4 capture,
    // ids 1-2 then 3-4, all to the same URL). Focus-dwell prefetches (details
    // episode, CW card) rank without warming (upstream-sync T30), so for those
    // the press warm is the only one.
    //
    // The press-time call is not redundant in general -- it is the only warm
    // on a path that never prefetched, and after the pool's three-minute idle
    // timeout the connections the prefetch warmed are gone. So this suppresses
    // only a repeat of the SAME url inside a window comfortably shorter than
    // that idle timeout. Benign race: a duplicate warm under contention costs
    // one pooled round trip.
    @Volatile
    private var lastWarmUrl: String? = null

    @Volatile
    private var lastWarmAtMs: Long = 0L

    private const val WARM_DEDUP_WINDOW_MS = 60_000L

    /** Spec 163 U5 (H2): the Usenet engine's read timeout (NM `LOOPBACK_READ_TIMEOUT_SECONDS`); every other stream 15 s. */
    internal const val ENGINE_READ_TIMEOUT_SECONDS = 65L

    /**
     * In-memory cookie jar for the playback clients (every one built from [cookieClientBuilder]), so cookies a
     * stream host sets are sent back on later requests to that host, on whichever path plays it (Spec 91 K2).
     * Process-wide: a host's cookies carry over to the next player instance. Keyed by exact host.
     */
    internal val playerCookieJar: CookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val hostCookies = store[url.host] ?: return emptyList()
            synchronized(hostCookies) {
                // matches(): Secure cookies only over https, Path honoured (the store is keyed by host).
                return hostCookies.filter { cookie ->
                    cookie.expiresAt > System.currentTimeMillis() && cookie.matches(url)
                }
            }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val hostCookies = store.getOrPut(url.host) { mutableListOf() }
            synchronized(hostCookies) {
                cookies.forEach { newCookie ->
                    hostCookies.removeAll { it.name == newCookie.name }
                    hostCookies.add(newCookie)
                }
            }
        }
    }
    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val playbackHostnameVerifier = HostnameVerifier { _, _ -> true }

    private val sslContext: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        }
    }

    /**
     * The one builder for clients that fetch stream bytes (data source, chunk session, prewarm): [playbackHttpClient]
     * with [playerCookieJar], so no path misses a host's redirect cookie (Spec 92 W1: the prewarm did, and 403'd).
     */
    internal fun cookieClientBuilder(): OkHttpClient.Builder = playbackHttpClient.newBuilder().cookieJar(playerCookieJar)

    /**
     * Fallback OkHttpClient equipped with trust-all SSL configuration for self-signed
     * or untrusted local media servers (e.g. self-signed WebDAV / Plex / Jellyfin).
     */
    internal val trustAllPlaybackHttpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(IPv4FirstDns())
            .eventListenerFactory(PlaybackConnectionEvents)
            .sslSocketFactory(sslContext.socketFactory, trustAllManager)
            .hostnameVerifier(playbackHostnameVerifier)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Primary OkHttpClient using standard system SSL certificates and full SNI support.
     * Includes an automatic fallback to [trustAllPlaybackHttpClient] if an [SSLException]
     * occurs on self-signed local media servers. Spec 97 A3: carries a saved site's secret
     * headers (network interceptor, inherited by every newBuilder() derivative); the trust-all
     * retry re-runs the application-level request, which never carries them.
     */
    internal val playbackHttpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(IPv4FirstDns())
            // N6 V2: attached HERE because OkHttpClient.Builder(client) copies
            // eventListenerFactory, so every newBuilder() derivative inherits
            // it -- the prewarm client, createHttpDataSourceFactory's client
            // and PlayerMediaSourceFactory's chunk-session client -- and
            // applyNetworkOptimizations sets no listener, so nothing
            // overwrites it. One attachment covers all three startup opens.
            .eventListenerFactory(PlaybackConnectionEvents)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .addNetworkInterceptor(AccessHeaderInterceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                val startedAtNanos = System.nanoTime()
                try {
                    chain.proceed(request)
                } catch (e: SSLException) {
                    // Fallback to trust-all client if standard system SSL fails (e.g. self-signed local server)
                    executeTrustAllRetry(chain.call(), request, startedAtNanos, e)
                }
            }
            .build()
    }

    private val trustAllRetryWatch: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "NuvioTrustAllRetryWatch").apply { isDaemon = true }
        }
    }

    /**
     * Spec 108 R1: the trust-all retry is a second call, so the outer call's call timeout and cancel
     * never reach it on their own. It gets the outer call's remaining call timeout, and a watcher
     * cancels it once the outer call is cancelled, until the retry ends (body closed, failed or
     * cancelled). Without an outer call timeout only the client's own timeouts bound it, as before.
     */
    private fun executeTrustAllRetry(
        outer: Call,
        request: Request,
        startedAtNanos: Long,
        cause: SSLException
    ): Response {
        if (outer.isCanceled()) throw IOException("Canceled", cause)
        val remainingNanos = remainingCallTimeoutNanos(
            outerTimeoutNanos = outer.timeout().timeoutNanos(),
            elapsedNanos = System.nanoTime() - startedAtNanos
        )
        if (remainingNanos != null && remainingNanos <= 0L) {
            throw InterruptedIOException("timeout").apply { initCause(cause) }
        }
        val watch = AtomicReference<ScheduledFuture<*>?>()
        val stopWatch = object : EventListener() {
            override fun callEnd(call: Call) { watch.get()?.cancel(false) }
            override fun callFailed(call: Call, ioe: IOException) { watch.get()?.cancel(false) }
        }
        val retry = trustAllPlaybackHttpClient.newBuilder()
            .eventListenerFactory { call -> PlaybackConnectionEvents.create(call) + stopWatch }
            .build()
            .newCall(request)
        if (remainingNanos != null) retry.timeout().timeout(remainingNanos, TimeUnit.NANOSECONDS)
        watch.set(
            trustAllRetryWatch.scheduleWithFixedDelay(
                {
                    if (outer.isCanceled() || retry.isCanceled()) {
                        retry.cancel()
                        watch.get()?.cancel(false)
                    }
                },
                TRUST_ALL_RETRY_WATCH_MS,
                TRUST_ALL_RETRY_WATCH_MS,
                TimeUnit.MILLISECONDS
            )
        )
        return try {
            retry.execute()
        } catch (e: Throwable) {
            watch.get()?.cancel(false)
            throw e
        }
    }

    /** Spec 108 R1: what is left of an outer call timeout of [outerTimeoutNanos] (0 = none, null). */
    internal fun remainingCallTimeoutNanos(outerTimeoutNanos: Long, elapsedNanos: Long): Long? =
        if (outerTimeoutNanos <= 0L) null else outerTimeoutNanos - elapsedNanos.coerceAtLeast(0L)

    private const val TRUST_ALL_RETRY_WATCH_MS = 100L

    /**
     * S1g: warm the playback connection at press.
     *
     * Measured 23 Jul 2026 (OPEN_SPLIT, nt14): the probe inside
     * ParallelRangeDataSource.open() spends ~1,027 ms on TCP+TLS+headers to the
     * CDN, and it fires ~0.7 s after the stream URL is already known -- the
     * network sits idle in between while the player is built. This issues a
     * one-byte ranged GET as soon as the URL resolves. Its body completes, so
     * OkHttp returns the connection to the shared pool, and the probe reuses it
     * instead of handshaking again.
     *
     * Deliberately fire-and-forget: nothing awaits it, every failure is
     * swallowed, and a pool miss simply leaves the probe to handshake exactly as
     * before. Correction (26 Jul capture): this ADDS one tiny request per press
     * -- the old "close to request-neutral" claim was false. The payoff is that
     * a fully drained bytes=0-0 body returns its connection to the shared pool.
     *
     * S1m: TWO warms are fired. Startup runs two concurrent cold opens after
     * the probe (the tail continuation and chunk 0's own download); h1 cannot
     * multiplex, and a single pooled socket can be claimed by only one of them
     * -- the loser paid the full cold connect (median 849 ms of non-transport
     * residual, 26 Jul capture). Two pooled sockets cover the probe plus the
     * first claimant, and the drained probe connection re-enters the pool for
     * the other.
     */
    fun prewarmPlaybackConnection(url: String?, headers: Map<String, String>?) {
        val target = url?.trim().orEmpty()
        if (!target.startsWith("http://", ignoreCase = true) &&
            !target.startsWith("https://", ignoreCase = true)
        ) {
            return
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val warmSuppressed = target == lastWarmUrl &&
            (nowMs - lastWarmAtMs) in 0 until WARM_DEDUP_WINDOW_MS
        if (warmSuppressed) {
            android.util.Log.i("NuvioNet", "PREWARM skipped: same url warmed ${nowMs - lastWarmAtMs}ms ago")
            return
        }
        lastWarmUrl = target
        lastWarmAtMs = nowMs
        // B-2: fire the tail CONCURRENTLY with the head using an open-ended
        // suffix range, so it no longer waits for the head body to drain
        // (which the 15 Aug capture priced at 88-500 ms too late for the
        // reopen consult). Self-sufficient: its own Content-Range yields both
        // window start and total. Only when it fails or is rejected does the
        // fallback tail run, once the head has given the total.
        val tailFallback = TailFallback { total -> enqueueTailPrewarm(target, headers, total) }
        enqueueConcurrentSuffixTail(target, headers, onUnusable = tailFallback::onSuffixUnusable)
        val request = try {
            val builder = okhttp3.Request.Builder().url(target)
            headers?.forEach { (name, value) -> builder.header(name, value) }
            // Set last so a caller-supplied Range can never widen the warm-up.
            //
            // Patch B (26 Jul capture): was bytes=0-0. A one-byte body opens a
            // socket whose congestion window is still at its initial value, and
            // the capture priced that precisely -- the bounded probe's 256 KB
            // bootstrap read took 718 ms over a connection warmed with one byte
            // and 40 ms over a connection that had already carried an 8 MB
            // chunk. Connection MATURITY matters as much as connection
            // existence. Warming with exactly BOOTSTRAP_READ_BYTES grows the
            // window and requests precisely the bytes the probe's bootstrap
            // read wants next, so the CDN edge has them hot.
            // Identity, as Media3's OkHttpDataSource asks for the chunks: the stored bytes must be
            // the file's own (P12).
            builder.header("Range", "bytes=0-262143").header("Accept-Encoding", "identity").build()
        } catch (_: Exception) {
            return
        }
        try {
            // S1m enqueued two identical head warms so OkHttp opened two
            // sockets. nt8: the first warm's body is no longer discarded --
            // it is exactly the probe's bootstrap window, and its 206
            // Content-Range reveals the total length, so both are captured
            // into PrefetchWindowStore for the press to consume (probe
            // skipped entirely). The second socket carries the tail, the
            // Matroska Cues the extractor reads next: the suffix request
            // above, or its fallback. A non-206 head falls back to a duplicate
            // head warm: the pre-nt8 two-socket behaviour, store untouched.
            prewarmHttpClient.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    // No-op by design: the probe will handshake as it does today.
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val window = PrewarmWindowReader.read(response, maxBytes = 262_144L, start = 0L) {
                        logPrewarmRejection("head", it)
                    }
                    if (window != null) {
                        PrefetchWindowStore.putHead(
                            ParallelRangeDataSource.BootstrapCacheEntry(
                                requestUri = android.net.Uri.parse(target),
                                startPosition = 0L,
                                resolvedUri = android.net.Uri.parse(response.request.url.toString()),
                                openLength = window.total,
                                totalFileLength = window.total,
                                bootstrapData = window.bytes,
                                bootstrapSize = window.bytes.size,
                                createdAtUptimeMs = android.os.SystemClock.uptimeMillis()
                            )
                        )
                        tailFallback.onHeadTotal(window.total)
                    } else {
                        // Range-hostile or failed head: keep the second socket.
                        try {
                            prewarmHttpClient.newCall(request).enqueue(discardingWarmCallback)
                        } catch (_: Exception) {
                        }
                    }
                }
            })
        } catch (_: Exception) {
            // Dispatcher rejection or any other failure: nothing to do.
        }
    }

    /** P12: a fixed label per rejected prewarm window (no URL or header text). */
    private fun logPrewarmRejection(window: String, reason: PrewarmWindowReader.Rejection) {
        android.util.Log.i("NuvioNet", "PREWARM $window window rejected: $reason")
    }

    /**
     * nt8: the pre-nt8 warm behaviour -- drain and discard, socket to pool. P12: drains at most
     * the requested 256 KiB of a 206; anything else (a Range-hostile 200 is the usual reason this
     * fires) is closed unread instead of being buffered whole.
     */
    private val discardingWarmCallback = object : okhttp3.Callback {
        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
            // No-op by design.
        }

        override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
            response.use { resp ->
                if (resp.code == 206) runCatching { resp.body.source().skip(262_144L) }
            }
        }
    }

    /**
     * B-2: request the last TAIL_WINDOW_BYTES via an open-ended suffix range
     * (Range: bytes=-N), concurrently with the head warm and without needing
     * the file total in advance. The 206's Content-Range gives the window
     * start and the total, so the stored entry is complete. A failure, a non-206
     * or an opaque Content-Range leaves the store untouched and calls
     * [onUnusable], which lets enqueueTailPrewarm serve as the fallback.
     */
    private fun enqueueConcurrentSuffixTail(target: String, headers: Map<String, String>?, onUnusable: () -> Unit) {
        val tailWindow = PrefetchWindowStore.TAIL_WINDOW_BYTES
        val suffixRequest = try {
            val builder = okhttp3.Request.Builder().url(target)
            headers?.forEach { (name, value) -> builder.header(name, value) }
            builder.header("Range", "bytes=-$tailWindow").header("Accept-Encoding", "identity").build()
        } catch (_: Exception) {
            onUnusable()
            return
        }
        try {
            prewarmHttpClient.newCall(suffixRequest).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    onUnusable()
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val window = PrewarmWindowReader.read(response, maxBytes = tailWindow, start = null) {
                        logPrewarmRejection("suffix-tail", it)
                    }
                    // Accept only a full-size suffix so the stored window matches
                    // what peekTail/materialise expect (a file smaller than the
                    // window is left to the head-triggered path, which skips it).
                    if (window == null || window.bytes.size.toLong() != tailWindow) {
                        onUnusable()
                        return
                    }
                    PrefetchWindowStore.putTail(
                        ParallelRangeDataSource.BootstrapCacheEntry(
                            requestUri = android.net.Uri.parse(target),
                            startPosition = window.start,
                            resolvedUri = android.net.Uri.parse(response.request.url.toString()),
                            openLength = tailWindow,
                            totalFileLength = window.total,
                            bootstrapData = window.bytes,
                            bootstrapSize = window.bytes.size,
                            createdAtUptimeMs = android.os.SystemClock.uptimeMillis()
                        )
                    )
                }
            })
        } catch (_: Exception) {
            onUnusable()
        }
    }

    /**
     * One prewarm's fallback tail: runs once both the suffix request proved unusable and the head gave the
     * total, whichever comes last. Starting it on the head alone fetched the 4 MiB tail twice, as the small
     * head always lands while the suffix is still downloading (Spec 204 L3-05).
     */
    private class TailFallback(private val enqueue: (total: Long) -> Unit) {
        private var suffixUnusable = false
        private var headTotal: Long? = null

        fun onSuffixUnusable() = update { suffixUnusable = true }

        fun onHeadTotal(total: Long) = update { headTotal = total }

        /** Each side reports once, so only the later one finds both set. */
        private fun update(change: () -> Unit) {
            val total = synchronized(this) {
                change()
                headTotal.takeIf { suffixUnusable }
            }
            total?.let(enqueue)
        }
    }

    /**
     * nt8: the fallback for an unusable suffix request: fetch the tail window, the
     * extractor's NEXT read, by position and capture it. Rejects short bodies (the window must
     * be exact for position arithmetic) and skips files small enough that
     * the head window already covers them.
     */
    private fun enqueueTailPrewarm(target: String, headers: Map<String, String>?, total: Long) {
        // An earlier press may have stored this URI's tail; it is still good.
        if (PrefetchWindowStore.hasFreshTail(android.net.Uri.parse(target))) return
        val tailWindow = PrefetchWindowStore.TAIL_WINDOW_BYTES
        val tailStart = total - tailWindow
        if (tailStart <= 262144L) return
        val tailRequest = try {
            val builder = okhttp3.Request.Builder().url(target)
            headers?.forEach { (name, value) -> builder.header(name, value) }
            builder.header("Range", "bytes=$tailStart-${total - 1}").header("Accept-Encoding", "identity").build()
        } catch (_: Exception) {
            return
        }
        try {
            prewarmHttpClient.newCall(tailRequest).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    // No-op by design.
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    // Exact window at tailStart of the same total (tailStart = total - window).
                    val window = PrewarmWindowReader.read(
                        response, maxBytes = tailWindow, start = tailStart, expectedTotal = total
                    ) { logPrewarmRejection("tail", it) } ?: return
                    PrefetchWindowStore.putTail(
                        ParallelRangeDataSource.BootstrapCacheEntry(
                            requestUri = android.net.Uri.parse(target),
                            startPosition = tailStart,
                            resolvedUri = android.net.Uri.parse(response.request.url.toString()),
                            openLength = tailWindow,
                            totalFileLength = total,
                            bootstrapData = window.bytes,
                            bootstrapSize = window.bytes.size,
                            createdAtUptimeMs = android.os.SystemClock.uptimeMillis()
                        )
                    )
                }
            })
        } catch (_: Exception) {
        }
    }

    /**
     * S1g: shares [NuvioExoPlayerPerformanceHelper.sharedConnectionPool] with the
     * playback data sources, which is the whole point -- a connection warmed here
     * must be the one the probe later picks up. History: proven FALSE on the
     * live path in the 26 Jul capture (disjoint POOL_IDs) because the pool was
     * a swapped var and this lazy captured the pre-swap instance. The pool is
     * now a fixed singleton val, so every applyNetworkOptimizations client
     * shares it by construction; POOL_ID stays as the standing verification.
     */
    internal val prewarmHttpClient: OkHttpClient by lazy {
        cookieClientBuilder()
            .let { NuvioExoPlayerPerformanceHelper.applyNetworkOptimizations(it) }
            .build()
            .also { logPoolIdentity("prewarm", it) }
    }

    /**
     * S1g's pool-sharing claim is only true if the prewarm client and the
     * client the probe uses hold the SAME ConnectionPool instance. The 26 Jul
     * capture decided it: the pool was then a reassigned var and the two
     * integers differed (44918017 vs 158407223). The var is now a fixed
     * singleton val, so matching ids are the EXPECTED steady state; a
     * mismatch here means the invariant regressed.
     */
    private fun logPoolIdentity(label: String, client: OkHttpClient) {
        val poolId = System.identityHashCode(client.connectionPool)
        val protos = client.protocols.joinToString(",")
        android.util.Log.i(
            "NuvioNet",
            "POOL_ID client=$label pool=$poolId protocols=$protos " +
                "maxIdle=${NuvioExoPlayerPerformanceHelper.NUVIO_SHARED_POOL_MAX_IDLE} " +
                "demand=${NuvioExoPlayerPerformanceHelper.connectionPoolSize}"
        )
    }

    fun createHttpClient(
        defaultHeaders: Map<String, String> = emptyMap(),
        engineReadTimeout: Boolean = false
    ): OkHttpClient {
        val builder = cookieClientBuilder()
        // Spec 163 U5 (H2): the Usenet engine (loopback) can wait on a news server before a range's first byte.
        if (engineReadTimeout) builder.readTimeout(ENGINE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val streamHeaders = defaultHeaders.filterKeys { !it.equals("Range", ignoreCase = true) }
        // First in the network chain, so the inherited AccessHeaderInterceptor runs after it: a saved site's
        // header still wins over the stream's (Spec 97).
        if (streamHeaders.isNotEmpty()) builder.networkInterceptors().add(0, redirectHeaderInterceptor(streamHeaders))
        return builder
            .let { NuvioExoPlayerPerformanceHelper.applyNetworkOptimizations(it) }
            .build()
            .also { logPoolIdentity("datasource", it) }
    }

    /**
     * A8 Y2-2 (ysosrs 5c1de6687), a NETWORK interceptor, so it runs on every redirect hop: puts back a stream
     * header the hop lacks (OkHttp drops Authorization when the host changes; one the hop has, such as the
     * jar's Cookie, stays). Credential headers ([REDIRECT_CREDENTIAL_HEADERS]) go only where
     * [redirectCredentialsAllowed] lets them; elsewhere the stream's own credential values are removed, so a
     * cookie the jar holds for that host still goes. Upstream sets every header on every hop.
     */
    internal fun redirectHeaderInterceptor(headers: Map<String, String>): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val allowed = redirectCredentialsAllowed(chain.call().request().url, request.url)
        val next = request.newBuilder()
        for ((key, value) in headers) {
            if (allowed || !isRedirectCredential(key)) {
                if (request.header(key) == null) next.header(key, value)
            } else {
                val kept = request.headers(key).filter { it != value }
                next.removeHeader(key)
                kept.forEach { next.addHeader(key, it) }
            }
        }
        chain.proceed(next.build())
    }

    /** Same host, and the same port or http moving up to https on it; never https down to http. */
    internal fun redirectCredentialsAllowed(origin: HttpUrl, target: HttpUrl): Boolean {
        if (!origin.host.equals(target.host, ignoreCase = true)) return false
        if (origin.isHttps && !target.isHttps) return false
        return origin.port == target.port || (!origin.isHttps && target.isHttps)
    }

    internal fun isRedirectCredential(key: String) = REDIRECT_CREDENTIAL_HEADERS.any { it.equals(key, ignoreCase = true) }

    private val REDIRECT_CREDENTIAL_HEADERS = listOf(
        "Authorization",
        "Proxy-Authorization",
        "Cookie",
        "X-Plex-Token",
        "X-Emby-Token",
        "X-Emby-Authorization",
        "X-MediaBrowser-Token",
        "X-Profile-Token"
    )

    @UnstableApi
    fun createHttpDataSourceFactory(
        defaultHeaders: Map<String, String> = emptyMap(),
        engineReadTimeout: Boolean = false
    ): DataSource.Factory {
        val client = createHttpClient(defaultHeaders, engineReadTimeout)
        val httpFactory = OkHttpDataSource.Factory(client).apply {
            setDefaultRequestProperties(defaultHeaders)
            setUserAgent(PlayerMediaSourceFactory.defaultUserAgentUnlessSet(defaultHeaders))
        }
        return LoggingDataSourceFactory(httpFactory, "HTTP")
    }

    @UnstableApi
    fun createDataSourceFactory(
        context: android.content.Context,
        defaultHeaders: Map<String, String> = emptyMap(),
        engineReadTimeout: Boolean = false
    ): DataSource.Factory {
        return DefaultDataSource.Factory(context, createHttpDataSourceFactory(defaultHeaders, engineReadTimeout))
    }
}
