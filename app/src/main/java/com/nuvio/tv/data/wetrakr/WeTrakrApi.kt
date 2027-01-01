package com.nuvio.tv.data.wetrakr

import java.io.IOException
import java.util.UUID
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * WeTrakr app identity (Spec 166 D2). [clientId] reads the app key the user pasted on this TV ([WeTrakrAppIdStore]),
 * once per request: null or blank = not set up. HTTPS only: no build talks to WeTrakr in the clear.
 */
data class WeTrakrApiConfiguration(
    val clientId: suspend () -> String?,
    val appVersion: String,
    val baseUrl: String = "https://api.wetrakr.com"
) {
    init {
        require(baseUrl.toHttpUrl().isHttps) { "WeTrakr needs HTTPS" }
    }
}

/** This TV's app key, or [WeTrakrSignedOutException] when none is set up: nothing is sent. */
internal suspend fun WeTrakrApiConfiguration.requireClientId(): String =
    clientId()?.takeIf(String::isNotBlank) ?: throw WeTrakrSignedOutException()

enum class WeTrakrHttpMethod { GET, POST, DELETE }

/**
 * One API call. [path] must have an allow-list shape (`/` + segments of letters, digits, `-`, `_`), so an id placed in
 * it can never become another endpoint. [jsonBody] may hold a token, so [toString] leaves it out. Every write gets its
 * own [idempotencyKey], kept for its resends: WeTrakr runs a write once per key (24 h; app, user and route), so a write
 * whose answer was lost is safe to send again (API Conventions › Retries and idempotency, read 2026-11-30). Not a data
 * class: a `copy()` with another body would carry the first write's key, and WeTrakr would replay the first answer.
 * [retryRateLimit] false: a `429` is this call's answer (the device-token poll's "slow down", the device code's "too
 * many codes"), never waited out and resent by the client.
 */
class WeTrakrRequest(
    val method: WeTrakrHttpMethod,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val jsonBody: String? = null,
    val retryRateLimit: Boolean = true
) {
    val idempotencyKey: String? = if (method == WeTrakrHttpMethod.GET) null else UUID.randomUUID().toString()

    init {
        require(SAFE_PATH.matches(path)) { "unsafe WeTrakr path" }
    }

    override fun toString(): String = "WeTrakrRequest($method $path)"
}

/** A 2xx answer. [headers] keys are lower-case. [body] may hold tokens: [toString] leaves it out. */
data class WeTrakrResponse(val status: Int, val body: String, val headers: Map<String, String>) {
    override fun toString(): String = "WeTrakrResponse(status=$status)"
}

internal fun Map<String, String>.intHeader(name: String): Int? = this[name]?.trim()?.toIntOrNull()

/** Every WeTrakr failure is an [IOException]: callers treat them as "couldn't reach WeTrakr" unless they look closer. */
open class WeTrakrException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * WeTrakr answered with a non-2xx status. [error] is the body's machine-readable code (`QUOTA_EXCEEDED`,
 * `PLAN_LIMIT_REACHED`, `TOKEN_REVOKED`...); the human `message` is never kept (it may echo input). [headers] (lower-case
 * keys) carry the allowance as it stood; [toString] leaves them out.
 */
class WeTrakrApiException(
    val status: Int,
    val error: String?,
    val headers: Map<String, String> = emptyMap()
) : WeTrakrException("WeTrakr HTTP $status${error?.let { " $it" } ?: ""}") {
    /** `429` for a daily allowance (the user's plan, this app key, or this user through this app). */
    val isDailyLimit: Boolean get() = status == 429 && error in WETRAKR_DAILY_LIMIT_ERRORS

    /** `423 Locked`: the app key is disabled; only its owner can get it back (a ticket at wetrakr.com/support). */
    val isKeySuspended: Boolean get() = status == 423
}

/** An allowance is spent (or the key is off), until [pausedUntilEpochMs]: no request was sent. */
class WeTrakrPausedException(val reason: WeTrakrPause, val pausedUntilEpochMs: Long) :
    WeTrakrException("WeTrakr paused: $reason")

/** A reply over [WETRAKR_MAX_BODY_BYTES]: not retried (it would only download the same reply again). */
class WeTrakrReplyTooLargeException : WeTrakrException("WeTrakr reply too large")

/** No usable WeTrakr sign-in (no app key on this TV, never signed in, signed out, or the grant was revoked). */
class WeTrakrSignedOutException : WeTrakrException("Not signed in to WeTrakr")

internal const val WETRAKR_ERROR_USER_QUOTA = "QUOTA_EXCEEDED"
internal const val WETRAKR_ERROR_APP_QUOTA = "APP_QUOTA_EXCEEDED"
internal const val WETRAKR_ERROR_APP_USER_QUOTA = "APP_USER_QUOTA_EXCEEDED"
internal const val WETRAKR_ERROR_CONCURRENCY = "CONCURRENCY_LIMIT"
internal const val WETRAKR_ERROR_IDEMPOTENCY_IN_PROGRESS = "IDEMPOTENCY_IN_PROGRESS"

internal val WETRAKR_DAILY_LIMIT_ERRORS = setOf(WETRAKR_ERROR_USER_QUOTA, WETRAKR_ERROR_APP_QUOTA, WETRAKR_ERROR_APP_USER_QUOTA)

/** The one boundary instance for WeTrakr JSON (KT-JSON-02). */
internal val weTrakrJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = false
    explicitNulls = false
    coerceInputValues = false
}

internal fun buildWeTrakrUrl(configuration: WeTrakrApiConfiguration, request: WeTrakrRequest): String {
    val builder = configuration.baseUrl.toHttpUrl().newBuilder().encodedPath(request.path)
    request.query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
    return builder.build().toString()
}

internal fun weTrakrHeaders(
    configuration: WeTrakrApiConfiguration,
    request: WeTrakrRequest,
    clientId: String,
    accessToken: String?
): Map<String, String> = buildMap {
    put("User-Agent", "NuvioKE/${configuration.appVersion}")
    put("Accept", "application/json")
    put("wetrakr-api-key", clientId)
    put("wetrakr-api-version", "1")
    accessToken?.takeIf(String::isNotBlank)?.let { put("Authorization", "Bearer $it") }
    request.idempotencyKey?.let { put("Idempotency-Key", it) }
    if (request.jsonBody != null) put("Content-Type", "application/json")
}

/**
 * The body's error code: `error` when it is a string, `error.code` when it is an object (the newer shape), else null.
 * Only a short code-shaped value is kept; the body is never logged (KT-JSON-04).
 */
internal fun weTrakrErrorCode(body: String): String? {
    if (body.isBlank() || body.length > MAX_ERROR_BODY_CHARS) return null
    val root = try {
        weTrakrJson.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    val code = when (val error = root["error"]) {
        is JsonPrimitive -> error.contentOrNull
        is JsonObject -> (error["code"] as? JsonPrimitive)?.contentOrNull
        else -> null
    }
    return code?.takeIf(ERROR_CODE::matches)
}

private val SAFE_PATH = Regex("(/[A-Za-z0-9_-]+)+")
private val ERROR_CODE = Regex("[A-Za-z_]{1,64}")
private const val MAX_ERROR_BODY_CHARS = 16 * 1024
