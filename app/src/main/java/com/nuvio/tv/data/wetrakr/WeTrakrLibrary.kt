package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingLibraryEntry
import com.nuvio.tv.core.tracking.TrackingLibraryProvider
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import com.nuvio.tv.core.tracking.parseTrackingExternalIds
import com.nuvio.tv.data.mdblist.mdbListImageUrl
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.LibraryEntryInput
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * WeTrakr as the Library source (Spec 166 W2a; port of Simkl's `SimklTrackingLibraryProvider`, Spec 106 S3a). The Library
 * shows every WeTrakr status list (G1: Watching, Waiting, Plan to watch, On hold, Watched, Dropped), so membership means
 * "on any list". WeTrakr keeps a title on one list, except a show, which stays on Watched beside the list it is on now (a
 * rewatch, a caught-up show): the Library shows that other list. Status changes (API Sync page, read 2026-12-03):
 * - an add puts a title on no list onto `planning` and never moves a listed one;
 * - [moveToList] writes the new status (`POST /sync/tracking`; a move leaves the old list). Waiting is WeTrakr's own (a
 *   show caught up and still airing) and cannot be written; a film takes only Plan to watch, Watched and Dropped;
 * - a removal ([removeFromWeTrakr]) takes a status away with `/sync/tracking/remove`, which keeps plays. A title's plays
 *   put it on Watched (and a show's on Watching or Waiting too), so taking it off those means deleting every play
 *   (`/sync/tracking/remove/all`): refused with nothing sent unless the user agreed to exactly that loss
 *   ([WeTrakrRemovalNeedsConfirmException], F1b). Ratings stay (WeTrakr keeps them apart).
 * All decide from WeTrakr's rows as of the write: each write first runs a gated sync (one `last_activities` call when
 * nothing moved); no synced library = no write. A mark, stop or other Library write sent between that sync and this
 * write's turn on the writer lock makes it decide again there from a fresh pull ([WeTrakrHistoryWriter.listWrite]).
 *
 * Reads come from the synced snapshot plus this TV's writes the snapshot does not hold yet: such a change stays until a
 * sync that started at least [SETTLE_MS] after it has settled ([WeTrakrSync.settledRunStart]), or the account changes
 * ([forget]). A title with no IMDb, TMDB or TVDB id is not listed (anime-only titles: [isWeTrakrUnmatchable]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrTrackingLibraryProvider(
    private val store: WeTrakrSyncStore,
    private val sync: WeTrakrSync,
    private val writer: WeTrakrHistoryWriter,
    private val activeProfileId: StateFlow<Int>,
    private val scope: CoroutineScope,
    private val projectionDispatcher: CoroutineDispatcher,
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) : TrackingLibraryProvider {
    override val providerId = TrackingProviderId.WETRAKR

    /** Per profile: this TV's library changes, oldest first, under an epoch [forget] moves (a grant change). */
    private class ProfileChanges(val epoch: Long, val made: List<WeTrakrLibraryChange>)

    private val changes = MutableStateFlow<Map<Int, ProfileChanges>>(emptyMap())

    private val perProfile = ConcurrentHashMap<Int, Flow<WeTrakrLibraryView>>()

    private fun viewFor(profileId: Int): Flow<WeTrakrLibraryView> = perProfile.computeIfAbsent(profileId) {
        combine(
            store.snapshot(profileId).map(::weTrakrLibraryRows).flowOn(projectionDispatcher),
            changes.map { it[profileId]?.made.orEmpty() }.distinctUntilChanged(),
            sync.settledRunStart(profileId)
        ) { rows, made, settled -> WeTrakrLibraryView(rows, liveChanges(made, settled)) }
            .shareIn(scope, SharingStarted.WhileSubscribed(SHARE_TIMEOUT_MS, replayExpirationMillis = 0L), replay = 1)
    }

    private val view: Flow<WeTrakrLibraryView> = activeProfileId.flatMapLatest(::viewFor)

    override val isRefreshing: Flow<Boolean> = activeProfileId.flatMapLatest(sync::isPulling)

    override val items: Flow<List<LibraryEntry>> = view.map(WeTrakrLibraryView::entries).distinctUntilChanged()

    override fun isInLibrary(itemId: String, itemType: String): Flow<Boolean> {
        val target = WeTrakrLibraryTarget.of(itemId, itemType) ?: return flowOf(false)
        return view.map { it.isListed(target) }.distinctUntilChanged()
    }

    /**
     * Decided from WeTrakr's rows (this TV's unsettled changes never override a fresh sync, but one: its own removal, which
     * the journal shows only ~5 s after it went, so rows read meanwhile still list the title), first from the sync this
     * call runs, then again under the writer lock from a fresh pull if anything was sent meanwhile. A removal that would
     * delete plays is refused ([removeFromWeTrakr]).
     */
    override suspend fun setInLibrary(profileId: Int, item: LibraryEntryInput, inLibrary: Boolean) {
        if (!inLibrary) return removeFromWeTrakr(profileId, item, agreed = null)
        val target = targetOf(item)
        val epoch = epochOf(profileId)
        val (matching) = decideAndSend(profileId, target, ownRemovalWins = true) { row ->
            if (row == null) listOf(statusRequest(STATUS_ADD, target.type, target.ids, WeTrakrStatus.PLANNING)) else emptyList()
        }
        // Sent, or WeTrakr already had it so: either way this TV shows it now, on the list WeTrakr has it on.
        val shown = matching?.listed ?: item.toListedEntry(nowEpochMs(), TrackingListStatus.PLAN_TO_WATCH)
        record(profileId, epoch, WeTrakrLibraryChange(target, shown, nowEpochMs()))
    }

    /** [item] as the detail page's status picker opens on it (F1/F2): this TV's view, no call. */
    suspend fun listing(profileId: Int, item: LibraryEntryInput): WeTrakrListing =
        WeTrakrLibraryTarget.of(item.itemId, item.itemType)?.let { currentView(profileId).listing(it) } ?: WeTrakrListing(null)

    /**
     * Puts [item] on [to] (F1/F2): one `POST /sync/tracking` with the new status, by the synced title's WeTrakr id when it
     * has one, else by [item]'s ids. Nothing is sent when it is already there. Watched on a film logs a play (a rewatch
     * when it had one); on a show WeTrakr marks every aired episode watched, skipping the ones already watched. Refused for
     * a status WeTrakr does not let an app write ([IllegalArgumentException]: Waiting; a film's Watching or On hold).
     * Returns the list it was on before, null for none. Decided like [setInLibrary].
     */
    suspend fun moveToList(profileId: Int, item: LibraryEntryInput, to: TrackingListStatus): TrackingListStatus? {
        val target = targetOf(item)
        val status = writableStatus(to, target.type) ?: throw IllegalArgumentException("WeTrakr does not take $to here")
        val epoch = epochOf(profileId)
        val (matching, sent) = decideAndSend(profileId, target, ownRemovalWins = true) { row ->
            when {
                row?.shown == status -> emptyList()
                else -> {
                    val ids = row?.ids ?: target.ids
                    // A film's Watched from here is a watch now: another play even when it had one (a planned rewatch).
                    // A show's marks only the episodes not watched yet.
                    val rewatch = if (status == WeTrakrStatus.WATCHED) target.type == WeTrakrMediaType.MOVIE else null
                    listOf(statusRequest(STATUS_ADD, target.type, ids, status, allowRewatch = rewatch))
                }
            }
        }
        val now = nowEpochMs()
        // Moved now; one already there keeps its date (its place on the shelf).
        val listed = matching?.listed?.takeUnless { sent } ?: (matching?.listed ?: item.toListedEntry(now, to)).copy(listedAt = now)
        val shown = listed.copy(trackerList = to)
        record(profileId, epoch, WeTrakrLibraryChange(target, shown, now))
        return matching?.listed?.trackerList
    }

    /**
     * Takes [item] off every WeTrakr list (D13, F1b): the status it was put on by hand (`/remove` with that status; none for
     * Watched or Waiting, which come from plays), then, when it has plays or is on Watched or Waiting, every play
     * (`remove/all` on the whole title, so the lists its plays put it on go too). Two calls at most; the one that deletes
     * goes last, so a failure before it leaves the plays. A `notFound` in a reply is not an error here (nothing to take). Refused with nothing sent when it would delete
     * plays the user did not [agreed] to lose ([WeTrakrRemovalNeedsConfirmException] carries what it would lose now).
     * Nothing listed = nothing sent. Decided like [setInLibrary]. The status call went and the plays call failed =
     * [WeTrakrHistoryNotRemovedException] (450955cc Q2); a title on Watched then shows there (where WeTrakr keeps it).
     */
    suspend fun removeFromWeTrakr(profileId: Int, item: LibraryEntryInput, agreed: WeTrakrListing?) {
        val target = WeTrakrLibraryTarget.of(item.itemId, item.itemType) ?: return
        val epoch = epochOf(profileId)
        var decided: WeTrakrLibraryRow? = null
        var planned: List<WeTrakrRequest> = emptyList()
        val (matching) = try {
            decideAndSend(profileId, target, notFoundFails = false) { row ->
                decided = row
                if (row == null) return@decideAndSend emptyList()
                val now = row.listing()
                if (now.removalNeedsConfirm && !now.losesOnly(agreed)) throw WeTrakrRemovalNeedsConfirmException(now)
                buildList {
                    row.statuses.filter { it in MANUAL_STATUSES }.forEach { add(statusRequest(STATUS_REMOVE, row.type, row.ids, it)) }
                    if (now.removalNeedsConfirm) add(statusRequest(STATUS_REMOVE_ALL, row.type, row.ids, WeTrakrStatus.WATCHED))
                }.also { planned = it }
            }
        } catch (partial: WeTrakrPartialWriteException) {
            // Only a failed plays call is "list gone, history kept"; any other partial failure stays a plain one.
            if (planned.getOrNull(partial.sent)?.path != STATUS_REMOVE_ALL) throw partial.failure
            decided?.takeIf { WeTrakrStatus.WATCHED in it.statuses }?.let { row ->
                record(profileId, epoch, WeTrakrLibraryChange(target, row.listed.copy(trackerList = TrackingListStatus.COMPLETED), nowEpochMs()))
            }
            throw WeTrakrHistoryNotRemovedException(partial.failure)
        }
        if (matching != null || currentView(profileId).isListed(target)) {
            record(profileId, epoch, WeTrakrLibraryChange(target, null, nowEpochMs(), sendsAfter = writer.sendCount()))
        }
    }

    /** The row a write decided from, and whether it sent anything. */
    private data class Decided(val row: WeTrakrLibraryRow?, val sent: Boolean)

    /**
     * Runs the gated sync, then [decide] under the writer lock on the row matching [target] (from a fresh pull if anything
     * was sent since the sync), sends its requests and returns the row it decided from. [ownRemovalWins]: this TV's own
     * unsettled removal of [target] counts as no row (the journal lags the removal). A reply naming the title in
     * `notFound` = [WeTrakrUnmatchableException] when [notFoundFails].
     */
    private suspend fun decideAndSend(
        profileId: Int,
        target: WeTrakrLibraryTarget,
        ownRemovalWins: Boolean = false,
        notFoundFails: Boolean = true,
        decide: (row: WeTrakrLibraryRow?) -> List<WeTrakrRequest>
    ): Decided {
        val seen = writer.sendCount()
        val first = weTrakrLibraryRows(syncedSnapshot(profileId))
        var matching: WeTrakrLibraryRow? = null
        val replies = writer.listWrite(profileId, seen) { stale ->
            matching = (if (stale) pulledRows(profileId) else first).firstOrNull { target.matches(it) }
                ?.takeUnless { ownRemovalWins && removedHere(profileId, target) }
            decide(matching)
        }
        if (notFoundFails && replies.any { weTrakrNotFoundCount(it.body) > 0 }) throw WeTrakrUnmatchableException()
        return Decided(matching, replies.isNotEmpty())
    }

    /**
     * This TV's latest unsettled change of [target] is a removal the journal may not show yet: under [JOURNAL_LAG_MS] old
     * and nothing sent since (a mark, a stop or another Library write may have listed the title again: its row is then
     * WeTrakr's word). Read under the writer lock.
     */
    private suspend fun removedHere(profileId: Int, target: WeTrakrLibraryTarget): Boolean {
        val removal = liveChanges(changes.value[profileId]?.made.orEmpty(), sync.settledRunStart(profileId).first())
            .lastOrNull { it.target.type == target.type && it.target.ids.matches(target.ids) }
            ?.takeIf { it.listed == null } ?: return false
        return removal.sendsAfter == writer.sendCount() && nowEpochMs() - removal.atEpochMs in 0 until JOURNAL_LAG_MS
    }

    override suspend fun refresh(intent: TrackingRefreshIntent) {
        sync.refresh(activeProfileId.value, intent)
    }

    /** WeTrakr's library for [profileId] now ([syncedSnapshot]), without this TV's changes. */
    override suspend fun readLibrary(profileId: Int): List<TrackingLibraryEntry> =
        weTrakrLibraryRows(syncedSnapshot(profileId)).map { row -> TrackingLibraryEntry(row.listed, row.ids.transferIds()) }

    /** The account on [profileId] changed: its changes on this TV were the old account's, and a write in flight too. */
    fun forget(profileId: Int) {
        changes.update { all -> all + (profileId to ProfileChanges((all[profileId]?.epoch ?: 0L) + 1L, emptyList())) }
    }

    /**
     * A sync run the user asked for (one `last_activities` call when nothing moved), then the snapshot. A run that does not
     * settle (failed, signed out, paused, kept marks unsent) or leaves no synced snapshot throws: nothing is read or written
     * from a stale or missing library.
     */
    private suspend fun syncedSnapshot(profileId: Int): WeTrakrSnapshot {
        if (!sync.refresh(profileId, TrackingRefreshIntent.USER_INITIATED)) throw WeTrakrException("WeTrakr library not synced")
        return store.get(profileId)?.takeIf { it.journalMark != null } ?: throw WeTrakrException("WeTrakr library not synced")
    }

    /** Under the writer lock: a pull only (the replay would wait on that lock), then the rows. */
    private suspend fun pulledRows(profileId: Int): List<WeTrakrLibraryRow> {
        if (!sync.pullNow(profileId)) throw WeTrakrException("WeTrakr library not synced")
        return weTrakrLibraryRows(store.get(profileId)?.takeIf { it.journalMark != null } ?: throw WeTrakrException("WeTrakr library not synced"))
    }

    private suspend fun currentView(profileId: Int): WeTrakrLibraryView = WeTrakrLibraryView(
        weTrakrLibraryRows(store.get(profileId)),
        liveChanges(changes.value[profileId]?.made.orEmpty(), sync.settledRunStart(profileId).first())
    )

    private fun epochOf(profileId: Int): Long = changes.value[profileId]?.epoch ?: 0L

    /** Kept only while [profileId]'s epoch is the one the write started on; settled changes leave as it goes. */
    private suspend fun record(profileId: Int, epoch: Long, made: WeTrakrLibraryChange) {
        val settled = sync.settledRunStart(profileId).first()
        changes.update { all ->
            val current = all[profileId]
            if ((current?.epoch ?: 0L) != epoch) all
            else all + (profileId to ProfileChanges(epoch, liveChanges(current?.made.orEmpty() + made, settled)))
        }
    }

    internal companion object {
        const val SHARE_TIMEOUT_MS = 5_000L

        /** How long this TV's removal may be missing from the journal (WeTrakr: ~5 s), with margin. */
        const val JOURNAL_LAG_MS = 30_000L

        /** How long a write gets to reach WeTrakr before a sync's answer replaces it (Simkl's rule). */
        const val SETTLE_MS = 60_000L

        /** The changes a settled run that started at [settledStart] may not hold yet. */
        fun liveChanges(made: List<WeTrakrLibraryChange>, settledStart: Long?): List<WeTrakrLibraryChange> =
            if (settledStart == null) made else made.filter { it.atEpochMs > settledStart - SETTLE_MS }

        private fun targetOf(item: LibraryEntryInput): WeTrakrLibraryTarget =
            WeTrakrLibraryTarget.of(item.itemId, item.itemType) ?: throw WeTrakrUnmatchableException()
    }
}

/** Removing this title at WeTrakr would delete plays ([listing] says which): nothing was sent (ask first, F1b). */
class WeTrakrRemovalNeedsConfirmException(val listing: WeTrakrListing) : WeTrakrException("WeTrakr removal would delete plays")

/** The title's hand-set status was removed at WeTrakr, then the call removing its plays failed ([failure]): plays kept. */
class WeTrakrHistoryNotRemovedException(val failure: WeTrakrException) :
    WeTrakrException(failure.message ?: "WeTrakr history not removed", failure)

/** WeTrakr does not know the title (no IMDb, TMDB or TVDB id, or the write came back in `notFound`). */
class WeTrakrUnmatchableException : WeTrakrException("WeTrakr could not match the title")

/**
 * One title at WeTrakr as the detail page's status picker shows it (F1/F2): its [list] as the Library shows it (null = on
 * none), whether it is on Watched ([onWatched]; a show may be there beside [list]) and how many plays it has ([watched]: a
 * film 1 once watched, a show its watched episodes).
 */
data class WeTrakrListing(val list: TrackingListStatus?, val onWatched: Boolean = false, val watched: Int = 0) {
    /**
     * Removing it deletes plays: on Watched or Waiting (both come from plays), or with any watch (it would put the title
     * back on a list).
     */
    val removalNeedsConfirm: Boolean
        get() = list != null && (onWatched || watched > 0 || list == TrackingListStatus.WAITING)

    /** Consent: removing it now deletes exactly what the user [agreed] to in the confirm. */
    fun losesOnly(agreed: WeTrakrListing?): Boolean =
        agreed != null && agreed.list == list && agreed.onWatched == onWatched && agreed.watched == watched
}

/** A title as the Library names it: its WeTrakr-usable ids and type. Null from [of] when it has none. */
internal data class WeTrakrLibraryTarget(val ids: WeTrakrIds, val type: WeTrakrMediaType) {
    fun matches(row: WeTrakrLibraryRow): Boolean = type == row.type && ids.matches(row.ids)

    companion object {
        fun of(itemId: String, itemType: String): WeTrakrLibraryTarget? {
            val ids = parseTrackingExternalIds(itemId).toWeTrakrIds() ?: return null
            return WeTrakrLibraryTarget(ids, if (isWeTrakrMovieType(itemType)) WeTrakrMediaType.MOVIE else WeTrakrMediaType.SHOW)
        }
    }
}

/** A change made on this TV: [listed] = added or moved (as the Library shows it), null = removed. */
internal data class WeTrakrLibraryChange(
    val target: WeTrakrLibraryTarget,
    val listed: LibraryEntry?,
    val atEpochMs: Long,
    /** A removal's: the writer's send count just after it went ([WeTrakrHistoryWriter.sendCount]). */
    val sendsAfter: Long? = null
)

/**
 * One synced title: its ids (filled in across rows, as the projection), every list it is on ([statuses]), the one the
 * Library shows ([shown]) and its plays ([watched]).
 */
internal data class WeTrakrLibraryRow(
    val type: WeTrakrMediaType,
    val ids: WeTrakrIds,
    val statuses: Set<WeTrakrStatus>,
    val shown: WeTrakrStatus,
    val watched: Int,
    val listed: LibraryEntry
) {
    fun listing() = WeTrakrListing(shown.libraryList, onWatched = WeTrakrStatus.WATCHED in statuses, watched = watched)
}

/** The snapshot's rows with this TV's newer changes on top. */
internal class WeTrakrLibraryView(private val rows: List<WeTrakrLibraryRow>, private val changes: List<WeTrakrLibraryChange>) {
    private fun changeFor(target: WeTrakrLibraryTarget): WeTrakrLibraryChange? =
        changes.lastOrNull { it.target.type == target.type && it.target.ids.matches(target.ids) }

    private fun syncedRow(target: WeTrakrLibraryTarget): WeTrakrLibraryRow? = rows.firstOrNull(target::matches)

    fun isListed(target: WeTrakrLibraryTarget): Boolean =
        changeFor(target)?.let { it.listed != null } ?: (syncedRow(target) != null)

    /** [target]'s list as shown (this TV's latest change first), with what the synced row says a removal would delete. */
    fun listing(target: WeTrakrLibraryTarget): WeTrakrListing {
        val synced = syncedRow(target)?.listing()
        val change = changeFor(target) ?: return synced ?: WeTrakrListing(null)
        val list = change.listed?.trackerList ?: return WeTrakrListing(null)
        val shown = (synced ?: WeTrakrListing(list)).copy(list = list)
        // Moved to Watched here: a play went with it, so a removal now deletes plays (asks first) before the sync shows them.
        return if (list == TrackingListStatus.COMPLETED) shown.copy(onWatched = true, watched = maxOf(shown.watched, 1)) else shown
    }

    /** Newest first, one per (type, id). */
    fun entries(): List<LibraryEntry> {
        val latest = mutableListOf<WeTrakrLibraryChange>()
        changes.asReversed().forEach { change ->
            if (latest.none { it.target.type == change.target.type && it.target.ids.matches(change.target.ids) }) latest += change
        }
        val synced = rows.filter { row -> latest.none { it.target.matches(row) } }.map { it.listed }
        return (synced + latest.mapNotNull { it.listed })
            .sortedByDescending(LibraryEntry::listedAt)
            .distinctBy { it.type to it.id }
    }
}

/**
 * Every listed title of [snapshot] with an IMDb, TMDB or TVDB id, one row per title (ids filled in through
 * [WeTrakrTitleIndex]). A show on Watched and another list shows the other list (where it is now); its date is that
 * list's (`tracked_at`, or the latest watch on Watched).
 */
internal fun weTrakrLibraryRows(snapshot: WeTrakrSnapshot?): List<WeTrakrLibraryRow> {
    if (snapshot == null) return emptyList()
    val titles = WeTrakrTitleIndex(snapshot)

    class Title(val type: WeTrakrMediaType, var ids: WeTrakrIds) {
        val entries = mutableListOf<Pair<WeTrakrStatus, WeTrakrListEntry>>()
        var watched = 0
    }
    val byAlias = HashMap<String, Title>()
    val all = mutableListOf<Title>()
    fun find(type: WeTrakrMediaType, ids: WeTrakrIds): Title? = ids.aliases(type).firstNotNullOfOrNull(byAlias::get)

    WeTrakrStatus.entries.forEach { status ->
        snapshot.list(status).forEach { entry ->
            val ids = titles.resolve(entry.type, entry.ids)
            val title = find(entry.type, ids) ?: Title(entry.type, ids).also(all::add)
            title.ids = title.ids.merged(ids)
            title.entries += status to entry
            title.ids.aliases(entry.type).forEach { byAlias[it] = title }
        }
    }
    snapshot.watchedMovies.forEach { movie -> find(WeTrakrMediaType.MOVIE, titles.resolve(WeTrakrMediaType.MOVIE, movie.ids))?.let { it.watched = 1 } }
    snapshot.watchedEpisodes.forEach { episode ->
        val show = titles.resolve(WeTrakrMediaType.SHOW, episode.showIds.merged(WeTrakrIds(wetrakr = episode.showId)))
        find(WeTrakrMediaType.SHOW, show)?.let { it.watched++ }
    }

    return all.mapNotNull { title ->
        val contentId = title.ids.contentId() ?: return@mapNotNull null
        val (shown, entry) = title.entries.filter { it.first != WeTrakrStatus.WATCHED }
            .maxByOrNull { parseWeTrakrTime(it.second.listedAt) ?: 0L }
            ?: title.entries.first()
        val statuses = title.entries.mapTo(LinkedHashSet()) { it.first }
        val listed = LibraryEntry(
            id = contentId,
            type = if (title.type == WeTrakrMediaType.MOVIE) "movie" else "series",
            name = title.entries.firstNotNullOfOrNull { it.second.title?.trim()?.takeIf(String::isNotEmpty) }
                ?: titles.title(title.type, title.ids)?.trim()?.takeIf(String::isNotEmpty) ?: contentId,
            poster = title.entries.firstNotNullOfOrNull { mdbListImageUrl(it.second.posterPath, POSTER_SIZE) },
            background = null,
            logo = null,
            description = null,
            releaseInfo = title.entries.firstNotNullOfOrNull { it.second.year }?.toString(),
            imdbRating = null,
            genres = emptyList(),
            addonBaseUrl = null,
            listedAt = parseWeTrakrTime(entry.listedAt) ?: 0L,
            trackerList = shown.libraryList
        )
        // A film's plays put it on Watched; one with none there is a watch the compact rows have not caught up with.
        val watched = if (title.type == WeTrakrMediaType.MOVIE && WeTrakrStatus.WATCHED in statuses) 1 else title.watched
        WeTrakrLibraryRow(title.type, title.ids, statuses, shown, watched, listed)
    }
}

/** The Library list a WeTrakr status shows as (G1; WeTrakr's Watched is the shelf KE calls Completed for Simkl). */
internal val WeTrakrStatus.libraryList: TrackingListStatus
    get() = when (this) {
        WeTrakrStatus.PLANNING -> TrackingListStatus.PLAN_TO_WATCH
        WeTrakrStatus.WATCHING -> TrackingListStatus.WATCHING
        WeTrakrStatus.WAITING -> TrackingListStatus.WAITING
        WeTrakrStatus.HOLD -> TrackingListStatus.ON_HOLD
        WeTrakrStatus.WATCHED -> TrackingListStatus.COMPLETED
        WeTrakrStatus.DROPPED -> TrackingListStatus.DROPPED
    }

/**
 * The status an app may write for [list] on [type] (API Sync page: a movie takes planning, watched, dropped; a show
 * planning, watching, watched, hold, dropped); null for one it may not (Waiting is WeTrakr's own).
 */
internal fun writableStatus(list: TrackingListStatus, type: WeTrakrMediaType): WeTrakrStatus? {
    val status = WeTrakrStatus.entries.firstOrNull { it.libraryList == list } ?: return null
    val allowed = if (type == WeTrakrMediaType.MOVIE) MOVIE_WRITABLE else SHOW_WRITABLE
    return status.takeIf { it in allowed }
}

private val MOVIE_WRITABLE = setOf(WeTrakrStatus.PLANNING, WeTrakrStatus.WATCHED, WeTrakrStatus.DROPPED)
private val SHOW_WRITABLE = setOf(WeTrakrStatus.PLANNING, WeTrakrStatus.WATCHING, WeTrakrStatus.WATCHED, WeTrakrStatus.HOLD, WeTrakrStatus.DROPPED)

/** The statuses a title holds by hand, taken away with `/remove`; Watched and Waiting come from plays. */
private val MANUAL_STATUSES = setOf(WeTrakrStatus.PLANNING, WeTrakrStatus.WATCHING, WeTrakrStatus.HOLD, WeTrakrStatus.DROPPED)

internal const val STATUS_ADD = "/sync/tracking"
internal const val STATUS_REMOVE = "/sync/tracking/remove"
internal const val STATUS_REMOVE_ALL = "/sync/tracking/remove/all"

/**
 * One title's status write to [path]: `{"movies"|"shows": [{"id": N | "ids": {...}, "status": ...}]}`, by WeTrakr's own
 * id when known (no other title can answer to it), else by the external ids. A show with `watched` and no seasons is the
 * whole show (WeTrakr: on remove/all it clears every episode).
 */
internal fun statusRequest(
    path: String,
    type: WeTrakrMediaType,
    ids: WeTrakrIds,
    status: WeTrakrStatus,
    allowRewatch: Boolean? = null
): WeTrakrRequest {
    val body = buildJsonObject {
        putJsonArray(type.section) {
            add(buildJsonObject {
                val own = ids.wetrakr
                if (own != null) put("id", own) else put("ids", ids.requestIds())
                put("status", status.apiValue)
            })
        }
        allowRewatch?.let { put("allow_rewatch", it) }
    }
    return WeTrakrRequest(WeTrakrHttpMethod.POST, path, jsonBody = body.toString())
}

private fun WeTrakrIds.aliases(type: WeTrakrMediaType): List<String> = listOfNotNull(
    wetrakr?.let { "$type|w$it" }, imdb?.let { "$type|$it" }, tmdb?.let { "$type|t$it" }, tvdb?.let { "$type|v$it" }
)

/** The ids a Library transfer matches by (`tt...`, `tmdb:N`). */
private fun WeTrakrIds.transferIds(): Set<String> = setOfNotNull(imdb, tmdb?.let { "tmdb:$it" })

private fun LibraryEntryInput.toListedEntry(nowEpochMs: Long, list: TrackingListStatus) = LibraryEntry(
    id = itemId,
    type = if (isWeTrakrMovieType(itemType)) "movie" else "series",
    name = title,
    poster = poster,
    posterShape = posterShape,
    background = background,
    logo = logo,
    description = description,
    releaseInfo = releaseInfo,
    imdbRating = imdbRating,
    genres = genres,
    addonBaseUrl = addonBaseUrl,
    listedAt = nowEpochMs,
    trackerList = list
)

private const val POSTER_SIZE = "w500"
private val MOVIE_TYPES = setOf("movie", "movies", "film")

/** A Library item type WeTrakr files as a film (the picker's rows and the provider's writes read it alike). */
internal fun isWeTrakrMovieType(itemType: String): Boolean = itemType.trim().lowercase() in MOVIE_TYPES
