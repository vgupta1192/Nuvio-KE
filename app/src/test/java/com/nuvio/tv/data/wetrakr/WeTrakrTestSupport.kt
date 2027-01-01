package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.data.simkl.FakeClock
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl

/** A recorded call to [FakeWeTrakrEngine]. */
data class WeTrakrSentCall(val method: WeTrakrHttpMethod, val url: String, val headers: Map<String, String>, val body: String?) {
    val path: String get() = url.toHttpUrl().encodedPath
    fun query(name: String): String? = url.toHttpUrl().queryParameter(name)
}

/** Answers from a queue (a [Throwable] entry is thrown as the transport failure) and records every call. */
class FakeWeTrakrEngine : WeTrakrHttpEngine {
    val calls = mutableListOf<WeTrakrSentCall>()
    private val answers = ArrayDeque<Any>()

    /** When set, every call suspends on it before answering (to hold a call in flight). */
    var hold: CompletableDeferred<Unit>? = null
    private var inFlight = 0
    var maxInFlight = 0
        private set

    fun reply(status: Int, body: String = "{}", headers: Map<String, String> = emptyMap()) {
        answers += WeTrakrRawResponse(status, body, headers.mapKeys { it.key.lowercase() })
    }

    fun fail(failure: IOException = IOException("connection reset")) {
        answers += failure
    }

    override suspend fun execute(method: WeTrakrHttpMethod, url: String, headers: Map<String, String>, body: String?): WeTrakrRawResponse {
        calls += WeTrakrSentCall(method, url, headers, body)
        inFlight++
        maxInFlight = maxOf(maxInFlight, inFlight)
        try {
            hold?.await()
        } finally {
            inFlight--
        }
        return when (val next = answers.removeFirstOrNull() ?: error("no answer queued for $method $url")) {
            is Throwable -> throw next
            else -> next as WeTrakrRawResponse
        }
    }
}

val WETRAKR_TEST_CONFIG = WeTrakrApiConfiguration(clientId = { "wt-client-key" }, appVersion = "1.3.0-ke100")

fun weTrakrClient(engine: FakeWeTrakrEngine, clock: FakeClock, configuration: WeTrakrApiConfiguration = WETRAKR_TEST_CONFIG) =
    WeTrakrClient(engine, configuration, monotonicMs = { clock.now }, sleep = clock.sleep, jitterMs = { 0L })
