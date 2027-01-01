package com.nuvio.tv.data.wetrakr

import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sends WeTrakr calls one at a time (WeTrakr asks for a user's requests "one after another": 2 writes / 10 reads in
 * flight per user, `429 CONCURRENCY_LIMIT` past that), paced under its per-minute windows (200 GET, 60 writes). Retried:
 * a dropped connection (a write too: its [WeTrakrRequest.idempotencyKey] makes the resend safe), 5xx and Cloudflare
 * 52x (2, 4 s plus jitter, or a `Retry-After` up to 30 s), `409 IDEMPOTENCY_IN_PROGRESS` (the first send still running),
 * and a `429` whose wait is at most 5 s (`CONCURRENCY_LIMIT`: its `Retry-After`, else 1 s, never the per-minute
 * window; any other `429`: its `Retry-After`, else `RateLimit-Reset`). Everything
 * else throws at once ([WeTrakrApiException]): `423` (key off), the daily `429`s, a longer per-minute wait, 4xx.
 * One lock serves every profile; a TV runs one profile at a time, so that costs nothing in practice.
 */
class WeTrakrClient(
    private val engine: WeTrakrHttpEngine,
    private val configuration: WeTrakrApiConfiguration,
    /** Monotonic milliseconds for pacing: a wall-clock step must not stall or burst calls. */
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val jitterMs: () -> Long = { Random.nextLong(MAX_JITTER_MS + 1) }
) {
    private val lock = Mutex()
    private var nextGetAt: Long? = null
    private var nextWriteAt: Long? = null

    /**
     * [accessToken] null = an app-key call (`/oauth/`, catalog). [clientId] null = this TV's app key (none set up:
     * [WeTrakrSignedOutException], nothing sent); the setup check passes the key it is checking. The hooks run under the
     * lock, so the next queued call sees their effect: [beforeSend] right before the first attempt (the quota check),
     * [onAnswer] with the reply or the [WeTrakrApiException] WeTrakr answered with (the quota record).
     */
    suspend fun execute(
        request: WeTrakrRequest,
        accessToken: String?,
        clientId: String? = null,
        beforeSend: () -> Unit = {},
        onAnswer: (WeTrakrResponse?, WeTrakrApiException?) -> Unit = { _, _ -> }
    ): WeTrakrResponse {
        val id = if (clientId == null) configuration.requireClientId() else clientId.ifBlank { throw WeTrakrSignedOutException() }
        return lock.withLock {
            beforeSend()
            val response = try {
                send(request, accessToken, id)
            } catch (failure: WeTrakrApiException) {
                onAnswer(null, failure)
                throw failure
            }
            onAnswer(response, null)
            response
        }
    }

    private suspend fun send(request: WeTrakrRequest, accessToken: String?, clientId: String): WeTrakrResponse {
        val url = buildWeTrakrUrl(configuration, request)
        val headers = weTrakrHeaders(configuration, request, clientId, accessToken)
        var attempt = 0
        while (true) {
            val raw = try {
                paced(request.method) { engine.execute(request.method, url, headers, request.jsonBody) }
            } catch (failure: WeTrakrException) {
                throw failure
            } catch (failure: IOException) {
                if (attempt >= MAX_RETRIES) throw WeTrakrException("WeTrakr unreachable", failure)
                sleep(backoffMs(attempt++))
                continue
            }
            if (raw.status in 200..299) return WeTrakrResponse(raw.status, raw.body, raw.headers)
            val error = weTrakrErrorCode(raw.body)
            val retryDelay = (if (attempt >= MAX_RETRIES) null else retryDelayMs(request, raw, error, attempt))
                ?: throw WeTrakrApiException(raw.status, error, raw.headers)
            attempt++
            sleep(retryDelay)
        }
    }

    private fun retryDelayMs(request: WeTrakrRequest, raw: WeTrakrRawResponse, error: String?, attempt: Int): Long? {
        val retryAfterMs = raw.headers.secondsAsMs("retry-after")
        return when {
            raw.status in SERVER_ERRORS -> when {
                retryAfterMs == null -> backoffMs(attempt)
                retryAfterMs <= MAX_SERVER_WAIT_MS -> maxOf(retryAfterMs, backoffMs(attempt))
                else -> null
            }
            raw.status == 409 && error == WETRAKR_ERROR_IDEMPOTENCY_IN_PROGRESS -> backoffMs(attempt)
            raw.status == 429 && request.retryRateLimit && error !in WETRAKR_DAILY_LIMIT_ERRORS -> {
                // A concurrency refusal is about requests in flight, not the minute's count: its window is unrelated.
                val wait = if (error == WETRAKR_ERROR_CONCURRENCY) retryAfterMs ?: MIN_WAIT_MS
                else retryAfterMs ?: raw.headers.secondsAsMs("ratelimit-reset")
                wait?.takeIf { it <= MAX_SHORT_WAIT_MS }?.coerceAtLeast(MIN_WAIT_MS)
            }
            else -> null
        }
    }

    private suspend fun <T> paced(method: WeTrakrHttpMethod, block: suspend () -> T): T {
        val readyAt = if (method == WeTrakrHttpMethod.GET) nextGetAt else nextWriteAt
        val wait = readyAt?.let { it - monotonicMs() } ?: 0L
        if (wait > 0) sleep(wait)
        try {
            return block()
        } finally {
            val done = monotonicMs()
            if (method == WeTrakrHttpMethod.GET) nextGetAt = done + GET_SPACING_MS else nextWriteAt = done + WRITE_SPACING_MS
        }
    }

    private fun backoffMs(attempt: Int): Long = (2_000L shl attempt) + jitterMs().coerceIn(0L, MAX_JITTER_MS)

    /** A whole-seconds header as milliseconds; absent, malformed, negative or over a day (no overflow) = null. */
    private fun Map<String, String>.secondsAsMs(name: String): Long? =
        this[name]?.trim()?.toLongOrNull()?.takeIf { it in 0..MAX_HEADER_SECONDS }?.times(1_000L)

    private companion object {
        const val MAX_RETRIES = 2
        const val MAX_HEADER_SECONDS = 86_400L
        const val GET_SPACING_MS = 300L
        const val WRITE_SPACING_MS = 1_000L
        const val MIN_WAIT_MS = 1_000L
        const val MAX_SHORT_WAIT_MS = 5_000L
        const val MAX_SERVER_WAIT_MS = 30_000L
        const val MAX_JITTER_MS = 1_000L
        val SERVER_ERRORS = setOf(500, 502, 503, 504, 520, 521, 522)
    }
}
