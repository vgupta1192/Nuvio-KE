package com.nuvio.tv.core.auth

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal class TransientAuthRefreshException(statusCode: Int) :
    IOException("Transient Supabase auth refresh response: HTTP $statusCode")

/**
 * The Supabase client's response check for the library's own refresh-token grant: a response
 * [shouldRetryAuthRefreshResponse] calls retryable throws [TransientAuthRefreshException], an IOException the
 * library treats as a network failure (keeps the session, retries) instead of a refusal (clears it).
 * Installed by SupabaseModule and exercised through the real library in SupabaseStartupRestoreTest.
 */
internal fun HttpClientConfig<*>.installAuthRefreshRetryValidator() {
    HttpResponseValidator {
        validateResponse { response ->
            val requestUrl = response.request.url
            val status = response.status.value
            val grantType = requestUrl.parameters.get("grant_type")
            // Spec 162 S6: only a refresh-grant 401/403 needs its body (an app-key refusal);
            // Ktor 3 saves non-streaming bodies (SaveBodyPlugin), so the library still reads it.
            val refusalBody = if (
                (status == 401 || status == 403) &&
                requestUrl.encodedPath.endsWith("/auth/v1/token") &&
                grantType == "refresh_token"
            ) {
                try {
                    response.bodyAsText()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            if (
                shouldRetryAuthRefreshResponse(
                    statusCode = status,
                    path = requestUrl.encodedPath,
                    grantType = grantType,
                    server = response.headers[HttpHeaders.Server],
                    cloudflareRay = response.headers["CF-Ray"],
                    responseBody = refusalBody
                )
            ) {
                throw TransientAuthRefreshException(status)
            }
        }
    }
}

internal fun shouldRetryAuthRefreshResponse(
    statusCode: Int,
    path: String,
    grantType: String?,
    server: String?,
    cloudflareRay: String?,
    responseBody: String? = null
): Boolean {
    if (!path.endsWith("/auth/v1/token") || grantType != "refresh_token") return false
    if (statusCode == 408 || statusCode == 429) return true
    // A8 Y6-1 on the library's own refresh: the server refusing the app's key says nothing about the
    // session, so it stays a retryable failure instead of ending the session and wiping the box.
    if ((statusCode == 401 || statusCode == 403) && responseBody != null && isAppKeyRefusedMessage(responseBody)) {
        return true
    }
    return statusCode == 403 && (
        !cloudflareRay.isNullOrBlank() ||
            server?.contains("cloudflare", ignoreCase = true) == true
        )
}

internal fun isInvalidAuthRefreshResponse(statusCode: Int, responseBody: String): Boolean {
    if (statusCode !in setOf(400, 401, 403)) return false
    // Markers live with the other auth classifiers in AuthSessionValidationPolicy.kt.
    return isInvalidAuthSessionMessage(responseBody)
}
