package com.nuvio.tv.data.wetrakr

import android.util.Log
import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.HomeCatalogOrdering
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.mdblist.mdbListImageUrl
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.MetaPreview
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** The addon id a WeTrakr Home row carries (its base URL is empty, its catalog id its order key). */
const val WETRAKR_HOME_ADDON_ID = "wetrakr"

/** WeTrakr's name (a brand, untranslated): the tag after every WeTrakr row title (G2), the source of its order entries. */
const val WETRAKR_BRAND = "WeTrakr"

/** A WeTrakr Home row, never an addon catalog: no addon has an empty base URL, nor a catalog id in WeTrakr's key form. */
fun isWeTrakrHomeRow(addonId: String?, addonBaseUrl: String?, catalogId: String?): Boolean =
    addonId == WETRAKR_HOME_ADDON_ID && addonBaseUrl.isNullOrEmpty() && catalogId != null &&
        HomeCatalogOrdering.isWeTrakrListKey(catalogId)

fun CatalogRow.isWeTrakrHomeRow(): Boolean = isWeTrakrHomeRow(addonId, addonBaseUrl, catalogId)

/**
 * One of the user's own WeTrakr lists as a Home row (Spec 166 W3e, mockup G2). [updatedAt] (`list_updated_at`) and
 * [itemCount] say when a kept first page is stale; [dynamic] names its kind in Home catalog order.
 */
data class WeTrakrHomeList(
    val id: Long,
    val name: String,
    val itemCount: Int,
    val dynamic: Boolean,
    val updatedAt: String? = null
) {
    val key: String get() = "${HomeCatalogOrdering.WETRAKR_KEY_PREFIX}$id"
}

/** Home's WeTrakr rows: every key Home may order (the index, hidden ones too), and the rows read so far by key. */
data class WeTrakrHomeRowsState(val keys: List<String> = emptyList(), val rows: Map<String, CatalogRow> = emptyMap())

/** One page of a list's titles in list order; [nextPage] null = the list ends here for Home. */
internal data class WeTrakrListPage(val items: List<WeTrakrListEntry>, val nextPage: Int?)

/**
 * The active profile's WeTrakr Home rows (Spec 166 W3e; MDBList's Spec 105 S5 rows for WeTrakr: D5, mockup G2), shown
 * while the profile is signed in, none on a rating-capped profile (WeTrakr titles carry no age rating here, as MDBList's;
 * no request either). On [refresh] (Home on top): the index `GET /sync/lists` (own lists, static and dynamic; locked and
 * collaborated ones left out) at most every [INDEX_FLOOR_MS], then `GET /sync/lists/{id}/items` page 1 of every shown
 * list, kept [FIRST_PAGE_TTL_MS] while the list's `list_updated_at` and count hold. A failed read (paused or key off
 * included: [WeTrakrSession] sends nothing then) serves what was held and is not tried again for [RETRY_MS]. Keys first
 * seen are admitted into Home's order before their rows show (first; past 10 at once hidden); hidden lists are not read.
 * Later pages come on [loadMore] (page numbers; a list stops at [MAX_TITLES] or a page that adds no new title). Everything
 * held belongs to one profile and grant: each profile keeps its own, a new sign-in ([WeTrakrSyncStore.generation])
 * starts over.
 */
class WeTrakrHomeRows(
    private val session: WeTrakrSession,
    private val store: WeTrakrSyncStore,
    private val accounts: TrackingAccountStore,
    private val profileManager: ProfileManager,
    private val ratingCap: ActiveRatingCap,
    private val layout: LayoutPreferenceDataStore,
    private val scope: CoroutineScope,
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    /** One list as Home shows it: [first] as read, then the pages loaded after it ([seen] = their titles' keys). */
    internal data class ListRow(
        val first: WeTrakrListPage,
        val items: List<MetaPreview>,
        val seen: Set<String>,
        val nextPage: Int?,
        val pages: Int,
        val loading: Boolean = false
    ) {
        fun appended(page: WeTrakrListPage) = copy(
            items = items + page.items.toHomePreviews(),
            seen = seen + page.items.map { it.homeKey },
            nextPage = page.nextPage,
            pages = pages + 1,
            loading = false
        )

        companion object {
            fun of(first: WeTrakrListPage) =
                ListRow(first, first.items.toHomePreviews(), first.items.mapTo(HashSet()) { it.homeKey }, first.nextPage, pages = 1)
        }
    }

    /** What was read for [profileId] under [grant]; [capped] = nothing (no request on a capped profile). */
    private data class Loaded(
        val profileId: Int,
        val grant: Long,
        val capped: Boolean,
        val lists: List<WeTrakrHomeList> = emptyList(),
        val rows: Map<String, ListRow> = emptyMap()
    )

    /** A kept answer read (or tried) at [readAt], not read again for [wait]; [stamp] = what it was read for. */
    private class Held<T>(val value: T?, val readAt: Long, val wait: Long, val stamp: String? = null)

    private class Cache(val profileId: Int, val grant: Long) {
        var index: Held<List<WeTrakrHomeList>>? = null
        val firstPages = HashMap<String, Held<WeTrakrListPage>>()
    }

    private val loaded = MutableStateFlow<Loaded?>(null)
    private val refreshLock = Mutex()
    /** Per profile, so switching profiles and back re-sends nothing inside the floors. Used only under [refreshLock]. */
    private val caches = HashMap<Int, Cache>()

    private val signedIn: Flow<Boolean> = accounts.account(TrackingProviderId.WETRAKR)
        .map { account -> account != null && !account.revoked }
        .distinctUntilChanged()

    /** Called when Home comes on top: re-reads the sign-in, the cap and the index; reads what is due. */
    fun refresh() {
        scope.launch {
            try {
                refreshLock.withLock { reload() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "WeTrakr rows not read: ${error.javaClass.simpleName}")
            }
        }
    }

    fun rows(): Flow<WeTrakrHomeRowsState> = shownState()
        .map { state -> if (state == null) WeTrakrHomeRowsState() else weTrakrHomeRowsState(state.lists, state.rows) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    /** The lists Home may order, hidden ones included, from the index last read (no request); null while none are shown. */
    fun index(): Flow<List<WeTrakrHomeList>?> = shownState()
        .map { it?.lists }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    private fun shownState(): Flow<Loaded?> = combine(profileManager.activeProfileId, signedIn, loaded) { profileId, on, state ->
        state?.takeIf { on && it.profileId == profileId && !it.capped }
    }

    /** The next page of list row [rowKey], unless it is loading, ends, or is not shown. A failure leaves the row as it was. */
    fun loadMore(rowKey: String) {
        var claimed: Triple<Loaded, ListRow, WeTrakrHomeList>? = null
        loaded.update { state ->
            claimed = null
            val row = state?.rows?.get(rowKey)
            val list = state?.lists?.firstOrNull { it.key == rowKey }
            if (state == null || row == null || list == null || row.loading || row.nextPage == null) {
                state
            } else {
                val loading = row.copy(loading = true)
                claimed = Triple(state, loading, list)
                state.copy(rows = state.rows + (rowKey to loading))
            }
        }
        val (state, row, list) = claimed ?: return
        val pageNumber = checkNotNull(row.nextPage)
        scope.launch {
            val page = try {
                if (store.generation(state.profileId) != state.grant) null
                else readPage(state.profileId, list, pageNumber, row.seen)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
            loaded.update { current ->
                val now = current?.rows?.get(rowKey)
                // A refresh that replaced the row (another first page, another grant or profile) wins.
                if (current == null || current.profileId != state.profileId || current.grant != state.grant ||
                    now == null || now.first !== row.first || now.nextPage != pageNumber
                ) {
                    current
                } else {
                    current.copy(rows = current.rows + (rowKey to (page?.let(now::appended) ?: now.copy(loading = false))))
                }
            }
        }
    }

    private suspend fun reload() {
        profileManager.activeProfileReady.first { it }
        val profileId = profileManager.activeProfileId.value
        if (!signedIn.first()) {
            loaded.value = null
            return
        }
        val grant = store.generation(profileId)
        val capped = ratingCap.current() != null
        // A switch while reading: that sign-in (or that cap) may be the other profile's.
        if (profileManager.activeProfileId.value != profileId) return
        if (capped) {
            loaded.value = Loaded(profileId, grant, capped = true)
            return
        }
        // Another sign-in on this profile: the old grant's rows go now, not when the new index answers.
        loaded.update { current -> if (current?.profileId == profileId && current.grant != grant) null else current }
        val cache = caches[profileId]?.takeIf { it.grant == grant } ?: Cache(profileId, grant).also { caches[profileId] = it }
        val index = try {
            lists(profileId, cache)
        } catch (signedOut: WeTrakrSignedOutException) {
            return
        } catch (failure: IOException) {
            emptyList() // nothing held either
        }
        val hidden = layout.admitMdbListKeys(profileId, index.map { it.key })
        if (profileManager.activeProfileId.value != profileId) return
        val shown = index.filter { it.key !in hidden }
        val shownKeys = shown.mapTo(HashSet()) { it.key }
        // In one update: a page loadMore appends meanwhile is kept, never overwritten by an older copy.
        loaded.update { current ->
            val kept = current?.takeIf { it.profileId == profileId && it.grant == grant }
            Loaded(profileId, grant, capped = false, lists = index, rows = kept?.rows.orEmpty().filterKeys { it in shownKeys })
        }
        for (list in shown) {
            if (profileManager.activeProfileId.value != profileId) return
            val page = try {
                firstPage(profileId, cache, list)
            } catch (signedOut: WeTrakrSignedOutException) {
                return
            } catch (failure: IOException) {
                continue // a row already shown keeps what it shows
            }
            loaded.update { current ->
                val row = current?.rows?.get(list.key)
                when {
                    current == null || current.profileId != profileId || current.grant != grant -> current
                    row != null && row.first == page -> current
                    else -> current.copy(rows = current.rows + (list.key to ListRow.of(page)))
                }
            }
        }
    }

    /** The index, kept [INDEX_FLOOR_MS]; a failure serves what was held (throws with none) and waits [RETRY_MS]. */
    private suspend fun lists(profileId: Int, cache: Cache): List<WeTrakrHomeList> {
        val kept = cache.index
        if (kept != null && waiting(kept)) return kept.value ?: throw WeTrakrException("WeTrakr lists not loaded")
        val now = nowEpochMs()
        return try {
            val reply = session.call(profileId, WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/lists"))
            weTrakrHomeLists(reply.body).also { cache.index = Held(it, now, INDEX_FLOOR_MS) }
        } catch (failure: IOException) {
            if (failure is WeTrakrSignedOutException) throw failure
            cache.index = Held(kept?.value, now, RETRY_MS)
            kept?.value ?: throw failure
        }
    }

    /** [list]'s first page, kept while its stamp (update time and count) holds and it is younger than the TTL. */
    private suspend fun firstPage(profileId: Int, cache: Cache, list: WeTrakrHomeList): WeTrakrListPage {
        val stamp = "${list.updatedAt}|${list.itemCount}"
        val kept = cache.firstPages[list.key]
        if (kept != null && waiting(kept) && (kept.value == null || kept.stamp == stamp)) {
            return kept.value ?: throw WeTrakrException("WeTrakr list not loaded")
        }
        val now = nowEpochMs()
        return try {
            readPage(profileId, list, page = 1, seen = emptySet()).also { cache.firstPages[list.key] = Held(it, now, FIRST_PAGE_TTL_MS, stamp) }
        } catch (failure: IOException) {
            if (failure is WeTrakrSignedOutException) throw failure
            cache.firstPages[list.key] = Held(kept?.value, now, RETRY_MS, stamp)
            kept?.value ?: throw failure
        }
    }

    /**
     * Page [page] of [list] (films and shows only), keeping titles not in [seen]. No next page once a page is short or
     * the page count says so, nothing new came, or [MAX_TITLES] is reached; titles past the cap are cut.
     */
    private suspend fun readPage(profileId: Int, list: WeTrakrHomeList, page: Int, seen: Set<String>): WeTrakrListPage {
        val response = session.call(
            profileId,
            WeTrakrRequest(
                WeTrakrHttpMethod.GET,
                "/sync/lists/${list.id}/items",
                mapOf(
                    "extended" to "movie_level_1,show_level_1", // title, year and poster, as the Library's list reads
                    "limit" to PAGE_SIZE.toString(),
                    "page" to page.toString()
                )
            )
        )
        val rows = weTrakrRows(response.body)
        val titles = weTrakrHomeListItems(rows)
        val fresh = titles.filter { it.homeKey !in seen }.distinctBy { it.homeKey }
        val kept = fresh.take((MAX_TITLES - seen.size).coerceAtLeast(0))
        val pageCount = response.headers.intHeader(HEADER_PAGE_COUNT)
        val more = if (pageCount != null) page < pageCount else rows.size >= PAGE_SIZE
        // Nothing new = an empty page, or titles all seen (a server that ignores `page`); a page of only seasons,
        // episodes or people reads on.
        val nothingNew = rows.isEmpty() || (titles.isNotEmpty() && fresh.isEmpty())
        val ends = !more || nothingNew || seen.size + kept.size >= MAX_TITLES
        return WeTrakrListPage(kept, if (ends) null else page + 1)
    }

    /** Within its wait (a clock set back before [Held.readAt] counts as due). */
    private fun waiting(kept: Held<*>): Boolean = nowEpochMs() - kept.readAt in 0 until kept.wait

    internal companion object {
        const val TAG = "WeTrakrHomeRows"
        const val PAGE_SIZE = 100
        const val MAX_TITLES = 5_000
        const val INDEX_FLOOR_MS = 30L * 60 * 1_000
        const val FIRST_PAGE_TTL_MS = 6L * 60 * 60 * 1_000
        const val RETRY_MS = 5L * 60 * 1_000
        const val HEADER_PAGE_COUNT = "x-pagination-page-count"
    }
}

/** Every list with a page read, as Home catalog rows (addon "WeTrakr", order key as catalog id), in index order. */
internal fun weTrakrHomeRowsState(lists: List<WeTrakrHomeList>, rows: Map<String, WeTrakrHomeRows.ListRow>): WeTrakrHomeRowsState {
    val built = LinkedHashMap<String, CatalogRow>()
    lists.forEach { list ->
        val row = rows[list.key] ?: return@forEach
        built[list.key] = CatalogRow(
            addonId = WETRAKR_HOME_ADDON_ID,
            addonName = WETRAKR_BRAND,
            addonBaseUrl = "",
            catalogId = list.key,
            catalogName = list.name,
            type = ContentType.UNKNOWN, // films and shows mixed, as MDBList's rows
            items = row.items,
            supportsSkip = true, // Home observes load-more only on paging rows; hasMore says whether a page follows
            isLoading = row.loading,
            hasMore = row.nextPage != null,
            currentPage = row.pages
        )
    }
    return WeTrakrHomeRowsState(lists.map { it.key }, built)
}

/**
 * `GET /sync/lists`: the user's own lists, static and dynamic, in WeTrakr's order. Left out: a locked one (past the plan
 * quota, its items answer 420), one owned by someone else, one without an id or name. A reply that is no array throws.
 */
internal fun weTrakrHomeLists(body: String): List<WeTrakrHomeList> = weTrakrRows(body).mapNotNull { row ->
    val id = row.number("id")?.takeIf { it > 0 } ?: return@mapNotNull null
    val name = row.text("name") ?: return@mapNotNull null
    if (row.flag("locked") == true) return@mapNotNull null
    if ((row["permissions"] as? JsonObject)?.flag("is_owner") == false) return@mapNotNull null
    val count = (row.number("items_count") ?: row.number("total_items"))?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
    WeTrakrHomeList(id, name, count, dynamic = row.text("kind") == "dynamic", updatedAt = row.text("list_updated_at"))
}.distinctBy { it.id }

/** A list page's films and shows in list order (seasons, episodes and people are not Home titles). */
internal fun weTrakrHomeListItems(rows: List<JsonObject>): List<WeTrakrListEntry> = rows.mapNotNull { row ->
    val type = when (row.text("type")?.lowercase()) {
        "movie" -> WeTrakrMediaType.MOVIE
        "show" -> WeTrakrMediaType.SHOW
        else -> return@mapNotNull null
    }
    decodeWeTrakrListEntries(listOf(row), type).firstOrNull()?.takeIf { it.ids.contentId() != null }
}

/** A title's identity on a Home list row: type and content id. */
private val WeTrakrListEntry.homeKey: String
    get() = "${if (type == WeTrakrMediaType.MOVIE) "movie" else "show"}:${ids.contentId()}"

/** A list page's titles as Home cards, built as the Library builds WeTrakr's shelves. */
private fun List<WeTrakrListEntry>.toHomePreviews(): List<MetaPreview> = mapNotNull { entry ->
    val contentId = entry.ids.contentId() ?: return@mapNotNull null
    LibraryEntry(
        id = contentId,
        type = if (entry.type == WeTrakrMediaType.MOVIE) "movie" else "series",
        name = entry.title?.trim()?.takeIf(String::isNotEmpty) ?: contentId,
        poster = mdbListImageUrl(entry.posterPath, POSTER_SIZE),
        background = null,
        logo = null,
        description = null,
        releaseInfo = entry.year?.toString(),
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null
    ).toMetaPreview()
}

private fun JsonObject.primitive(name: String): JsonPrimitive? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }

private fun JsonObject.text(name: String): String? =
    primitive(name)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }

private fun JsonObject.number(name: String): Long? = primitive(name)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }

private fun JsonObject.flag(name: String): Boolean? = primitive(name)?.booleanOrNull

private const val POSTER_SIZE = "w500"
private const val MAX_TEXT = 200
