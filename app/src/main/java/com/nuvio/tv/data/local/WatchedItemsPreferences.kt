package com.nuvio.tv.data.local

import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.WatchedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** A title's art as stored on its watched items (Spec 118 R1). */
internal data class WatchedArt(val poster: String?, val backdrop: String?)

internal fun WatchedItem.hasArt(): Boolean = poster != null || backdrop != null

/** Per title, the newest poster and the newest backdrop its items carry (either may be null). */
internal fun watchedArtByContent(items: Iterable<WatchedItem>): Map<String, WatchedArt> =
    items.filter { it.hasArt() }
        .groupBy { it.contentId }
        .mapValues { (_, group) ->
            val newestFirst = group.sortedByDescending { it.watchedAt }
            WatchedArt(newestFirst.firstNotNullOfOrNull { it.poster }, newestFirst.firstNotNullOfOrNull { it.backdrop })
        }

/**
 * [this] with each art field it lacks taken from its title's art in [art]. Synced and newly marked
 * items come without art (the sync model has no art field), so every write keeps what was already
 * hydrated; a field the item has is never replaced.
 */
internal fun WatchedItem.withArtFrom(art: Map<String, WatchedArt>): WatchedItem {
    if (poster != null && backdrop != null) return this
    val known = art[contentId] ?: return this
    return copy(poster = poster ?: known.poster, backdrop = backdrop ?: known.backdrop)
}

/** Key of a watched item in the stored lists: "<contentId>|<season or _>|<episode or _>". */
internal fun watchedItemKey(contentId: String, season: Int?, episode: Int?): String =
    "$contentId|${season ?: "_"}|${episode ?: "_"}"

internal fun WatchedItem.key(): String = watchedItemKey(contentId, season, episode)

/** Content id, season and episode of a [watchedItemKey]. */
internal fun parseWatchedItemKey(key: String): Triple<String, Int?, Int?> {
    val title = key.substringBeforeLast('|')
    return Triple(
        title.substringBeforeLast('|'),
        title.substringAfterLast('|').toIntOrNull(),
        key.substringAfterLast('|').toIntOrNull()
    )
}

@Singleton
class WatchedItemsPreferences @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "watched_items_preferences"
        private const val TAG = "WatchedItemsPrefs"
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private val watchedItemsKey = stringSetPreferencesKey("watched_items")
    // Written by versions before the unsent list; only read, to build that list once (unsentOf).
    private val lastSuccessfulPushMsKey = longPreferencesKey("last_successful_watched_push_ms")
    // The two lists of UnsentChanges, changed in the same edit as the items.
    private val unsentKey = stringSetPreferencesKey("watched_items_unsent")
    private val pendingDeletesKey = stringSetPreferencesKey("watched_items_pending_deletes")
    private val deltaCursorKey = longPreferencesKey("watched_items_delta_cursor")
    private val deltaInitializedKey = booleanPreferencesKey("watched_items_delta_initialized")

    /**
     * The items the server has not got yet, of [keys] ([watchedItemKey]) or all of them (Spec 201 D7). A marked item
     * joins the list in the edit that marks it and leaves it when it was sent ([markSent]) or a pull shows the server
     * has it, so an item the server lacks was unmarked elsewhere unless it is listed here.
     */
    suspend fun unsentItems(
        keys: Set<String>? = null,
        profileId: Int = profileManager.activeProfileId.value
    ): List<WatchedItem> {
        val preferences = store(profileId).data.first()
        val unsent = unsentOf(preferences)
        return preferences[watchedItemsKey].orEmpty()
            .filter { json -> extractWatchedItemKey(json).let { it in unsent && (keys == null || it in keys) } }
            .mapNotNull(::decodeWatchedItem)
    }

    /** Takes [sent] off the unsent list, except an item marked again since it was read. */
    suspend fun markSent(sent: Collection<WatchedItem>, profileId: Int = profileManager.activeProfileId.value) {
        if (sent.isEmpty()) return
        val sentAt = sent.associate { it.key() to it.watchedAt }
        store(profileId).edit { preferences ->
            val markedAgain = preferences[watchedItemsKey].orEmpty()
                .filter { extractWatchedItemKey(it) in sentAt }
                .mapNotNull(::decodeWatchedItem)
                .filter { sentAt[it.key()] != it.watchedAt }
                .mapTo(HashSet()) { it.key() }
            preferences[unsentKey] = unsentOf(preferences) - (sentAt.keys - markedAgain)
        }
    }

    /** The removals the server has not got yet, of [keys] or all of them: key to the time it was unmarked here. */
    suspend fun pendingDeletes(
        keys: Set<String>? = null,
        profileId: Int = profileManager.activeProfileId.value
    ): Map<String, Long> = storedDeletes(store(profileId).data.first()).pendingDeletes(keys)

    /** The title-wide entries of whole-title removals ([UnsentChanges]). */
    suspend fun titleRemovals(profileId: Int = profileManager.activeProfileId.value): Map<String, Long> =
        storedDeletes(store(profileId).data.first()).titleRemovals()

    /** Drops [done] ([pendingDeletes] that were sent, [titleRemovals] a pull has applied), except one removed again since. */
    suspend fun settleDeletes(done: Map<String, Long>, profileId: Int = profileManager.activeProfileId.value) {
        if (done.isEmpty()) return
        store(profileId).edit { preferences ->
            preferences[pendingDeletesKey] = storedDeletes(preferences).apply { settled(done) }.encodeDeletes()
        }
    }

    /** The pending deletes alone; its unsent list is not read. */
    private fun storedDeletes(preferences: Preferences): UnsentChanges =
        UnsentChanges(emptySet(), preferences[pendingDeletesKey].orEmpty())

    /** Both stored lists. Read them before changing the items of the same edit ([unsentOf]). */
    private fun changesOf(preferences: Preferences): UnsentChanges =
        UnsentChanges(unsentOf(preferences), preferences[pendingDeletesKey].orEmpty())

    private fun MutablePreferences.write(changes: UnsentChanges) {
        this[unsentKey] = changes.unsent.toSet()
        this[pendingDeletesKey] = changes.encodeDeletes()
    }

    /**
     * The stored unsent list. Absent (not merely empty) means none was built yet: the first run after the update that
     * added it, or a wiped or restored store. Then it is every item newer than the old push watermark, the rule that
     * decided "not sent yet" before (0 = every item). Read it before changing the items of the same edit.
     */
    private fun unsentOf(preferences: Preferences): Set<String> = preferences[unsentKey] ?: run {
        val watermark = preferences[lastSuccessfulPushMsKey] ?: 0L
        preferences[watchedItemsKey].orEmpty()
            .mapNotNull(::decodeWatchedItem)
            .filter { it.watchedAt > watermark }
            .mapTo(HashSet()) { it.key() }
    }

    suspend fun getDeltaCursor(profileId: Int = profileManager.activeProfileId.value): Long {
        val prefs = store(profileId).data.first()
        return prefs[deltaCursorKey] ?: 0L
    }

    suspend fun isDeltaInitialized(profileId: Int = profileManager.activeProfileId.value): Boolean {
        val prefs = store(profileId).data.first()
        return prefs[deltaInitializedKey] ?: false
    }

    suspend fun setDeltaState(cursor: Long, initialized: Boolean = true, profileId: Int = profileManager.activeProfileId.value) {
        store(profileId).edit { prefs ->
            prefs[deltaCursorKey] = cursor.coerceAtLeast(0L)
            prefs[deltaInitializedKey] = initialized
        }
        Log.d(TAG, "setDeltaState: profile=$profileId cursor=${cursor.coerceAtLeast(0L)} initialized=$initialized")
    }

    private val decodeAll = LastDecoded<Set<String>, List<WatchedItem>> { raw -> raw.mapNotNull(::decodeWatchedItem) }

    // Spec 180 S4: decoded only when the watched set changed (not on a cursor or unsent-list edit), and
    // once per change for every collector.
    internal val allItems: Flow<List<WatchedItem>> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data
            .map { preferences -> preferences[watchedItemsKey] ?: emptySet() }
            .distinctUntilChanged()
            .map { raw -> decodeAll(raw) }
            .flowOn(Dispatchers.Default)
    }

    fun isWatched(contentId: String, season: Int? = null, episode: Int? = null): Flow<Boolean> {
        return allItems.map { items ->
            items.any { item ->
                item.contentId == contentId &&
                    item.season == season &&
                    item.episode == episode
            }
        }
    }

    fun getWatchedEpisodesForContent(contentId: String): Flow<Set<Pair<Int, Int>>> {
        return allItems.map { items ->
            items.filter { it.contentId == contentId && it.season != null && it.episode != null }
                .map { it.season!! to it.episode!! }
                .toSet()
        }
    }

    fun getWatchedEpisodesWithTimestamps(contentId: String): Flow<Map<Pair<Int, Int>, Long>> {
        return allItems.map { items ->
            items.filter { it.contentId == contentId && it.season != null && it.episode != null }
                .associate { (it.season!! to it.episode!!) to it.watchedAt }
        }
    }

    suspend fun markAsWatched(
        item: WatchedItem,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        store(profileId).edit { preferences ->
            val current = preferences[watchedItemsKey] ?: emptySet()
            val itemKey = item.key()
            val changes = changesOf(preferences)
            val art = artFor(current, setOf(item.contentId))
            val filtered = current.filterNot { json ->
                extractWatchedItemKey(json) == itemKey
            }
            preferences[watchedItemsKey] = filtered.toSet() + encodeWatchedItem(item.withArtFrom(art))
            changes.saved(itemKey)
            preferences.write(changes)
        }
    }

    suspend fun markAsWatchedBatch(
        items: List<WatchedItem>,
        profileId: Int = profileManager.activeProfileId.value
    ) {
        if (items.isEmpty()) return
        store(profileId).edit { preferences ->
            val current = preferences[watchedItemsKey] ?: emptySet()
            val newKeys = items.map { it.key() }.toSet()
            val changes = changesOf(preferences)
            val art = artFor(current, items.mapTo(HashSet()) { it.contentId })
            val filtered = current.filterNot { json ->
                extractWatchedItemKey(json) in newKeys
            }
            preferences[watchedItemsKey] = filtered.toSet() + items.map { encodeWatchedItem(it.withArtFrom(art)) }
            newKeys.forEach(changes::saved)
            preferences.write(changes)
        }
    }

    /**
     * Unmarks one item, or without [season] and [episode] the whole title: its own item and every episode, as
     * WatchProgressPreferences.removeProgress does, or a series unmark would leave episode flags that flip the watched
     * badge back. [recordDeletes] (signed in) queues the removal for the server in the same edit; signed out it must
     * not reach an account that signs in later.
     *
     * @return the keys ([watchedItemKey]) whose delete was queued.
     */
    suspend fun unmarkAsWatched(
        contentId: String,
        season: Int? = null,
        episode: Int? = null,
        recordDeletes: Boolean,
        profileId: Int = profileManager.activeProfileId.value
    ): Set<String> {
        val wholeTitle = season == null && episode == null
        return unmark(contentId, if (wholeTitle) null else setOf(watchedItemKey(contentId, season, episode)), recordDeletes, profileId)
    }

    /** As [unmarkAsWatched], for several episodes in one edit. */
    suspend fun unmarkAsWatchedBatch(
        contentId: String,
        episodes: List<Pair<Int, Int>>,
        recordDeletes: Boolean,
        profileId: Int = profileManager.activeProfileId.value
    ): Set<String> {
        if (episodes.isEmpty()) return emptySet()
        return unmark(contentId, episodes.mapTo(HashSet()) { (s, e) -> watchedItemKey(contentId, s, e) }, recordDeletes, profileId)
    }

    /** [itemKeys] null = the whole title. */
    private suspend fun unmark(contentId: String, itemKeys: Set<String>?, recordDeletes: Boolean, profileId: Int): Set<String> {
        var queued = emptySet<String>()
        store(profileId).edit { preferences ->
            val changes = changesOf(preferences)
            val (removed, kept) = preferences[watchedItemsKey].orEmpty().partition { json ->
                val key = extractWatchedItemKey(json)
                if (itemKeys == null) key.substringBefore('|') == contentId else key in itemKeys
            }
            val keptKeys = kept.mapTo(HashSet(), ::extractWatchedItemKey)
            changes.retainUnsent { it in keptKeys }
            if (recordDeletes) {
                val watchedAt = removed.mapNotNull(::decodeWatchedItem).associate { it.key() to it.watchedAt }
                queued = itemKeys ?: (watchedAt.keys + watchedItemKey(contentId, null, null))
                // An item from a device whose clock runs ahead must not outlive its own removal, nor stretch another's.
                val now = System.currentTimeMillis()
                queued.forEach { changes.removed(it, maxOf(now, watchedAt[it] ?: 0L)) }
                if (itemKeys == null) changes.titleRemoved(contentId, now)
            }
            preferences[watchedItemsKey] = kept.toSet()
            preferences.write(changes)
        }
        return queued
    }

    suspend fun getAllItems(profileId: Int = profileManager.activeProfileId.value): List<WatchedItem> {
        val preferences = store(profileId).data.first()
        return (preferences[watchedItemsKey] ?: emptySet()).mapNotNull { raw ->
            decodeWatchedItem(raw)
        }
    }

    /**
     * Applies one delta page: [upserts] and [deletes] ([watchedItemKey]) hold the last event of each item,
     * [uploadedAt] the newest watchedAt any upsert event of the page had per item. A local item no newer than that did
     * reach the server, or a later mark elsewhere replaced it there, so it stops being unsent before the last event applies. A delete keeps an unsent item: it is a
     * later mark.
     */
    suspend fun applyRemoteChanges(
        upserts: List<WatchedItem>,
        deletes: Collection<String>,
        uploadedAt: Map<String, Long> = emptyMap(),
        profileId: Int = profileManager.activeProfileId.value
    ) {
        if (upserts.isEmpty() && deletes.isEmpty()) {
            Log.d(TAG, "applyRemoteChanges: no changes for profile $profileId")
            return
        }
        store(profileId).edit { preferences ->
            val currentItems = preferences[watchedItemsKey].orEmpty().mapNotNull(::decodeWatchedItem)
            val itemsByKey = currentItems.associateByTo(LinkedHashMap()) { it.key() }
            val changes = changesOf(preferences)
            changes.retainUnsent { key ->
                val watchedAt = itemsByKey[key]?.watchedAt ?: return@retainUnsent false
                (uploadedAt[key] ?: Long.MIN_VALUE) < watchedAt
            }
            deletes.forEach { key -> if (key !in changes.unsent) itemsByKey.remove(key) }
            val art = watchedArtByContent(currentItems)
            upserts.forEach { mergeRemoteItem(itemsByKey, changes, it.withArtFrom(art), knownHere = it.key() in itemsByKey) }
            preferences[watchedItemsKey] = itemsByKey.values.map(::encodeWatchedItem).toSet()
            preferences.write(changes)
            Log.d(TAG, "applyRemoteChanges: profile=$profileId before=${currentItems.size} after=${itemsByKey.size} upserts=${upserts.size} deletes=${deletes.size} unsent=${changes.unsent.size}")
        }
    }

    /**
     * Applies a full reply of the server. A local item it lacks was unmarked on another device, unless it is unsent
     * ([unsentItems]). An empty reply changes nothing while local items exist.
     *
     * @return false when an empty reply was ignored.
     */
    suspend fun replaceWithRemoteItems(
        remoteItems: List<WatchedItem>,
        profileId: Int = profileManager.activeProfileId.value
    ): Boolean {
        var applied = true
        store(profileId).edit { preferences ->
            val current = preferences[watchedItemsKey].orEmpty()
            if (remoteItems.isEmpty() && current.isNotEmpty()) {
                Log.w(TAG, "replaceWithRemoteItems: remote list empty while local has ${current.size} entries; preserving local watched items")
                applied = false
                return@edit
            }
            val localItems = current.mapNotNull(::decodeWatchedItem)
            val localKeys = localItems.mapTo(HashSet()) { it.key() }
            val changes = changesOf(preferences)
            changes.retainUnsent { it in localKeys }
            val merged = localItems.filter { it.key() in changes.unsent }.associateByTo(LinkedHashMap()) { it.key() }
            val art = watchedArtByContent(localItems)
            remoteItems.forEach { mergeRemoteItem(merged, changes, it.withArtFrom(art), knownHere = it.key() in localKeys) }
            preferences[watchedItemsKey] = merged.values.map(::encodeWatchedItem).toSet()
            preferences.write(changes)
            Log.d(TAG, "replaceWithRemoteItems: profile=$profileId local=${current.size} remote=${remoteItems.size} stored=${merged.size} unsent=${changes.unsent.size}")
        }
        return applied
    }

    /** The server's item wins, except over a newer unsent local mark, and when it was unmarked here since. */
    private fun mergeRemoteItem(
        items: MutableMap<String, WatchedItem>,
        changes: UnsentChanges,
        remote: WatchedItem,
        knownHere: Boolean
    ) {
        val key = remote.key()
        if (changes.settleRemote(key, remote.contentId, remote.watchedAt, knownHere)) return
        if (key in changes.unsent && items.getValue(key).watchedAt > remote.watchedAt) return
        items[key] = remote
        changes.uploaded(key)
    }

    /**
     * Fills the missing poster/backdrop of every item of each title in [art] (by contentId) in
     * [profileId], in one edit (Spec 118 R1). A field an item has is kept, and an item removed
     * meanwhile stays removed.
     */
    internal suspend fun mergeArtwork(art: Map<String, WatchedArt>, profileId: Int) {
        val usable = art.filterValues { it.poster != null || it.backdrop != null }
        if (usable.isEmpty()) return
        store(profileId).edit { preferences ->
            val current = preferences[watchedItemsKey] ?: return@edit
            preferences[watchedItemsKey] = current.mapTo(HashSet(current.size)) { json ->
                if (extractWatchedItemKey(json).substringBefore('|') !in usable) return@mapTo json
                val item = decodeWatchedItem(json) ?: return@mapTo json
                val filled = item.withArtFrom(usable)
                if (filled == item) json else encodeWatchedItem(filled)
            }
        }
    }

    /** The art of [contentIds]' stored items, decoding only those titles' entries. */
    private fun artFor(current: Set<String>, contentIds: Set<String>): Map<String, WatchedArt> =
        watchedArtByContent(
            current.filter { extractWatchedItemKey(it).substringBefore('|') in contentIds }
                .mapNotNull(::decodeWatchedItem)
        )

    suspend fun clearAll(profileId: Int = profileManager.activeProfileId.value) {
        store(profileId).edit { preferences ->
            preferences.remove(watchedItemsKey)
            preferences.remove(unsentKey)
            preferences.remove(pendingDeletesKey)
            preferences.remove(deltaCursorKey)
            preferences.remove(deltaInitializedKey)
        }
    }

    private fun decodeWatchedItem(json: String): WatchedItem? =
        runCatching { localStoreJson.decodeFromString(WatchedItem.serializer(), json) }.getOrNull()

    private fun encodeWatchedItem(item: WatchedItem): String =
        localStoreJson.encodeToString(WatchedItem.serializer(), item)

    /**
     * Extracts a composite key from a raw JSON string without full deserialization.
     * Looks for "contentId", "season", "episode" fields via simple string search.
     * Falls back to a full decode only if the fast path fails.
     */
    private fun extractWatchedItemKey(json: String): String {
        val contentId = extractJsonStringField(json, "contentId")
        val season = extractJsonIntField(json, "season")
        val episode = extractJsonIntField(json, "episode")
        if (contentId != null) {
            return watchedItemKey(contentId, season, episode)
        }
        // Fallback: full deserialization (should rarely happen with well-formed JSON)
        val item = decodeWatchedItem(json)
            ?: return json // use raw json as unique key for malformed entries
        return item.key()
    }

    private fun extractJsonStringField(json: String, field: String): String? {
        val marker = "\"$field\""
        val fieldIdx = json.indexOf(marker)
        if (fieldIdx < 0) return null
        val colonIdx = json.indexOf(':', fieldIdx + marker.length)
        if (colonIdx < 0) return null
        val openQuote = json.indexOf('"', colonIdx + 1)
        if (openQuote < 0) return null
        val closeQuote = json.indexOf('"', openQuote + 1)
        if (closeQuote < 0) return null
        return json.substring(openQuote + 1, closeQuote)
    }

    private fun extractJsonIntField(json: String, field: String): Int? {
        val marker = "\"$field\""
        val fieldIdx = json.indexOf(marker)
        if (fieldIdx < 0) return null
        val colonIdx = json.indexOf(':', fieldIdx + marker.length)
        if (colonIdx < 0) return null
        // Skip whitespace after colon
        var i = colonIdx + 1
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length) return null
        // Handle null
        if (json.startsWith("null", i)) return null
        // Parse integer
        val start = i
        if (json[i] == '-') i++
        while (i < json.length && json[i].isDigit()) i++
        if (i == start) return null
        return json.substring(start, i).toIntOrNull()
    }
}
