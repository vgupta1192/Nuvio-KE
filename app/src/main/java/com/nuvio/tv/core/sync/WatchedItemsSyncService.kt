package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.auth.withJwtRefreshRetry
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.local.parseWatchedItemKey
import com.nuvio.tv.data.local.watchedItemKey
import com.nuvio.tv.data.remote.supabase.SupabaseWatchedItem
import com.nuvio.tv.data.remote.supabase.SupabaseWatchedItemEvent
import com.nuvio.tv.data.repository.WatchedArtworkHydrator
import com.nuvio.tv.domain.model.WatchedItem
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WatchedItemsSyncService"
private const val WATCHED_ITEMS_PAGE_SIZE = 900
private const val WATCHED_ITEMS_DELTA_PAGE_SIZE = 900
private const val WATCHED_ITEM_EVENT_UPSERT = "upsert"
private const val WATCHED_ITEM_EVENT_DELETE = "delete"

data class WatchedItemsRemoteSyncResult(
    val upsertedItems: Int,
    val deletedItems: Int,
    val usedSnapshot: Boolean
)

@Singleton
class WatchedItemsSyncService @Inject constructor(
    private val authManager: AuthManager,
    private val postgrest: Postgrest,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val profileManager: ProfileManager,
    private val syncClientIdentity: SyncClientIdentity,
    private val pushHealth: SyncPushHealth,
    private val artworkHydrator: WatchedArtworkHydrator
) {
    /**
     * Held by a pull (fetch, merge, send) and by every push and delete. A push finishing between a snapshot's fetch
     * and its merge would take the row off the unsent list while the fetched reply lacks it, and the merge would
     * delete it (Spec 201 D8). Local saves never wait for it.
     */
    private val syncMutex = Mutex()

    private suspend fun fetchDeltaCursor(profileId: Int): Long {
        Log.d(TAG, "fetchDeltaCursor: requesting cursor for profile $profileId")
        val params = buildJsonObject {
            put("p_profile_id", profileId)
        }
        return authManager.withJwtRefreshRetry {
            postgrest.rpc("sync_get_watched_items_delta_cursor", params).decodeAs<Long>()
        }.also { cursor ->
            Log.d(TAG, "fetchDeltaCursor: cursor=$cursor for profile $profileId")
        }
    }

    private suspend fun pullDeltaPage(profileId: Int, cursor: Long): List<SupabaseWatchedItemEvent> {
        Log.d(TAG, "pullDeltaPage: requesting events after cursor $cursor for profile $profileId limit=$WATCHED_ITEMS_DELTA_PAGE_SIZE")
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_since_event_id", cursor)
            put("p_limit", WATCHED_ITEMS_DELTA_PAGE_SIZE)
        }
        return authManager.withJwtRefreshRetry {
            postgrest.rpc("sync_pull_watched_items_delta", params).decodeList<SupabaseWatchedItemEvent>()
        }.also { events ->
            val firstEvent = events.firstOrNull()?.eventId
            val lastEvent = events.lastOrNull()?.eventId
            val upserts = events.count { it.operation.equals(WATCHED_ITEM_EVENT_UPSERT, ignoreCase = true) }
            val deletes = events.count { it.operation.equals(WATCHED_ITEM_EVENT_DELETE, ignoreCase = true) }
            Log.d(TAG, "pullDeltaPage: received ${events.size} events for profile $profileId first=$firstEvent last=$lastEvent upserts=$upserts deletes=$deletes")
        }
    }

    /**
     * Sends the items of [keys] ([watchedItemKey]) the server has not got yet, right after a mark. Only those: an older
     * unsent item waits for a pull, which first shows what other devices did since.
     */
    suspend fun pushUnsentToRemote(
        keys: Set<String>,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock { sendUnsentLocked(keys, profileId) }.recorded(profileId)
    }

    /** Records this send right after a local change. One that found nothing to send says nothing about what waits. */
    private fun Result<Int>.recorded(profileId: Int): Result<Unit> {
        if (getOrNull() != 0) pushHealth.record(SyncDomain.WATCHED_ITEMS, profileId, this)
        return map { }
    }

    /** Sends the unsent items of [keys] (null = all) and returns how many. A failure leaves them listed for the next pull. */
    private suspend fun sendUnsentLocked(keys: Set<String>?, profileId: Int): Result<Int> = try {
        val items = watchedItemsPreferences.unsentItems(keys, profileId)
        if (items.isNotEmpty()) {
            sendItems(items, profileId)
            watchedItemsPreferences.markSent(items, profileId)
        }
        Result.success(items.size)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to push watched items to remote", e.forLog())
        Result.failure(e)
    }

    private suspend fun sendItems(items: Collection<WatchedItem>, profileId: Int) {
        val params = buildJsonObject {
            put("p_items", buildJsonArray {
                items.forEach { item ->
                    addJsonObject {
                        put("content_id", item.contentId)
                        put("content_type", item.contentType)
                        put("title", item.title)
                        if (item.season != null) put("season", item.season)
                        else put("season", JsonPrimitive(null as Int?))
                        if (item.episode != null) put("episode", item.episode)
                        else put("episode", JsonPrimitive(null as Int?))
                        put("watched_at", item.watchedAt)
                    }
                }
            })
            put("p_profile_id", profileId)
            putSyncOriginClientId(syncClientIdentity)
        }
        authManager.withJwtRefreshRetry {
            postgrest.rpc("sync_push_watched_items", params)
        }

        Log.d(TAG, "Pushed ${items.size} watched items to remote for profile $profileId")
    }

    suspend fun pullFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<List<WatchedItem>> = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "pullFromRemote: starting full watched items snapshot for profile $profileId")
            val allItems = mutableListOf<WatchedItem>()
            var page = 1

            while (true) {
                val params = buildJsonObject {
                    put("p_profile_id", profileId)
                    put("p_page", page)
                    put("p_page_size", WATCHED_ITEMS_PAGE_SIZE)
                }
                val response = authManager.withJwtRefreshRetry {
                    postgrest.rpc("sync_pull_watched_items", params)
                }
                val remote = response.decodeList<SupabaseWatchedItem>()

                Log.d(TAG, "pullFromRemote: page $page fetched ${remote.size} watched items for profile $profileId")

                allItems.addAll(remote.map { entry ->
                    WatchedItem(
                        contentId = entry.contentId,
                        contentType = entry.contentType,
                        title = entry.title,
                        season = entry.season,
                        episode = entry.episode,
                        watchedAt = entry.watchedAt
                    )
                })

                if (remote.size < WATCHED_ITEMS_PAGE_SIZE) break
                page++
            }

            Log.d(TAG, "pullFromRemote: fetched ${allItems.size} total watched items from Supabase for profile $profileId")
            Result.success(allItems)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items from remote", e.forLog())
            Result.failure(e)
        }
    }

    /** Applies the server's changes since the last pull, then sends what it has not got yet. */
    suspend fun syncDeltaFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchedItemsRemoteSyncResult> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            pullAndSendLocked(profileId) { syncDeltaFromRemoteLocked(profileId) }
        }
    }.also { if (it.isSuccess) artworkHydrator.request(profileId) }

    /** As [syncDeltaFromRemote], from the server's full reply. */
    suspend fun syncSnapshotFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchedItemsRemoteSyncResult> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            pullAndSendLocked(profileId) { syncSnapshotFromRemoteLocked(profileId) }
        }
    }.also { if (it.isSuccess) artworkHydrator.request(profileId) }

    /**
     * Runs [pull], then sends all queued deletes and unsent items. In that order: an old unmark must not erase, nor an
     * old mark overwrite, what another device did since, and the pull drops those from the lists.
     */
    private suspend fun pullAndSendLocked(
        profileId: Int,
        pull: suspend () -> Result<WatchedItemsRemoteSyncResult>
    ): Result<WatchedItemsRemoteSyncResult> {
        // Read before the pull: one stored while it runs has not met the replies already fetched.
        val titleRemovals = watchedItemsPreferences.titleRemovals(profileId)
        val result = pull()
        result.onSuccess { pulled ->
            // An empty snapshot may be a glitch: it cannot show what was used elsewhere since a removal, so those wait.
            val deletes = if (!pulled.usedSnapshot || pulled.upsertedItems > 0) {
                watchedItemsPreferences.settleDeletes(titleRemovals, profileId)
                sendDeletesLocked(keys = null, profileId)
            } else {
                null
            }
            val unsent = sendUnsentLocked(keys = null, profileId)
            pushHealth.record(SyncDomain.WATCHED_ITEMS, profileId, deletes?.takeIf { it.isFailure } ?: unsent)
        }
        return result
    }

    private suspend fun syncSnapshotFromRemoteLocked(
        profileId: Int
    ): Result<WatchedItemsRemoteSyncResult> {
        return try {
            val cursorBeforeSnapshot = try {
                fetchDeltaCursor(profileId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "syncSnapshotFromRemote: delta cursor unavailable, applying snapshot without initialized cursor for profile $profileId", e.forLog())
                null
            }
            Result.success(pullSnapshotFromRemote(profileId, cursorBeforeSnapshot))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items snapshot from remote", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun syncDeltaFromRemoteLocked(
        profileId: Int
    ): Result<WatchedItemsRemoteSyncResult> {
        return try {
            val deltaInitialized = watchedItemsPreferences.isDeltaInitialized(profileId)
            val deltaCursor = watchedItemsPreferences.getDeltaCursor(profileId)
            val localCount = watchedItemsPreferences.getAllItems(profileId).size
            Log.d(
                TAG,
                "syncDeltaFromRemote: start profile=$profileId localCount=$localCount deltaInitialized=$deltaInitialized cursor=$deltaCursor"
            )
            if (!deltaInitialized) {
                Log.d(TAG, "syncDeltaFromRemote: delta not initialized, taking one full snapshot for profile $profileId")
                val cursorBeforeSnapshot = try {
                    fetchDeltaCursor(profileId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "syncDeltaFromRemote: delta cursor unavailable, falling back to snapshot for profile $profileId", e.forLog())
                    return Result.success(pullSnapshotFromRemote(profileId, cursorBeforeSnapshot = null))
                }
                return Result.success(pullSnapshotFromRemote(profileId, cursorBeforeSnapshot))
            }

            var cursor = deltaCursor
            var totalUpserts = 0
            var totalDeletes = 0
            var page = 1

            while (true) {
                Log.d(TAG, "syncDeltaFromRemote: pulling delta page $page from cursor $cursor for profile $profileId")
                val events = try {
                    pullDeltaPage(profileId, cursor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "syncDeltaFromRemote: watched items delta pull unavailable, falling back to snapshot for profile $profileId", e.forLog())
                    return Result.success(pullSnapshotFromRemote(profileId, cursorBeforeSnapshot = null))
                }
                if (events.isEmpty()) {
                    Log.d(TAG, "syncDeltaFromRemote: no watched item delta events for profile $profileId at cursor $cursor")
                    break
                }

                // Last event per item wins, in event order: a mark undone in the same page stays undone (L16-02).
                val pageChanges = linkedMapOf<String, WatchedItem?>()
                val uploadedAt = hashMapOf<String, Long>()
                events.sortedBy { it.eventId }.forEach { event ->
                    val key = watchedItemKey(event.contentId, event.season, event.episode)
                    if (event.operation.equals(WATCHED_ITEM_EVENT_DELETE, ignoreCase = true)) {
                        pageChanges[key] = null
                    } else if (event.operation.equals(WATCHED_ITEM_EVENT_UPSERT, ignoreCase = true)) {
                        pageChanges[key] = WatchedItem(
                            contentId = event.contentId,
                            contentType = event.contentType,
                            title = event.title,
                            season = event.season,
                            episode = event.episode,
                            watchedAt = event.watchedAt
                        )
                        uploadedAt[key] = maxOf(uploadedAt[key] ?: 0L, event.watchedAt)
                    }
                }
                val upserts = pageChanges.values.filterNotNull()
                val deletes = pageChanges.filterValues { it == null }.keys

                watchedItemsPreferences.applyRemoteChanges(upserts, deletes, uploadedAt, profileId)
                cursor = maxOf(cursor, events.maxOf { it.eventId })
                watchedItemsPreferences.setDeltaState(cursor, initialized = true, profileId = profileId)
                totalUpserts += upserts.size
                totalDeletes += deletes.size
                Log.d(TAG, "syncDeltaFromRemote: applied page $page for profile $profileId newCursor=$cursor pageUpserts=${upserts.size} pageDeletes=${deletes.size}")

                if (events.size < WATCHED_ITEMS_DELTA_PAGE_SIZE) break
                page++
            }

            val finalLocalCount = watchedItemsPreferences.getAllItems(profileId).size
            Log.d(TAG, "syncDeltaFromRemote: finished profile=$profileId appliedUpserts=$totalUpserts appliedDeletes=$totalDeletes cursor=$cursor finalLocalCount=$finalLocalCount")
            Result.success(
                WatchedItemsRemoteSyncResult(
                    upsertedItems = totalUpserts,
                    deletedItems = totalDeletes,
                    usedSnapshot = false
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items delta from remote", e.forLog())
            Result.failure(e)
        }
    }

    /**
     * Pulls and merges the full reply. [cursorBeforeSnapshot] (read before the fetch, null = unavailable) becomes the
     * delta cursor. An ignored empty reply keeps the old cursor, so the delete events behind it are still read.
     */
    private suspend fun pullSnapshotFromRemote(
        profileId: Int,
        cursorBeforeSnapshot: Long?
    ): WatchedItemsRemoteSyncResult {
        val remoteWatchedItems = pullFromRemote(profileId).getOrElse { throw it }
        val applied = watchedItemsPreferences.replaceWithRemoteItems(remoteWatchedItems, profileId = profileId)
        if (applied || !watchedItemsPreferences.isDeltaInitialized(profileId)) {
            watchedItemsPreferences.setDeltaState(cursorBeforeSnapshot ?: 0L, initialized = cursorBeforeSnapshot != null, profileId = profileId)
        }
        Log.d(TAG, "pullSnapshotFromRemote: ${remoteWatchedItems.size} snapshot items for profile $profileId applied=$applied cursor=$cursorBeforeSnapshot")
        return WatchedItemsRemoteSyncResult(
            upsertedItems = remoteWatchedItems.size,
            deletedItems = 0,
            usedSnapshot = true
        )
    }

    /**
     * Sends the queued deletes of [keys] ([watchedItemKey]), right after an unmark. One marked again meanwhile is off
     * the queue, and one that cannot be sent stays on it for the next pull.
     */
    suspend fun sendDeletesToRemote(
        keys: Set<String>,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock { sendDeletesLocked(keys, profileId) }.recorded(profileId)
    }

    /** Sends the queued deletes of [keys] (null = all) and returns how many. A failure leaves them queued. */
    private suspend fun sendDeletesLocked(keys: Set<String>?, profileId: Int): Result<Int> = try {
        val deletes = watchedItemsPreferences.pendingDeletes(keys, profileId)
        if (deletes.isNotEmpty()) {
            val params = buildJsonObject {
                put("p_profile_id", profileId)
                put("p_keys", buildJsonArray {
                    deletes.keys.forEach { key ->
                        val (contentId, season, episode) = parseWatchedItemKey(key)
                        addJsonObject {
                            put("content_id", contentId)
                            if (season != null) put("season", season)
                            if (episode != null) put("episode", episode)
                        }
                    }
                })
                putSyncOriginClientId(syncClientIdentity)
            }
            authManager.withJwtRefreshRetry {
                postgrest.rpc("sync_delete_watched_items", params)
            }
            Log.d(TAG, "Deleted ${deletes.size} watched items from remote for profile $profileId")
            watchedItemsPreferences.settleDeletes(deletes, profileId)
        }
        Result.success(deletes.size)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to delete watched items from remote", e.forLog())
        Result.failure(e)
    }
}
