package com.nuvio.tv.ui.components.posteroptions

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.data.repository.parseTmdbId
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.airedRule
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reusable controller for the long-press / hold-down poster options menu.
 *
 * Inject into a ViewModel via Hilt and call [bind] from the VM's init with
 * `viewModelScope`. The screen renders [PosterOptionsHost] with [state] and
 * wires [show] to each card's `onLongPress`.
 */
class PosterOptionsController @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val watchProgressRepository: WatchProgressRepository,
    private val metaRepository: MetaRepository,
    private val watchedSeriesStateHolder: WatchedSeriesStateHolder,
    private val tmdbService: TmdbService
) {
    private val _state = MutableStateFlow(PosterOptionsState())
    val state: StateFlow<PosterOptionsState> = _state.asStateFlow()

    private val targetFlow = MutableStateFlow<MetaPreview?>(null)

    private var scope: CoroutineScope? = null
    private var bound = false
    private var showJob: kotlinx.coroutines.Job? = null

    /** Ids whose watched toggle is still being saved. The menu closes at once, so a title can be opened again before that. */
    private val watchedInFlight = mutableSetOf<String>()

    private fun isWatchedInFlight(vararg ids: String?): Boolean = ids.any { it != null && it in watchedInFlight }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun bind(scope: CoroutineScope) {
        if (bound) return
        bound = true
        this.scope = scope

        targetFlow
            .flatMapLatest { item ->
                if (item == null) {
                    flowOf(false to false)
                } else {
                    val isSeries = item.apiType.equals("series", ignoreCase = true) ||
                        item.apiType.equals("tv", ignoreCase = true) ||
                        item.apiType.equals("anime", ignoreCase = true)
                    if (isSeries) {
                        combine(
                            libraryRepository.isInLibrary(item.id, item.apiType),
                            watchedSeriesStateHolder.fullyWatchedSeriesIds
                        ) { lib, watchedIds -> lib to (item.id in watchedIds) }
                    } else {
                        combine(
                            libraryRepository.isInLibrary(item.id, item.apiType),
                            watchProgressRepository.isWatched(item.id)
                        ) { lib, watched -> lib to watched }
                    }
                }
            }
            .onEach { (isInLibrary, isWatched) ->
                _state.update { current ->
                    current.copy(
                        isInLibrary = isInLibrary,
                        isWatched = isWatched
                    )
                }
            }
            .launchIn(scope)
    }

    /**
     * Opens the menu on [item]. A TMDB-numbered title needs its IMDb id first, maybe from the network: the menu opens at
     * once with its two toggles waiting ([PosterOptionsState.isResolving]), at most [CANONICAL_LOOKUP_TIMEOUT_MS]
     * (Spec 218 L11-04). Every other title opens once its library and watched states are read.
     */
    fun show(item: MetaPreview, addonBaseUrl: String?) {
        val launchScope = this.scope ?: return
        showJob?.cancel()
        if (needsLookup(item)) {
            // The menu open before this one must not write its states onto this title.
            targetFlow.value = null
            _state.update { current ->
                current.copy(
                    target = item,
                    originalItemId = item.id,
                    addonBaseUrl = addonBaseUrl.orEmpty(),
                    isInLibrary = false,
                    isWatched = false,
                    isLibraryPending = false,
                    isWatchedPending = isWatchedInFlight(item.id),
                    isResolving = true
                )
            }
        }
        showJob = launchScope.launch {
            val canonical = withTimeoutOrNull(CANONICAL_LOOKUP_TIMEOUT_MS) { canonicalize(item) } ?: item
            val isSeries = canonical.apiType.equals("series", ignoreCase = true) ||
                canonical.apiType.equals("tv", ignoreCase = true) ||
                canonical.apiType.equals("anime", ignoreCase = true)
            val initialIsInLibrary = runCatching {
                libraryRepository.isInLibrary(canonical.id, canonical.apiType).first()
            }.getOrDefault(false)
            val initialIsWatched = if (isSeries) {
                canonical.id in watchedSeriesStateHolder.fullyWatchedSeriesIds.value
            } else {
                runCatching {
                    watchProgressRepository.isWatched(canonical.id).first()
                }.getOrDefault(false)
            }

            // The runCatching reads above swallow a cancellation: a dismissed menu must not open again.
            currentCoroutineContext().ensureActive()
            _state.update { current ->
                current.copy(
                    target = canonical,
                    originalItemId = item.id,
                    addonBaseUrl = addonBaseUrl.orEmpty(),
                    isInLibrary = initialIsInLibrary,
                    isWatched = initialIsWatched,
                    isLibraryPending = false,
                    isWatchedPending = isWatchedInFlight(canonical.id, item.id),
                    isResolving = false
                )
            }
            targetFlow.value = canonical
        }
    }

    private fun needsLookup(item: MetaPreview): Boolean =
        !item.id.startsWith("tt", ignoreCase = false) && parseTmdbId(item.id) != null

    private suspend fun canonicalize(item: MetaPreview): MetaPreview {
        if (item.id.startsWith("tt", ignoreCase = false)) return item
        val tmdbNumber = parseTmdbId(item.id) ?: return item
        val mediaType = if (item.apiType.equals("series", ignoreCase = true) ||
            item.apiType.equals("tv", ignoreCase = true) ||
            item.apiType.equals("anime", ignoreCase = true)
        ) "tv" else "movie"
        val imdb = runCatching { tmdbService.tmdbToImdb(tmdbNumber, mediaType) }.getOrNull()
        return if (!imdb.isNullOrBlank()) item.copy(id = imdb) else item
    }

    private suspend fun ensureCanonical(): MetaPreview? {
        val current = _state.value.target ?: return null
        val canonical = canonicalize(current)
        if (canonical.id != current.id && _state.value.target?.id == current.id) {
            _state.update { it.copy(target = canonical) }
            targetFlow.value = canonical
        }
        return canonical
    }

    fun dismiss() {
        showJob?.cancel()
        showJob = null
        targetFlow.value = null
        _state.update { it.copy(target = null, isResolving = false) }
    }

    fun toggleLibrary() {
        val state = _state.value
        if (state.target == null) return
        if (state.isLibraryPending || state.isResolving) return
        val scope = this.scope ?: return

        _state.update { it.copy(isLibraryPending = true) }
        scope.launch {
            // Removed under the id the menu found it by; only an add looks the IMDb id up again.
            val canonical = if (state.isInLibrary) state.target else ensureCanonical()
            if (canonical == null) {
                _state.update { it.copy(isLibraryPending = false) }
                return@launch
            }
            val input = canonical.toLibraryEntryInput(state.addonBaseUrl.takeIf { it.isNotBlank() })
            try {
                // What the label said: the id found just above may name a title the menu read as not saved.
                libraryRepository.setInLibrary(input, inLibrary = !state.isInLibrary)
                _state.update { it.copy(isLibraryPending = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to toggle library for ${canonical.id}: ${error.message}")
                _state.update { it.copy(isLibraryPending = false) }
            }
        }
    }

    fun toggleMovieWatched() {
        val state = _state.value
        val item = state.target ?: return
        if (!item.apiType.equals("movie", ignoreCase = true)) return
        if (state.isWatchedPending || state.isResolving) return
        val scope = this.scope ?: return

        val currentlyWatched = state.isWatched
        // Collect all known ID variants: original UI id (e.g. "tmdb:123"),
        // canonical id (e.g. "tt1979376"), and imdbId field if available.
        val optimisticIds = buildSet {
            add(item.id)
            state.originalItemId?.takeIf { it != item.id }?.let(::add)
            item.imdbId?.takeIf(String::isNotBlank)?.let(::add)
        }

        watchProgressRepository.applyOptimisticWatchedMovie(optimisticIds, add = !currentlyWatched)

        watchedInFlight += optimisticIds
        _state.update { it.copy(isWatchedPending = true) }
        scope.launch {
            var applied = false
            try {
                // Unmarked under the id it was read as watched by, as toggleLibrary removes.
                val canonical = (if (currentlyWatched) item else ensureCanonical()) ?: return@launch
                save {
                    if (currentlyWatched) {
                        watchProgressRepository.removeFromHistory(canonical.id, contentType = "movie")
                    } else {
                        watchProgressRepository.markAsCompleted(buildCompletedMovieProgress(canonical))
                    }
                }
                applied = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to toggle watched for ${item.id}: ${error.message}")
            } finally {
                // Not saved: the target vanished, the write failed, or the screen was left first (Spec 201 L16-11).
                if (!applied) watchProgressRepository.revertOptimisticWatchedMovie(optimisticIds, add = !currentlyWatched)
                endWatchedToggle(optimisticIds)
            }
        }
    }

    fun toggleSeriesWatched() {
        val state = _state.value
        val item = state.target ?: return
        val isSeries = item.apiType.equals("series", ignoreCase = true) ||
            item.apiType.equals("tv", ignoreCase = true) ||
            item.apiType.equals("anime", ignoreCase = true)
        if (!isSeries) return
        if (state.isWatchedPending || state.isResolving) return
        val scope = this.scope ?: return

        val currentlyWatched = state.isWatched

        // Optimistic UI update — badge changes immediately. Only this series' id is flipped,
        // under the holder's lock, so concurrent CW badge updates to other series survive
        // both this step and the revert below.
        val applyOptimistic: (Set<String>) -> Set<String> = { ids ->
            if (currentlyWatched) ids - item.id else ids + item.id
        }
        val revertOptimistic: (Set<String>) -> Set<String> = { ids ->
            if (currentlyWatched) ids + item.id else ids - item.id
        }
        watchedSeriesStateHolder.update(applyOptimistic)

        val inFlightIds = setOfNotNull(item.id, state.originalItemId)
        watchedInFlight += inFlightIds
        _state.update { it.copy(isWatchedPending = true) }
        scope.launch {
            var applied = false
            try {
                // Unmarked under the id it was read as watched by, as toggleLibrary removes.
                val canonical = (if (currentlyWatched) item else ensureCanonical()) ?: return@launch
                applied = if (currentlyWatched) {
                    unmarkSeriesWatched(canonical)
                } else {
                    markSeriesWatched(canonical)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                Log.w(TAG, "Failed to toggle series watched for ${item.id}: ${error.message}")
            } finally {
                // The write never landed (the target vanished, the meta fetch failed, the write threw, or the
                // screen was left first). The optimistic badge is persisted to disk, so without this revert it
                // would keep claiming "watched" until the next CW-pipeline revalidation.
                if (!applied) watchedSeriesStateHolder.update(revertOptimistic)
                endWatchedToggle(inFlightIds)
            }
        }
    }

    /** Another title may be open by now, with a toggle of its own still running. */
    private fun endWatchedToggle(ids: Set<String>) {
        watchedInFlight -= ids
        _state.update { it.copy(isWatchedPending = isWatchedInFlight(it.target?.id, it.originalItemId)) }
    }

    /**
     * Runs a mark's [write] to its end even if the screen is left meanwhile, so the badge and the stores agree. A screen
     * left before it starts no write: the lookups ahead of it may have swallowed the cancellation, and the profile it
     * was meant for may no longer be the active one.
     */
    private suspend fun save(write: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) { write() }
    }

    /** Marks the aired episodes only (Spec 203 D3).
     *  @return true when the watched state was actually written; false when the meta fetch
     *  failed or no episode has aired, and nothing was marked (the caller must revert optimistic state). */
    private suspend fun markSeriesWatched(item: MetaPreview): Boolean {
        val episodes = fetchSeriesEpisodes(item)
            ?.filter { it.season != null && it.episode != null && it.season != 0 }
            ?: run {
                // A failed fetch must not become "series watched": that would write bogus
                // completion for every episode. Fail loudly instead.
                Log.w(TAG, "markSeriesWatched: meta fetch failed for ${item.id}; not marking")
                return false
            }
        if (episodes.isEmpty()) {
            save { watchProgressRepository.markAsCompleted(buildCompletedMovieProgress(item)) }
            return true
        }

        val airedEpisodes = episodes.filter(episodes.airedRule())
        if (airedEpisodes.isEmpty()) return false

        val progressList = airedEpisodes.map { video ->
            WatchProgress(
                contentId = item.id,
                contentType = item.apiType,
                name = item.name,
                poster = item.poster,
                backdrop = item.backdropUrl,
                logo = item.logo,
                videoId = video.id,
                season = video.season,
                episode = video.episode,
                episodeTitle = video.title,
                position = 1L,
                duration = 1L,
                lastWatched = System.currentTimeMillis(),
                progressPercent = 100f
            )
        }
        save { watchProgressRepository.markAsCompletedBatch(progressList) }
        return true
    }

    /** @return true when the unwatched state was actually written. The fetch-failed branch
     *  still removes the whole-series watch state (progress AND episode flags), so it
     *  counts as applied. */
    private suspend fun unmarkSeriesWatched(item: MetaPreview): Boolean {
        val episodes = fetchSeriesEpisodes(item)
            ?.filter { it.season != null && it.episode != null && it.season != 0 }
            ?: run {
                // Fetch failed: the safe removal is the whole-series key (the same state
                // the mark path writes), not a guessed episode set.
                Log.w(TAG, "unmarkSeriesWatched: meta fetch failed for ${item.id}; removing series-level watch state")
                save { watchProgressRepository.removeFromHistory(item.id) }
                return true
            }
        if (episodes.isEmpty()) {
            save { watchProgressRepository.removeFromHistory(item.id) }
            return true
        }

        // The video ids and type markSeriesWatched marks with: trackers use them when no stored progress names an episode
        // (Spec 106 S5b).
        save {
            watchProgressRepository.removeFromHistoryBatch(
                contentId = item.id,
                episodes = episodes.map { it.season!! to it.episode!! },
                videoIds = episodes.associate { (it.season!! to it.episode!!) to it.id },
                contentType = item.apiType
            )
        }
        return true
    }

    /** null = fetch FAILED (caller must not guess); empty list = meta loaded, no episodes. */
    private suspend fun fetchSeriesEpisodes(item: MetaPreview): List<Video>? {
        val type = if (item.apiType.equals("tv", ignoreCase = true) ||
            item.apiType.equals("anime", ignoreCase = true)
        ) "series" else item.apiType
        var episodes: List<Video> = emptyList()
        var succeeded = false
        metaRepository.getMetaFromPrimaryAddon(type, item.id)
            .collect { networkResult ->
                if (networkResult is NetworkResult.Success) {
                    succeeded = true
                    episodes = networkResult.data.videos
                }
            }
        return if (succeeded) episodes else null
    }

    companion object {
        private const val TAG = "PosterOptionsCtrl"

        /** The same cap Details puts on this lookup. */
        private const val CANONICAL_LOOKUP_TIMEOUT_MS = 5_000L
    }
}

private fun buildCompletedMovieProgress(item: MetaPreview): WatchProgress {
    return WatchProgress(
        contentId = item.id,
        contentType = item.apiType,
        name = item.name,
        poster = item.poster,
        backdrop = item.backdropUrl,
        logo = item.logo,
        videoId = item.id,
        season = null,
        episode = null,
        episodeTitle = null,
        position = 1L,
        duration = 1L,
        lastWatched = System.currentTimeMillis(),
        progressPercent = 100f
    )
}

private fun MetaPreview.toLibraryEntryInput(addonBaseUrl: String?): LibraryEntryInput {
    // The library renders as portrait. If the source MetaPreview was built for landscape
    // display (e.g. TMDB collection / more-like-this), its `poster` field holds the backdrop.
    // Prefer `rawPosterUrl` (the proper portrait) when available so the saved entry isn't a
    // stretched/cropped landscape inside a portrait card.
    val isLandscapeSource = posterShape == com.nuvio.tv.domain.model.PosterShape.LANDSCAPE
    val portraitPoster = rawPosterUrl?.takeIf { it.isNotBlank() }
    val savedPoster = if (isLandscapeSource && portraitPoster != null) portraitPoster else poster
    val savedShape = if (isLandscapeSource) com.nuvio.tv.domain.model.PosterShape.POSTER else posterShape
    return LibraryEntryInput(
        itemId = id,
        itemType = apiType,
        title = name,
        poster = savedPoster,
        posterShape = savedShape,
        background = background,
        logo = logo,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating,
        genres = genres,
        addonBaseUrl = addonBaseUrl
    )
}
