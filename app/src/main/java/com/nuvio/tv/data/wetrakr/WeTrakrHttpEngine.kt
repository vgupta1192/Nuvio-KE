package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.network.executeCancellable
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSource

/** One raw HTTP exchange, any status. [headers] keys are lower-case. [body] may hold tokens: [toString] leaves it out. */
data class WeTrakrRawResponse(val status: Int, val body: String, val headers: Map<String, String>) {
    override fun toString(): String = "WeTrakrRawResponse(status=$status)"
}

/** The transport seam: OkHttp in the app, a fake in tests. Throws [IOException] when no answer came back. */
fun interface WeTrakrHttpEngine {
    suspend fun execute(method: WeTrakrHttpMethod, url: String, headers: Map<String, String>, body: String?): WeTrakrRawResponse
}

/**
 * OkHttp transport over the `@WeTrakr` client (no cache, no redirects). [executeCancellable] ties the call to the
 * coroutine, so a timeout or a closed screen really stops it, body read included.
 */
class OkHttpWeTrakrEngine(private val client: OkHttpClient) : WeTrakrHttpEngine {
    override suspend fun execute(
        method: WeTrakrHttpMethod,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): WeTrakrRawResponse {
        val builder = Request.Builder().url(url)
        headers.forEach(builder::header)
        val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
        when (method) {
            WeTrakrHttpMethod.GET -> builder.get()
            WeTrakrHttpMethod.POST -> builder.post(requestBody ?: EMPTY_BODY.toRequestBody(JSON_MEDIA_TYPE))
            WeTrakrHttpMethod.DELETE -> builder.delete(requestBody)
        }
        return withContext(Dispatchers.IO) {
            client.newCall(builder.build()).executeCancellable { response ->
                WeTrakrRawResponse(
                    status = response.code,
                    body = readWeTrakrBody(response.body.source(), response.body.contentLength()),
                    headers = response.headers.toMultimap().entries.associate { (name, values) ->
                        name.lowercase() to values.joinToString(",")
                    }
                )
            }
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        const val EMPTY_BODY = "{}"
    }
}

/**
 * The largest reply read. A compact sync page (5,000 rows of ~150-250 bytes) is about 1.25 MB; the cap guards against a
 * broken or hostile answer, read in bounded chunks (KT-JSON-03).
 */
internal const val WETRAKR_MAX_BODY_BYTES = 8L * 1024L * 1024L

internal fun readWeTrakrBody(source: BufferedSource, contentLength: Long, maxBytes: Long = WETRAKR_MAX_BODY_BYTES): String {
    if (contentLength > maxBytes) throw WeTrakrReplyTooLargeException()
    val buffer = Buffer()
    while (true) {
        val read = source.read(buffer, minOf(8_192L, maxBytes - buffer.size + 1L))
        if (read == -1L) break
        if (buffer.size > maxBytes) throw WeTrakrReplyTooLargeException()
    }
    return buffer.readUtf8()
}
