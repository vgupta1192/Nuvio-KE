package com.nuvio.tv.core.calendar

import android.util.Log
import com.nuvio.tv.core.di.Validated
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Fetches, parses, and caches Simkl's TV and anime calendars (`https://data.simkl.in/calendar/v2/`)
 * per profile via [CalendarCacheStore] (Spec 175 D13).
 *
 * Refresh policy:
 * - 6 h TTL: fresh disk cache returns immediately with zero network calls. A cache parsed under
 *   an older [SimklCalendarParser.PARSE_VERSION] is never fresh (it still serves during backoff).
 * - Per-profile coalescing: concurrent refreshes for the same profile serialize on a per-profile
 *   [Mutex], so callers opening Calendar and Home's premiere scan never double-fetch.
 * - Generation guard: captures [CalendarCacheStore.generation] before fetching so a profile
 *   deletion mid-fetch refuses the write and returns [CalendarLoadResult.Error].
 * - Failure backoff: IO/HTTP/parse failures preserve existing cached entries and `fetchedAtEpochMs`,
 *   increment `consecutiveFailures`, and schedule `nextRetryAtEpochMs` with doubling backoff
 *   (`30m -> 1h -> 2h -> 4h -> 6h` cap). Backoff deadlines further than [MAX_BACKOFF_MS] in the
 *   future (e.g. clock jump or corrupt marker) are ignored.
 * - Anime feed: when only it fails, the refresh still succeeds with the new TV entries and the
 *   previous anime ones, and the same backoff schedules the retry. A TV failure keeps the whole cache.
 * - Past week: the feed starts at yesterday, so a refresh keeps the entries of the last
 *   [KEEP_AIRED_DAYS] days from the snapshot it replaces ([keepAiredEntries]).
 * - `force = true` bypasses both TTL and backoff (used by the Calendar screen's Retry action).
 */
@Singleton
class CalendarRepository internal constructor(
    private val okHttpClient: OkHttpClient,
    private val cacheStore: CalendarCacheStore,
    private val clock: Clock = Clock.systemUTC(),
    private val calendarUrl: String = SIMKL_TV_CALENDAR_URL,
    private val animeCalendarUrl: String = SIMKL_ANIME_CALENDAR_URL
) {

    @Inject
    constructor(
        @Validated okHttpClient: OkHttpClient,
        cacheStore: CalendarCacheStore
    ) : this(
        okHttpClient = okHttpClient,
        cacheStore = cacheStore,
        clock = Clock.systemUTC(),
        calendarUrl = SIMKL_TV_CALENDAR_URL,
        animeCalendarUrl = SIMKL_ANIME_CALENDAR_URL
    )

    private data class WriteBackoff(
        val generation: Long,
        val failures: Int,
        val nextRetryAtEpochMs: Long
    )

    private enum class PersistOutcome { PERSISTED, WRITE_FAILED, INVALIDATED }

    private val profileMutexes = ConcurrentHashMap<Int, Mutex>()
    private val writeBackoffs = ConcurrentHashMap<Int, WriteBackoff>()

    private fun mutexFor(profileId: Int): Mutex = profileMutexes.computeIfAbsent(profileId) { Mutex() }

    /**
     * Reads the current on-disk snapshot for [profileId] through [CalendarCacheStore], or `null`
     * if no valid snapshot has ever been fetched.
     */
    suspend fun readCache(profileId: Int): CalendarCacheSnapshot? =
        cacheStore.read(profileId)?.takeIf { it.fetchedAtEpochMs > 0L }

    /**
     * Returns a cached snapshot if fresh or in backoff, otherwise fetches from Simkl.
     */
    suspend fun getOrRefresh(profileId: Int): CalendarLoadResult =
        refresh(profileId = profileId, force = false)

    /**
     * Loads or refreshes the Simkl calendar for [profileId].
     *
     * When [force] is `false`, a fresh cache ([CalendarCacheSnapshot.isFresh]) returns [CalendarLoadResult.Ready] with
     * `fromCache = true, stale = false`, and an active backoff window returns either a stale
     * cached snapshot (`Ready(fromCache = true, stale = true)`) or a no-cache
     * [CalendarLoadResult.Error] without touching the network.
     *
     * When [force] is `true`, both TTL and backoff are bypassed.
     */
    suspend fun refresh(profileId: Int, force: Boolean = false): CalendarLoadResult {
        // Captured before the lock: a caller parked here while a delete lands must not adopt the
        // post-delete generation and write a deleted profile's snapshot back (D13).
        val entryGeneration = cacheStore.generation(profileId)
        return mutexFor(profileId).withLock {
            if (cacheStore.generation(profileId) != entryGeneration) {
                writeBackoffs.remove(profileId)
                return@withLock CalendarLoadResult.Error(
                    cause = IOException("calendar cache invalidated for profile $profileId"),
                    cachedSnapshot = null
                )
            }
            val now = clock.millis()
            val cached = cacheStore.read(profileId)
            val goodCache = cached?.takeIf { it.fetchedAtEpochMs > 0L }

            if (!force) {
                if (goodCache != null && goodCache.isFresh(now)) {
                    return@withLock CalendarLoadResult.Ready(
                        snapshot = goodCache,
                        fromCache = true,
                        stale = false
                    )
                }
                val diskBackoffUntil = cached?.nextRetryAtEpochMs ?: 0L
                val writeBackoffUntil = writeBackoffs[profileId]
                    ?.takeIf { it.generation == entryGeneration }
                    ?.nextRetryAtEpochMs
                    ?: 0L
                val activeBackoffUntil = when {
                    isBackoffActive(now, diskBackoffUntil) -> diskBackoffUntil
                    isBackoffActive(now, writeBackoffUntil) -> writeBackoffUntil
                    else -> 0L
                }
                if (activeBackoffUntil > 0L) {
                    return@withLock if (goodCache != null) {
                        CalendarLoadResult.Ready(
                            snapshot = goodCache,
                            fromCache = true,
                            stale = true
                        )
                    } else {
                        CalendarLoadResult.Error(
                            cause = IOException("Calendar refresh in backoff until $activeBackoffUntil"),
                            cachedSnapshot = null
                        )
                    }
                }
            }

            val tvEntries = try {
                fetchAndParse(calendarUrl, SimklCalendarFeed.TV, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Calendar refresh failed for profile $profileId: ${e.javaClass.simpleName}: ${e.message}")
                val nextFailures = (cached?.consecutiveFailures ?: 0) + 1
                val nextRetryAt = now + computeBackoffMs(nextFailures)
                if (goodCache != null) {
                    val updated = goodCache.copy(
                        consecutiveFailures = nextFailures,
                        nextRetryAtEpochMs = nextRetryAt
                    )
                    when (persistBestEffort(profileId, updated, entryGeneration)) {
                        PersistOutcome.PERSISTED -> writeBackoffs.remove(profileId)
                        PersistOutcome.WRITE_FAILED -> recordWriteBackoff(profileId, entryGeneration, now)
                        PersistOutcome.INVALIDATED -> {
                            writeBackoffs.remove(profileId)
                            return@withLock CalendarLoadResult.Error(
                                cause = IOException("calendar cache invalidated for profile $profileId"),
                                cachedSnapshot = null
                            )
                        }
                    }
                    return@withLock CalendarLoadResult.Error(
                        cause = e,
                        cachedSnapshot = updated
                    )
                } else {
                    val backoffMarker = CalendarCacheSnapshot(
                        fetchedAtEpochMs = 0L,
                        horizonEndEpochMs = 0L,
                        entries = emptyList(),
                        consecutiveFailures = nextFailures,
                        nextRetryAtEpochMs = nextRetryAt
                    )
                    when (persistBestEffort(profileId, backoffMarker, entryGeneration)) {
                        PersistOutcome.PERSISTED, PersistOutcome.INVALIDATED -> writeBackoffs.remove(profileId)
                        PersistOutcome.WRITE_FAILED -> recordWriteBackoff(profileId, entryGeneration, now)
                    }
                    return@withLock CalendarLoadResult.Error(
                        cause = e,
                        cachedSnapshot = null
                    )
                }
            }

            val animeEntries = try {
                fetchAndParse(animeCalendarUrl, SimklCalendarFeed.ANIME, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Anime calendar refresh failed for profile $profileId: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            val entries = tvEntries + (animeEntries ?: currentRuleEntries(goodCache).filter { it.isAnime })
            val failures = if (animeEntries == null) (cached?.consecutiveFailures ?: 0) + 1 else 0

            val fresh = CalendarCacheSnapshot(
                fetchedAtEpochMs = now,
                horizonEndEpochMs = now + SimklCalendarParser.HORIZON_FUTURE_DAYS * MILLIS_PER_DAY,
                entries = keepAiredEntries(goodCache, entries, now) + entries,
                consecutiveFailures = failures,
                nextRetryAtEpochMs = if (failures > 0) now + computeBackoffMs(failures) else 0L,
                parseVersion = SimklCalendarParser.PARSE_VERSION
            )
            val persisted = when (persistBestEffort(profileId, fresh, entryGeneration)) {
                PersistOutcome.PERSISTED -> {
                    writeBackoffs.remove(profileId)
                    true
                }
                PersistOutcome.WRITE_FAILED -> {
                    recordWriteBackoff(profileId, entryGeneration, now)
                    false
                }
                PersistOutcome.INVALIDATED -> {
                    writeBackoffs.remove(profileId)
                    return@withLock CalendarLoadResult.Error(
                        cause = IOException("calendar cache invalidated for profile $profileId"),
                        cachedSnapshot = null
                    )
                }
            }
            CalendarLoadResult.Ready(
                snapshot = fresh,
                fromCache = false,
                stale = false,
                persisted = persisted
            )
        }
    }

    private fun recordWriteBackoff(profileId: Int, generation: Long, nowEpochMs: Long) {
        val prevFailures = writeBackoffs[profileId]
            ?.takeIf { it.generation == generation }
            ?.failures
            ?: 0
        val nextFailures = prevFailures + 1
        writeBackoffs[profileId] = WriteBackoff(
            generation = generation,
            failures = nextFailures,
            nextRetryAtEpochMs = nowEpochMs + computeBackoffMs(nextFailures)
        )
    }

    /**
     * Persists [snapshot] under [generation]. Distinguishes profile invalidation from disk I/O
     * failures so callers know whether a later disk read can observe [snapshot]. Always rethrows
     * [CancellationException].
     */
    private suspend fun persistBestEffort(
        profileId: Int,
        snapshot: CalendarCacheSnapshot,
        generation: Long
    ): PersistOutcome = try {
        if (cacheStore.write(profileId, snapshot, generation)) {
            PersistOutcome.PERSISTED
        } else {
            PersistOutcome.INVALIDATED
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Calendar cache write failed for profile $profileId: ${e.javaClass.simpleName}: ${e.message}")
        PersistOutcome.WRITE_FAILED
    }

    private suspend fun fetchAndParse(
        url: String,
        feed: SimklCalendarFeed,
        nowEpochMs: Long
    ): List<SimklCalendarEntry> {
        val request = Request.Builder()
            .url(url)
            .cacheControl(NO_HTTP_CACHE)
            .get()
            .build()
        val call = okHttpClient.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val entries = response.use { res ->
                            if (!res.isSuccessful) {
                                throw IOException("Simkl calendar HTTP ${res.code}")
                            }
                            val contentLength = res.body.contentLength()
                            if (contentLength > MAX_RESPONSE_BODY_BYTES) {
                                throw IOException(
                                    "Simkl calendar response too large: $contentLength bytes (cap $MAX_RESPONSE_BODY_BYTES)"
                                )
                            }
                            BoundedInputStream(res.body.byteStream(), MAX_RESPONSE_BODY_BYTES).use { stream ->
                                SimklCalendarParser.parse(stream, nowEpochMs, feed)
                            }
                        }
                        if (continuation.isActive) {
                            continuation.resume(entries)
                        }
                    } catch (e: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long
    ) : InputStream() {
        private var totalRead: Long = 0L

        override fun read(): Int {
            if (totalRead >= maxBytes) {
                if (delegate.read() != -1) {
                    throw IOException("Simkl calendar response exceeded $maxBytes bytes")
                }
                return -1
            }
            val value = delegate.read()
            if (value != -1) {
                totalRead += 1L
            }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = maxBytes - totalRead
            if (remaining < 0L) {
                throw IOException("Simkl calendar response exceeded $maxBytes bytes")
            }
            val toRead = minOf(len.toLong(), remaining + 1L).toInt()
            val count = delegate.read(b, off, toRead)
            if (count > 0) {
                totalRead += count.toLong()
                if (totalRead > maxBytes) {
                    throw IOException("Simkl calendar response exceeded $maxBytes bytes")
                }
            }
            return count
        }

        override fun close() {
            delegate.close()
        }
    }

    internal companion object {
        private const val TAG = "CalendarRepository"
        internal const val SIMKL_TV_CALENDAR_URL = "https://data.simkl.in/calendar/v2/tv.json"
        internal const val SIMKL_ANIME_CALENDAR_URL = "https://data.simkl.in/calendar/v2/anime.json"
        internal const val CACHE_TTL_MS: Long = 6L * 60L * 60L * 1000L
        internal const val INITIAL_BACKOFF_MS: Long = 30L * 60L * 1000L
        internal const val MAX_BACKOFF_MS: Long = 6L * 60L * 60L * 1000L
        internal const val MAX_RESPONSE_BODY_BYTES: Long = 16L * 1024L * 1024L
        private const val MILLIS_PER_DAY: Long = 24L * 60L * 60L * 1000L
        private val NO_HTTP_CACHE: CacheControl = CacheControl.Builder().noCache().noStore().build()

        /** The agenda looks back 7 local days; one more covers zones behind UTC. */
        private const val KEEP_AIRED_DAYS: Long = 8L

        /**
         * Entries of [previous] that aired in the last [KEEP_AIRED_DAYS] days and that the [fresh]
         * feed no longer covers: dated up to yesterday (its first day, which can be partial) and not in
         * it. A later entry missing from it was moved or cancelled. A snapshot
         * from another parse rule gives nothing.
         */
        internal fun keepAiredEntries(
            previous: CalendarCacheSnapshot?,
            fresh: List<SimklCalendarEntry>,
            nowEpochMs: Long
        ): List<SimklCalendarEntry> {
            val yesterday = Instant.ofEpochMilli(nowEpochMs).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
            // ISO dates compare as text.
            val kept = yesterday.minusDays(KEEP_AIRED_DAYS - 1).toString()..yesterday.toString()
            val listed = fresh.mapTo(HashSet()) { Triple(it.simklId, it.season, it.episode) }
            return currentRuleEntries(previous).filter {
                it.airDateIso in kept && Triple(it.simklId, it.season, it.episode) !in listed
            }
        }

        private fun currentRuleEntries(snapshot: CalendarCacheSnapshot?): List<SimklCalendarEntry> =
            snapshot?.takeIf { it.parseVersion == SimklCalendarParser.PARSE_VERSION }?.entries.orEmpty()

        internal fun isBackoffActive(nowEpochMs: Long, nextRetryAtEpochMs: Long): Boolean {
            if (nextRetryAtEpochMs <= nowEpochMs) return false
            return (nextRetryAtEpochMs - nowEpochMs) in 1L..MAX_BACKOFF_MS
        }

        /**
         * Doubling backoff starting at 30 min and capped at 6 h:
         * 1 -> 30m, 2 -> 1h, 3 -> 2h, 4 -> 4h, 5+ -> 6h.
         */
        internal fun computeBackoffMs(consecutiveFailures: Int): Long {
            val shift = (consecutiveFailures.coerceAtLeast(1) - 1).coerceAtMost(4)
            return (INITIAL_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}
