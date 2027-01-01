package com.nuvio.tv.data.wetrakr

import android.util.Log
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingHistoryWriter
import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingMutationResult
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingScrobbleAction
import com.nuvio.tv.core.tracking.TrackingScrobbleEvent
import com.nuvio.tv.core.tracking.TrackingScrobbler
import com.nuvio.tv.data.simkl.entryEpisode
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.round
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** At or above this a play counts as watched: KE's own threshold, sent to WeTrakr as `min_progress` (default 80). */
internal const val WETRAKR_WATCHED_PERCENT = 90.0

/**
 * WeTrakr's scrobble (Spec 166 W1d; API Scrobble page, read 2026-11-30): one call per player event, never on a timer.
 * Every call carries `min_progress=90` (WeTrakr: "the same value on start, checkin and stop"), so a stop at 90 % or more
 * logs a play and one below keeps the title paused in the playing list (Continue Watching). Seeks send nothing (the next
 * event carries the position) and a pause saves the position, so the defaults stay. KE's player already drops short
 * plays, so no delayed start (ysosrs). `404` = WeTrakr could not resolve the title: nothing changed, nothing to do.
 * Failures are thrown (the coordinator logs them) and not retried: the next event covers them. While the profile or the
 * app key is paused, a start, a pause or an unfinished stop is dropped and a watching stop becomes a pending mark (W1e,
 * as Simkl): a watching stop is a history write, so it goes through [WeTrakrHistoryWriter]'s order. An anime-only
 * episode ([weTrakrAnimeTitle], D10/D11) sends only its watching stop: WeTrakr places it on its own show, so a start, a
 * pause or an unfinished stop would come back as a resume row under the show's ids beside KE's local anime one, which
 * Remove cannot reach (its resume stays local). Its marks are never sent, so that stop is ordered and counted with the
 * writes ([WeTrakrHistoryWriter.countedSend]) but never kept: while paused it is dropped (pending marks never hold anime).
 */
class WeTrakrScrobbler(
    private val session: WeTrakrSession,
    private val writer: WeTrakrHistoryWriter,
    private val appVersion: String
) : TrackingScrobbler {
    override val providerId = TrackingProviderId.WETRAKR

    override suspend fun scrobble(profileId: Int, action: TrackingScrobbleAction, event: TrackingScrobbleEvent) {
        if (!event.progressPercent.isFinite()) return
        val target = event.media.toWeTrakrTarget()
        val watchingStop = action == TrackingScrobbleAction.STOP && event.progressPercent >= WETRAKR_WATCHED_PERCENT
        val title = target?.let(::weTrakrPlaybackTitle)
            ?: event.media.weTrakrAnimeTitle()?.takeIf { watchingStop }
            ?: return
        val request = WeTrakrRequest(
            WeTrakrHttpMethod.POST,
            "/scrobble/${action.wireValue}",
            query = mapOf("min_progress" to WETRAKR_WATCHED_PERCENT.toInt().toString()),
            jsonBody = weTrakrScrobbleBody(title, event.progressPercent, appVersion)
        )
        val send: suspend () -> Unit = {
            try {
                session.call(profileId, request)
            } catch (failure: WeTrakrApiException) {
                if (failure.status != 404) throw failure
            }
        }
        if (target != null && watchingStop) {
            writer.watchedStop(profileId, target, send)
            return
        }
        try {
            // An anime episode's finished play lands on WeTrakr's show (D11), which may be a Library row: ordered and
            // counted with the writes, so a Library decision taken meanwhile is taken again.
            if (watchingStop) writer.countedSend(send) else send()
        } catch (failure: WeTrakrException) {
            // Dropped: nothing to keep from a start, a pause, an unfinished stop or an anime episode's watching stop.
            if (!failure.isPause) throw failure
        }
    }
}

/**
 * Watched marks made in KE (Spec 166 W1d): `POST /sync/tracking` with status `watched` and `allow_rewatch: false` (a mark
 * of a title already watched adds no second play; real plays come from the scrobble), unmarks `POST
 * /sync/tracking/remove/all` (every play of that film or episode). Up to [BATCH] items a call. Only titles with an IMDb,
 * TMDB or TVDB id are sent ([toWeTrakrTarget]); the rest count as not found and stay local ([isWeTrakrUnmatchable]).
 *
 * While the profile or the app key is paused ([isPause]) a write is kept as pending marks and sent after the reset (W1e,
 * Simkl's `SimklHistoryWriter` parity); it then counts as done. Writes run one at a time ([lock]): live ones, replayed
 * ones and watching stops, so a replayed mark never overtakes the user's later word on the same title. A live write
 * drops the kept marks of the opposite op on its keys before it is sent and the same op's once it went (a failed send
 * leaves an equal kept mark to go later). Grant changes clear the kept marks under [lock] too ([clearPending]), so a
 * replay in flight finishes before the account changes and none starts over the next grant with the old one's marks.
 */
class WeTrakrHistoryWriter(
    private val session: WeTrakrSession,
    private val pending: WeTrakrPendingMarks,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val logRefused: (Int) -> Unit = { Log.w(TAG, "WeTrakr refused $it pending marks; dropped") }
) : TrackingHistoryWriter {
    override val providerId = TrackingProviderId.WETRAKR

    private val lock = Mutex()

    /** Every send made under [lock] (marks, watching stops, replays, Library writes); read by [listWrite]'s callers. */
    private val sends = AtomicLong()

    /** The send count now: a Library write reads it before its sync and passes it to [listWrite]. */
    internal fun sendCount(): Long = sends.get()

    override suspend fun addToHistory(profileId: Int, items: Collection<TrackingHistoryItem>): TrackingMutationResult {
        val targets = items.mapNotNull { item -> item.media.toWeTrakrTarget()?.let { it to item.watchedAtEpochMs } }
        return liveWrite(profileId, items.size, targets, WeTrakrPendingOp.ADD, allowRewatch = false)
    }

    override suspend fun removeFromHistory(profileId: Int, items: Collection<TrackingMediaReference>): TrackingMutationResult {
        val targets = items.mapNotNull { media -> media.toWeTrakrTarget()?.let { it to null } }
        return liveWrite(profileId, items.size, targets, WeTrakrPendingOp.REMOVE, allowRewatch = false)
    }

    /** A scrobble stop that marks [target] watched ([WeTrakrScrobbler]): ordered with the marks, kept like one when paused. */
    internal suspend fun watchedStop(profileId: Int, target: WeTrakrTarget, send: suspend () -> Unit) {
        lock.withLock {
            pending.supersede(profileId, listOf(target), onlyOp = WeTrakrPendingOp.REMOVE)
            try {
                sends.incrementAndGet()
                send()
            } catch (failure: WeTrakrException) {
                if (!failure.isPause) throw failure
                // A finished play: replayed as a real watch at the time it ended.
                pending.add(profileId, listOf(target.toPendingMark(WeTrakrPendingOp.ADD, nowEpochMs(), allowRewatch = true)))
                return@withLock
            }
            pending.supersede(profileId, listOf(target))
        }
    }

    /** A play sent outside the marks (an anime episode's finished play, D11): ordered and counted under [lock], never kept. */
    internal suspend fun countedSend(send: suspend () -> Unit) {
        lock.withLock {
            sends.incrementAndGet()
            send()
        }
    }

    /**
     * Sends [profileId]'s pending marks, oldest first, one call per run of marks sent alike. A batch WeTrakr refuses for
     * good ([isRefusedForGood]) is dropped and logged; any other failure (a pause too) keeps it and is thrown.
     */
    suspend fun replayPending(profileId: Int) {
        while (true) {
            lock.withLock {
                val batch = pending.firstBatch(profileId, BATCH)
                if (batch.isEmpty()) return
                val first = batch.first()
                val targets = batch.mapNotNull { mark -> mark.target()?.let { it to mark.watchedAtEpochMs } }
                try {
                    if (targets.isNotEmpty()) {
                        sends.incrementAndGet()
                        post(profileId, first.op, targets, first.allowRewatch)
                    }
                } catch (failure: WeTrakrApiException) {
                    if (!failure.isRefusedForGood) throw failure
                    logRefused(batch.size)
                }
                pending.drop(profileId, batch)
            }
        }
    }

    /** The account on [profileId] changed: its kept marks were the old grant's. Waits for a write in flight. */
    suspend fun clearPending(profileId: Int) {
        lock.withLock { pending.clear(profileId) }
    }

    private suspend fun liveWrite(
        profileId: Int,
        attempted: Int,
        targets: List<Pair<WeTrakrTarget, Long?>>,
        op: WeTrakrPendingOp,
        allowRewatch: Boolean
    ): TrackingMutationResult {
        if (attempted == 0) return TrackingMutationResult(0)
        var notFound = attempted - targets.size
        if (targets.isEmpty()) return TrackingMutationResult(attempted, notFound)
        lock.withLock {
            pending.supersede(profileId, targets.map { it.first }, onlyOp = op.opposite)
            val chunks = targets.chunked(BATCH)
            for ((index, chunk) in chunks.withIndex()) {
                val reply = try {
                    sends.incrementAndGet()
                    post(profileId, op, chunk, allowRewatch)
                } catch (failure: WeTrakrException) {
                    if (!failure.isPause) throw failure
                    // This chunk and the rest go after the reset; the chunks already sent stay sent.
                    val unsent = chunks.drop(index).flatten()
                    pending.add(profileId, unsent.map { (target, at) -> target.toPendingMark(op, at ?: nowEpochMs(), allowRewatch) })
                    return TrackingMutationResult(attempted, notFound)
                }
                notFound += weTrakrNotFoundCount(reply.body).coerceAtMost(chunk.size)
                // A mark by hand leaves a kept real play to be replayed (it logs the play the hand mark would not).
                pending.supersede(profileId, chunk.map { it.first }, keepRealPlays = !allowRewatch)
            }
        }
        return TrackingMutationResult(attemptedCount = attempted, notFoundCount = notFound)
    }

    /**
     * A Library write (W2a: a status set or taken away, a whole title's plays removed). It takes its turn with the marks;
     * nothing is kept for later: a pause fails it (the Library keeps showing WeTrakr's last state, Simkl's E4).
     *
     * [decide] runs under [lock] and gives the requests, sent in order (empty: nothing to send). Its argument is true when
     * anything was sent since [seenSends] (a mark or stop that went while the caller synced, or another Library write): the
     * caller's decision may be stale and must be taken again from a fresh pull, so a planning add never moves a title a
     * watch has just put on Watched, and a removal never wipes a watch that overtook it. No send can start while [lock]
     * is held. A failure after the first request went is a [WeTrakrPartialWriteException], so the caller can say what
     * did change (450955cc Q2).
     */
    internal suspend fun listWrite(
        profileId: Int,
        seenSends: Long,
        decide: suspend (stale: Boolean) -> List<WeTrakrRequest>
    ): List<WeTrakrResponse> = lock.withLock {
        decide(sends.get() != seenSends).mapIndexed { index, request ->
            sends.incrementAndGet()
            try {
                session.call(profileId, request)
            } catch (failure: WeTrakrException) {
                if (index == 0) throw failure
                throw WeTrakrPartialWriteException(index, failure)
            }
        }
    }

    private suspend fun post(profileId: Int, op: WeTrakrPendingOp, targets: List<Pair<WeTrakrTarget, Long?>>, allowRewatch: Boolean): WeTrakrResponse {
        val adding = op == WeTrakrPendingOp.ADD
        val path = if (adding) "/sync/tracking" else "/sync/tracking/remove/all"
        val body = weTrakrWatchedBody(targets, withDates = adding, allowRewatch = allowRewatch.takeIf { adding })
        return session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.POST, path, jsonBody = body))
    }

    private companion object {
        const val TAG = "WeTrakrWrites"

        /** WeTrakr takes up to 5,000 items and 1 MB a write; 1,000 stays well inside both. */
        const val BATCH = 1_000
    }
}

/** A Library write's first [sent] requests went through, then [failure] failed the next one (index [sent]). */
class WeTrakrPartialWriteException(val sent: Int, val failure: WeTrakrException) :
    WeTrakrException(failure.message ?: "WeTrakr write partly sent", failure)

/**
 * The profile or the app key is paused: an allowance spent (checked before sending, or answered `429` with a daily
 * code) or the key turned off (`423`, D7). A write then waits; nothing else about it is wrong.
 */
internal val WeTrakrException.isPause: Boolean
    get() = this is WeTrakrPausedException || (this is WeTrakrApiException && (isDailyLimit || isKeySuspended))

/**
 * A write WeTrakr will refuse the same way every time (a bad body): a 4xx that is not about the account (401, 403),
 * a timeout (408), a write in progress (409), the key (423) or an allowance (429). A 400 without WeTrakr's error code (an
 * edge page) is not WeTrakr's word on the body either.
 */
internal val WeTrakrApiException.isRefusedForGood: Boolean
    get() = status in 400..499 && status !in setOf(401, 403, 408, 409, 423, 429) && (status != 400 || error != null)

/**
 * A film or one episode as WeTrakr is sent it: the title's IMDb, TMDB and TVDB ids (an episode's are its show's) plus,
 * for an episode, its season and number in the show's own numbering. Null for a whole series, an episode without a
 * season, or a title with none of those ids (an anime-only episode is scrobbled by [weTrakrAnimeTitle], never marked).
 */
internal data class WeTrakrTarget(
    val ids: WeTrakrIds,
    val title: String?,
    val year: Int?,
    val season: Int?,
    val number: Int?
) {
    val isMovie: Boolean get() = season == null
}

internal fun TrackingMediaReference.toWeTrakrTarget(): WeTrakrTarget? {
    val weTrakrIds = ids.toWeTrakrIds() ?: return null
    val name = title?.trim()?.takeIf(String::isNotEmpty)
    val episode = episode
    if (episode == null) {
        val movie = kind == TrackingMediaKind.MOVIE || catalog?.contentType?.trim()?.lowercase() in MOVIE_TYPES
        return if (movie) WeTrakrTarget(weTrakrIds, name, year, null, null) else null
    }
    val season = episode.season?.takeIf { it >= 0 } ?: return null
    if (episode.number < 0) return null
    return WeTrakrTarget(weTrakrIds, name, year, season, episode.number)
}

private val MOVIE_TYPES = setOf("movie", "film")

/** `{"imdb":..,"tmdb":..,"tvdb":..}`, the external ids WeTrakr resolves by. */
internal fun WeTrakrIds.requestIds(): JsonObject = buildJsonObject {
    imdb?.let { put("imdb", it) }
    tmdb?.let { put("tmdb", it) }
    tvdb?.let { put("tvdb", it) }
}

/** The media object of a scrobble or a playing-list cancel: ids, plus title and year when known (they help resolve). */
internal fun weTrakrMediaObject(ids: WeTrakrIds, title: String?, year: Int?): JsonObject = buildJsonObject {
    put("ids", ids.requestIds())
    title?.let { put("title", it) }
    year?.let { put("year", it) }
}

/** `{movie}` or `{show, episode}`: the scrobble's and the cancel's shared title part. */
internal fun weTrakrPlaybackTitle(target: WeTrakrTarget): JsonObject = buildJsonObject {
    val media = weTrakrMediaObject(target.ids, target.title, target.year)
    if (target.isMovie) {
        put("movie", media)
    } else {
        put("show", media)
        put("episode", buildJsonObject {
            put("season", checkNotNull(target.season))
            put("number", checkNotNull(target.number))
        })
    }
}

/**
 * `{show, episode}` for an anime episode named by no IMDb, TMDB or TVDB id but by its MyAnimeList or Kitsu entry (Spec 166
 * D10; WeTrakr Scrobble page, read 2026-12-03: "A show sent with only a MyAnimeList or Kitsu id is read the anime way:
 * that id names one season, so send the episode number as that entry counts it, from 1"). The entry and its number are
 * Simkl's [entryEpisode] (the video id `mal:ID:N` / `kitsu:ID:N`, else a reference named only by entry ids). Null for
 * anything else, an AniList/AniDB entry included (the page names only those two for entry numbering). Watching stops
 * only (D11, [WeTrakrScrobbler]): WeTrakr documents this shape for the scrobble alone, so marks of such titles stay local.
 */
internal fun TrackingMediaReference.weTrakrAnimeTitle(): JsonObject? {
    if (ids.toWeTrakrIds() != null) return null
    val entry = entryEpisode()?.takeIf { it.number >= 1 } ?: return null
    val key = when (entry.key) {
        "mal" -> "myanimelist"
        "kitsu" -> "kitsu"
        else -> return null
    }
    return buildJsonObject {
        put("show", buildJsonObject {
            put("ids", buildJsonObject { put(key, entry.id) })
            title?.trim()?.takeIf(String::isNotEmpty)?.let { put("title", it) }
            year?.let { put("year", it) }
        })
        put("episode", buildJsonObject { put("number", entry.number) })
    }
}

/** `/scrobble/{action}` body: the title ([weTrakrPlaybackTitle] or [weTrakrAnimeTitle]), `progress` (0-100, two decimals) and `app_version`. */
internal fun weTrakrScrobbleBody(title: JsonObject, progressPercent: Double, appVersion: String): String = buildJsonObject {
    title.forEach { (key, value) -> put(key, value) }
    put("progress", round(progressPercent.coerceIn(0.0, 100.0) * 100.0) / 100.0)
    put("app_version", appVersion)
}.toString()

/**
 * `/sync/tracking` (and `/remove/all`) body, in WeTrakr's documented nested form: films under `movies`, each with
 * `status: watched`; episodes under `shows`, one object per show with `status: watched` and `seasons[].episodes[]`
 * (WeTrakr: "with nested seasons only the nested items are removed, never the whole show"). [withDates] adds each item's
 * `tracked_at` (none before 2001: WeTrakr then uses its now); [allowRewatch] goes on the body when set.
 */
internal fun weTrakrWatchedBody(items: List<Pair<WeTrakrTarget, Long?>>, withDates: Boolean, allowRewatch: Boolean?): String {
    fun JsonObjectBuilder.trackedAt(at: Long?) {
        if (withDates) weTrakrTime(at)?.let { put("tracked_at", it) }
    }
    val movies = items.filter { it.first.isMovie }.distinctBy { it.first.ids }
    val shows = items.filterNot { it.first.isMovie }.groupBy { it.first.ids }
    return buildJsonObject {
        if (movies.isNotEmpty()) putJsonArray("movies") {
            movies.forEach { (target, at) ->
                addJsonObject {
                    put("ids", target.ids.requestIds())
                    put("status", WeTrakrStatus.WATCHED.apiValue)
                    trackedAt(at)
                }
            }
        }
        if (shows.isNotEmpty()) putJsonArray("shows") {
            shows.forEach { (ids, episodes) ->
                addJsonObject {
                    put("ids", ids.requestIds())
                    put("status", WeTrakrStatus.WATCHED.apiValue)
                    putJsonArray("seasons") {
                        episodes.groupBy { checkNotNull(it.first.season) }.toSortedMap().forEach { (season, inSeason) ->
                            addJsonObject {
                                put("number", season)
                                putJsonArray("episodes") {
                                    inSeason.distinctBy { it.first.number }.forEach { (target, at) ->
                                        addJsonObject {
                                            put("number", checkNotNull(target.number))
                                            trackedAt(at)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        allowRewatch?.let { put("allow_rewatch", it) }
    }.toString()
}

/** "2026-11-17T05:21:03Z"; null for none or before 2001 (a missing or bogus time). */
internal fun weTrakrTime(epochMs: Long?): String? =
    epochMs?.takeIf { it >= MIN_TRACKED_AT_MS }?.let { Instant.ofEpochMilli(it).toString() }

private const val MIN_TRACKED_AT_MS = 978_307_200_000L

/**
 * The items a tracking write could not resolve (`notFound`, `not_found` read too): films one each, a show its nested
 * episodes (one when it lists none). 0 for a reply without them or one that does not parse.
 */
internal fun weTrakrNotFoundCount(body: String): Int {
    val root = try {
        weTrakrJson.parseToJsonElement(body) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } ?: return 0
    val missing = (root["notFound"] ?: root["not_found"]) as? JsonObject ?: return 0
    return missing.values.sumOf { list ->
        (list as? JsonArray)?.sumOf { item ->
            val seasons = (item as? JsonObject)?.get("seasons") as? JsonArray
            val nested = seasons?.sumOf { ((it as? JsonObject)?.get("episodes") as? JsonArray)?.size ?: 0 } ?: 0
            nested.coerceAtLeast(1)
        } ?: 0
    }
}
