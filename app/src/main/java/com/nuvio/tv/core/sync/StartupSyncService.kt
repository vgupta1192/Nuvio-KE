package com.nuvio.tv.core.sync

import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.StartupSyncPreferences
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.repository.AddonRepositoryImpl
import com.nuvio.tv.data.repository.LibraryRepositoryImpl
import com.nuvio.tv.domain.model.AuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "StartupSyncService"
private const val FORCE_RESYNC_MIN_INTERVAL_MS = 30_000L
private const val FULL_STARTUP_PULL_TTL_MS = 6 * 60 * 60 * 1000L
private const val FOREGROUND_ACTIVITY_PULL_DELAY_MS = 2_500L
private const val FOREGROUND_ACTIVITY_PULL_MIN_INTERVAL_MS = 2 * 60_000L
private const val PERIODIC_SURFACE_PULL_INTERVAL_MS = 15 * 60_000L

internal data class SurfacePullFreshness(
    val key: String? = null,
    val pulledAtMs: Long = 0L
) {
    fun isRecent(candidateKey: String, nowMs: Long, minIntervalMs: Long): Boolean {
        return key == candidateKey &&
            pulledAtMs > 0L &&
            nowMs >= pulledAtMs &&
            nowMs - pulledAtMs < minIntervalMs
    }
}

@Singleton
class StartupSyncService @Inject constructor(
    private val authManager: AuthManager,
    private val addonSyncService: AddonSyncService,
    private val collectionSyncService: CollectionSyncService,
    private val homeCatalogSettingsSyncService: HomeCatalogSettingsSyncService,
    private val watchProgressSyncService: WatchProgressSyncService,
    private val librarySyncService: LibrarySyncService,
    private val watchedItemsSyncService: WatchedItemsSyncService,
    private val profileSettingsSyncService: ProfileSettingsSyncService,
    private val profileSyncService: ProfileSyncService,
    private val addonRepository: AddonRepositoryImpl,
    private val libraryRepository: LibraryRepositoryImpl,
    private val watchProgressPreferences: WatchProgressPreferences,
    private val profileManager: ProfileManager,
    private val startupSyncPreferences: StartupSyncPreferences,
    private val pushHealth: SyncPushHealth,
    private val cwEnrichmentCache: com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Scheduler state below is touched from Main (requestSyncNow) and IO (auth collector,
    // job bodies): the job fields, pendingResync* writes and lastPulled* reads and writes
    // hold this object's monitor (L9-66). The force* flags are volatile, last-writer-wins.
    private var startupPullJob: Job? = null
    private var activityPullJob: Job? = null
    private var periodicSurfacePullJob: Job? = null
    private var lastPulledKey: String? = null
    private var lastPulledIncludedProfileSettings: Boolean = false
    private var lastPulledAtMs: Long = 0L
    private var activityPullFreshness = SurfacePullFreshness()
    @Volatile
    private var forceSyncRequested: Boolean = false
    @Volatile
    private var forceSyncIncludesProfileSettings: Boolean = true
    @Volatile
    private var pendingResyncKey: String? = null
    @Volatile
    private var pendingResyncProfileId: Int? = null
    @Volatile
    private var pendingResyncIncludesProfileSettings: Boolean = false

    /** Pull job bodies (startup or activity) running now; > 0 = the sync line says syncing. */
    private val runningPulls = MutableStateFlow(0)

    /** The Account pane's sync line; null until the stored last-ok time has loaded (else it would read "never"). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val syncStatus: StateFlow<SyncStatus?> = combine(
        runningPulls,
        profileManager.activeProfileId.flatMapLatest { profileId ->
            startupSyncPreferences.lastSyncOkAtMs(profileId).map { profileId to it }
        },
        pushHealth.state
    ) { running, (profileId, lastOkAtMs), health ->
        SyncStatus(
            running = running > 0,
            lastOkAtMs = lastOkAtMs,
            pending = pendingChanges(health, profileId)
        )
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        scope.launch {
            // Collector-local: push failures recorded while signed out (ungated profile edits) or
            // by a push still in flight at sign-out must not show as the next account's waiting changes.
            var healthUserId: String? = null
            authManager.authState.collect { state ->
                when (state) {
                    is AuthState.FullAccount -> {
                        if (state.userId != healthUserId) {
                            pushHealth.clear()
                            healthUserId = state.userId
                        }
                        // activeProfileId reads 1 until the stored profile loads (A8 Y5-1): pull the stored
                        // profile, read from the one flow that is null until then (ProfileManager).
                        val storedProfileId = profileManager.storedActiveProfileId.filterNotNull().first()
                        // A sign-out or another account during the wait: that state's own pass handles it.
                        if (authManager.authState.value != state) return@collect
                        val force = forceSyncRequested
                        val includeProfileSettings = if (force) forceSyncIncludesProfileSettings else true
                        val started = scheduleStartupPull(
                            userId = state.userId,
                            profileId = storedProfileId,
                            force = force,
                            includeProfileSettings = includeProfileSettings
                        )
                        if (force && started) forceSyncRequested = false
                    }
                    is AuthState.SignedOut -> synchronized(this@StartupSyncService) {
                        startupPullJob?.cancel()
                        startupPullJob = null
                        activityPullJob?.cancel()
                        activityPullJob = null
                        periodicSurfacePullJob?.cancel()
                        periodicSurfacePullJob = null
                        lastPulledKey = null
                        lastPulledIncludedProfileSettings = false
                        lastPulledAtMs = 0L
                        activityPullFreshness = SurfacePullFreshness()
                        forceSyncRequested = false
                        forceSyncIncludesProfileSettings = true
                        pendingResyncKey = null
                        pendingResyncProfileId = null
                        pendingResyncIncludesProfileSettings = false
                        pushHealth.clear()
                        healthUserId = null
                    }
                    is AuthState.Loading -> Unit
                }
            }
        }
    }

    @Synchronized
    fun startPeriodicSurfacePulls() {
        if (periodicSurfacePullJob?.isActive == true) return
        periodicSurfacePullJob = scope.launch {
            while (true) {
                delay(PERIODIC_SURFACE_PULL_INTERVAL_MS)
                scheduleActivityPull(reason = "periodic")
            }
        }
    }

    @Synchronized
    fun stopPeriodicSurfacePulls() {
        periodicSurfacePullJob?.cancel()
        periodicSurfacePullJob = null
    }

    /**
     * Forces a startup pull. Returns whether one started now: false when signed out, parked
     * behind a running pull (re-runs after only if that pull fails or does not cover it), or
     * throttled within [FORCE_RESYNC_MIN_INTERVAL_MS] of the last pull of the same key.
     */
    fun requestSyncNow(includeProfileSettings: Boolean = true): Boolean {
        forceSyncRequested = true
        forceSyncIncludesProfileSettings = forceSyncIncludesProfileSettings || includeProfileSettings
        val state = authManager.authState.value as? AuthState.FullAccount ?: return false
        // The stored profile, as the collect pass (A8 Y5-1); not loaded yet: the request stays for that pass.
        val profileId = profileManager.storedActiveProfileId.value ?: return false
        val started = scheduleStartupPull(
            userId = state.userId,
            profileId = profileId,
            force = true,
            includeProfileSettings = includeProfileSettings
        )
        if (started) forceSyncRequested = false
        return started
    }

    fun requestForegroundSync() {
        scheduleActivityPull(
            reason = "foreground",
            delayMs = FOREGROUND_ACTIVITY_PULL_DELAY_MS,
            minIntervalMs = FOREGROUND_ACTIVITY_PULL_MIN_INTERVAL_MS
        )
    }

    fun requestAddonSyncNow() {
        val profileId = profileManager.activeProfileId.value
        Log.d(TAG, "Manual addon sync enqueued for profile $profileId")
        scope.launch {
            Log.d(TAG, "Manual addon sync starting for profile $profileId")

            addonRepository.isSyncingFromRemote = true
            try {
                val remoteAddonUrls = addonSyncService.fetchAndApplyRemoteAddonUrls(profileId).getOrElse { throw it }

                addonRepository.reconcileWithRemoteAddonUrls(
                    remoteUrls = remoteAddonUrls,
                    removeMissingLocal = true,
                    profileId = profileId
                )

                Log.d(TAG, "Manual addon sync pulled ${remoteAddonUrls.size} addons for profile $profileId")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Manual addon sync failed for profile $profileId", e.forLog())
            } finally {
                addonRepository.isSyncingFromRemote = false
            }
        }
    }

    @Synchronized
    private fun scheduleActivityPull(
        reason: String,
        delayMs: Long = 0L,
        minIntervalMs: Long = 0L
    ): Boolean {
        val state = authManager.authState.value as? AuthState.FullAccount ?: return false
        val key = pullKey(state.userId)
        val now = SystemClock.elapsedRealtime()
        if (startupPullJob?.isActive == true || activityPullJob?.isActive == true) return false
        if (activityPullFreshness.isRecent(key, now, minIntervalMs)) return false

        activityPullJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val currentState = authManager.authState.value as? AuthState.FullAccount ?: return@launch
            if (pullKey(currentState.userId) != key || startupPullJob?.isActive == true) return@launch
            // Checked after the delay: no live session (saved login still retrying, or a refresh failing mid-session)
            // means every step would be refused (withJwtRefreshRetry); nothing is marked fresh (Spec 162 S6 F2).
            if (!authManager.hasLiveSession()) return@launch
            val profileId = profileManager.activeProfileId.value
            Log.d(TAG, "Activity sync started profile=$profileId reason=$reason")
            runningPulls.update { it + 1 }
            try {
                val succeeded = coroutineScope {
                    val watchState = async { pullPeriodicWatchState(profileId) }
                    val library = async { pullPeriodicLibrary(profileId) }
                    watchState.await() && library.await()
                }
                if (succeeded) {
                    synchronized(this@StartupSyncService) {
                        activityPullFreshness = SurfacePullFreshness(
                            key = key,
                            pulledAtMs = SystemClock.elapsedRealtime()
                        )
                    }
                    // Both activity steps succeeded: refresh the sync line (Spec 31 defaults).
                    markSyncOk(profileId)
                }
                Log.d(TAG, "Activity sync completed profile=$profileId reason=$reason succeeded=$succeeded")
            } finally {
                runningPulls.update { it - 1 }
            }
        }
        return true
    }

    private suspend fun pullPeriodicWatchState(profileId: Int): Boolean {
        if (authManager.authState.value !is AuthState.FullAccount) return false

        Log.d(TAG, "Periodic watch state pull: profile=$profileId")

        val watchedItemsSucceeded = pullWatchedItemsDelta(profileId)
        val watchProgressSucceeded = syncWatchProgressRemote(
            profileId = profileId,
            failureMessage = "Periodic watch progress pull failed",
            useSnapshot = false
        ).isSuccess
        return watchedItemsSucceeded && watchProgressSucceeded
    }

    private suspend fun pullPeriodicLibrary(profileId: Int): Boolean {
        if (authManager.authState.value !is AuthState.FullAccount) return false

        Log.d(TAG, "Periodic library pull requested profile=$profileId")
        return pullNuvioLibrary(profileId)
    }

    private fun pullKey(userId: String, profileId: Int = profileManager.activeProfileId.value): String =
        "${userId}_p${profileId}"

    @Synchronized
    private fun scheduleStartupPull(
        userId: String,
        force: Boolean = false,
        includeProfileSettings: Boolean = true,
        profileId: Int
    ): Boolean {
        // Not started without a live session (as scheduleActivityPull): the live FullAccount re-runs the collect pass.
        if (!authManager.hasLiveSession()) return false
        // The profile is fixed here and passed down: the job pulls exactly the profile its
        // key names, even if the user switches profile while it runs (L9-66).
        val key = pullKey(userId, profileId)
        val now = SystemClock.elapsedRealtime()
        val sameKey = lastPulledKey == key
        val coversProfileSettings = !includeProfileSettings || lastPulledIncludedProfileSettings
        if (!force && sameKey && coversProfileSettings) {
            return false
        }
        if (
            force &&
            sameKey &&
            coversProfileSettings &&
            startupPullJob?.isActive != true &&
            now - lastPulledAtMs < FORCE_RESYNC_MIN_INTERVAL_MS
        ) {
            return false
        }
        // Never cancel an active sync — it may be mid-write to DataStore.
        // Instead, schedule a follow-up sync after the current one finishes.
        if (startupPullJob?.isActive == true) {
            if (force) {
                pendingResyncKey = key
                pendingResyncProfileId = profileId
                pendingResyncIncludesProfileSettings =
                    pendingResyncIncludesProfileSettings || includeProfileSettings
            }
            return false
        }
        val cancelledActivityJob = activityPullJob
        cancelledActivityJob?.cancel()
        activityPullJob = null

        runningPulls.update { it + 1 }
        startupPullJob = scope.launch {
            // cancel() does not wait: let the activity job's finally blocks reset the shared
            // isSyncingFromRemote flags BEFORE this job sets them (L9-76).
            cancelledActivityJob?.join()
            val maxAttempts = 3
            var syncCompleted = false
            for (attempt in 1..maxAttempts) {
                val result = pullRemoteData(
                    userId = userId,
                    profileId = profileId,
                    force = force,
                    includeProfileSettings = includeProfileSettings
                )
                if (result.isSuccess) {
                    synchronized(this@StartupSyncService) {
                        lastPulledKey = key
                        lastPulledIncludedProfileSettings = includeProfileSettings
                        lastPulledAtMs = SystemClock.elapsedRealtime()
                        activityPullFreshness = SurfacePullFreshness(
                            key = key,
                            pulledAtMs = lastPulledAtMs
                        )
                    }
                    syncCompleted = true
                    break
                }

                Log.w(TAG, "Startup sync attempt $attempt failed for key=$key", result.exceptionOrNull()?.forLog())
                if (attempt < maxAttempts) {
                    delay(3000)
                }
            }
            
            // Release the job slot in the same critical section that drains the parked
            // request: a requestSyncNow after this point schedules directly instead of
            // parking behind a job that will never drain again, and the drained request is
            // scheduled below without seeing this job as active (L9-66).
            val thisJob = coroutineContext.job
            // The parked request re-runs for the profile it named, not whatever is active now (Spec 162 S6).
            val resync = synchronized(this@StartupSyncService) {
                if (startupPullJob === thisJob) startupPullJob = null
                val resyncKey = pendingResyncKey ?: return@synchronized null
                val resyncProfileId = pendingResyncProfileId ?: return@synchronized null
                val includes = pendingResyncIncludesProfileSettings
                pendingResyncKey = null
                pendingResyncProfileId = null
                pendingResyncIncludesProfileSettings = false
                (resyncProfileId to includes).takeIf {
                    !syncCompleted ||
                        resyncKey != lastPulledKey ||
                        (includes && !lastPulledIncludedProfileSettings)
                }
            }
            if (resync != null) {
                val state = authManager.authState.value as? AuthState.FullAccount ?: return@launch
                scheduleStartupPull(
                    userId = state.userId,
                    profileId = resync.first,
                    force = true,
                    includeProfileSettings = resync.second
                )
            }
        }.also { job ->
            // Runs once per job, also when cancelled before it started: balances the increment above.
            job.invokeOnCompletion { runningPulls.update { it - 1 } }
        }
        return true
    }

    /**
     * One startup pull: broad data, then watched items + watch progress as a snapshot,
     * or as deltas (warm) when this key pulled fully within [FULL_STARTUP_PULL_TTL_MS].
     * Each isSyncingFromRemote flag is reset by the finally of the step that set it;
     * resetting them here as well could clear a concurrent requestAddonSyncNow's flag.
     */
    private suspend fun pullRemoteData(
        userId: String,
        profileId: Int,
        force: Boolean,
        includeProfileSettings: Boolean
    ): Result<Unit> {
        try {
            val syncState = startupSyncPreferences.getState(profileId)
            val pulledThisKey = synchronized(this) {
                lastPulledKey == pullKey(userId, profileId) && lastPulledAtMs > 0L
            }
            val warm = !force &&
                pulledThisKey &&
                syncState.lastFullPullUserId == userId &&
                syncState.lastFullPullAtMs > 0L &&
                System.currentTimeMillis() - syncState.lastFullPullAtMs < FULL_STARTUP_PULL_TTL_MS &&
                (!includeProfileSettings || syncState.lastFullPullIncludedProfileSettings)

            Log.d(TAG, "Pulling remote data for profile $profileId warm=$warm")
            val broad = pullBroadRemoteData(profileId, includeProfileSettings)

            Log.d(TAG, "Watch progress sync: profile=$profileId warm=$warm")
            val watchedItemsOk =
                if (warm) pullWatchedItemsDelta(profileId) else pullWatchedItemsSnapshot(profileId)
            val watchProgressOk = syncWatchProgressRemote(
                profileId = profileId,
                failureMessage = "Failed to sync watch progress (warm=$warm), continuing",
                useSnapshot = !warm
            ).isSuccess
            val outcomes = mapOf(
                CorePullStep.PROFILES to true, // reached only when the profiles pull succeeded (it throws)
                CorePullStep.ADDONS to broad.addonsOk,
                CorePullStep.LIBRARY to broad.libraryOk,
                CorePullStep.WATCHED_ITEMS to watchedItemsOk,
                CorePullStep.WATCH_PROGRESS to watchProgressOk
            )
            // Warm/cold bookkeeping: marked even when steps failed (they keep local data).
            startupSyncPreferences.markFullPull(
                profileId = profileId,
                userId = userId,
                includeProfileSettings = includeProfileSettings
            )
            if (pullSucceeded(outcomes)) {
                markSyncOk(profileId)
            } else {
                Log.w(TAG, "Startup sync finished with failed steps: $outcomes")
            }
            return Result.success(Unit)
        } catch (e: CancellationException) {
            // Review 2026-08-29-110531: without this clause the caller converts a
            // cancellation into Result.failure on a cancelled scope
            // (startupPullJob?.cancel() on sign-out is the realistic trigger).
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Startup sync failed", e.forLog())
            return Result.failure(e)
        }
    }

    private data class BroadPullOutcome(val addonsOk: Boolean, val libraryOk: Boolean)

    /**
     * The sync-line stamp is display state: a failed write is logged, never fails the pull
     * (a startup retry) or escapes the activity job (no handler on [scope]).
     */
    private suspend fun markSyncOk(profileId: Int) {
        try {
            startupSyncPreferences.markSyncOk(profileId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to store the last sync time for profile $profileId", e.forLog())
        }
    }

    /**
     * Re-sends every per-profile push [pushHealth] records as failed for [profileId] with the services' own push code,
     * which records the new outcome. Returns the domains still failed: their download is skipped so a change the
     * server never got is not overwritten (Spec 162 S6, Arshad 7799fdea; e.g. an edit made while the saved login was
     * still retrying, or offline). Not re-sent (f339093a): the account-wide profiles list (server wins on the pull, so
     * a profile deleted offline comes back instead of leaving its remote data to a reused id), and watch state and the
     * library (their own queues).
     */
    private suspend fun resendFailedPushes(profileId: Int): Set<SyncDomain> {
        val failed = pushHealth.state.value.failed
            .filter { it.profileId == profileId }
            .map { it.domain }
            .toSet()
        val stillFailed = mutableSetOf<SyncDomain>()
        for (domain in failed) {
            val result = when (domain) {
                SyncDomain.PROFILE_SETTINGS -> profileSettingsSyncService.pushCurrentProfileToRemote(profileId)
                SyncDomain.ADDONS -> addonSyncService.pushToRemote(profileId)
                SyncDomain.COLLECTIONS -> collectionSyncService.pushToRemote(profileId)
                SyncDomain.HOME_CATALOG -> {
                    // Its push only sends for the active profile (else a no-op success that would clear the mark):
                    // a pass for another profile keeps the local layout and the mark for that profile's own pass.
                    if (profileManager.activeProfileId.value != profileId) {
                        stillFailed += domain
                        continue
                    }
                    homeCatalogSettingsSyncService.pushToRemote(reason = "startup resend", profileId = profileId)
                }
                SyncDomain.PROFILES, SyncDomain.WATCHED_ITEMS, SyncDomain.WATCH_PROGRESS -> continue
            }
            Log.d(TAG, "Re-sent failed $domain push for profile $profileId ok=${result.isSuccess}")
            if (result.isFailure) stillFailed += domain
        }
        return stillFailed
    }

    /**
     * Pulls everything but watch state, after re-sending failed pushes ([resendFailedPushes]); a profiles pull failure
     * throws, addons / library report their outcome, a domain still unsent keeps its local copy.
     */
    private suspend fun pullBroadRemoteData(
        profileId: Int,
        includeProfileSettings: Boolean
    ): BroadPullOutcome {
        val unsent = resendFailedPushes(profileId)
        profileSyncService.pullFromRemote().getOrElse { throw it }
        // The pull decided the profiles list (never re-sent, f339093a): a failed profiles push no longer waits.
        pushHealth.record(SyncDomain.PROFILES, profileId = null, Result.success(Unit))
        Log.d(TAG, "Pulled profiles from remote")

        if (includeProfileSettings && SyncDomain.PROFILE_SETTINGS in unsent) {
            Log.w(TAG, "Profile settings push still failing for profile $profileId; keeping local settings")
        } else if (includeProfileSettings) {
            profileSettingsSyncService.pullCurrentProfileFromRemote(profileId)
                .onSuccess { applied ->
                    Log.d(TAG, "Profile settings blob pull completed for profile $profileId (applied=$applied)")
                }
                .onFailure { e ->
                    Log.e(TAG, "Failed to pull profile settings blob, keeping local settings", e.forLog())
                }
        }

        return coroutineScope {
            val libraryJob = async { pullNuvioLibrary(profileId) }

            val addonJob = async {
                if (SyncDomain.ADDONS in unsent) {
                    Log.w(TAG, "Addon push still failing for profile $profileId; keeping local addons")
                    return@async false
                }
                addonRepository.isSyncingFromRemote = true
                try {
                    val remoteAddonUrls = addonSyncService.fetchAndApplyRemoteAddonUrls(profileId).getOrElse { throw it }
                    addonRepository.reconcileWithRemoteAddonUrls(
                        remoteUrls = remoteAddonUrls,
                        removeMissingLocal = true,
                        profileId = profileId
                    )
                    Log.d(TAG, "Pulled ${remoteAddonUrls.size} addons from remote for profile $profileId")
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to pull addons from remote, keeping local cache", e.forLog())
                    false
                } finally {
                    addonRepository.isSyncingFromRemote = false
                }
            }

            val collectionJob = async {
                if (SyncDomain.COLLECTIONS in unsent) {
                    Log.w(TAG, "Collections push still failing for profile $profileId; keeping local")
                    return@async
                }
                try {
                    collectionSyncService.pullFromRemote(profileId)
                        .onSuccess { applied ->
                            Log.d(TAG, "Collections pull completed for profile $profileId (applied=$applied)")
                        }
                        .onFailure { e ->
                            Log.e(TAG, "Failed to pull collections from remote, keeping local", e.forLog())
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to pull collections from remote", e.forLog())
                }
            }

            val homeCatalogJob = async {
                if (SyncDomain.HOME_CATALOG in unsent) {
                    Log.w(TAG, "Home catalog push still failing for profile $profileId; keeping local")
                    return@async
                }
                try {
                    homeCatalogSettingsSyncService.pullFromRemote(profileId)
                        .onSuccess { applied ->
                            Log.d(TAG, "Home catalog settings pull completed for profile $profileId (applied=$applied)")
                        }
                        .onFailure { e ->
                            Log.e(TAG, "Failed to pull home catalog settings from remote, keeping local", e.forLog())
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to pull home catalog settings from remote", e.forLog())
                }
            }

            val addonsOk = addonJob.await()
            collectionJob.await()
            homeCatalogJob.await()
            BroadPullOutcome(addonsOk = addonsOk, libraryOk = libraryJob.await())
        }
    }

    private suspend fun pullNuvioLibrary(profileId: Int): Boolean {
        libraryRepository.isSyncingFromRemote = true
        return try {
            val result = librarySyncService.syncFromRemote(profileId).getOrElse { throw it }
            libraryRepository.hasCompletedInitialPull = true
            Log.d(
                TAG,
                "Library pull completed profile=$profileId snapshot=${result.usedSnapshot} " +
                    "upserts=${result.appliedUpserts} deletes=${result.appliedDeletes}"
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            libraryRepository.hasCompletedInitialPull = true
            Log.e(TAG, "Library pull failed profile=$profileId, continuing", e.forLog())
            false
        } finally {
            libraryRepository.isSyncingFromRemote = false
        }
    }

    private suspend fun pullWatchedItemsDelta(profileId: Int): Boolean {
        return try {
            Log.d(TAG, "Starting watched items delta sync for profile $profileId")
            val watchedItemsResult = watchedItemsSyncService.syncDeltaFromRemote(profileId).getOrElse { throw it }
            Log.d(
                TAG,
                "Watched items sync applied ${watchedItemsResult.upsertedItems} upserts and ${watchedItemsResult.deletedItems} deletes (snapshot=${watchedItemsResult.usedSnapshot})"
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items, continuing with other syncs", e.forLog())
            false
        }
    }

    private suspend fun pullWatchedItemsSnapshot(profileId: Int): Boolean {
        return try {
            Log.d(TAG, "Starting watched items snapshot sync for profile $profileId")
            val watchedItemsResult = watchedItemsSyncService.syncSnapshotFromRemote(profileId).getOrElse { throw it }
            Log.d(
                TAG,
                "Watched items snapshot applied ${watchedItemsResult.upsertedItems} upserts and ${watchedItemsResult.deletedItems} deletes (snapshot=${watchedItemsResult.usedSnapshot})"
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull watched items snapshot, continuing with other syncs", e.forLog())
            false
        }
    }

    /** Evicts CW cache cards of [profileId] whose content has no progress entry left (L9-09). */
    private suspend fun evictDeletedFromContinueWatchingCache(profileId: Int) {
        val currentContentIds = watchProgressPreferences.getAllRawEntries(profileId)
            .values.mapTo(mutableSetOf()) { it.contentId }
        val cachedInProgress = cwEnrichmentCache.getInProgressSnapshot(profileId)
        val cachedNextUp = cwEnrichmentCache.getNextUpSnapshot(profileId)
        val filteredInProgress = cachedInProgress.filter { it.contentId in currentContentIds }
        val filteredNextUp = cachedNextUp.filter { it.contentId in currentContentIds }
        if (filteredInProgress.size != cachedInProgress.size) {
            cwEnrichmentCache.saveInProgressSnapshot(filteredInProgress, force = true, profileId = profileId)
        }
        if (filteredNextUp.size != cachedNextUp.size) {
            cwEnrichmentCache.saveNextUpSnapshot(filteredNextUp, force = true, profileId = profileId)
        }
    }

    private suspend fun syncWatchProgressRemote(
        profileId: Int,
        failureMessage: String,
        useSnapshot: Boolean
    ): Result<Unit> {
        try {
            val syncResult = if (useSnapshot) {
                watchProgressSyncService.syncSnapshotFromRemote(profileId).getOrElse { throw it }
            } else {
                watchProgressSyncService.syncDeltaFromRemote(profileId).getOrElse { throw it }
            }
            Log.d(
                TAG,
                "Watch progress sync applied ${syncResult.upsertedEntries} upserts and ${syncResult.deletedEntries} deletes (snapshot=${syncResult.usedSnapshot})"
            )
            // Evict deleted entries from CW enrichment cache so stale items
            // don't persist on screen via loadContinueWatching() cache restore.
            if (syncResult.deletedEntries > 0) {
                evictDeletedFromContinueWatchingCache(profileId)
            }
            return Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, failureMessage, e.forLog())
            return Result.failure(e)
        }
    }
}
