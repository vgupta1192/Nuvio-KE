package com.nuvio.tv.data.repository

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.recommendations.TvRecommendationManager
import com.nuvio.tv.core.recommendations.WatchNextRemoval
import com.nuvio.tv.core.sync.WatchProgressSyncService
import com.nuvio.tv.core.sync.WatchedItemsSyncService
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingProgressProvider
import com.nuvio.tv.core.tracking.TrackingProgressRouter
import com.nuvio.tv.core.tracking.buildTrackingMediaReference
import com.nuvio.tv.core.tracking.isEpisodeVideoId
import com.nuvio.tv.core.tracking.mergeEpisodeProgressProjection
import com.nuvio.tv.core.tracking.mergeNextUpSeedProjection
import com.nuvio.tv.core.tracking.mergeProgressProjection
import com.nuvio.tv.core.tracking.mergeWatchedItemProjection
import com.nuvio.tv.core.tracking.projectProgressEntry
import com.nuvio.tv.core.tracking.watchedEpisodesByShow
import android.util.Log
import com.nuvio.tv.data.local.ContinueWatchingSettingsDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.local.key
import com.nuvio.tv.core.util.parseRuntimeMinutes
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.model.progressKey
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val PROGRESS_ARTWORK_HYDRATION_BATCH = 10

/**
 * Pure planner for progress artwork backfill: artwork-less entries not already
 * claimed, first [PROGRESS_ARTWORK_HYDRATION_BATCH] of them, in emission order.
 * The caller claims the whole batch BEFORE launching hydration (mirrors
 * planLogoHydrationBatch), so the hydration's own writes re-emitting allProgress
 * cannot relaunch hydration for entries still waiting in the batch. Claims are per profile
 * ([progressHydrationClaim]): another profile's claim must not block this one's entry (T31, P44).
 */
internal fun planProgressArtworkHydrationBatch(
    items: List<WatchProgress>,
    claims: Set<String>,
    profileId: Int
): List<WatchProgress> = items
    .filter {
        it.poster == null && it.backdrop == null &&
            progressHydrationClaim(profileId, it.contentId) !in claims
    }
    .take(PROGRESS_ARTWORK_HYDRATION_BATCH)

internal fun progressHydrationClaim(profileId: Int, contentId: String): String = "$profileId:$contentId"

@Singleton
class WatchProgressRepositoryImpl @Inject constructor(
    private val watchProgressPreferences: WatchProgressPreferences,
    private val continueWatchingSettings: ContinueWatchingSettingsDataStore,
    private val layoutPreferenceDataStore: com.nuvio.tv.data.local.LayoutPreferenceDataStore,
    private val watchProgressSyncService: WatchProgressSyncService,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val watchedItemsSyncService: WatchedItemsSyncService,
    private val authManager: AuthManager,
    private val metaRepository: MetaRepository,
    private val tmdbService: TmdbService,
    private val profileManager: com.nuvio.tv.core.profile.ProfileManager,
    private val tvRecommendationManager: TvRecommendationManager,
    // Spec 104 S2b: reads follow the Continue Watching source; trackers get extra writes. Local writes never change.
    private val trackingRouter: TrackingProgressRouter,
) : WatchProgressRepository {
    companion object {
        private const val TAG = "WatchProgressRepo"
    }

    private data class EpisodeMetadata(
        val runtimeMs: Long = 0L
    )

    private data class ContentMetadata(
        val name: String?,
        val poster: String?,
        val backdrop: String?,
        val logo: String?,
        val episodes: Map<Pair<Int, Int>, EpisodeMetadata>,
        val runtimeMs: Long = 0L
    )

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Read in allProgress.onEach on collector threads and written there too: concurrent set.
    private val hydrationClaims: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The watched film ids as stored (or a tracker's), numbered in the order they were read. */
    private class StoredWatchedMovies(val ids: Set<String>, val number: Long)

    /**
     * A film's watched toggle shown before the stores say so; [ids] are its known id variants (tmdb:, tt).
     * [settledBy] = the number of the first stored state that agreed with it: it overrules older ones only.
     */
    private data class WatchedMovieToggle(
        val profileId: Int,
        val ids: Set<String>,
        val watched: Boolean,
        val settledBy: Long? = null
    ) {
        fun appliesTo(stored: StoredWatchedMovies) = settledBy == null || stored.number < settledBy

        fun agreesWith(stored: StoredWatchedMovies) =
            if (watched) stored.ids.containsAll(ids) else ids.none { it in stored.ids }
    }

    // Per profile that made them (Spec 48 P2, NM 198acd375). A settled one stays listed, at most one per film: every
    // screen reads the stores at its own pace, and removing it would show the old state on those still behind.
    private val watchedMovieToggles = MutableStateFlow<List<WatchedMovieToggle>>(emptyList())
    private val storedWatchedMoviesCount = AtomicLong()

    /**
     * Drops the launcher Watch Next rows of items whose progress was removed or finished, so
     * a row cannot relaunch them: an episode's row when season/episode are given, else the
     * whole title; one launcher scan per call. Callers run it LAST, so a cancellation here can
     * only skip the prune, never their remote delete or upload; a launcher failure is
     * logged and never fails the repository operation.
     */
    private suspend fun pruneWatchNext(removals: List<WatchNextRemoval>) {
        try {
            tvRecommendationManager.onProgressRemoved(removals.distinct())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watch Next prune failed for ${removals.size} item(s)", e)
        }
    }

    /**
     * Sends these just-saved rows; the caller does not wait. A row removed meanwhile is not sent, and one that
     * cannot be sent now stays on its store's unsent list for the next pull.
     */
    private fun sendUnsent(progress: List<WatchProgress>, watched: List<WatchedItem>, profileId: Int) {
        if (!authManager.isAuthenticated) return
        syncScope.launch {
            watchProgressSyncService.pushUnsentToRemote(progress.mapTo(HashSet()) { it.progressKey }, profileId)
            if (watched.isNotEmpty()) {
                watchedItemsSyncService.pushUnsentToRemote(watched.mapTo(HashSet()) { it.key() }, profileId)
            }
        }
    }

    /**
     * Runs a removal on both stores and sends the deletes they queued. Leaving the screen cannot stop it half way, and
     * the caller does not wait for the server: a delete that cannot be sent now stays queued for the next pull.
     * Progress first: the server adds a watched item for a completed progress row that a push still in flight brings.
     */
    private suspend fun removeAndSend(
        profileId: Int,
        removeProgress: suspend (recordDeletes: Boolean) -> Set<String>,
        unmark: suspend (recordDeletes: Boolean) -> Set<String> = { emptySet() }
    ) = withContext(NonCancellable) {
        val signedIn = authManager.isAuthenticated
        val progressKeys = removeProgress(signedIn)
        val watchedKeys = unmark(signedIn)
        if (progressKeys.isEmpty() && watchedKeys.isEmpty()) return@withContext
        syncScope.launch {
            if (progressKeys.isNotEmpty()) watchProgressSyncService.sendDeletesToRemote(progressKeys, profileId)
            if (watchedKeys.isNotEmpty()) watchedItemsSyncService.sendDeletesToRemote(watchedKeys, profileId)
        }
    }

    private suspend fun fetchContentMetadata(
        contentId: String,
        contentType: String
    ): ContentMetadata? {
        val typeCandidates = buildList {
            val normalized = contentType.lowercase()
            if (normalized.isNotBlank()) add(normalized)
            if (normalized in listOf("series", "tv")) {
                add("series")
                add("tv")
            } else {
                add("movie")
            }
        }.distinct()

        val idCandidates = buildList {
            add(contentId)
            if (contentId.startsWith("tmdb:")) add(contentId.substringAfter(':'))
            if (contentId.startsWith("trakt:")) add(contentId.substringAfter(':'))
        }.distinct()

        for (type in typeCandidates) {
            for (candidateId in idCandidates) {
                val result = withTimeoutOrNull(3500) {
                    metaRepository.getMetaFromPrimaryAddon(type = type, id = candidateId)
                        .first { it !is NetworkResult.Loading }
                } ?: continue

                val meta = (result as? NetworkResult.Success)?.data ?: continue
                val episodes = meta.videos
                    .mapNotNull { video ->
                        val season = video.season ?: return@mapNotNull null
                        val episode = video.episode ?: return@mapNotNull null
                        (season to episode) to EpisodeMetadata(
                            runtimeMs = (video.runtime ?: 0).toLong() * 60_000L
                        )
                    }
                    .toMap()

                return ContentMetadata(
                    name = meta.name,
                    poster = meta.poster,
                    backdrop = meta.backdropUrl,
                    logo = meta.logo,
                    episodes = episodes,
                    runtimeMs = (parseRuntimeMinutes(meta.runtime) ?: 0).toLong() * 60_000L
                )
            }
        }
        return null
    }

    override val allProgress: Flow<List<WatchProgress>>
        get() = trackingRouter.project(localAllProgress(), { allProgress }) { tracker, local ->
            mergeProgressProjection(tracker, local) { retainsLocalEntry(it) }
        }

    private fun localAllProgress(): Flow<List<WatchProgress>> =
        watchProgressPreferences.allProgress
            .onEach { items ->
                // Captured at the claim: the merge must not land in whichever profile is active
                // when the fetch ends (T31, P44). A list still in flight across a profile switch
                // can be claimed for the new profile; accepted: the merge only fills empty
                // content fields of an existing same-key entry, and the old one stays unclaimed.
                val profileId = profileManager.activeProfileId.value
                // add() is the atomic claim: concurrent collectors cannot both take an id.
                val batch = planProgressArtworkHydrationBatch(items, hydrationClaims, profileId)
                    .filter { hydrationClaims.add(progressHydrationClaim(profileId, it.contentId)) }
                if (batch.isNotEmpty()) {
                    syncScope.launch { hydrateProgressArtwork(batch, profileId) }
                }
            }

    override val watchedItems: Flow<List<WatchedItem>>
        get() = trackingRouter.project(watchedItemsPreferences.allItems, { watchedItems }) { tracker, local ->
            mergeWatchedItemProjection(tracker, local) { retainsLocalItem(it) }
        }.distinctUntilChanged()

    override fun getProgress(contentId: String): Flow<WatchProgress?> {
        val local = watchProgressPreferences.getProgress(contentId)
        return trackingRouter.project(local, { allProgress.map { entries -> entries.firstOrNull { it.contentId == contentId } } }) { tracker, own ->
            projectProgressEntry(tracker, own, own != null && retainsLocalEntry(own))
        }
    }

    override fun getEpisodeProgress(contentId: String, season: Int, episode: Int): Flow<WatchProgress?> {
        val local = watchProgressPreferences.getEpisodeProgress(contentId, season, episode)
        return trackingRouter.project(local, { episodeProgress(contentId).map { it[season to episode] } }) { tracker, own ->
            projectProgressEntry(tracker, own, own != null && retainsLocalEntry(own))
        }
    }

    override fun getAllEpisodeProgress(contentId: String): Flow<Map<Pair<Int, Int>, WatchProgress>> {
        val local = watchProgressPreferences.getAllEpisodeProgress(contentId)
        return trackingRouter.project(local, { episodeProgress(contentId) }) { tracker, own ->
            mergeEpisodeProgressProjection(tracker, own) { retainsLocalEntry(it) }
        }
    }

    override fun observeNextUpSeeds(): Flow<List<WatchProgress>> {
        return trackingRouter.project(localNextUpSeeds(), { nextUpSeeds }) { tracker, own ->
            mergeNextUpSeedProjection(tracker, own) { retainsLocalEntry(it) }
        }
    }

    private fun localNextUpSeeds(): Flow<List<WatchProgress>> {
        // Use watched items (fully synced with pagination) to build seeds
        // instead of watch progress (limited to 1000 entries).
        return combine(
            watchedItemsPreferences.allItems,
            layoutPreferenceDataStore.nextUpFromFurthestEpisode
        ) { items, useFurthest ->
            items
                .filter { item ->
                    (item.contentType.equals("series", ignoreCase = true) ||
                        item.contentType.equals("tv", ignoreCase = true)) &&
                        item.season != null &&
                        item.episode != null &&
                        item.season != 0 &&
                        !isMalformedNextUpSeedContentId(item.contentId)
                }
                .groupBy { it.contentId }
                .mapNotNull { (_, episodes) ->
                    val latest = episodes.maxWithOrNull(
                        if (useFurthest) {
                            compareBy<WatchedItem> { it.season ?: 0 }
                                .thenBy { it.episode ?: 0 }
                                .thenBy { it.watchedAt }
                        } else {
                            compareBy<WatchedItem> { it.watchedAt }
                                .thenBy { it.season ?: 0 }
                                .thenBy { it.episode ?: 0 }
                        }
                    ) ?: return@mapNotNull null
                    WatchProgress(
                        contentId = latest.contentId,
                        contentType = latest.contentType,
                        name = latest.title,
                        poster = null,
                        backdrop = null,
                        logo = null,
                        videoId = latest.contentId,
                        season = latest.season,
                        episode = latest.episode,
                        episodeTitle = null,
                        position = 1L,
                        duration = 1L,
                        lastWatched = latest.watchedAt,
                        progressPercent = 100f
                    )
                }
        }.flowOn(Dispatchers.Default)
            .distinctUntilChanged()
    }

    private fun isMalformedNextUpSeedContentId(contentId: String?): Boolean {
        val trimmed = contentId?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val lowered = trimmed.lowercase()
        return lowered == "tmdb" ||
            lowered == "imdb" ||
            lowered == "trakt" ||
            lowered == "tmdb:" ||
            lowered == "imdb:" ||
            lowered == "trakt:"
    }

    @OptIn(FlowPreview::class)
    override fun observeWatchedMovieIds(): Flow<Set<String>> {
        val baseFlow = combine(
            watchProgressPreferences.allProgress,
            watchedItemsPreferences.allItems
        ) { progressList, watchedItems ->
            val completedIds = mutableSetOf<String>()
            val replayingIds = mutableSetOf<String>()
            val filmIds = mutableSetOf<String>()
            for (progress in progressList) {
                if (progress.isCompleted()) {
                    completedIds.add(progress.contentId)
                    if (progress.contentType.equals("movie", ignoreCase = true)) filmIds.add(progress.contentId)
                } else if (progress.position > 0L ||
                    progress.progressPercent?.let { it > 0f } == true
                ) {
                    replayingIds.add(progress.contentId)
                }
            }
            val watchedTitles = watchedItems.filter { it.season == null && it.episode == null }
            watchedTitles.filter { it.contentType.equals("movie", ignoreCase = true) }.mapTo(filmIds) { it.contentId }
            val watchedIds = (completedIds + watchedTitles.map { it.contentId }) - replayingIds
            // The local set also holds series ids, and a film and a series can share a TMDB number.
            watchedIds + tmdbAliases(filmIds - replayingIds)
        }.debounce(500)
        val routedBase = trackingRouter.project(baseFlow, { watchedMovieIds }) { tracker, local ->
            tracker + tmdbAliases(tracker) + local.filter(this::retainsLocal)
        }
            .map { StoredWatchedMovies(it, storedWatchedMoviesCount.incrementAndGet()) }
            .onEach(::settleWatchedMovieToggles)
        return combine(routedBase, profileManager.activeProfileId, watchedMovieToggles) { stored, profileId, toggles ->
            toggles.filter { it.profileId == profileId && it.appliesTo(stored) }
                .fold(stored.ids) { ids, toggle -> if (toggle.watched) ids + toggle.ids else ids - toggle.ids }
        }.distinctUntilChanged()
    }

    /**
     * The "tmdb:" forms of those [filmIds] whose TMDB number is known without a network call (Spec 201 L8-11): cast,
     * studio and collection rows name films that way, the stores by their IMDb id.
     */
    private fun tmdbAliases(filmIds: Set<String>): List<String> = filmIds.mapNotNull { id ->
        if (id.startsWith("tt")) tmdbService.cachedTmdbId(id)?.let { "tmdb:$it" } else null
    }

    /**
     * Ends the toggles [stored] agrees with, or they would overrule every later change until the app restarts (Spec 201
     * L16-11). A state read before a toggle shows what the toggle changed, so it does not agree. One exception, accepted:
     * a tracker's side has no debounce, so a second toggle within half a second of the first, on a film the tracker
     * cannot hold, may settle early and show the old tick until the stores catch up.
     */
    private fun settleWatchedMovieToggles(stored: StoredWatchedMovies) {
        val profileId = profileManager.activeProfileId.value
        watchedMovieToggles.update { toggles ->
            toggles.map {
                if (it.settledBy == null && it.profileId == profileId && it.agreesWith(stored)) it.copy(settledBy = stored.number) else it
            }
        }
    }

    /** [contentId] is about to be marked or unmarked as a title ([watched]): a toggle saying the opposite is out of date. */
    private fun dropOppositeToggle(profileId: Int, contentId: String, watched: Boolean) {
        watchedMovieToggles.update { toggles ->
            toggles.filterNot { it.profileId == profileId && it.watched != watched && contentId in it.ids }
        }
    }

    override fun applyOptimisticWatchedMovie(ids: Set<String>, add: Boolean) {
        val toggle = WatchedMovieToggle(profileManager.activeProfileId.value, ids, watched = add)
        watchedMovieToggles.update { toggles ->
            toggles.filterNot { it.profileId == toggle.profileId && it.ids.any(ids::contains) } + toggle
        }
    }

    override fun revertOptimisticWatchedMovie(ids: Set<String>, add: Boolean) {
        // The active profile may have changed since the toggle, so revert it wherever it is.
        watchedMovieToggles.update { toggles -> toggles.filterNot { it.watched == add && it.ids.any(ids::contains) } }
    }

    override suspend fun getWatchedShowEpisodes(): Map<String, Set<Pair<Int, Int>>> {
        val profileId = profileManager.activeProfileId.value
        val local = watchedItemsPreferences.getAllItems(profileId)
        val provider = trackingRouter.activeProvider()
        val items = provider?.let { mergeWatchedItemProjection(it.watchedItems.first(), local) { item -> it.retainsLocalItem(item) } } ?: local
        return items.watchedEpisodesByShow()
    }

    /** The tracker's per-entry keep check (Spec 105 S6 N4b) for a local progress entry. */
    private fun TrackingProgressProvider.retainsLocalEntry(entry: WatchProgress): Boolean =
        retainsLocalEpisode(entry.contentId, entry.season, entry.episode, entry.lastWatched)

    private fun TrackingProgressProvider.retainsLocalItem(item: WatchedItem): Boolean =
        retainsLocalEpisode(item.contentId, item.season, item.episode, item.watchedAt)

    override fun isWatched(contentId: String, season: Int?, episode: Int?): Flow<Boolean> {
        val progressFlow = if (season != null && episode != null) {
            watchProgressPreferences.getEpisodeProgress(contentId, season, episode)
        } else {
            watchProgressPreferences.getProgress(contentId)
        }
        val itemFlow = watchedItemsPreferences.allItems.map { items ->
            items.firstOrNull { it.contentId == contentId && it.season == season && it.episode == episode }
        }
        // The times of each local watch (a completed play, a mark); empty = not watched here (for the per-entry keep check).
        val local = combine(progressFlow, itemFlow) { progressEntry, item ->
            val hasStartedReplay = progressEntry?.let { entry ->
                !entry.isCompleted() &&
                    (entry.position > 0L || entry.progressPercent?.let { it > 0f } == true)
            } == true
            if (hasStartedReplay) emptyList() else listOfNotNull(progressEntry?.takeIf { it.isCompleted() }?.lastWatched, item?.watchedAt)
        }
        return trackingRouter.route(local.map { it.isNotEmpty() }) { provider ->
            combine(provider.isWatched(contentId, season, episode), local, provider.localRetentionChanges) { tracker, watchedAt, _ ->
                tracker || watchedAt.any { provider.retainsLocalEpisode(contentId, season, episode, it) }
            }
        }
    }

    override suspend fun saveProgress(progress: WatchProgress, syncRemote: Boolean) {
        // Clear any CW dismiss keys for this series so it reappears in Continue Watching.
        if (progress.contentType.equals("series", ignoreCase = true) ||
            progress.contentType.equals("tv", ignoreCase = true)) {
            continueWatchingSettings.removeDismissedNextUpKeysForContent(progress.contentId)
        }
        val profileId = profileManager.activeProfileId.value
        // Read next to the profile capture, before the local write (see markOnTrackers).
        trackingRouter.activeProvider()?.applyOptimisticProgress(progress)
        if (progress.isCompleted() && progress.season == null) dropOppositeToggle(profileId, progress.contentId, watched = true)
        watchProgressPreferences.saveProgress(progress, profileId = profileId)

        val watchedItem = if (progress.isCompleted()) progress.toWatchedItem() else null
        if (watchedItem != null) watchedItemsPreferences.markAsWatched(watchedItem, profileId = profileId)
        if (syncRemote) sendUnsent(listOf(progress), listOfNotNull(watchedItem), profileId)
    }

    override suspend fun mergeContinueWatchingMetadata(enriched: List<WatchProgress>, profileId: Int) {
        watchProgressPreferences.mergeContinueWatchingMetadata(enriched, profileId = profileId)
    }

    override suspend fun removeProgress(contentId: String, season: Int?, episode: Int?) {
        val profileId = profileManager.activeProfileId.value
        // Read next to the profile capture, before the local removal (see markOnTrackers).
        removeTrackerProgress(profileId, contentId, listOf(season to episode))
        removeAndSend(
            profileId,
            removeProgress = { watchProgressPreferences.removeProgress(contentId, season, episode, it, profileId) }
        )
        pruneWatchNext(listOf(WatchNextRemoval(contentId, season, episode)))
    }

    override suspend fun removeFromHistory(
        contentId: String,
        season: Int?,
        episode: Int?,
        contentType: String?,
        videoId: String?
    ) {
        val profileId = profileManager.activeProfileId.value
        val videoIds = if (season != null && episode != null && videoId != null) mapOf((season to episode) to videoId) else emptyMap()
        unmarkOnTrackers(profileId, contentId, listOf(season to episode), contentType, videoIds)
        removeTrackerProgress(profileId, contentId, listOf(season to episode))
        if (season == null) dropOppositeToggle(profileId, contentId, watched = false)
        removeAndSend(
            profileId,
            removeProgress = { watchProgressPreferences.removeProgress(contentId, season, episode, it, profileId) },
            unmark = { watchedItemsPreferences.unmarkAsWatched(contentId, season, episode, it, profileId) }
        )
        pruneWatchNext(listOf(WatchNextRemoval(contentId, season, episode)))
    }

    override suspend fun removeFromHistoryBatch(
        contentId: String,
        episodes: List<Pair<Int, Int>>,
        videoIds: Map<Pair<Int, Int>, String>,
        contentType: String?
    ) {
        if (episodes.isEmpty()) return
        val profileId = profileManager.activeProfileId.value
        unmarkOnTrackers(profileId, contentId, episodes, contentType, videoIds)
        removeTrackerProgress(profileId, contentId, episodes)
        removeAndSend(
            profileId,
            removeProgress = { watchProgressPreferences.removeProgressBatch(contentId, episodes, it, profileId) },
            unmark = { watchedItemsPreferences.unmarkAsWatchedBatch(contentId, episodes, it, profileId) }
        )
        pruneWatchNext(episodes.map { (season, episode) -> WatchNextRemoval(contentId, season, episode) })
    }

    override suspend fun markAsCompleted(progress: WatchProgress, broadcastToTrackers: Boolean) {
        val profileId = profileManager.activeProfileId.value
        val now = System.currentTimeMillis()
        markOnTrackers(profileId, listOf(progress), now, broadcastToTrackers)
        if (progress.contentType.equals("series", ignoreCase = true) ||
            progress.contentType.equals("tv", ignoreCase = true)) {
            continueWatchingSettings.removeDismissedNextUpKeysForContent(progress.contentId)
        }
        if (progress.season == null) dropOppositeToggle(profileId, progress.contentId, watched = true)
        watchProgressPreferences.markAsCompleted(progress, profileId = profileId)
        val watchedItem = progress.toWatchedItem(watchedAt = now)
        watchedItemsPreferences.markAsWatched(watchedItem, profileId = profileId)
        sendUnsent(listOf(progress), listOf(watchedItem), profileId)
        pruneWatchNext(listOf(WatchNextRemoval(progress.contentId, progress.season, progress.episode)))
    }

    override suspend fun markAsCompletedBatch(progressList: List<WatchProgress>) {
        if (progressList.isEmpty()) return
        val profileId = profileManager.activeProfileId.value
        val now = System.currentTimeMillis()
        markOnTrackers(profileId, progressList, now, broadcast = true)
        val firstProgress = progressList.first()
        if (firstProgress.contentType.equals("series", ignoreCase = true) ||
            firstProgress.contentType.equals("tv", ignoreCase = true)) {
            continueWatchingSettings.removeDismissedNextUpKeysForContent(firstProgress.contentId)
        }
        watchProgressPreferences.markAsCompletedBatch(progressList, profileId = profileId)
        val watchedItems = progressList.map { progress -> progress.toWatchedItem(watchedAt = now) }
        watchedItemsPreferences.markAsWatchedBatch(watchedItems, profileId = profileId)
        sendUnsent(progressList, watchedItems, profileId)
        pruneWatchNext(progressList.map { WatchNextRemoval(it.contentId, it.season, it.episode) })
    }

    /*
     * Tracker side of marks and unmarks (Spec 104 S2b). Each runs first in its repository call, right after the profile
     * is captured, so the tracker state it reads is that profile's; a profile switch inside its short reads (an unmark's
     * stored-progress read, then the source) can still pair them, an accepted window. Only marks a tracker
     * can take are shown optimistically or sent: never a whole series (it would mark or wipe every episode there).
     */

    /**
     * The Continue Watching tracker shows the marks at once; [broadcast] also sends them to every connected tracker
     * (off for the player's own completion: its scrobble already reports the play).
     */
    private suspend fun markOnTrackers(profileId: Int, marks: List<WatchProgress>, watchedAt: Long, broadcast: Boolean) {
        val sendable = marks
            .map { mark ->
                mark to buildTrackingMediaReference(
                    contentType = mark.contentType,
                    parentMetaId = mark.contentId,
                    videoId = mark.videoId,
                    title = mark.name,
                    seasonNumber = mark.season,
                    episodeNumber = mark.episode,
                    episodeTitle = mark.episodeTitle
                )
            }
            .filterNot { (_, media) -> media.isWholeSeries }
        if (sendable.isEmpty()) return
        // Enqueue first: it reads the connected trackers without suspending, so they are the captured profile's.
        if (broadcast) {
            trackingRouter.addToHistory(profileId, sendable.map { (_, media) -> TrackingHistoryItem(media, watchedAt) })
        }
        trackingRouter.activeProvider()?.let { provider ->
            sendable.forEach { (mark, _) -> provider.applyOptimisticProgress(mark.copy(progressPercent = 100f, lastWatched = watchedAt)) }
        }
    }

    /**
     * Drops the resume points on the Continue Watching tracker too (a resume point is not watched history, so a whole
     * series is fine here); without it the tracker's entry brings the title back at its next refresh.
     */
    private suspend fun removeTrackerProgress(profileId: Int, contentId: String, episodes: List<Pair<Int?, Int?>>) {
        val provider = trackingRouter.activeProvider() ?: return
        episodes.forEach { (season, episode) ->
            provider.applyOptimisticRemoval(contentId, season, episode)
            trackingRouter.removeProgress(profileId, provider, contentId, season, episode)
        }
    }

    /**
     * An unmark is sendable for an episode, or for a title [contentType] names a film; anything else stays with Nuvio.
     * An episode's reference carries the video id and type its mark was built from, so a tracker files the unmark where
     * the mark went (Spec 106 D17: an anime addon's `mal:42203:7` under an IMDb title) and both carry one pending-mark
     * key (D18). Its stored progress (read before it is removed) is the mark's own record, so it wins while its video id
     * is an episode's own: the caller's screen may show another addon's ids than the mark's surface did. Without one, the
     * caller's [videoIds] and [contentType] fill the gap (Spec 106 S5b), else whatever is stored.
     */
    private suspend fun unmarkOnTrackers(
        profileId: Int,
        contentId: String,
        episodes: List<Pair<Int?, Int?>>,
        contentType: String?,
        videoIds: Map<Pair<Int, Int>, String>
    ) {
        val stored = if (episodes.any { (season, episode) -> season != null && episode != null }) {
            watchProgressPreferences.getAllEpisodeProgress(contentId, profileId).firstOrNull().orEmpty()
        } else {
            emptyMap()
        }
        val references = episodes.mapNotNull { (season, episode) ->
            val key = if (season != null && episode != null) season to episode else null
            val progress = key?.let(stored::get)
            val markRecord = progress?.takeIf { isEpisodeVideoId(it.videoId) }
            val callerVideoId = key?.let(videoIds::get)
            // Type and video id come from one source, so the reference's kind matches the id it was marked with.
            val (type, videoId) = when {
                key == null -> (contentType ?: return@mapNotNull null) to null
                markRecord != null -> markRecord.contentType to markRecord.videoId
                callerVideoId != null -> (contentType ?: progress?.contentType ?: "series") to callerVideoId
                else -> (progress?.contentType ?: contentType ?: "series") to progress?.videoId
            }
            buildTrackingMediaReference(
                contentType = type,
                parentMetaId = contentId,
                videoId = videoId,
                seasonNumber = season,
                episodeNumber = episode
            )
        }.filterNot(TrackingMediaReference::isWholeSeries)
        if (references.isEmpty()) return
        trackingRouter.removeFromHistory(profileId, references)
        trackingRouter.activeProvider()?.let { provider ->
            references.forEach { provider.applyOptimisticRemoval(contentId, it.episode?.season, it.episode?.number) }
        }
    }

    private fun WatchProgress.toWatchedItem(watchedAt: Long = System.currentTimeMillis()): WatchedItem =
        WatchedItem(
            contentId = contentId,
            contentType = contentType,
            title = name,
            season = season,
            episode = episode,
            watchedAt = watchedAt
        )

    /** [items] is a claimed batch from [planProgressArtworkHydrationBatch] for [profileId]. */
    private suspend fun hydrateProgressArtwork(items: List<WatchProgress>, profileId: Int) {
        items.forEach { progress ->
            runCatching {
                val metadata = fetchContentMetadata(
                    contentId = progress.contentId,
                    contentType = progress.contentType
                ) ?: return@runCatching
                val episodeRuntimeMs = if (progress.season != null && progress.episode != null)
                    metadata.episodes[progress.season to progress.episode]?.runtimeMs ?: 0L
                else 0L
                val durationMs = progress.duration.takeIf { it > 0 }
                    ?: episodeRuntimeMs.takeIf { it > 0 }
                    ?: metadata.runtimeMs

                // If addon returned no backdrop or poster, fall back to TMDB
                var backdropToSave = progress.backdrop ?: metadata.backdrop
                var posterToSave = progress.poster ?: metadata.poster
                if (backdropToSave == null && posterToSave == null) {
                    val tmdbImages = tmdbService.fetchImdbImages(progress.contentId, progress.contentType)
                    backdropToSave = tmdbImages?.backdropUrl
                    posterToSave = tmdbImages?.posterUrl
                }

                val hasNewData = posterToSave != null || backdropToSave != null
                    || metadata.logo != null || durationMs > 0
                if (hasNewData) {
                    // Merge into the entry as it is NOW, not the launch-time snapshot:
                    // playback may have saved a newer position during the fetch.
                    watchProgressPreferences.mergeHydratedArtwork(
                        snapshot = progress,
                        poster = posterToSave,
                        backdrop = backdropToSave,
                        logo = metadata.logo,
                        name = metadata.name,
                        durationMs = durationMs,
                        profileId = profileId
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Progress artwork hydration failed for ${progress.contentId}", error)
            }
        }
    }
}
