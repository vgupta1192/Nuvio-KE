package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.auth.withJwtRefreshRetry
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.remote.supabase.SupabaseWatchProgress
import com.nuvio.tv.data.remote.supabase.SupabaseWatchProgressEvent
import com.nuvio.tv.domain.model.WatchProgress
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.addJsonObject
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WatchProgressSyncService"
private const val WATCH_PROGRESS_DELTA_PAGE_SIZE = 900
private const val WATCH_PROGRESS_EVENT_UPSERT = "upsert"
private const val WATCH_PROGRESS_EVENT_DELETE = "delete"

private const val PROGRESS_CAP_STEP = 100

/** A full reply. [cutOffAt] = its oldest row's time when older ones may have been left out, else null. */
private data class ProgressSnapshot(val entries: Map<String, WatchProgress>, val cutOffAt: Long?)

data class WatchProgressRemoteSyncResult(
    val upsertedEntries: Int,
    val deletedEntries: Int,
    val usedSnapshot: Boolean,
    /** False when a snapshot was empty or may have been cut off: it proves nothing about rows it lacks. */
    val complete: Boolean = true
)

@Singleton
class WatchProgressSyncService @Inject constructor(
    private val authManager: AuthManager,
    private val postgrest: Postgrest,
    private val watchProgressPreferences: WatchProgressPreferences,
    private val profileManager: ProfileManager,
    private val syncClientIdentity: SyncClientIdentity,
    private val pushHealth: SyncPushHealth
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
            postgrest.rpc("sync_get_watch_progress_delta_cursor", params).decodeAs<Long>()
        }.also { cursor ->
            Log.d(TAG, "fetchDeltaCursor: cursor=$cursor for profile $profileId")
        }
    }

    private suspend fun pullDeltaPage(profileId: Int, cursor: Long): List<SupabaseWatchProgressEvent> {
        Log.d(TAG, "pullDeltaPage: requesting progress events after cursor $cursor for profile $profileId limit=$WATCH_PROGRESS_DELTA_PAGE_SIZE")
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_since_event_id", cursor)
            put("p_limit", WATCH_PROGRESS_DELTA_PAGE_SIZE)
        }
        return authManager.withJwtRefreshRetry {
            postgrest.rpc("sync_pull_watch_progress_delta", params).decodeList<SupabaseWatchProgressEvent>()
        }.also { events ->
            val firstEvent = events.firstOrNull()?.eventId
            val lastEvent = events.lastOrNull()?.eventId
            val upserts = events.count { it.operation.equals(WATCH_PROGRESS_EVENT_UPSERT, ignoreCase = true) }
            val deletes = events.count { it.operation.equals(WATCH_PROGRESS_EVENT_DELETE, ignoreCase = true) }
            Log.d(TAG, "pullDeltaPage: received ${events.size} progress events for profile $profileId first=$firstEvent last=$lastEvent upserts=$upserts deletes=$deletes")
        }
    }

    /**
     * Sends the queued deletes of [keys], right after a removal. One played again meanwhile is off the queue, and one
     * that cannot be sent stays on it for the next pull.
     */
    suspend fun sendDeletesToRemote(
        keys: Set<String>,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock { sendDeletesLocked(keys, profileId) }.recorded(profileId)
    }

    /** Sends the queued deletes of [keys] (null = all) and returns how many. A failure leaves them queued. */
    private suspend fun sendDeletesLocked(keys: Set<String>?, profileId: Int): Result<Int> = try {
        val deletes = watchProgressPreferences.pendingDeletes(keys, profileId)
        if (deletes.isNotEmpty()) {
            val params = buildJsonObject {
                put("p_keys", buildJsonArray {
                    deletes.keys.forEach { add(it) }
                })
                put("p_profile_id", profileId)
                putSyncOriginClientId(syncClientIdentity)
            }
            authManager.withJwtRefreshRetry {
                postgrest.rpc("sync_delete_watch_progress", params)
            }
            Log.d(TAG, "Deleted ${deletes.size} watch progress entries from remote for profile $profileId")
            watchProgressPreferences.settleDeletes(deletes, profileId)
        }
        Result.success(deletes.size)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to delete watch progress from remote", e.forLog())
        Result.failure(e)
    }

    /**
     * Sends the entries of [keys] the server has not got yet, right after a local change. Only those: an older unsent
     * entry waits for a pull, which first shows whether another device played the title since.
     *
     * @param profileId The profile to push data for. Captured at call-site to
     *   prevent race conditions when the active profile changes mid-operation.
     */
    suspend fun pushUnsentToRemote(
        keys: Set<String>,
        profileId: Int = profileManager.activeProfileId.value
    ): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock { sendUnsentLocked(keys, profileId) }.recorded(profileId)
    }

    /** Records this send right after a local change. One that found nothing to send says nothing about what waits. */
    private fun Result<Int>.recorded(profileId: Int): Result<Unit> {
        if (getOrNull() != 0) pushHealth.record(SyncDomain.WATCH_PROGRESS, profileId, this)
        return map { }
    }

    /** Sends the unsent entries of [keys] (null = all) and returns how many. A failure leaves them listed for the next pull. */
    private suspend fun sendUnsentLocked(keys: Set<String>?, profileId: Int): Result<Int> = try {
        val entries = watchProgressPreferences.unsentEntries(keys, profileId)
        if (entries.isNotEmpty()) {
            sendEntries(entries, profileId)
            watchProgressPreferences.markSent(entries, profileId)
        }
        Result.success(entries.size)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to push watch progress to remote", e.forLog())
        Result.failure(e)
    }

    private suspend fun sendEntries(entries: Map<String, WatchProgress>, profileId: Int) {
        val params = buildJsonObject {
            put("p_entries", buildJsonArray {
                entries.forEach { (key, progress) ->
                    addJsonObject {
                        put("content_id", progress.contentId)
                        put("content_type", progress.contentType)
                        put("video_id", progress.videoId)
                        progress.season?.let { put("season", it) }
                        progress.episode?.let { put("episode", it) }
                        put("position", progress.position)
                        put("duration", progress.duration)
                        put("last_watched", progress.lastWatched)
                        put("progress_key", key)
                    }
                }
            })
            put("p_profile_id", profileId)
            putSyncOriginClientId(syncClientIdentity)
        }
        authManager.withJwtRefreshRetry {
            postgrest.rpc("sync_push_watch_progress", params)
        }
        Log.d(TAG, "Pushed ${entries.size} watch progress entries to remote for profile $profileId")
    }

    /**
     * Pull watch progress from Supabase via SECURITY DEFINER RPC.
     * Uses get_sync_owner() server-side to fetch the correct user's data,
     * bypassing RLS (which would block linked devices from reading owner data).
     * Caller is responsible for merging into local.
     * The server's docs name a cap on the reply (200 rows, newest first), so a row count that is a round hundred may
     * mean older rows were left out ([ProgressSnapshot.cutOffAt]).
     *
     * @param profileId The profile to pull data for. Captured at call-site to
     *   prevent race conditions when the active profile changes mid-operation.
     */
    private suspend fun pullFromRemote(profileId: Int): Result<ProgressSnapshot> = withContext(Dispatchers.IO) {
        try {
            val params = buildJsonObject {
                put("p_profile_id", profileId)
            }
            val response = authManager.withJwtRefreshRetry {
                postgrest.rpc("sync_pull_watch_progress", params)
            }
            val remote = response.decodeList<SupabaseWatchProgress>()

            Log.d(TAG, "pullFromRemote: fetched ${remote.size} entries from Supabase via RPC for profile $profileId")
            if (BuildConfig.DEBUG) {
                remote.forEach { entry ->
                    Log.d(TAG, "  pull entry: key=${entry.progressKey} contentId=${entry.contentId} type=${entry.contentType} pos=${entry.position} dur=${entry.duration} lastWatched=${entry.lastWatched}")
                }
            }

            val pulled = remote.mapNotNull { entry ->
            val cid: String? = entry.contentId
            if (cid == null || cid.isBlank()) {
                Log.w(TAG, "Dropping pulled entry with missing contentId (key=${entry.progressKey})")
                return@mapNotNull null
            }
                entry.progressKey to WatchProgress(
                    contentId = cid,
                    contentType = entry.contentType,
                    name = "",
                    poster = null,
                    backdrop = null,
                    logo = null,
                    videoId = entry.videoId,
                    season = entry.season,
                    episode = entry.episode,
                    episodeTitle = null,
                    position = entry.position,
                    duration = entry.duration,
                    lastWatched = entry.lastWatched,
                    source = WatchProgress.SOURCE_LOCAL
                )
            }

            val normalized = normalizePulledEntries(pulled)
            Log.d(TAG, "pullFromRemote: normalized ${pulled.size} -> ${normalized.size} entries")
            val cutOffAt = if (remote.size % PROGRESS_CAP_STEP == 0) remote.minOfOrNull { it.lastWatched } else null
            Result.success(ProgressSnapshot(normalized.toMap(), cutOffAt))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watch progress from remote", e.forLog())
            Result.failure(e)
        }
    }

    /** Applies the server's changes since the last pull, then sends what it has not got yet. */
    suspend fun syncDeltaFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchProgressRemoteSyncResult> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            pullAndSendLocked(profileId) { syncDeltaFromRemoteLocked(profileId) }
        }
    }

    /** As [syncDeltaFromRemote], from the server's full reply. */
    suspend fun syncSnapshotFromRemote(
        profileId: Int = profileManager.activeProfileId.value
    ): Result<WatchProgressRemoteSyncResult> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            pullAndSendLocked(profileId) { syncSnapshotFromRemoteLocked(profileId) }
        }
    }

    /**
     * Runs [pull], then sends all queued deletes and unsent entries. In that order: an old removal must not erase, nor
     * an old play overwrite, what another device did since, and the pull drops those from the lists.
     */
    private suspend fun pullAndSendLocked(
        profileId: Int,
        pull: suspend () -> Result<WatchProgressRemoteSyncResult>
    ): Result<WatchProgressRemoteSyncResult> {
        // Read before the pull: one stored while it runs has not met the replies already fetched.
        val titleRemovals = watchProgressPreferences.titleRemovals(profileId)
        val result = pull()
        result.onSuccess { pulled ->
            // An incomplete snapshot cannot show what was used elsewhere since a removal, so those wait.
            val deletes = if (pulled.complete) {
                watchProgressPreferences.settleDeletes(titleRemovals, profileId)
                sendDeletesLocked(keys = null, profileId)
            } else {
                null
            }
            val unsent = sendUnsentLocked(keys = null, profileId)
            pushHealth.record(SyncDomain.WATCH_PROGRESS, profileId, deletes?.takeIf { it.isFailure } ?: unsent)
        }
        return result
    }

    private suspend fun syncSnapshotFromRemoteLocked(profileId: Int): Result<WatchProgressRemoteSyncResult> {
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
            Log.e(TAG, "Failed to pull watch progress snapshot from remote", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun syncDeltaFromRemoteLocked(
        profileId: Int
    ): Result<WatchProgressRemoteSyncResult> {
        return try {
            val deltaInitialized = watchProgressPreferences.isDeltaInitialized(profileId)
            val deltaCursor = watchProgressPreferences.getDeltaCursor(profileId)
            val localCount = watchProgressPreferences.getAllRawEntries(profileId).size
            Log.d(
                TAG,
                "syncDeltaFromRemote: start profile=$profileId localCount=$localCount deltaInitialized=$deltaInitialized cursor=$deltaCursor"
            )
            if (!deltaInitialized) {
                Log.d(TAG, "syncDeltaFromRemote: delta not initialized, taking one watch progress snapshot for profile $profileId")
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
                Log.d(TAG, "syncDeltaFromRemote: pulling progress delta page $page from cursor $cursor for profile $profileId")
                val events = try {
                    pullDeltaPage(profileId, cursor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "syncDeltaFromRemote: delta pull unavailable, falling back to snapshot for profile $profileId", e.forLog())
                    return Result.success(pullSnapshotFromRemote(profileId, cursorBeforeSnapshot = null))
                }
                if (events.isEmpty()) {
                    Log.d(TAG, "syncDeltaFromRemote: no watch progress delta events for profile $profileId at cursor $cursor")
                    break
                }

                val pageChanges = linkedMapOf<String, WatchProgress?>()
                val uploadedAt = hashMapOf<String, Long>()
                events.sortedBy { it.eventId }.forEach { event ->
                    if (event.operation.equals(WATCH_PROGRESS_EVENT_DELETE, ignoreCase = true)) {
                        pageChanges[event.progressKey] = null
                    } else if (event.operation.equals(WATCH_PROGRESS_EVENT_UPSERT, ignoreCase = true)) {
                        // Don't synthesize series-level mirror keys from individual delta events.
                        // normalizePulledEntries creates a series key (contentId) from any episode
                        // key (contentId_s1e5), which would resurrect series entries that were
                        // explicitly deleted remotely. Only apply normalization on full snapshots.
                        val progress = event.toWatchProgress()
                        if (progress != null) {
                            pageChanges[event.progressKey] = progress
                            uploadedAt[event.progressKey] = maxOf(uploadedAt[event.progressKey] ?: 0L, progress.lastWatched)
                        }
                    }
                }

                val upserts = pageChanges.mapNotNull { (key, progress) ->
                    progress?.let { key to it }
                }.toMap()
                val deletes = pageChanges.filterValues { it == null }.keys
                watchProgressPreferences.applyRemoteChanges(
                    upserts = upserts,
                    deletes = deletes,
                    uploadedAt = uploadedAt,
                    profileId = profileId
                )
                cursor = maxOf(cursor, events.maxOf { it.eventId })
                watchProgressPreferences.setDeltaState(cursor, initialized = true, profileId = profileId)
                totalUpserts += upserts.size
                totalDeletes += deletes.size
                Log.d(TAG, "syncDeltaFromRemote: applied page $page for profile $profileId newCursor=$cursor pageUpserts=${upserts.size} pageDeletes=${deletes.size}")

                if (events.size < WATCH_PROGRESS_DELTA_PAGE_SIZE) break
                page++
            }

            val finalLocalCount = watchProgressPreferences.getAllRawEntries(profileId).size
            Log.d(TAG, "syncDeltaFromRemote: finished profile=$profileId appliedUpserts=$totalUpserts appliedDeletes=$totalDeletes cursor=$cursor finalLocalCount=$finalLocalCount")
            Result.success(
                WatchProgressRemoteSyncResult(
                    upsertedEntries = totalUpserts,
                    deletedEntries = totalDeletes,
                    usedSnapshot = false
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watch progress delta from remote", e.forLog())
            Result.failure(e)
        }
    }

    /**
     * Pulls and merges the full reply. [cursorBeforeSnapshot] (read before the fetch, null = unavailable) becomes the
     * delta cursor. An ignored empty reply or a cut-off one keeps the old cursor, so the delete events behind it are
     * still read.
     */
    private suspend fun pullSnapshotFromRemote(
        profileId: Int,
        cursorBeforeSnapshot: Long?
    ): WatchProgressRemoteSyncResult {
        val (remoteEntries, cutOffAt) = pullFromRemote(profileId).getOrElse { throw it }
        val applied = watchProgressPreferences.mergeRemoteEntries(remoteEntries, cutOffAt, profileId)
        if ((applied && cutOffAt == null) || !watchProgressPreferences.isDeltaInitialized(profileId)) {
            watchProgressPreferences.setDeltaState(cursorBeforeSnapshot ?: 0L, initialized = cursorBeforeSnapshot != null, profileId = profileId)
        }
        Log.d(TAG, "pullSnapshotFromRemote: ${remoteEntries.size} snapshot entries for profile $profileId applied=$applied cutOffAt=$cutOffAt cursor=$cursorBeforeSnapshot")
        return WatchProgressRemoteSyncResult(
            upsertedEntries = remoteEntries.size,
            deletedEntries = 0,
            usedSnapshot = true,
            complete = remoteEntries.isNotEmpty() && cutOffAt == null
        )
    }

    private fun normalizePulledEntries(
        entries: List<Pair<String, WatchProgress>>
    ): List<Pair<String, WatchProgress>> {
        if (entries.isEmpty()) return entries

        val byKey = linkedMapOf<String, WatchProgress>()
        entries.sortedByDescending { it.second.lastWatched }
            .forEach { (key, progress) ->
                val existing = byKey[key]
                if (existing == null || progress.lastWatched > existing.lastWatched) {
                    byKey[key] = progress
                }
            }

        val latestEpisodeByContent = byKey.entries
            .asSequence()
            .mapNotNull { (key, progress) ->
                if (isSeriesType(progress.contentType) &&
                    progress.season != null &&
                    progress.episode != null &&
                    key != progress.contentId
                ) {
                    progress
                } else {
                    null
                }
            }
            .groupBy { it.contentId }
            .mapValues { (_, episodes) -> episodes.maxWithOrNull(
                compareBy<WatchProgress> { it.lastWatched }
                    .thenBy { it.season ?: 0 }
                    .thenBy { it.episode ?: 0 }
            ) }

        latestEpisodeByContent.forEach { (contentId, latestEpisode) ->
            val latest = latestEpisode ?: return@forEach
            val existingSeriesEntry = byKey[contentId]
            if (existingSeriesEntry == null || existingSeriesEntry.lastWatched < latest.lastWatched) {
                byKey[contentId] = latest
            }
        }

        return byKey.entries
            .sortedByDescending { it.value.lastWatched }
            .map { it.key to it.value }
    }

    private fun isSeriesType(contentType: String): Boolean {
        return contentType.lowercase() in setOf("series", "tv")
    }

    private fun SupabaseWatchProgressEvent.toWatchProgress(): WatchProgress? {
        val cid: String? = contentId
        if (cid == null || cid.isBlank()) {
            Log.w(TAG, "Dropping sync event with missing contentId (progressKey=$progressKey)")
            return null
        }
        return WatchProgress(
            contentId = cid,
            contentType = contentType,
            name = "",
            poster = null,
            backdrop = null,
            logo = null,
            videoId = videoId,
            season = season,
            episode = episode,
            episodeTitle = null,
            position = position,
            duration = duration,
            lastWatched = lastWatched,
            source = WatchProgress.SOURCE_LOCAL
        )
    }
}
