package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.network.AddonHostGuard
import com.nuvio.tv.core.network.tls.AddonCertPins
import com.nuvio.tv.core.network.tls.AddonTlsTrust
import com.nuvio.tv.core.network.tls.platformTrustManager
import com.nuvio.tv.core.player.MemoryBudget
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * Spec 187 (finding 12/F34): six addons on one host, each answering in [ANSWER_MS], fetched
 * the way the stream search does (a [withFetchSlot] permit per addon, its deadline started at the
 * permit, Retrofit on the HTTP client). Times are scaled down from the real 20 s answer / 25 s
 * deadline; the ratio is what matters: one answer fits the deadline, two in a row do not.
 */
class AddonHostLimitTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `the api client lets all six addons on one host answer inside the deadline`() {
        val context = mockk<Context>(relaxed = true) { every { cacheDir } returns tmp.root }
        val client = NetworkModule.provideApiOkHttpClient(
            context,
            AddonTlsTrust(platformTrustManager()) { AddonCertPins.EMPTY },
            AddonHostGuard()
        )

        val outcomes = fetchSixAddonsOnOneHost(client)

        assertTrue(client.dispatcher.maxRequestsPerHost >= 2 * MemoryBudget.streamFetchConcurrency)
        assertEquals(ADDONS, outcomes.count { it == "ok" })
        assertEquals(0, outcomes.count { it == "timeout" })
    }

    @Test
    fun `a default-dispatcher client still cuts the sixth addon on one host inside its deadline`() {
        val client = OkHttpClient()

        val outcomes = fetchSixAddonsOnOneHost(client)

        // OkHttp's per-host default (5) holds the sixth call in its queue until a socket frees;
        // that wait runs on the sixth addon's deadline, so it is cut though it answers in time.
        assertEquals(5, client.dispatcher.maxRequestsPerHost)
        assertEquals(5, outcomes.count { it == "ok" })
        assertEquals(1, outcomes.count { it == "timeout" })
    }

    private fun fetchSixAddonsOnOneHost(client: OkHttpClient): List<String> {
        repeat(ADDONS) {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"streams":[]}""")
                    .setHeadersDelay(ANSWER_MS, TimeUnit.MILLISECONDS)
            )
        }
        val api = NetworkModule.provideAddonApi(
            NetworkModule.provideRetrofit(
                client,
                NetworkModule.provideWireConverterFactory(NetworkModule.provideWireJson())
            )
        )
        // The low-RAM tier's search concurrency (MemoryBudget.streamFetchConcurrency on the Shield).
        val slots = Semaphore(ADDONS)
        return runBlocking(Dispatchers.IO) {
            List(ADDONS) { i ->
                async {
                    try {
                        withFetchSlot(slots, DEADLINE_MS, onStart = {}) {
                            api.getStreams(server.url("/addon$i/stream/movie/tt1.json").toString(), null)
                        }
                        "ok"
                    } catch (_: TimeoutCancellationException) {
                        "timeout"
                    }
                }
            }.awaitAll()
        }
    }

    private companion object {
        const val ADDONS = 6
        const val ANSWER_MS = 2_000L
        const val DEADLINE_MS = 3_000L
    }
}
