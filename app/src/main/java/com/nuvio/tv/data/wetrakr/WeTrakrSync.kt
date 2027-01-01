package com.nuvio.tv.data.wetrakr

import android.util.Log
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Brings a profile's [WeTrakrSnapshot] up to date the way WeTrakr asks (Spec 166 W1c; API Sync page, read 2026-11-30):
 * `GET /sync/last_activities` first. An unchanged `all` stamp the journal had already caught up with is a quiet check:
 * only the check time is saved (ysosrs `b6cd8f3d4`). Otherwise only the sections whose stamps moved are read:
 *
 * - Status lists (Library shelves): arrivals from `/sync/tracking/{status}/{movies|shows}?from_date=` (an arrival also
 *   leaves the other lists), departures from the journal (`GET /sync/journal`, read from 5 s before the stored mark,
 *   entries already applied skipped). A tracking list's `from_date` never shows what left it; the journal does.
 *   `400 JOURNAL_EXPIRED` (over 30 days) = a full sync. The mark is the `last_activities` read, never the later journal
 *   reply, so a change made between the two is read again next run.
 * - Watched movies and episodes (compact rows, 5,000 a page, `X-Pagination-Next` cursor): the rows changed since the mark
 *   when a watched stamp moved, all of them again when a removed stamp moved (a deleted play changes a row the journal
 *   only names per play). Rows are WeTrakr's own counts, never kept by hand.
 * - Playing (Continue Watching's resume points; no journal entries): read again whenever `last_playback_at` moved.
 *
 * A full sync also runs once [FULL_RESYNC_MS] has passed since the last one (D8), so a change the incremental path missed
 * or a field WeTrakr renamed (R1) is repaired within a day; it costs about 15 calls for a small library, 44 for a large.
 *
 * The reply of `last_activities` is read before the fetches it anchors and saved only when every fetch succeeded, so a
 * failed run reads the same sections again next time. Automatic runs (app start, resume, profile switch) skip within
 * [AUTOMATIC_FLOOR_MS] of the last check; nothing is sent while the profile or the app key is paused. A
 * [TrackingRefreshIntent.HELD_MARKS] run sends the kept marks and reads nothing (Spec 166 D21).
 */
class WeTrakrSync(
    private val session: WeTrakrSession,
    private val store: WeTrakrSyncStore,
    private val accounts: TrackingAccountStore,
    private val replayPending: suspend (profileId: Int) -> Unit = {},
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    private val locksGuard = Mutex()
    private val locks = mutableMapOf<Int, Mutex>()

    /** Per profile: when the last run that settled ([refresh] true) started. */
    private val settledStarts = MutableStateFlow<Map<Int, Long>>(emptyMap())

    /** Profiles with a pull running now. */
    private val pulling = MutableStateFlow<Set<Int>>(emptySet())

    /**
     * Per profile: the generation and start of the last run that reached WeTrakr, failed or not (an entry is read and
     * written under its profile's lock; concurrent because two profiles may sync at once).
     */
    private val attempts = ConcurrentHashMap<Int, Pair<Long, Long>>()


    /** When [profileId]'s last settled run started (null: none since the app started). */
    fun settledRunStart(profileId: Int): Flow<Long?> = settledStarts.map { it[profileId] }.distinctUntilChanged()

    fun isPulling(profileId: Int): Flow<Boolean> = pulling.map { profileId in it }.distinctUntilChanged()

    /**
     * True when the snapshot now holds WeTrakr's state as of this call (synced, or nothing had moved) and every kept mark
     * went (W1e); false when it was skipped (signed out, paused, the automatic floor), the account changed meanwhile, or
     * kept marks are still unsent. WeTrakr failures of the pull throw ([WeTrakrException]); nothing is saved then.
     */
    suspend fun refresh(profileId: Int, intent: TrackingRefreshIntent): Boolean {
        val startedAt = nowEpochMs()
        val settled = run(profileId, intent)
        // Never backwards: runs overlap and may end out of order.
        if (settled) settledStarts.update { it + (profileId to maxOf(it[profileId] ?: startedAt, startedAt)) }
        return settled
    }

    private suspend fun run(profileId: Int, intent: TrackingRefreshIntent): Boolean {
        if (!signedIn(profileId) || session.quota.isPaused(profileId)) return false
        // Outside the sync lock, first: marks the pull reads back must have gone. A batch that fails for now must not
        // hold the sync back either: it stays kept and goes next run, and the run reports not settled, so the screen
        // keeps the marks WeTrakr has not got yet (Simkl's rule).
        val replayed = try {
            replayPending(profileId)
            true
        } catch (failure: IOException) {
            Log.w(TAG, "WeTrakr pending marks not sent: ${failure.javaClass.simpleName}")
            false
        }
        // Spec 166 D21/D24: WeTrakr is not in use, so nothing reads a fresh snapshot; the kept marks were the run's work.
        if (intent == TrackingRefreshIntent.HELD_MARKS) return false
        return pull(profileId, intent) && replayed
    }

    /**
     * A pull only (no kept-mark replay), for a decision taken under [WeTrakrHistoryWriter]'s lock: the replay takes that
     * lock, the pull only the sync lock. True when the snapshot now holds WeTrakr's state (Simkl's `pullNow`).
     */
    internal suspend fun pullNow(profileId: Int): Boolean =
        signedIn(profileId) && !session.quota.isPaused(profileId) && pull(profileId, TrackingRefreshIntent.USER_INITIATED)

    private suspend fun signedIn(profileId: Int): Boolean =
        accounts.get(profileId, TrackingProviderId.WETRAKR)?.let { !it.revoked } == true

    private suspend fun pull(profileId: Int, intent: TrackingRefreshIntent): Boolean = lockFor(profileId).withLock {
        pulling.update { it + profileId }
        try {
            pullLocked(profileId, intent)
        } finally {
            pulling.update { it - profileId }
        }
    }

    private suspend fun pullLocked(profileId: Int, intent: TrackingRefreshIntent): Boolean {
        val account = accounts.get(profileId, TrackingProviderId.WETRAKR)?.takeIf { !it.revoked } ?: return false
        if (session.quota.isPaused(profileId)) return false
        val generation = store.generation(profileId)
        val current = store.get(profileId)
        if (intent == TrackingRefreshIntent.AUTOMATIC) {
            val now = nowEpochMs()
            fun recent(at: Long?) = at != null && now - at in 0 until AUTOMATIC_FLOOR_MS
            // A failing run is not retried on every resume either: each try costs a full sync's calls.
            // Same grant only: a new sign-in (a cleared store, a new generation) syncs at once.
            val attempt = attempts[profileId]?.takeIf { it.first == generation }?.second
            if (recent(attempt) || (current?.journalMark != null && recent(account.lastSyncedAtEpochMs))) return false
        }
        val startedAt = nowEpochMs()
        attempts[profileId] = generation to startedAt

        val activities = decodeWeTrakrActivities(get(profileId, "/sync/last_activities"))
        // A full sync over a snapshot that failed under [FULL_RESYNC_MS] ago: the incremental path runs instead, so a
        // section the full read cannot decode costs one full sync a day, not one per run (or per cold start: the try is
        // saved before the read), and the other sections keep syncing. A successful full sync leaves no try behind.
        val fullTried = current?.fullAttemptEpochMs?.let { startedAt - it in 0 until FULL_RESYNC_MS } == true
        suspend fun resync(over: WeTrakrSnapshot): WeTrakrSnapshot {
            // A grant change meanwhile drops this write, and the final save below with it.
            store.saveIf(profileId, generation, over.copy(fullAttemptEpochMs = startedAt))
            return fullSync(profileId, activities, startedAt)
        }
        val next = when {
            current?.journalMark == null -> fullSync(profileId, activities, startedAt)
            fullSyncDue(current, startedAt) && !fullTried -> resync(current)
            isQuiet(current, activities) -> null
            else -> incremental(profileId, current, activities)
                ?: if (fullTried) throw WeTrakrException("WeTrakr full sync failed recently") else resync(current)
        }
        if (next != null && !store.saveIf(profileId, generation, next)) return false
        // The check time, for this grant only: a sign-in that landed meanwhile cleared the store (a new generation).
        if (store.generation(profileId) != generation) return false
        accounts.update(profileId, TrackingProviderId.WETRAKR) { stored ->
            stored?.takeIf { !it.revoked }?.copy(lastSyncedAtEpochMs = nowEpochMs()) ?: stored
        }
        return true
    }

    /**
     * Drops the resume points of [contentId] (only the episode's when [season] and [episode] are given) at WeTrakr, then
     * from the snapshot (Continue Watching > Remove). The targets come from WeTrakr's playing list as it is now, not the
     * snapshot, so a pause made since the last sync goes too: one read (episodes only for an episode, both lists for a
     * title), then `DELETE /scrobble/playing` per session, always with the title in the body (WeTrakr: without one it
     * cancels the latest session, whatever it is). A cancel logs no play and puts the title back as it was. `404` = already
     * gone. A fresh row is the title's when its ids name [contentId], or its WeTrakr id is the one the snapshot's session
     * of [contentId] resolved to (a fresh row may lack the id a list row filled in). The type is the snapshot's session's
     * when it has one: TMDB and TVDB number films and shows apart, so `tmdb:N` must not cancel the other type's N; with
     * none known, both lists are read. The calls run outside the sync lock (a long full sync must not hold a removal past
     * the router's time bound); only the snapshot edit takes it, and the router's bound can end that wait after the cancels
     * went: the snapshot then keeps the session until the playing list is read again (its stamp moved, or the daily full
     * sync; Simkl's accepted window). Any other failure, a session that cannot be named in a cancel too, is thrown after
     * the others were tried.
     */
    suspend fun removePlayback(profileId: Int, contentId: String, season: Int?, episode: Int?) {
        if (isWeTrakrUnmatchable(contentId)) return
        val generation = store.generation(profileId)
        val episodeOnly = season != null && episode != null
        val known = store.get(profileId)?.let(::weTrakrNamedPlaying).orEmpty()
            .filter { it.contentId == contentId && (!episodeOnly || (it.season == season && it.episode == episode)) }
        val knownIds = known.mapNotNullTo(HashSet()) { it.trackingProviderItemId?.toLongOrNull() }
        val types = when {
            episodeOnly -> listOf(WeTrakrMediaType.SHOW)
            known.isNotEmpty() -> known.map { if (it.season == null) WeTrakrMediaType.MOVIE else WeTrakrMediaType.SHOW }.distinct()
            else -> WeTrakrMediaType.entries
        }
        val targets = types.flatMap { playingRows(profileId, it) }.filter { playing ->
            val show = playing.show
            val titleIds = show?.ids ?: playing.ids
            (titleIds.namedBy(contentId) || titleIds.wetrakr in knownIds) &&
                (!episodeOnly || (show != null && playing.season == season && playing.number == episode))
        }
        var firstFailure: WeTrakrException? = null
        val cancelled = targets.filter { playing ->
            val body = weTrakrCancelBody(playing) ?: run {
                if (firstFailure == null) firstFailure = WeTrakrException("WeTrakr session without external ids")
                return@filter false
            }
            try {
                session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.DELETE, "/scrobble/playing", jsonBody = body))
                true
            } catch (failure: WeTrakrException) {
                val gone = failure is WeTrakrApiException && failure.status == 404
                if (!gone && firstFailure == null) firstFailure = failure
                gone
            }
        }
        if (cancelled.isNotEmpty()) {
            lockFor(profileId).withLock {
                val snapshot = store.get(profileId) ?: return@withLock
                val kept = snapshot.playing.filterNot { held -> cancelled.any { it.samePlaybackAs(held) } }
                store.saveIf(profileId, generation, snapshot.copy(playing = kept))
            }
        }
        firstFailure?.let { throw it }
    }

    /**
     * Nothing moved since the last sync, and the journal had shown everything up to that stamp: `last_activities` moves
     * at write time, the journal about 5 s later, so a stamp past the mark still has entries to read.
     */
    private fun isQuiet(current: WeTrakrSnapshot, activities: Map<String, String>): Boolean {
        val all = activities[ALL] ?: return false
        if (all != current.activities[ALL]) return false
        val allAt = parseWeTrakrTime(all) ?: return false
        val markAt = parseWeTrakrTime(current.journalMark) ?: return false
        return allAt <= markAt
    }

    /** The last full sync is a day old (D8), or its time is unknown or ahead of the device clock (a clock set back). */
    private fun fullSyncDue(current: WeTrakrSnapshot, now: Long): Boolean {
        val last = current.lastFullSyncEpochMs ?: return true
        return now - last !in 0 until FULL_RESYNC_MS
    }

    private suspend fun fullSync(profileId: Int, activities: Map<String, String>, startedAt: Long): WeTrakrSnapshot {
        val movies = watchedMovies(profileId)
        val episodes = watchedEpisodes(profileId)
        val lists = WeTrakrStatus.entries.associateWith { status ->
            status.targets.flatMap { target -> listRows(profileId, status, target, fromDate = null) }
        }
        val playing = WeTrakrMediaType.entries.flatMap { playingRows(profileId, it) }
        val ratings = WeTrakrMediaType.entries.flatMap { target -> ratingRows(profileId, target).mapNotNull { it.rating } }
        return WeTrakrSnapshot(
            activities = activities,
            // Read before the fetches: a change made while they ran is read again, never missed. The device clock only
            // for an account with no stamp at all (nothing to miss before it).
            journalMark = activities.anchor() ?: Instant.ofEpochMilli(nowEpochMs() - JOURNAL_OVERLAP_MS).toString(),
            lastFullSyncEpochMs = startedAt,
            watchedMovies = movies,
            watchedEpisodes = episodes,
            lists = lists,
            playing = playing,
            ratings = ratings
        ).withWatchedMoviesOnly()
    }

    /**
     * Null when the journal cannot bring the snapshot up to date (expired, too long to read, a read stamp renamed): do a
     * full sync.
     */
    private suspend fun incremental(profileId: Int, current: WeTrakrSnapshot, activities: Map<String, String>): WeTrakrSnapshot? {
        // WeTrakr: "once a field appears it stays". A stamp read below that the saved reply had and this one lacks is a
        // renamed field (R1): compared as null from now on, its section would never read as moved again. A full sync
        // instead (checked before the journal, so it costs no journal call) takes the new reply as the baseline. Only the
        // stamps read here count, and a stamp with an old name (hold, once paused) is present when either name is.
        if (READ_STAMPS.any { names -> names.any(current.activities::containsKey) && names.none(activities::containsKey) }) {
            return null
        }
        val mark = checkNotNull(current.journalMark)
        val from = overlap(mark) ?: return null
        val journal = readJournal(profileId, from) ?: return null
        val applied = current.appliedEntryIds.toHashSet()
        var next = current.withDepartures(journal.entries.filter { it.entryId !in applied })

        fun moved(vararg keys: String) = keys.any { activities[it] != current.activities[it] }

        next = when {
            moved(MOVIES_REMOVED) -> next.copy(watchedMovies = watchedMovies(profileId))
            moved(MOVIES_WATCHED) ->
                next.copy(watchedMovies = mergeWatchedMovies(next.watchedMovies, watchedMovies(profileId, from)))
            else -> next
        }
        next = when {
            // A show's whole history removed (remove/all on the show) may move only the shows' stamp.
            moved(EPISODES_REMOVED, SHOWS_REMOVED) ->
                next.copy(watchedEpisodes = watchedEpisodes(profileId))
            moved(EPISODES_WATCHED) ->
                next.copy(watchedEpisodes = mergeWatchedEpisodes(next.watchedEpisodes, watchedEpisodes(profileId, from)))
            else -> next
        }
        for (status in WeTrakrStatus.entries) {
            for (target in status.targets) {
                if (!moved(*status.stampKeys(target).toTypedArray())) continue
                next = next.withArrivals(status, listRows(profileId, status, target, from))
            }
        }
        if (WeTrakrMediaType.entries.any { moved(it.playbackStamp) }) {
            next = next.copy(playing = WeTrakrMediaType.entries.flatMap { playingRows(profileId, it) })
        }
        if (moved(RATINGS_UPDATED, RATINGS_REMOVED)) {
            next = next.withRatings(WeTrakrMediaType.entries.flatMap { target -> ratingRows(profileId, target, from) })
        }

        // Anchored to the activities read, which came before every fetch of this run: the journal's own visible_until is
        // later, and a list change between the two would fall before the next run's from_date. Never backwards.
        val newMark = listOfNotNull(activities.anchor(), journal.visibleUntil?.takeIf { parseWeTrakrTime(it) != null })
            .minByOrNull { parseWeTrakrTime(it)!! }
            ?.takeIf { parseWeTrakrTime(it)!! > parseWeTrakrTime(mark)!! }
            ?: mark
        // Only the entries the next read's overlap can bring again need remembering.
        val keepFrom = parseWeTrakrTime(newMark)!! - JOURNAL_OVERLAP_MS
        val keep = journal.entries.filter { (parseWeTrakrTime(it.actionAt) ?: Long.MAX_VALUE) >= keepFrom }.map { it.entryId }
        return next.copy(activities = activities, journalMark = newMark, appliedEntryIds = keep).withWatchedMoviesOnly()
    }

    /** Every page of the journal from [from]; null when it expired (`400 JOURNAL_EXPIRED`) or runs past [MAX_JOURNAL_PAGES]. */
    private suspend fun readJournal(profileId: Int, from: String): WeTrakrJournal? {
        val entries = mutableListOf<WeTrakrJournalEntry>()
        var visibleUntil: String? = null
        var previous: List<WeTrakrJournalEntry>? = null
        var rows = 0
        // Several rows of which none decode, across the whole read: a renamed field (R1). The journal is the only source of
        // departures, so reading past it would lose every removal. Same threshold as [decodedOrFail].
        fun done(): WeTrakrJournal {
            if (rows >= 2 && entries.isEmpty()) throw unexpectedShape()
            return WeTrakrJournal(entries, visibleUntil)
        }
        for (page in 1..MAX_JOURNAL_PAGES) {
            val query = mapOf("from_date" to from, "limit" to JOURNAL_LIMIT.toString(), "page" to page.toString())
            val response = try {
                session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/journal", query))
            } catch (failure: WeTrakrApiException) {
                if (failure.status == 400 && failure.error == ERROR_JOURNAL_EXPIRED) return null
                throw failure
            }
            val decoded = decodeWeTrakrJournal(response.body)
            // The first page's, an empty one's too: later pages can only reach further, and what they bring is remembered
            // as applied.
            if (page == 1) visibleUntil = decoded.visibleUntil
            if (decoded.rowCount == 0) return done()
            rows += decoded.rowCount
            // The same page again (`page` ignored): reading on would only repeat it, and stopping would skip the rest.
            if (decoded.entries.isNotEmpty() && decoded.entries == previous) return null
            previous = decoded.entries
            entries += decoded.entries
            if (!hasMorePages(response, page, decoded.rowCount, servedSize(response, JOURNAL_LIMIT))) return done()
        }
        return null
    }

    private suspend fun listRows(profileId: Int, status: WeTrakrStatus, target: WeTrakrMediaType, fromDate: String?): List<WeTrakrListEntry> {
        val query = buildMap {
            put("extended", if (target == WeTrakrMediaType.MOVIE) "movie_level_1" else "show_level_1")
            fromDate?.let { put("from_date", it) }
        }
        return pagedRows(profileId, "/sync/tracking/${status.apiValue}/${target.section}", query)
            .decodedOrFail { decodeWeTrakrListEntries(it, target) }
    }

    /** The ratings of [target] (W2d; compact, `from_date` when given; with it, ratings taken away since come too). */
    private suspend fun ratingRows(profileId: Int, target: WeTrakrMediaType, fromDate: String? = null): List<WeTrakrRatingRow> =
        compactRows(profileId, "/sync/ratings/${target.section}", fromDate).decodedOrFail { decodeWeTrakrRatings(it, target) }

    /**
     * Changes [profileId]'s stored snapshot under the sync lock, so a pull in flight cannot overwrite it (the ratings
     * writer keeps what it just sent: a sync until WeTrakr's stamp moves would read the old value). Dropped when the
     * grant changed since [generation] or there is no snapshot.
     */
    suspend fun editSnapshot(profileId: Int, generation: Long, edit: (WeTrakrSnapshot) -> WeTrakrSnapshot) {
        lockFor(profileId).withLock {
            val snapshot = store.get(profileId) ?: return@withLock
            store.saveIf(profileId, generation, edit(snapshot))
        }
    }

    private suspend fun playingRows(profileId: Int, target: WeTrakrMediaType): List<WeTrakrPlaying> =
        pagedRows(profileId, "/sync/tracking/playing/${target.playingSection}", emptyMap()).decodedOrFail { decodeWeTrakrPlaying(it, target) }

    private suspend fun watchedMovies(profileId: Int, from: String? = null): List<WeTrakrWatchedMovie> =
        compactRows(profileId, "/sync/tracking/watched/movies", from).decodedOrFail(::decodeWeTrakrWatchedMovies)

    private suspend fun watchedEpisodes(profileId: Int, from: String? = null): List<WeTrakrWatchedEpisode> =
        compactRows(profileId, "/sync/tracking/watched/episodes", from).decodedOrFail(::decodeWeTrakrWatchedEpisodes)

    /**
     * A full-mode list, every page (asked 100 a page). Ends at the page count when sent, else at a page shorter than the
     * size WeTrakr says it served (`X-Pagination-Limit`: a larger limit is capped, not refused); an empty page ends it
     * too, and one the same as the last (a `page` ignored) fails it.
     */
    private suspend fun pagedRows(profileId: Int, path: String, query: Map<String, String>): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        var previous: List<JsonObject>? = null
        for (page in 1..MAX_LIST_PAGES) {
            val response = session.call(
                profileId,
                WeTrakrRequest(WeTrakrHttpMethod.GET, path, query + mapOf("limit" to PAGE_LIMIT.toString(), "page" to page.toString()))
            )
            val pageRows = weTrakrRows(response.body)
            if (pageRows.isEmpty()) return rows
            if (pageRows == previous) throw unexpectedShape()
            rows += pageRows
            previous = pageRows
            if (!hasMorePages(response, page, pageRows.size, servedSize(response, PAGE_LIMIT))) return rows
        }
        throw WeTrakrException("WeTrakr list too long")
    }

    /** A compact list, walked with the `X-Pagination-Next` cursor until a page comes without one. */
    private suspend fun compactRows(profileId: Int, path: String, fromDate: String? = null): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        val seen = HashSet<String>()
        var cursor: String? = null
        repeat(MAX_COMPACT_PAGES) {
            val query = buildMap {
                put("compact", "true")
                put("limit", COMPACT_LIMIT.toString())
                fromDate?.let { put("from_date", it) }
                cursor?.let { put("after", it) }
            }
            val response = session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, path, query))
            rows += weTrakrRows(response.body)
            val next = response.headers[HEADER_NEXT]?.trim()?.takeIf(String::isNotEmpty) ?: return rows
            // An opaque cursor, but bounded and never one already sent (a loop would walk the same page forever).
            if (!CURSOR_SHAPE.matches(next) || !seen.add(next)) throw unexpectedShape()
            cursor = next
        }
        throw WeTrakrException("WeTrakr list too long")
    }

    private suspend fun get(profileId: Int, path: String): String =
        session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, path)).body

    private suspend fun lockFor(profileId: Int): Mutex = locksGuard.withLock { locks.getOrPut(profileId) { Mutex() } }

    companion object {
        private const val TAG = "WeTrakrSync"

        /** Automatic runs skip within 15 min of the last check (as Simkl): a quiet check still costs one call. */
        const val AUTOMATIC_FLOOR_MS = 15L * 60_000L

        /** A full sync runs again this long after the last one (D8). */
        const val FULL_RESYNC_MS = 24L * 60 * 60_000L

        /** Journal entries show up about 5 s after their write: re-read from that far before the mark. */
        internal const val JOURNAL_OVERLAP_MS = 5_000L
        private const val JOURNAL_LIMIT = 1_000
        private const val MAX_JOURNAL_PAGES = 20
        private const val PAGE_LIMIT = 100
        private const val MAX_LIST_PAGES = 200
        private const val COMPACT_LIMIT = 5_000
        private const val MAX_COMPACT_PAGES = 100
        private const val HEADER_NEXT = "x-pagination-next"
        private const val HEADER_PAGE_COUNT = "x-pagination-page-count"
        private const val HEADER_PAGE_LIMIT = "x-pagination-limit"
        private val CURSOR_SHAPE = Regex("[!-~]{1,512}")

        /** The page size WeTrakr served (`X-Pagination-Limit`: a larger limit is capped, not refused), else [requested]. */
        private fun servedSize(response: WeTrakrResponse, requested: Int): Int =
            response.headers.intHeader(HEADER_PAGE_LIMIT)?.takeIf { it in 1..requested } ?: requested

        /** More pages: by the page count when sent, else while a page comes back as full as [fullSize]. */
        private fun hasMorePages(response: WeTrakrResponse, page: Int, rowCount: Int, fullSize: Int): Boolean {
            val count = response.headers.intHeader(HEADER_PAGE_COUNT)
            return if (count != null) page < count else rowCount > 0 && rowCount >= fullSize
        }
    }
}

internal const val ERROR_JOURNAL_EXPIRED = "JOURNAL_EXPIRED"
private const val ALL = "all"
private const val JOURNAL_VISIBLE_UNTIL = "journal_visible_until"

/**
 * The server stamp a run is current to: `journal_visible_until` (the journal is complete up to it), else `all` (older,
 * so only more is read again). Null for an account with no stamp yet.
 */
private fun Map<String, String>.anchor(): String? =
    listOfNotNull(this[JOURNAL_VISIBLE_UNTIL], this[ALL]).firstOrNull { parseWeTrakrTime(it) != null }

/**
 * Several rows of which none decode mean WeTrakr changed the shape (R1): fail the section, never save it empty. A lone row
 * is skipped as the decoders skip any unusable row: failing on it would block every run whose window still holds it.
 */
private inline fun <T> List<JsonObject>.decodedOrFail(decode: (List<JsonObject>) -> List<T>): List<T> =
    decode(this).also { if (size >= 2 && it.isEmpty()) throw unexpectedShape() }

/**
 * `DELETE /scrobble/playing` body for one session: `{movie}` or `{show, episode}` by external ids; null for a session
 * without them (never sent bodiless: that would cancel the latest session, whichever it is).
 */
internal fun weTrakrCancelBody(playing: WeTrakrPlaying): String? {
    val show = playing.show
    val ids = (show?.ids ?: playing.ids).copy(wetrakr = null).takeUnless { it.isEmpty } ?: return null
    val target = if (show == null) WeTrakrTarget(ids, null, null, null, null)
    else WeTrakrTarget(ids, null, null, playing.season ?: return null, playing.number ?: return null)
    return weTrakrPlaybackTitle(target).toString()
}

/** The same session: the same movie, or the same show's same episode. */
private fun WeTrakrPlaying.samePlaybackAs(other: WeTrakrPlaying): Boolean {
    val show = show
    val otherShow = other.show
    return if (show == null || otherShow == null) show == null && otherShow == null && ids.matches(other.ids)
    else show.ids.matches(otherShow.ids) && season == other.season && number == other.number
}

/** The playing list's path segment and `last_activities` section: movies, or episodes (never shows). */
private val WeTrakrMediaType.playingSection: String get() = if (this == WeTrakrMediaType.MOVIE) "movies" else "episodes"

private val WeTrakrMediaType.playbackStamp: String get() = "$playingSection.last_playback_at"

private const val MOVIES_WATCHED = "movies.last_tracking_watched_at"
private const val MOVIES_REMOVED = "movies.last_tracking_removed_at"
private const val EPISODES_WATCHED = "episodes.last_tracking_watched_at"
private const val EPISODES_REMOVED = "episodes.last_tracking_removed_at"
private const val SHOWS_REMOVED = "shows.last_tracking_removed_at"
private const val RATINGS_UPDATED = "ratings.last_updated_at"
private const val RATINGS_REMOVED = "ratings.last_removed_at"

/** Every stamp an incremental run reads, each with its other names (one entry = one stamp). */
private val READ_STAMPS: List<List<String>> =
    listOf(MOVIES_WATCHED, MOVIES_REMOVED, EPISODES_WATCHED, EPISODES_REMOVED, SHOWS_REMOVED, RATINGS_UPDATED, RATINGS_REMOVED)
        .map(::listOf) +
        WeTrakrMediaType.entries.map { listOf(it.playbackStamp) } +
        WeTrakrStatus.entries.flatMap { status -> status.targets.map(status::stampKeys) }

/** [mark] less the journal overlap, as WeTrakr reads a date; null when the mark does not parse (a full sync then). */
private fun overlap(mark: String): String? =
    parseWeTrakrTime(mark)?.let { Instant.ofEpochMilli(it - WeTrakrSync.JOURNAL_OVERLAP_MS).toString() }

internal data class WeTrakrJournalEntry(
    val entryId: String,
    val category: String,
    val status: String,
    val actionAt: String,
    val type: String?,
    val ids: WeTrakrIds
)

internal data class WeTrakrJournal(val entries: List<WeTrakrJournalEntry>, val visibleUntil: String?)

internal data class WeTrakrJournalPage(val entries: List<WeTrakrJournalEntry>, val visibleUntil: String?, val rowCount: Int)

/**
 * Departures from the journal: a title whose latest entry for a list (oldest first, as WeTrakr orders them) is `removed`
 * leaves that list. Only its latest counts, so a title taken off and put back in the same read stays; so does a held
 * entry listed after the removal (an arrival read before the journal showed the removal, which lags ~5 s). On `watched` only
 * shows count (a show leaving the watched list carries no play); a movie's `watched` entries are single plays, and the
 * watched rows read again settle them.
 */
internal fun WeTrakrSnapshot.withDepartures(entries: List<WeTrakrJournalEntry>): WeTrakrSnapshot {
    val latest = HashMap<Triple<WeTrakrStatus, WeTrakrMediaType, String>, WeTrakrJournalEntry>()
    for (entry in entries) {
        val type = when (entry.type) {
            "movie" -> WeTrakrMediaType.MOVIE
            "show" -> WeTrakrMediaType.SHOW
            else -> continue
        }
        val status = WeTrakrStatus.entries.firstOrNull { entry.category in it.journalCategories } ?: continue
        // A movie's `paused` is a pause point (playing), not the on-hold list; a movie's `watched` is one play.
        if (type == WeTrakrMediaType.MOVIE && (status == WeTrakrStatus.HOLD || status == WeTrakrStatus.WATCHED)) continue
        val key = entry.ids.journalKey() ?: continue
        latest[Triple(status, type, key)] = entry
    }
    val gone = latest.filterValues { it.status == "removed" }.map { (key, entry) -> key to entry }
    if (gone.isEmpty()) return this
    return copy(lists = lists.mapValues { (status, held) ->
        held.filterNot { entry ->
            gone.any { (key, removal) ->
                key.first == status && key.second == entry.type && removal.ids.matches(entry.ids) &&
                    !entry.listedAfter(removal.actionAt)
            }
        }
    })
}

/** Listed after [at] (both WeTrakr's own times); unknown either way = not after. */
private fun WeTrakrListEntry.listedAfter(at: String): Boolean {
    val listed = parseWeTrakrTime(listedAt) ?: return false
    val removed = parseWeTrakrTime(at) ?: return false
    return listed > removed
}

private fun WeTrakrIds.journalKey(): String? =
    wetrakr?.let { "w$it" } ?: imdb ?: tmdb?.let { "t$it" } ?: tvdb?.let { "v$it" }

/**
 * Titles read from a list with `from_date`: each replaces the copy already held (same type and title), new ones first,
 * and leaves the other lists (a title sits in one list at a time), so a move is settled even without its journal
 * departure. Except a show's watched list, which keeps a finished show while it is watched again, on hold or caught up.
 */
internal fun WeTrakrSnapshot.withArrivals(status: WeTrakrStatus, arrived: List<WeTrakrListEntry>): WeTrakrSnapshot {
    if (arrived.isEmpty()) return this
    fun WeTrakrListEntry.arrivedHere() = arrived.any { it.type == type && it.ids.matches(ids) }
    return copy(lists = WeTrakrStatus.entries.associateWith { other ->
        val held = list(other)
        when {
            other == status -> arrived + held.filterNot { it.arrivedHere() }
            else -> held.filterNot { it.arrivedHere() && !(it.type == WeTrakrMediaType.SHOW && coexists(status, other)) }
        }
    })
}

/** A show may be in watched and in any list but planning at once (WeTrakr Sync docs: rewatches, caught-up shows). */
private fun coexists(a: WeTrakrStatus, b: WeTrakrStatus): Boolean =
    (a == WeTrakrStatus.WATCHED || b == WeTrakrStatus.WATCHED) && a != WeTrakrStatus.PLANNING && b != WeTrakrStatus.PLANNING

/** A watched movie that has no play left is off the watched shelf too (its departure carries no list entry). */
private fun WeTrakrSnapshot.withWatchedMoviesOnly(): WeTrakrSnapshot {
    val shelf = list(WeTrakrStatus.WATCHED)
    val kept = shelf.filter { entry -> entry.type == WeTrakrMediaType.SHOW || watchedMovies.any { it.ids.matches(entry.ids) } }
    return if (kept.size == shelf.size) this else copy(lists = lists + (WeTrakrStatus.WATCHED to kept))
}

/** One row of a ratings read: [rating] null = taken away since the read's `from_date` (`status: removed`). */
internal data class WeTrakrRatingRow(val type: WeTrakrMediaType, val ids: WeTrakrIds, val rating: WeTrakrRating?)

/** Ratings read with `from_date`: each changed one replaces the copy held, each removed one leaves. */
internal fun WeTrakrSnapshot.withRatings(changed: List<WeTrakrRatingRow>): WeTrakrSnapshot {
    if (changed.isEmpty()) return this
    val kept = ratings.filterNot { held -> changed.any { it.type == held.type && it.ids.matches(held.ids) } }
    return copy(ratings = changed.mapNotNull { it.rating } + kept)
}

internal fun mergeWatchedMovies(current: List<WeTrakrWatchedMovie>, changed: List<WeTrakrWatchedMovie>): List<WeTrakrWatchedMovie> =
    changed + current.filterNot { held -> changed.any { it.ids.matches(held.ids) } }

internal fun mergeWatchedEpisodes(current: List<WeTrakrWatchedEpisode>, changed: List<WeTrakrWatchedEpisode>): List<WeTrakrWatchedEpisode> =
    changed + current.filterNot { held -> changed.any { it.sameAs(held) } }

// Decoding (R1: lenient per row, a row without what it needs is skipped; a reply of the wrong shape fails its section).

private fun parseJson(body: String): JsonElement = try {
    weTrakrJson.parseToJsonElement(body)
} catch (_: SerializationException) {
    throw unexpectedShape()
} catch (_: IllegalArgumentException) {
    throw unexpectedShape()
}

/** A list reply: a JSON array; its non-object items are dropped. */
internal fun weTrakrRows(body: String): List<JsonObject> =
    (parseJson(body) as? JsonArray ?: throw unexpectedShape()).filterIsInstance<JsonObject>()

/**
 * `last_activities` flattened: top-level stamps as is, each section's as "section.field". A reply with none of the
 * documented keys is a changed shape (R1): saved, it would read as "nothing ever moves" from then on.
 */
internal fun decodeWeTrakrActivities(body: String): Map<String, String> {
    val root = parseJson(body) as? JsonObject ?: throw unexpectedShape()
    if (ACTIVITY_KEYS.none(root::containsKey)) throw unexpectedShape()
    return buildMap {
        root.forEach { (section, value) ->
            when (value) {
                is JsonPrimitive -> value.stamp()?.let { put(section, it) }
                is JsonObject -> value.forEach { (field, stamp) -> (stamp as? JsonPrimitive)?.stamp()?.let { put("$section.$field", it) } }
                else -> Unit
            }
        }
    }
}

internal fun decodeWeTrakrWatchedMovies(rows: List<JsonObject>): List<WeTrakrWatchedMovie> = rows.mapNotNull { row ->
    val ids = row.ids().takeUnless { it.isEmpty } ?: return@mapNotNull null
    WeTrakrWatchedMovie(ids, row.string("last_watched_at", "watched_at"), row.plays())
}

internal fun decodeWeTrakrWatchedEpisodes(rows: List<JsonObject>): List<WeTrakrWatchedEpisode> = rows.mapNotNull { row ->
    val showId = row.long("show_id")?.takeIf { it > 0 }
    val showIds = idsOf(row["show_ids"], showId)
    if (showIds.isEmpty) return@mapNotNull null
    WeTrakrWatchedEpisode(
        episodeId = row.long("id")?.takeIf { it > 0 },
        showId = showId,
        showIds = showIds,
        season = row.long("season_number")?.takeIf { it in 0..MAX_NUMBER }?.toInt() ?: return@mapNotNull null,
        number = row.long("number")?.takeIf { it in 0..MAX_NUMBER }?.toInt() ?: return@mapNotNull null,
        lastWatchedAt = row.string("last_watched_at", "watched_at"),
        plays = row.plays()
    )
}

/** A full-mode list row (the compact media object plus what the list adds). A row of another type is not this list's. */
internal fun decodeWeTrakrListEntries(rows: List<JsonObject>, target: WeTrakrMediaType): List<WeTrakrListEntry> = rows.mapNotNull { row ->
    val type = row.string("type")?.lowercase()
    if (type != null && type != target.wireType) return@mapNotNull null
    val ids = row.ids().takeUnless { it.isEmpty } ?: return@mapNotNull null
    WeTrakrListEntry(
        type = target,
        ids = ids,
        title = row.string("title", "name"),
        year = row.string("release_date", "first_air_date")?.take(4)?.toIntOrNull()?.takeIf { it in 1870..2200 }
            ?: row.long("year")?.takeIf { it in 1870L..2200L }?.toInt(),
        posterPath = row.string("poster_path")?.takeIf { it.startsWith("/") || it.startsWith("https://") },
        listedAt = row.string("tracked_at", "watched_at", "last_watched_at")
    )
}

/** `/sync/tracking/playing/{movies,episodes}` rows; one without a playback block or a usable title is skipped. */
internal fun decodeWeTrakrPlaying(rows: List<JsonObject>, target: WeTrakrMediaType): List<WeTrakrPlaying> = rows.mapNotNull { row ->
    val playback = row["playback"] as? JsonObject ?: return@mapNotNull null
    val progress = playback.double("progress_percent")?.coerceIn(0.0, 100.0) ?: return@mapNotNull null
    val ids = row.ids()
    val base = WeTrakrPlaying(
        ids = ids,
        title = row.string("title", "name"),
        progressPercent = progress,
        status = playback.string("status"),
        trackedAt = playback.string("tracked_at"),
        runtimeSeconds = playback.long("runtime_seconds")?.takeIf { it > 0 }
    )
    if (target == WeTrakrMediaType.MOVIE) {
        base.takeUnless { ids.isEmpty }
    } else {
        val show = row["show"] as? JsonObject ?: return@mapNotNull null
        val showIds = show.ids().takeUnless { it.isEmpty } ?: return@mapNotNull null
        base.copy(
            show = WeTrakrShowRef(showIds, show.string("title", "name")),
            season = row.long("season_number")?.takeIf { it in 0..MAX_NUMBER }?.toInt() ?: return@mapNotNull null,
            number = row.long("number")?.takeIf { it in 0..MAX_NUMBER }?.toInt() ?: return@mapNotNull null
        )
    }
}

/**
 * `/sync/ratings/{movies,shows}` rows: a removed one (`status: removed`) without a rating, else the value (`rating` on the
 * row, or `interactions.user.rating` as the full mode documents it) in 0-10. A row of another type, without ids or
 * without a usable value is skipped.
 */
internal fun decodeWeTrakrRatings(rows: List<JsonObject>, target: WeTrakrMediaType): List<WeTrakrRatingRow> = rows.mapNotNull { row ->
    val type = row.string("type")?.lowercase()
    if (type != null && type != target.wireType) return@mapNotNull null
    val ids = row.ids().takeUnless { it.isEmpty } ?: return@mapNotNull null
    if (row.string("status")?.lowercase() == "removed") return@mapNotNull WeTrakrRatingRow(target, ids, null)
    val user = ((row["interactions"] as? JsonObject)?.get("user") as? JsonObject)
    val rating = (row.double("rating") ?: user?.double("rating"))?.takeIf { it in 0.0..10.0 } ?: return@mapNotNull null
    WeTrakrRatingRow(target, ids, WeTrakrRating(target, ids, rating, row.string("rated_at") ?: user?.string("rated_at")))
}

internal fun decodeWeTrakrJournal(body: String): WeTrakrJournalPage {
    val root = parseJson(body) as? JsonObject ?: throw unexpectedShape()
    val rows = (root["journal"] as? JsonArray ?: throw unexpectedShape()).filterIsInstance<JsonObject>()
    val entries = rows.mapNotNull { row ->
        WeTrakrJournalEntry(
            entryId = row.string("entry_id") ?: return@mapNotNull null,
            category = row.string("category")?.lowercase() ?: return@mapNotNull null,
            status = row.string("status")?.lowercase() ?: return@mapNotNull null,
            actionAt = row.string("action_at") ?: return@mapNotNull null,
            type = row.string("type")?.lowercase(),
            ids = row.ids()
        )
    }
    return WeTrakrJournalPage(entries, root.string("visible_until"), rows.size)
}

private val WeTrakrMediaType.wireType: String get() = if (this == WeTrakrMediaType.MOVIE) "movie" else "show"

/** The row's own ids: WeTrakr's `id` plus its `ids` object. */
private fun JsonObject.ids(): WeTrakrIds = idsOf(this["ids"], long("id")?.takeIf { it > 0 })

/** External ids come as strings or numbers; an IMDb id must look like one, the numeric ids be positive. */
private fun idsOf(element: JsonElement?, wetrakrId: Long?): WeTrakrIds {
    val ids = element as? JsonObject
    return WeTrakrIds(
        wetrakr = wetrakrId,
        imdb = ids?.string("imdb")?.takeIf(WETRAKR_IMDB_ID::matches),
        tmdb = ids?.long("tmdb")?.takeIf { it > 0 },
        tvdb = ids?.long("tvdb")?.takeIf { it > 0 }
    )
}

private fun JsonObject.plays(): Int = long("plays", "watched_count")?.coerceIn(1, Int.MAX_VALUE.toLong())?.toInt() ?: 1

/**
 * A `last_activities` stamp. A null one stays as "" (never parses as a time, compares as moved), so a stamp that goes back
 * to null is not taken for a renamed field.
 */
private fun JsonPrimitive.stamp(): String? = if (this is JsonNull) "" else text()

private fun JsonPrimitive.text(): String? =
    takeIf { it !is JsonNull }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }

private fun JsonObject.string(vararg names: String): String? =
    names.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.text() }

private fun JsonObject.long(vararg names: String): Long? = names.firstNotNullOfOrNull { name ->
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }
}

private fun JsonObject.double(name: String): Double? =
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
        ?.takeIf { it.isFinite() }

private val ACTIVITY_KEYS = listOf(ALL, JOURNAL_VISIBLE_UNTIL, "movies", "shows", "episodes")
/** An IMDb id as WeTrakr is sent and read back by it. */
internal val WETRAKR_IMDB_ID = Regex("tt\\d{5,12}")
private const val MAX_NUMBER = 10_000L
private const val MAX_TEXT = 1_000
