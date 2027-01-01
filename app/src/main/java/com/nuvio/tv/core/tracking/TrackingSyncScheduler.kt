package com.nuvio.tv.core.tracking

import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.mdblist.MdbListHomeRows
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "TrackingSync"

/** A tracker refresh at most this often on app resume; a profile switch always refreshes (Spec 104 S2d, mockup A2). */
internal const val TRACKING_AUTOMATIC_REFRESH_INTERVAL_MS = 5L * 60_000L

/**
 * When connected trackers refresh by themselves (Spec 104 S2d): when the app comes to the front (cold start included)
 * at most every [TRACKING_AUTOMATIC_REFRESH_INTERVAL_MS], and on a profile switch. Never on a timer: both services
 * penalise polling. Runs apart from `StartupSyncService`, which is gated on a Nuvio account; trackers sync without one.
 * A run in which a tracker could not be reached does not count for the five minutes, so the next return to the app tries
 * again (Spec 201 L16-10). In a build with no tracker it does nothing.
 *
 * Spec 166 D21: only trackers in use ([inUse]: the profile's chosen Continue Watching and Library sources, plus MDBList
 * while its Watchlist row is on Home, D24) sync. Every other connected tracker only sends the marks it held while its day was
 * spent or Simkl's write lock was on ([TrackingRefreshIntent.HELD_MARKS]); its library is not refreshed.
 */
@Singleton
class TrackingSyncScheduler internal constructor(
    private val progressRefresh: TrackingProgressRefreshCoordinator,
    private val libraryProviders: TrackingLibraryProviderRegistry,
    private val registry: TrackingProviderRegistry,
    private val profileManager: ProfileManager,
    private val inUse: suspend (profileId: Int) -> Set<TrackingProviderId>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long
) {
    @Inject
    constructor(
        progressRefresh: TrackingProgressRefreshCoordinator,
        libraryProviders: TrackingLibraryProviderRegistry,
        registry: TrackingProviderRegistry,
        profileManager: ProfileManager,
        settings: ContinueWatchingSettingsDataStore,
        mdbListHomeRows: MdbListHomeRows
    ) : this(
        progressRefresh, libraryProviders, registry, profileManager,
        inUse = { profileId -> trackersInUse(profileId, settings, mdbListHomeRows) },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        nowMs = SystemClock::elapsedRealtime
    )

    private val gate = TrackingRefreshGate()

    // Read and written only inside the gate's block or its shouldRun, both under the gate's lock.
    private val lastRunAtMs = mutableMapOf<Int, Long>()

    init {
        if (registry.hasProviders) {
            scope.launch {
                // The stored id, not activeProfileId (1 until it loads): the load itself is not a switch.
                profileManager.storedActiveProfileId.filterNotNull().distinctUntilChanged().drop(1)
                    .collect { refresh(force = true) }
            }
        }
    }

    /** MainActivity.onResume. */
    fun onAppForeground() {
        if (!registry.hasProviders) return
        scope.launch { refresh(force = false) }
    }

    internal suspend fun refresh(force: Boolean) {
        val profileId = profileManager.storedActiveProfileId.filterNotNull().first()
        gate.runIfNeeded(
            profileGeneration = profileId.toLong(),
            shouldRun = {
                force || lastRunAtMs[profileId]?.let { nowMs() - it >= TRACKING_AUTOMATIC_REFRESH_INTERVAL_MS } ?: true
            }
        ) {
            lastRunAtMs[profileId] = nowMs()
            val used = try {
                inUse(profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Unreadable source choices: every tracker syncs, as before D21 (a few spare calls, never a missed sync).
                Log.w(TAG, "trackers in use not read: ${error.javaClass.simpleName}")
                TrackingProviderId.entries.toSet()
            }
            val idle = TrackingProviderId.entries.toSet() - used
            var unreachable = false
            progressRefresh.refreshConnected(TrackingRefreshIntent.AUTOMATIC, oneAtATime = true, heldMarksOnly = idle)
                .forEach { failure ->
                    if (failure.cause is IOException) unreachable = true
                    Log.w(TAG, "${failure.providerId.storageId} progress refresh failed: ${failure.cause.javaClass.simpleName}")
                }
            val connected = registry.connectedProviderIds()
            libraryProviders.providers().filter { it.providerId in connected && it.providerId in used }.forEach { provider ->
                trackerCallFailure { provider.refresh(TrackingRefreshIntent.AUTOMATIC) }?.let { error ->
                    if (error is IOException) unreachable = true
                    Log.w(TAG, "${provider.providerId.storageId} library refresh failed: ${error.javaClass.simpleName}")
                }
            }
            if (unreachable) lastRunAtMs -= profileId
        }
    }
}

/**
 * Spec 166 D21/D24: [profileId]'s chosen Continue Watching and Library sources, and MDBList while its Watchlist row is on
 * Home. The chosen sources, not the effective ones: those read Nuvio while a tracker's sign-in state still loads (cold
 * start, a profile switch), which would leave the source tracker unsynced until the next run. A chosen tracker that is
 * signed out is skipped by the refreshes' own connection checks.
 */
internal suspend fun trackersInUse(
    profileId: Int,
    settings: ContinueWatchingSettingsDataStore,
    mdbListHomeRows: MdbListHomeRows
): Set<TrackingProviderId> =
    buildSet {
        settings.getProgressSource(profileId).providerId?.let(::add)
        settings.getLibrarySource(profileId).providerId?.let(::add)
        if (TrackingProviderId.MDBLIST !in this && mdbListHomeRows.watchlistOnHome()) add(TrackingProviderId.MDBLIST)
    }
