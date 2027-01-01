package com.nuvio.tv.core.calendar

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Cache
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarRepositoryTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    /** The anime feed, answered apart so each test's queue and request count are the TV feed's. */
    private lateinit var animeServer: MockWebServer
    private var animeResponse = MockResponse().setBody("""{"calendar":[],"metadata":{}}""")
    private lateinit var httpCache: Cache
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var clock: MutableClock
    private lateinit var store: CalendarCacheStore
    private lateinit var repository: CalendarRepository

    private val t0EpochMs: Long = Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        animeServer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = animeResponse
            }
            start()
        }
        httpCache = Cache(File(tempFolder.root, "http_cache_validated"), 20L * 1024L * 1024L)
        okHttpClient = OkHttpClient.Builder().cache(httpCache).build()
        clock = MutableClock(t0EpochMs)
        store = CalendarCacheStore(
            cacheDir = File(tempFolder.root, CalendarCacheStore.CACHE_DIR_NAME),
            ioDispatcher = UnconfinedTestDispatcher()
        )
        repository = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = store,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
    }

    @After
    fun tearDown() {
        httpCache.close()
        server.shutdown()
        animeServer.shutdown()
    }

    @Test
    fun `fresh fetch caches snapshot and 6h TTL hit makes zero network calls`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))

        val first = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(first.fromCache)
        assertFalse(first.stale)
        assertEquals(1, first.snapshot.entries.size)
        assertEquals(t0EpochMs, first.snapshot.fetchedAtEpochMs)
        assertEquals(1, server.requestCount)

        // Advance 5h 59m: still within 6h TTL, must not touch the network.
        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS - 60_000L)
        val cached = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(cached.fromCache)
        assertFalse(cached.stale)
        assertEquals(first.snapshot.entries, cached.snapshot.entries)
        assertEquals(1, server.requestCount)
    }

    /** A pre-Spec 193 cache file: no parseVersion key, the 00:00Z row stored as an all-day entry. */
    private fun writeOldRuleCache(fetchedAtEpochMs: Long) {
        val oldFile = store.fileFor(profileId = 1)
        oldFile.parentFile?.mkdirs()
        oldFile.writeText(
            """{"fetchedAtEpochMs":$fetchedAtEpochMs,"horizonEndEpochMs":${fetchedAtEpochMs + 33L * 86_400_000L},
            "entries":[{"simklId":1361012,"imdbId":"tt0068049","tmdbId":null,"showTitle":"The Big Match Revisited",
            "posterPath":null,"season":11,"episode":10,"episodeTitle":"5th November 1972","airInstantEpochMs":null,
            "airDateIso":"2026-12-05","hasAirTime":false}],"consecutiveFailures":0,"nextRetryAtEpochMs":0}"""
        )
    }

    @Test
    fun `cache written before the parse rule changed is refetched inside the TTL and replaced whole`() = runTest {
        writeOldRuleCache(fetchedAtEpochMs = t0EpochMs - 60_000L)
        assertEquals(0, store.read(profileId = 1)!!.parseVersion)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_ALL_MATCHABLE_JSON)
        )

        val refreshed = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(refreshed.fromCache)
        assertEquals(1, server.requestCount)
        assertEquals(SimklCalendarParser.PARSE_VERSION, refreshed.snapshot.parseVersion)
        // The same episode the old cache held all-day is now one timed entry, with no all-day copy left.
        val bigMatch = refreshed.snapshot.entries.filter { it.simklId == 1361012L }
        assertEquals(1, bigMatch.size)
        assertTrue(bigMatch.single().hasAirTime)
        assertEquals(Instant.parse("2026-12-05T00:00:00Z").toEpochMilli(), bigMatch.single().airInstantEpochMs)
        assertEquals(refreshed.snapshot, store.read(profileId = 1))

        val cached = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(cached.fromCache)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a refresh keeps the past week the feed dropped, once and under one parse rule`() = runTest {
        fun entry(id: Long, date: String) = SimklCalendarEntry(
            simklId = id, imdbId = "tt$id", tmdbId = null, showTitle = "Show $id", posterPath = null,
            season = 1, episode = 1, episodeTitle = null, airInstantEpochMs = null, airDateIso = date, hasAirTime = false
        )
        // Now is 5 December; the feed starts at the 4th.
        val fresh = listOf(entry(1, "2026-12-04"), entry(2, "2026-12-09"))
        val previous = CalendarCacheSnapshot(
            fetchedAtEpochMs = 1L,
            horizonEndEpochMs = 1L,
            entries = listOf(
                entry(10, "2026-11-26"), // too old
                entry(11, "2026-11-27"),
                entry(12, "2026-12-03"),
                entry(2, "2026-12-03"), // moved: the feed lists it later
                entry(1, "2026-12-04"),
                entry(13, "2026-12-06") // cancelled: inside the feed, not in it
            ),
            parseVersion = SimklCalendarParser.PARSE_VERSION
        )

        assertEquals(
            listOf(11L, 12L),
            CalendarRepository.keepAiredEntries(previous, fresh, t0EpochMs).map { it.simklId }
        )
        assertEquals(
            emptyList<SimklCalendarEntry>(),
            CalendarRepository.keepAiredEntries(previous.copy(parseVersion = 0), fresh, t0EpochMs)
        )
        assertEquals(emptyList<SimklCalendarEntry>(), CalendarRepository.keepAiredEntries(null, fresh, t0EpochMs))

        // The refresh itself keeps and stores them.
        store.write(1, previous, store.generation(1))
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val refreshed = repository.refresh(profileId = 1, force = true) as CalendarLoadResult.Ready
        assertTrue(refreshed.snapshot.entries.map { it.simklId }.containsAll(listOf(11L, 12L, 2465711L)))
        assertEquals(refreshed.snapshot, store.read(1))
    }

    @Test
    fun `an anime feed failure keeps the previous anime, takes the new TV entries and retries after the backoff`() = runTest {
        val tvFeed = MockResponse().setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
        server.enqueue(tvFeed)
        animeResponse = MockResponse().setBody(SimklCalendarParserTest.ANIME_EXCERPT_JSON)
        val both = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        val anime = both.snapshot.entries.filter { it.isAnime }
        assertEquals(listOf(1224, 5), anime.map { it.episode })
        assertTrue(both.snapshot.entries.any { !it.isAnime })
        assertTrue(both.snapshot.isFresh(clock.millis()))

        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)
        server.enqueue(tvFeed)
        animeResponse = MockResponse().setResponseCode(500)
        val partial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(partial.fromCache)
        assertEquals(anime, partial.snapshot.entries.filter { it.isAnime })
        assertEquals(clock.millis(), partial.snapshot.fetchedAtEpochMs)
        assertFalse(partial.snapshot.isFresh(clock.millis()))

        // In the backoff the partial snapshot serves without a request; after it, both feeds are read again.
        clock.advanceMillis(CalendarRepository.INITIAL_BACKOFF_MS - 1L)
        val waiting = repository.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(waiting.fromCache)
        assertTrue(waiting.stale)
        assertEquals(2, server.requestCount)

        clock.advanceMillis(1L)
        server.enqueue(tvFeed)
        animeResponse = MockResponse().setBody(SimklCalendarParserTest.ANIME_EXCERPT_JSON)
        val recovered = repository.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(recovered.fromCache)
        assertEquals(anime, recovered.snapshot.entries.filter { it.isAnime })
        assertEquals(0, recovered.snapshot.consecutiveFailures)
        assertTrue(recovered.snapshot.isFresh(clock.millis()))
    }

    @Test
    fun `a TV feed failure keeps the cached anime with the rest`() = runTest {
        server.enqueue(MockResponse().setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        animeResponse = MockResponse().setBody(SimklCalendarParserTest.ANIME_EXCERPT_JSON)
        val both = repository.refresh(profileId = 1) as CalendarLoadResult.Ready

        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)
        server.enqueue(MockResponse().setResponseCode(500))
        val failed = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertEquals(both.snapshot.entries, failed.cachedSnapshot!!.entries)
    }

    @Test
    fun `old-rule cache serves only during backoff after a failed refetch and is refetched once it ends`() = runTest {
        writeOldRuleCache(fetchedAtEpochMs = t0EpochMs - 60_000L)
        server.enqueue(MockResponse().setResponseCode(500))

        val failed = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertEquals(0, failed.cachedSnapshot!!.parseVersion)
        assertEquals(1, server.requestCount)

        clock.advanceMillis(CalendarRepository.INITIAL_BACKOFF_MS - 60_000L)
        val inBackoff = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(inBackoff.fromCache)
        assertTrue(inBackoff.stale)
        assertEquals(1, server.requestCount)

        // Past the backoff but still inside the old cache's 6 h TTL: the version guard refetches.
        clock.advanceMillis(60_000L)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_ALL_MATCHABLE_JSON)
        )
        val refreshed = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(refreshed.fromCache)
        assertEquals(2, server.requestCount)
        assertEquals(SimklCalendarParser.PARSE_VERSION, refreshed.snapshot.parseVersion)
    }

    @Test
    fun `fetch bypasses OkHttp HTTP disk cache even when response is cacheable`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Cache-Control", "public, max-age=86400")
                .setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
        )

        val result = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(result.fromCache)
        assertEquals(0, httpCache.writeSuccessCount())
        assertFalse(httpCache.urls().hasNext())
    }

    @Test
    fun `stale cache after 6h triggers network refresh`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))

        repository.refresh(profileId = 1)
        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)

        val refreshed = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(refreshed.fromCache)
        assertFalse(refreshed.stale)
        assertEquals(t0EpochMs + CalendarRepository.CACHE_TTL_MS, refreshed.snapshot.fetchedAtEpochMs)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `failure preserves cached entries and doubles backoff from 30m to 6h cap`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val initial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        val goodEntries = initial.snapshot.entries

        // Make cache stale.
        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)

        val expectedBackoffsMs = listOf(
            30L * 60_000L,   // failure 1: 30m
            60L * 60_000L,   // failure 2: 1h
            120L * 60_000L,  // failure 3: 2h
            240L * 60_000L,  // failure 4: 4h
            360L * 60_000L,  // failure 5: 6h cap
            360L * 60_000L   // failure 6: stays capped at 6h
        )

        var expectedRequests = 1
        expectedBackoffsMs.forEachIndexed { index, expectedBackoff ->
            server.enqueue(MockResponse().setResponseCode(500))
            val failureTime = clock.millis()
            val error = repository.refresh(profileId = 1) as CalendarLoadResult.Error
            expectedRequests += 1

            assertEquals(expectedRequests, server.requestCount)
            val retained = error.cachedSnapshot
            assertNotNull(retained)
            assertEquals(goodEntries, retained!!.entries)
            assertEquals(t0EpochMs, retained.fetchedAtEpochMs)
            assertEquals(index + 1, retained.consecutiveFailures)
            assertEquals(failureTime + expectedBackoff, retained.nextRetryAtEpochMs)

            // Just before backoff expires: returns stale cache without hitting network.
            clock.advanceMillis(expectedBackoff - 1_000L)
            val duringBackoff = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
            assertTrue(duringBackoff.fromCache)
            assertTrue(duringBackoff.stale)
            assertEquals(goodEntries, duringBackoff.snapshot.entries)
            assertEquals(expectedRequests, server.requestCount)

            // Advance past backoff so the next iteration retries.
            clock.advanceMillis(1_000L)
        }
    }

    @Test
    fun `http 200 with HTML error page or truncated JSON keeps cache and enters backoff`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val initial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        val goodEntries = initial.snapshot.entries

        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)

        // HTTP 200 carrying an HTML error page.
        val htmlFailureTime = clock.millis()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>")
        )
        val htmlError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertNotNull(htmlError.cachedSnapshot)
        assertEquals(goodEntries, htmlError.cachedSnapshot!!.entries)
        assertEquals(t0EpochMs, htmlError.cachedSnapshot.fetchedAtEpochMs)
        assertEquals(1, htmlError.cachedSnapshot.consecutiveFailures)
        assertEquals(htmlFailureTime + CalendarRepository.INITIAL_BACKOFF_MS, htmlError.cachedSnapshot.nextRetryAtEpochMs)

        // Advance past the 30m backoff and return HTTP 200 carrying truncated JSON.
        clock.advanceMillis(CalendarRepository.INITIAL_BACKOFF_MS)
        val truncatedFailureTime = clock.millis()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"calendar":[{"simkl_id":2465711""")
        )
        val truncatedError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertNotNull(truncatedError.cachedSnapshot)
        assertEquals(goodEntries, truncatedError.cachedSnapshot!!.entries)
        assertEquals(t0EpochMs, truncatedError.cachedSnapshot.fetchedAtEpochMs)
        assertEquals(2, truncatedError.cachedSnapshot.consecutiveFailures)
        assertEquals(
            truncatedFailureTime + 2L * CalendarRepository.INITIAL_BACKOFF_MS,
            truncatedError.cachedSnapshot.nextRetryAtEpochMs
        )

        // Inside the 1h backoff window: serves intact cache with no additional network call.
        clock.advanceMillis(30L * 60_000L)
        val duringBackoff = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(duringBackoff.fromCache)
        assertTrue(duringBackoff.stale)
        assertEquals(goodEntries, duringBackoff.snapshot.entries)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `offline failure returns intact cache when disk cache exists`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val initial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready

        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)
        server.shutdown()

        val offlineError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertNotNull(offlineError.cachedSnapshot)
        assertEquals(initial.snapshot.entries, offlineError.cachedSnapshot!!.entries)
        assertEquals(t0EpochMs, offlineError.cachedSnapshot.fetchedAtEpochMs)

        // Subsequent call during backoff serves the cached snapshot directly.
        val fromDisk = repository.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(fromDisk.fromCache)
        assertTrue(fromDisk.stale)
        assertEquals(initial.snapshot.entries, fromDisk.snapshot.entries)
    }

    @Test
    fun `first-run failure writes backoff marker, suppresses retry inside window, and retries after`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))

        val firstError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertNull(firstError.cachedSnapshot)
        assertNull(repository.readCache(profileId = 1))
        assertEquals(1, server.requestCount)

        val marker = store.read(profileId = 1)
        assertNotNull(marker)
        assertEquals(0L, marker!!.fetchedAtEpochMs)
        assertEquals(1, marker.consecutiveFailures)
        assertEquals(t0EpochMs + CalendarRepository.INITIAL_BACKOFF_MS, marker.nextRetryAtEpochMs)

        // Second call inside the 30m backoff window must not hit the network.
        clock.advanceMillis(CalendarRepository.INITIAL_BACKOFF_MS - 60_000L)
        val suppressed = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertNull(suppressed.cachedSnapshot)
        assertEquals(1, server.requestCount)

        // Call after the backoff window expires hits the network and succeeds.
        clock.advanceMillis(60_000L)
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val recovered = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(recovered.fromCache)
        assertEquals(0, recovered.snapshot.consecutiveFailures)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `far-future backoff deadline beyond MAX_BACKOFF_MS is ignored without overflow`() = runTest {
        assertFalse(CalendarRepository.isBackoffActive(nowEpochMs = t0EpochMs, nextRetryAtEpochMs = Long.MAX_VALUE))
        assertFalse(CalendarRepository.isBackoffActive(nowEpochMs = -1_000L, nextRetryAtEpochMs = Long.MAX_VALUE))
        assertFalse(CalendarRepository.isBackoffActive(nowEpochMs = t0EpochMs, nextRetryAtEpochMs = t0EpochMs))
        assertFalse(CalendarRepository.isBackoffActive(nowEpochMs = t0EpochMs, nextRetryAtEpochMs = t0EpochMs - 1L))
        assertTrue(CalendarRepository.isBackoffActive(nowEpochMs = t0EpochMs, nextRetryAtEpochMs = t0EpochMs + 1L))
        assertFalse(
            CalendarRepository.isBackoffActive(
                nowEpochMs = t0EpochMs,
                nextRetryAtEpochMs = t0EpochMs + CalendarRepository.MAX_BACKOFF_MS + 1L
            )
        )
        assertTrue(
            CalendarRepository.isBackoffActive(
                nowEpochMs = t0EpochMs,
                nextRetryAtEpochMs = t0EpochMs + CalendarRepository.MAX_BACKOFF_MS
            )
        )

        store.write(
            profileId = 1,
            snapshot = CalendarCacheSnapshot(
                fetchedAtEpochMs = t0EpochMs - CalendarRepository.CACHE_TTL_MS,
                horizonEndEpochMs = t0EpochMs,
                entries = emptyList(),
                consecutiveFailures = 3,
                nextRetryAtEpochMs = t0EpochMs + CalendarRepository.MAX_BACKOFF_MS + 60_000L
            ),
            generation = store.generation(profileId = 1)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))

        val refreshed = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(refreshed.fromCache)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `responses exceeding 16 MB cap by content length or chunked body keep cache and enter backoff`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val initial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        val goodEntries = initial.snapshot.entries

        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)

        // Case 1: declared Content-Length exceeds 16 MB.
        val declaredFailureTime = clock.millis()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("x")
                .setHeader("Content-Length", (CalendarRepository.MAX_RESPONSE_BODY_BYTES + 1L).toString())
        )
        val declaredError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertTrue(declaredError.cause is IOException)
        assertTrue(declaredError.cause?.message?.contains("too large") == true)
        assertNotNull(declaredError.cachedSnapshot)
        assertEquals(goodEntries, declaredError.cachedSnapshot!!.entries)
        assertEquals(1, declaredError.cachedSnapshot.consecutiveFailures)
        assertEquals(
            declaredFailureTime + CalendarRepository.INITIAL_BACKOFF_MS,
            declaredError.cachedSnapshot.nextRetryAtEpochMs
        )

        // Case 2: chunked response (no Content-Length) exceeds 16 MB.
        clock.advanceMillis(CalendarRepository.INITIAL_BACKOFF_MS)
        val chunkedFailureTime = clock.millis()
        val oversizedBuffer = Buffer().apply {
            val chunk = ByteArray(64 * 1024) { ' '.code.toByte() }
            writeUtf8("""{"calendar":[""")
            repeat(257) { write(chunk) } // 16 MiB + 64 KiB > 16 MB cap
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setChunkedBody(oversizedBuffer, 64 * 1024)
        )
        val chunkedError = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertTrue(chunkedError.cause is IOException)
        assertTrue(chunkedError.cause?.message?.contains("exceeded") == true)
        assertNotNull(chunkedError.cachedSnapshot)
        assertEquals(goodEntries, chunkedError.cachedSnapshot!!.entries)
        assertEquals(2, chunkedError.cachedSnapshot.consecutiveFailures)
        assertEquals(
            chunkedFailureTime + 2L * CalendarRepository.INITIAL_BACKOFF_MS,
            chunkedError.cachedSnapshot.nextRetryAtEpochMs
        )
    }

    @Test
    fun `cancelling coroutine while fetch is in flight cancels OkHttp call and delivers no result`() = runBlocking {
        val requestArrived = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val callCancelled = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseServer.await(5, TimeUnit.SECONDS)
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
            }
        }

        val cancelClient = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    callCancelled.countDown()
                }
            })
            .build()
        val cancelStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, "calendar_cancel"),
            ioDispatcher = Dispatchers.IO
        )
        val cancelRepo = CalendarRepository(
            okHttpClient = cancelClient,
            cacheStore = cancelStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )

        var delivered: CalendarLoadResult? = null
        val job = launch(Dispatchers.IO) {
            delivered = cancelRepo.refresh(profileId = 1)
        }
        try {
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()

            assertTrue(job.isCancelled)
            assertTrue(callCancelled.await(5, TimeUnit.SECONDS))
            assertNull(delivered)
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun `disk write failure during successful fetch still returns Ready`() = runTest {
        // A regular file where the cache directory should be forces FileOutputStream to throw IOException.
        val blockingFile = File(tempFolder.root, "not_a_directory").apply { writeText("block") }
        val failingStore = CalendarCacheStore(
            cacheDir = blockingFile,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        val repo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = failingStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))

        val result = repo.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(result.fromCache)
        assertFalse(result.stale)
        assertEquals(1, result.snapshot.entries.size)
        // With no in-memory snapshot (D13), a failed disk write leaves no cached file to read.
        assertNull(repo.readCache(profileId = 1))
    }

    @Test
    fun `fetch in flight when profile is deleted refuses write, leaves no file, and returns Error`() = runBlocking {
        val ioStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, "calendar_delete_in_flight"),
            ioDispatcher = Dispatchers.IO
        )
        val ioRepo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = ioStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
            }
        }

        val deferred = async(Dispatchers.IO) { ioRepo.refresh(profileId = 1) }
        try {
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
            // Delete the profile while the fetch is in flight at the server.
            ioStore.delete(profileId = 1)
        } finally {
            releaseResponse.countDown()
        }

        val result = deferred.await() as CalendarLoadResult.Error
        assertTrue(result.cause is IOException)
        assertNull(result.cachedSnapshot)
        assertFalse(ioStore.fileFor(1).exists())
        assertNull(ioRepo.readCache(profileId = 1))
    }

    @Test
    fun `a caller queued across a delete neither fetches nor persists for the deleted profile`() = runBlocking {
        val ioStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, "calendar_delete_queued"),
            ioDispatcher = Dispatchers.IO
        )
        val ioRepo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = ioStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
            }
        }

        // Two coalesced callers: the first is provably in flight at the server before the second
        // starts, so the second is the queued one and captures the pre-delete generation (D13).
        val first = async(Dispatchers.IO) { ioRepo.refresh(profileId = 1) }
        var second: Deferred<CalendarLoadResult>? = null
        try {
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
            val secondStarted = CountDownLatch(1)
            second = async(Dispatchers.IO) {
                secondStarted.countDown()
                ioRepo.refresh(profileId = 1)
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            // The queued caller captures its generation and parks; the pause lets it get there first.
            delay(100)
            assertFalse(second.isCompleted)
            ioStore.delete(profileId = 1)
        } finally {
            releaseResponse.countDown()
        }

        val results = listOf(first, requireNotNull(second)).awaitAll()
        assertTrue(results.all { it is CalendarLoadResult.Error })
        // Only the in-flight caller reached the server: a queued caller must not fetch for a deleted profile.
        assertEquals(1, server.requestCount)
        assertFalse(ioStore.fileFor(1).exists())
        assertNull(ioRepo.readCache(profileId = 1))
    }

    @Test
    fun `failing fetch across a delete returns Error without the deleted profile's snapshot`() = runBlocking {
        val ioStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, "calendar_delete_failing"),
            ioDispatcher = Dispatchers.IO
        )
        val ioRepo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = ioStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        // A good cache first, so the failure branch has a snapshot it could wrongly hand back.
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        assertTrue(ioRepo.refresh(profileId = 1) is CalendarLoadResult.Ready)
        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)

        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                return MockResponse().setResponseCode(500)
            }
        }

        val deferred = async(Dispatchers.IO) { ioRepo.refresh(profileId = 1) }
        try {
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
            ioStore.delete(profileId = 1)
        } finally {
            releaseResponse.countDown()
        }

        val result = deferred.await() as CalendarLoadResult.Error
        assertTrue(result.cause is IOException)
        // The deleted profile's snapshot must not come back through the failure branch.
        assertNull(result.cachedSnapshot)
        assertFalse(ioStore.fileFor(1).exists())
        assertNull(ioRepo.readCache(profileId = 1))
    }

    @Test
    fun `cold start reads from disk and delete removes the file so the next getOrRefresh fetches`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val initial = repository.refresh(profileId = 1) as CalendarLoadResult.Ready
        assertEquals(1, server.requestCount)

        // Cold start: new store and repository over the same cache directory read from disk.
        val coldStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, CalendarCacheStore.CACHE_DIR_NAME),
            ioDispatcher = UnconfinedTestDispatcher()
        )
        val coldRepo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = coldStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        assertEquals(initial.snapshot, coldRepo.readCache(profileId = 1))

        // Delete removes the file and bumps the generation; readCache returns null and next getOrRefresh fetches.
        coldStore.delete(profileId = 1)
        assertNull(coldRepo.readCache(profileId = 1))
        assertFalse(coldStore.fileFor(1).exists())

        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val refetched = coldRepo.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(refetched.fromCache)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `force true bypasses active backoff and fresh TTL`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        repository.refresh(profileId = 1)

        // Expire TTL and fail once so 30m backoff is active.
        clock.advanceMillis(CalendarRepository.CACHE_TTL_MS)
        server.enqueue(MockResponse().setResponseCode(502))
        val failed = repository.refresh(profileId = 1) as CalendarLoadResult.Error
        assertEquals(1, failed.cachedSnapshot!!.consecutiveFailures)

        // Immediately force retry: must bypass backoff, hit network, and reset failure counters.
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val forcedAfterBackoff = repository.refresh(profileId = 1, force = true) as CalendarLoadResult.Ready
        assertFalse(forcedAfterBackoff.fromCache)
        assertEquals(0, forcedAfterBackoff.snapshot.consecutiveFailures)
        assertEquals(0L, forcedAfterBackoff.snapshot.nextRetryAtEpochMs)
        assertEquals(3, server.requestCount)

        // Immediately force refresh while cache is fresh: must bypass TTL too.
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val forcedWhileFresh = repository.refresh(profileId = 1, force = true) as CalendarLoadResult.Ready
        assertFalse(forcedWhileFresh.fromCache)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `coalesces concurrent refreshes for the same profile`() = runBlocking {
        val ioStore = CalendarCacheStore(
            cacheDir = File(tempFolder.root, "calendar_concurrent"),
            ioDispatcher = Dispatchers.IO
        )
        val ioRepo = CalendarRepository(
            okHttpClient = okHttpClient,
            cacheStore = ioStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON)
            }
        }

        val first = async(Dispatchers.IO) { ioRepo.refresh(profileId = 1) }
        assertTrue(requestArrived.await(5, TimeUnit.SECONDS))

        // Caller 2 starts while caller 1 is provably blocked inside the server response.
        val secondEntered = CountDownLatch(1)
        val second = async(Dispatchers.IO) {
            secondEntered.countDown()
            ioRepo.refresh(profileId = 1)
        }
        assertTrue(secondEntered.await(5, TimeUnit.SECONDS))
        // Give caller 2 time to reach the per-profile mutex and verify it is blocked on caller 1.
        Thread.sleep(50)
        assertFalse(second.isCompleted)

        releaseResponse.countDown()
        val results = listOf(first, second).awaitAll()

        assertEquals(1, server.requestCount)
        assertTrue(results.all { it is CalendarLoadResult.Ready })
        val ready = results.map { it as CalendarLoadResult.Ready }
        assertEquals(1, ready.count { !it.fromCache })
        assertEquals(1, ready.count { it.fromCache })
    }

    @Test
    fun `disk write failure returns Ready with persisted false and backs off subsequent getOrRefresh calls`() = runTest {
        // A regular file as cacheDir forces CalendarCacheStore.write to fail with IOException.
        val blockingFile = tempFolder.newFile("not_a_directory")
        val failingStore = CalendarCacheStore(
            cacheDir = blockingFile,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        val failingRepo = CalendarRepository(
            okHttpClient = OkHttpClient.Builder().build(),
            cacheStore = failingStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))

        val first = failingRepo.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(first.fromCache)
        assertFalse(first.persisted)
        assertTrue(first.snapshot.entries.isNotEmpty())
        assertEquals(1, server.requestCount)

        // Immediate retry within 30m backoff must not hit the network again.
        clock.advanceMillis(10_000L)
        val second = failingRepo.getOrRefresh(profileId = 1)
        assertTrue(second is CalendarLoadResult.Error)
        assertEquals(1, server.requestCount)

        // Explicit force=true bypasses write-failure backoff.
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val forced = failingRepo.refresh(profileId = 1, force = true) as CalendarLoadResult.Ready
        assertFalse(forced.persisted)
        assertEquals(2, server.requestCount)

        // Recovery: once disk becomes writable, a force=true refresh persists and clears write backoff.
        assertTrue(blockingFile.delete())
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val recovered = failingRepo.refresh(profileId = 1, force = true) as CalendarLoadResult.Ready
        assertTrue(recovered.persisted)
        assertFalse(recovered.fromCache)
        assertEquals(3, server.requestCount)

        // After recovery, the cache is fresh on disk and getOrRefresh serves it without network or backoff.
        val cachedAfterRecovery = failingRepo.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertTrue(cachedAfterRecovery.fromCache)
        assertFalse(cachedAfterRecovery.stale)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `profile delete invalidates pending write backoff and simultaneous network plus write failure backs off`() = runTest {
        val blockingFile = tempFolder.newFile("blocking_for_delete")
        val failingStore = CalendarCacheStore(
            cacheDir = blockingFile,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        val failingRepo = CalendarRepository(
            okHttpClient = OkHttpClient.Builder().build(),
            cacheStore = failingStore,
            clock = clock,
            calendarUrl = server.url("/calendar/v2/tv.json").toString(),
            animeCalendarUrl = animeServer.url("/calendar/v2/anime.json").toString()
        )

        // Simultaneous network failure + disk-write failure records write backoff.
        server.enqueue(MockResponse().setResponseCode(500))
        val netAndDiskError = failingRepo.getOrRefresh(profileId = 1)
        assertTrue(netAndDiskError is CalendarLoadResult.Error)
        assertEquals(1, server.requestCount)

        // Immediate retry stays in backoff (0 extra HTTP requests).
        clock.advanceMillis(10_000L)
        val backedOff = failingRepo.getOrRefresh(profileId = 1)
        assertTrue(backedOff is CalendarLoadResult.Error)
        assertEquals(1, server.requestCount)

        // Deleting the profile bumps generation and invalidates the pending write backoff entry.
        failingStore.delete(profileId = 1)
        server.enqueue(MockResponse().setResponseCode(200).setBody(SimklCalendarParserTest.LIVE_EXCERPT_JSON))
        val afterDelete = failingRepo.getOrRefresh(profileId = 1) as CalendarLoadResult.Ready
        assertFalse(afterDelete.fromCache)
        assertFalse(afterDelete.persisted)
        assertEquals(2, server.requestCount)
    }

    private class MutableClock(
        private var currentEpochMs: Long,
        private val zoneId: ZoneId = ZoneOffset.UTC
    ) : Clock() {
        fun advanceMillis(deltaMs: Long) {
            currentEpochMs += deltaMs
        }

        override fun getZone(): ZoneId = zoneId

        override fun withZone(zone: ZoneId): Clock = MutableClock(currentEpochMs, zone)

        override fun instant(): Instant = Instant.ofEpochMilli(currentEpochMs)
    }
}
