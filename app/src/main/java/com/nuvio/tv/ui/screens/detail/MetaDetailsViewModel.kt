package com.nuvio.tv.ui.screens.detail

import kotlinx.coroutines.flow.stateIn
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.health.AddonHealthStore
import com.nuvio.tv.core.health.HealthOutcome
import com.nuvio.tv.core.player.ScreensaverController
import com.nuvio.tv.core.player.StreamAutoPlayPolicy
import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.core.profile.activeProfileIdOrNull
import com.nuvio.tv.core.profile.profileNameOrNull
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbDetailFacts
import com.nuvio.tv.core.tmdb.TmdbMetadataService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tmdb.metaLookupId
import com.nuvio.tv.core.tmdb.withTmdbFacts
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.core.player.toParentalWarnings
import com.nuvio.tv.data.repository.ImdbEpisodeRatingsRepository
import com.nuvio.tv.data.repository.ParentalGuideRepository
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.ui.screens.search.toDiscoverCatalogs
import com.nuvio.tv.domain.model.isEpisodeWatched
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.MetaTrailer
import com.nuvio.tv.domain.model.NextToWatch
import com.nuvio.tv.domain.model.TmdbSettings
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.airedRule
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.playRequestVideoId
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.local.TrailerSettingsDataStore
import com.nuvio.tv.data.trailer.TrailerService
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.data.simkl.SimklDuplicateEntriesException
import com.nuvio.tv.data.simkl.SimklListing
import com.nuvio.tv.data.wetrakr.WeTrakrListing
import com.nuvio.tv.data.wetrakr.WeTrakrApiException
import com.nuvio.tv.data.wetrakr.WeTrakrListsRead
import com.nuvio.tv.data.wetrakr.WETRAKR_FREE_LIST_ITEMS
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.nuvio.tv.data.wetrakr.WeTrakrHistoryNotRemovedException
import com.nuvio.tv.data.simkl.SimklRemovalNeedsConfirmException
import com.nuvio.tv.data.wetrakr.WeTrakrRemovalNeedsConfirmException
import com.nuvio.tv.ui.screens.library.libraryTrackerListLabel
import com.nuvio.tv.core.util.appLanguageContext
import com.nuvio.tv.core.util.isUnreleased
import java.io.IOException
import java.time.LocalDate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.ui.components.sources.lastPlayedIndex
import com.nuvio.tv.ui.components.sources.toLastPlayed
import com.nuvio.tv.ui.screens.stream.streamLinkCacheKey
import com.nuvio.tv.ui.screens.stream.streamRuntimeMinutes
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject

private const val TAG = "MetaDetailsViewModel"
private const val STREAM_PREFETCH_DEBOUNCE_MS = 300L
/** Spec 190: the longest Detail waits for MDBList's age (the search rescue's budget, Spec 102 R8); then unknown, blocked. */
private const val MDBLIST_AGE_BUDGET_MS = 6_000L

// S4a-2: episode focus moves on every D-pad press while scrolling a season,
// which is far faster than opening a details page, so this is deliberately
// longer than STREAM_PREFETCH_DEBOUNCE_MS. collectLatest cancels a pending
// delay when focus moves again, so scrolling past an episode starts no work
// at all and only a deliberate pause triggers a scrape. [inferred] -- chosen
// as 2x the hero debounce; Spec 42 P3 raised it to 1.5 s and capped it at
// EPISODE_FOCUS_PREFETCH_MAX scrapes per Details page: with one stream gateway each scrape is a
// full server-side fan-out that keeps running after focus moves on (the client call is not
// cancelled, StreamSearchSessionCache), so slow scrolling cost one gateway search per episode.
private const val EPISODE_FOCUS_PREFETCH_DEBOUNCE_MS = 1_500L
private const val EPISODE_FOCUS_PREFETCH_MAX = 2

@HiltViewModel
class MetaDetailsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val metaRepository: MetaRepository,
    // S4a: used only to pre-scrape the play target while this page is open.
    private val streamRepository: com.nuvio.tv.domain.repository.StreamRepository,
    private val tmdbSettingsDataStore: TmdbSettingsDataStore,
    private val tmdbService: TmdbService,
    private val tmdbMetadataService: TmdbMetadataService,
    private val imdbEpisodeRatingsRepository: ImdbEpisodeRatingsRepository,
    private val libraryRepository: LibraryRepository,
    private val watchProgressRepository: WatchProgressRepository,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val trailerService: TrailerService,
    private val trailerSettingsDataStore: TrailerSettingsDataStore,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val watchedSeriesStateHolder: com.nuvio.tv.data.local.WatchedSeriesStateHolder,
    val posterOptions: com.nuvio.tv.ui.components.posteroptions.PosterOptionsController,
    private val prefetchSelectionSupplier: com.nuvio.tv.core.stream.PrefetchSelectionSupplier,
    private val streamLinkCacheDataStore: com.nuvio.tv.data.local.StreamLinkCacheDataStore,
    savedStateHandle: SavedStateHandle,
    private val healthStore: AddonHealthStore,
    private val addonRepository: AddonRepository,
    private val parentalGuideRepository: ParentalGuideRepository,
    private val activeRatingCap: ActiveRatingCap,
    private val contentFilter: com.nuvio.tv.data.repository.CatalogContentFilter,
    private val activeContentFilter: com.nuvio.tv.core.contentfilter.ActiveContentFilter,
    private val titleTagLookup: com.nuvio.tv.core.contentfilter.TitleTagLookup,
    private val profileDataStore: com.nuvio.tv.data.local.ProfileDataStore,
    private val detailSimklRelated: DetailSimklRelated,
    private val detailSimklLists: DetailSimklLists,
    private val detailMdbListLists: DetailMdbListLists,
    private val detailWeTrakrLists: DetailWeTrakrLists,
    private val detailMdbListRatings: DetailMdbListRatings,
    private val mdbListAgeTier: com.nuvio.tv.data.mdblist.MdbListAgeTier,
    private val screensaverController: ScreensaverController
) : ViewModel() {
    /** The title as the route names it; its artwork picks go by these (Spec 211 P1). */
    val itemId: String = savedStateHandle["itemId"] ?: ""
    val itemType: String = savedStateHandle["itemType"] ?: ""
    private val preferredAddonBaseUrl: String? = savedStateHandle["addonBaseUrl"]

    private val _uiState = MutableStateFlow(MetaDetailsUiState())
    val uiState: StateFlow<MetaDetailsUiState> = _uiState.asStateFlow()

    /** Spec 106 F1: the Simkl page address of the title last looked up (item id to address), for the picker's link. */
    private var simklPageAddress: Pair<String, String>? = null

    /** The loaded meta's episode list, re-emitted only when it changes. */
    private val metaVideos = _uiState.map { it.meta?.videos }.distinctUntilChanged()

    // S4a: the details page resolves its play target (NextToWatch -> the
    // "Next S1 E2" / "Resume ..." button) well before the press, but the addon
    // scrape cannot start until StreamScreenViewModel exists, which is after it.
    // Measured 24 Jul 2026 (Xiaomi, auto-play Best quality): that scrape is
    // 1,949-2,896 ms and is paid on every play. Kick it off here instead.
    //
    // Debounced so an accidental open that is immediately backed out of does not
    // scrape. Every millisecond of debounce is a millisecond of head start given
    // up, so it is deliberately short. StreamPrefetchCache keeps at most one
    // prefetch in flight and drops the result if nothing consumes it.
    private var lastStreamPrefetchKey: String? = null
    private var streamPrefetchJob: Job? = null

    // T27 (upstream-sync P23): this ViewModel keeps running under the player, where a progress
    // save can flip the hero target (episode completed -> next one); that must not start a scrape +
    // prewarm GET mid-playback. New prefetches start only while Details is resumed; an in-flight
    // one is left alone (the Stream screen joins it after a Play press). A hero target skipped
    // while away starts on resume; an episode-focus one is dropped (focus is not intent).
    // Main-thread confined, like the lifecycle events and the observers that read them.
    private var detailsOnTop = true
    private var heroPrefetchSkippedWhileAway: Pair<StreamPrefetchTarget, String>? = null

    /** Fork: details-page source line. Key of the hero-target prefetch; SEARCHING until the supplier signals. */
    private val heroSourceKey = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    // P10 (data-additions st2): the hero target's stream-link cache key (set with heroSourceKey,
    // setHeroTarget) and a nonce bumped on each resume (Back from the player is when the cache
    // changes). The cached link is read and parsed off the main thread whenever either changes; any
    // age counts, as on the Sources screen.
    private val heroLinkKey = MutableStateFlow<String?>(null)
    private val heroLinkRefresh = MutableStateFlow(0)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val heroLastPlayed = combine(heroLinkKey, heroLinkRefresh) { key, _ -> key }
        .mapLatest { key ->
            key?.let { streamLinkCacheDataStore.getValid(it, maxAgeMs = Long.MAX_VALUE)?.toLastPlayed() }
        }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)

    /** The hero target: the source line's prefetch key and its stream-link cache key, always together. */
    private fun setHeroTarget(sourceKey: String?, linkKey: String?) {
        heroSourceKey.value = sourceKey
        heroLinkKey.value = linkKey
    }

    val heroSourceSignal: kotlinx.coroutines.flow.StateFlow<com.nuvio.tv.core.stream.SourcePrefetchSignal?> =
        kotlinx.coroutines.flow.combine(
            heroSourceKey,
            prefetchSelectionSupplier.uiSignals,
            playerSettingsDataStore.playerSettings,
            heroLastPlayed
        ) { key, signals, settings, lastPlayed ->
            val sig = key?.let { signals[it] }
            when {
                key == null -> null
                settings.streamAutoPlayMode == com.nuvio.tv.data.local.StreamAutoPlayMode.MANUAL -> null
                sig == null -> com.nuvio.tv.core.stream.SourcePrefetchSignal(
                    key, com.nuvio.tv.core.stream.SourcePrefetchPhase.SEARCHING, null
                )
                sig.phase == com.nuvio.tv.core.stream.SourcePrefetchPhase.EMPTY -> null
                // "Last played" when the auto-play winner is the source played last (Sources' matcher).
                else -> sig.copy(lastPlayed = sig.winner != null && lastPlayedIndex(listOf(sig.winner), lastPlayed) == 0)
            }
        }.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Eagerly,
            null
        )

    /**
     * nt4: kick the stream prefetch as early as the play target is knowable -
     * at raw-meta time, before enrichment - so the prewarm has the maximum head
     * start to finish before the user presses. Mirrors the post-applyMeta
     * observer's target selection ([heroPrefetchTarget]), so the key matches
     * and the observer's later fire is a dedup no-op rather than a re-scrape.
     */
    private fun launchEarlyStreamPrefetch(rawMeta: Meta) {
        viewModelScope.launch {
            val hasSeasons = rawMeta.videos.any { it.season != null }
            val nextToWatch = if (hasSeasons) computeNextToWatchFromStore(rawMeta) else null
            val target = heroPrefetchTarget(rawMeta, nextToWatch, hasSeasons)
            target?.let {
                onStreamPrefetchTarget(it.type, it.videoId, it.season, it.episode, it.contentId, "details_hero_early")
            }
        }
    }

    private fun onStreamPrefetchTarget(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        contentId: String?,
        source: String
    ): Boolean {
        if (type.isBlank() || videoId.isBlank()) return false
        // Hero targets (the Play button's) vs a focused episode (focus is not intent).
        val isHero = source != "episode_focus"
        val key = com.nuvio.tv.core.stream.StreamPrefetchCache.keyOf(type, videoId, season, episode)
        if (!detailsOnTop) {
            if (isHero) {
                // Key the source line to the new target (SEARCHING), never the old target's result.
                setHeroTarget(key, streamLinkCacheKey(type, videoId))
                heroPrefetchSkippedWhileAway =
                    StreamPrefetchTarget(type, videoId, season, episode, contentId) to source
            }
            return false
        }
        if (key == lastStreamPrefetchKey) return false
        lastStreamPrefetchKey = key
        if (isHero) setHeroTarget(key, streamLinkCacheKey(type, videoId))
        streamPrefetchJob?.cancel()
        streamPrefetchJob = viewModelScope.launch {
            delay(STREAM_PREFETCH_DEBOUNCE_MS)
            // P2: cap the prefetch's wait at the auto-play timeout when eager
            // ready is on, so a slow source (a bridge measured at 6-9s for 2-3
            // streams) no longer holds up ranking, prewarm and the hero
            // source line. Null = pre-P2 behaviour (wait for full completion),
            // used when the toggle is off or the timeout is instant/unlimited.
            val capMs = playerSettingsDataStore.playerSettings.first().eagerReadyCapMs()
            if (!detailsOnTop) {
                // Left during the debounce: forget the key; a hero target starts on resume.
                if (lastStreamPrefetchKey == key) lastStreamPrefetchKey = null
                if (isHero) {
                    heroPrefetchSkippedWhileAway =
                        StreamPrefetchTarget(type, videoId, season, episode, contentId) to source
                }
                return@launch
            }
            // S4a covers BOTH shapes: a movie's own id, and a series' hero
            // target (resume/next episode). Both now rank and prewarm
            // through the same supplier the Continue Watching path uses
            // (a focused episode ranks only, T30: the press warms).
            com.nuvio.tv.core.stream.StreamPrefetchCache.prefetch(
                repository = streamRepository,
                type = type,
                videoId = videoId,
                season = season,
                episode = episode,
                source = source,
                capMs = capMs,
                republishOnDedup = isHero,
                // Spec 141 D2: a new scrape's line reads searching, never an older scrape's Ready.
                onRankPending = if (isHero) {
                    { prefetchSelectionSupplier.clearSignal(key) }
                } else {
                    null
                },
                rank = { groups ->
                    prefetchSelectionSupplier.rankAndPrewarm(
                        groups = groups,
                        contentId = contentId,
                        // The target's own runtime from the held meta, by the Stream screen's rule.
                        runtimeMinutes = _uiState.value.meta?.let { streamRuntimeMinutes(it, season, episode) },
                        episode = season != null && episode != null,
                        film = com.nuvio.tv.core.stream.ContentIdentity.isFilmType(type),
                        uiKey = if (isHero) key else null,
                        prewarm = isHero
                    )
                }
            )
        }
        return true
    }


    /**
     * S4a-2: the episode list is the last uncovered play path.
     *
     * S4a prefetches the hero button's target -- a movie, or a series' resume/
     * next episode -- and S4a-3 the top Continue Watching entry. Picking any
     * OTHER episode from the list has always started from cold: full scrape,
     * full rank, all after the press.
     *
     * The recorded blocker ("fires in a sub-composable with neither the
     * ViewModel nor onEvent in scope") was half right. MetaDetailsContent
     * genuinely does not receive the ViewModel -- but lastFocusedEpisodeIdBySeason
     * is a ViewModel-owned map already being written from that callback, so the
     * data flow existed and only the hook was missing. One threaded callback,
     * not a new MetaDetailsEvent.
     *
     * Focus is not intent, so this is debounced harder than the hero path and
     * capped per page (Spec 42 P3); the rank runs only after a scrape completes,
     * so a scroll-through ranks nothing. No prewarm GET on focus (T30): the
     * press warms the link.
     */
    fun onEpisodeFocusedForPrefetch(episode: Video) {
        val meta = _uiState.value.meta ?: return
        if (episode.id.isBlank()) return
        episodeFocusPrefetchRequests.tryEmit(
            StreamPrefetchTarget(
                type = meta.apiType,
                videoId = episode.id,
                season = episode.season,
                episode = episode.episode,
                contentId = meta.id
            )
        )
    }

    private val episodeFocusPrefetchRequests =
        MutableSharedFlow<StreamPrefetchTarget>(extraBufferCapacity = 16)

    // Collector-only (collectLatest runs one block at a time): no synchronisation needed.
    private var episodeFocusPrefetchCount = 0

    private val episodeFocusPrefetchObserver: Job = viewModelScope.launch {
        episodeFocusPrefetchRequests
            .distinctUntilChanged()
            .collectLatest { target ->
                delay(EPISODE_FOCUS_PREFETCH_DEBOUNCE_MS)
                if (episodeFocusPrefetchCount >= EPISODE_FOCUS_PREFETCH_MAX) return@collectLatest
                // Counted only when a prefetch starts (not the hero target again, not while away).
                if (onStreamPrefetchTarget(
                    target.type,
                    target.videoId,
                    target.season,
                    target.episode,
                    target.contentId,
                    "episode_focus"
                )
                ) episodeFocusPrefetchCount++
            }
    }

    private val streamPrefetchObserver: Job = viewModelScope.launch {
        _uiState
            .map { state ->
                state.meta?.let { heroPrefetchTarget(it, state.nextToWatch, hasSeasons = state.seasons.isNotEmpty()) }
            }
            .distinctUntilChanged()
            .collectLatest { target ->
                if (target != null) {
                    onStreamPrefetchTarget(
                        target.type,
                        target.videoId,
                        target.season,
                        target.episode,
                        target.contentId,
                        "details_hero"
                    )
                } else {
                    // Fork (B1): a null target must CLEAR the hero-key state.
                    // Otherwise the source line stays keyed to the previous
                    // target with no prefetch behind it and the combine
                    // synthesises SEARCHING forever (the caught-up spin, and
                    // any future null-target transition). lastStreamPrefetchKey
                    // is cleared with it so a later return to the SAME target
                    // re-enters onStreamPrefetchTarget - re-keying the line via
                    // a cheap cache-dedup republish - instead of dedup-skipping
                    // with the line still hidden.
                    setHeroTarget(null, null)
                    lastStreamPrefetchKey = null
                    heroPrefetchSkippedWhileAway = null
                }
            }
    }

    /** Shown text in the app language (D10): the injected application context keeps the system one. */
    private val localizedContext: Context
        get() = context.appLanguageContext()
    val effectiveAutoplayEnabled = playerSettingsDataStore.playerSettings
        .map(StreamAutoPlayPolicy::isEffectivelyEnabled)
        .distinctUntilChanged()

    private var idleTimerJob: Job? = null
    private var trailerFetchJob: Job? = null
    private var moreLikeThisJob: Job? = null
    // The running load: a new one (Retry) cancels it, so a load still waiting on its content-filter
    // check (up to 8 s, Spec 117 P8) can never publish over the newer one.
    private var loadMetaJob: Job? = null
    // Spec 117 P8: the current load's content filter, set by loadMeta before any meta arrives and read
    // only on that load's coroutine (loads never overlap: loadMetaJob). Starts closed: nothing checked.
    private var filterGate: DetailFilterGate = DetailFilterGate.broken(profileName = null)
    private var tmdbDetailsJob: Job? = null
    private var aboutJob: Job? = null
    /** The last TMDB detail facts and the meta id they belong to; main thread only. */
    private var tmdbDetailFacts: TmdbFactsFor? = null

    private class TmdbFactsFor(val metaId: String, val facts: TmdbDetailFacts)

    val lastFocusedEpisodeIdBySeason = androidx.compose.runtime.mutableStateMapOf<Int, String>()
    private var episodeRatingsJob: Job? = null
    private var nextToWatchJob: Job? = null
    /** applyLoadedMeta's post-paint nextToWatch refine; see calculateNextToWatch's guard. */
    private var refineNextToWatchJob: Job? = null

    private var trailerDelayMs = 7000L
    private var trailerAutoplayEnabled = false
    private var trailerHasPlayed = false
    /** The Trailers tab's pending resolve; a dismiss or another pick ends it, so a closed trailer stays closed. */
    private var sharedTrailerJob: Job? = null
    private var suppressSeasonAutoSwitch = false

    private var isPlayButtonFocused = false
    private var artworkPanelOpen = false
    private var hideUnreleasedContent = false

    /** Content ID used for watch-progress and watched-items lookups.
     *  Starts as the navigation [itemId] (which may be "tmdb:123") and is
     *  updated to [Meta.id] once meta loads (typically an IMDB ID like "tt0396375").
     *  This ensures progress is read from the same key it was written under. */
    private val _effectiveContentId = MutableStateFlow(itemId)
    private val _optimisticUnmarks = mutableSetOf<Pair<Int, Int>>()

    init {
        viewModelScope.coroutineContext[Job]?.invokeOnCompletion {
            // A screen cleared while another Details screen is on top must not drop that screen's
            // hold; one paused underneath already released its own on ON_PAUSE.
            if (detailsOnTop && trailerHoldsDimOff(_uiState.value)) {
                screensaverController.setTrailerWatched(false)
            }
        }
        posterOptions.bind(viewModelScope)
        observeMetaViewSettings()
        observeTrailerAutoplaySettings()
        observeLibraryState()
        observeMdbListLists()
        observeWeTrakrLists()
        observeMdbListRatings()
        observeWatchProgress()
        observeWatchedEpisodes()
        observeMovieWatched()
        observeMovieResumeProgress()
        observeRelatedWatchedStatus()
        observeBlurUnwatchedEpisodes()
        observeOverallRatingsVisibility()
        observeDetailImdbRatingsVisibility()
        observeShowFullReleaseDate()
        observeHideUnreleasedContent()
        loadMeta()
    }

    private fun observeHideUnreleasedContent() {
        viewModelScope.launch {
            layoutPreferenceDataStore.hideUnreleasedContent
                .distinctUntilChanged()
                .collectLatest { enabled ->
                    hideUnreleasedContent = enabled
                }
        }
    }

    private fun observeMetaViewSettings() {
        viewModelScope.launch {
            layoutPreferenceDataStore.detailPageTrailerButtonEnabled
                .distinctUntilChanged()
                .collectLatest { enabled ->
                    _uiState.update { state ->
                        if (state.trailerButtonEnabled == enabled) {
                            state
                        } else {
                            state.copy(trailerButtonEnabled = enabled)
                        }
                    }
                    if (enabled) fetchTrailerUrlIfMissing()
                }
        }
    }

    private fun setTrailerPlaybackState(
        isPlaying: Boolean,
        showControls: Boolean,
        hideLogo: Boolean
    ) {
        screensaverController.setTrailerWatched(isPlaying && showControls)
        _uiState.update { state ->
            if (state.isTrailerPlaying == isPlaying &&
                state.showTrailerControls == showControls &&
                state.hideLogoDuringTrailer == hideLogo
            ) {
                state
            } else {
                state.copy(
                    isTrailerPlaying = isPlaying,
                    showTrailerControls = showControls,
                    hideLogoDuringTrailer = hideLogo
                )
            }
        }
    }

    private fun updateNextToWatch(nextToWatch: NextToWatch) {
        _uiState.update { state ->
            if (state.nextToWatch == nextToWatch) return@update state
            val nextSeason = nextToWatch.nextSeason
            val meta = state.meta
            val shouldSwitchSeason = !suppressSeasonAutoSwitch &&
                nextSeason != null &&
                nextSeason != state.selectedSeason &&
                meta != null &&
                state.seasons.contains(nextSeason)
            if (shouldSwitchSeason) {
                state.copy(
                    nextToWatch = nextToWatch,
                    selectedSeason = nextSeason,
                    episodesForSeason = getEpisodesForSeason(meta.videos, nextSeason)
                )
            } else {
                state.copy(nextToWatch = nextToWatch)
            }
        }
    }

    private fun observeTrailerAutoplaySettings() {
        viewModelScope.launch {
            trailerSettingsDataStore.settings.collectLatest { settings ->
                trailerAutoplayEnabled = settings.enabled
                trailerDelayMs = settings.delaySeconds * 1000L
                if (settings.enabled) {
                    fetchTrailerUrlIfMissing()
                } else {
                    idleTimerJob?.cancel()
                }
            }
        }
    }

    fun onEvent(event: MetaDetailsEvent) {
        when (event) {
            is MetaDetailsEvent.OnSeasonSelected -> selectSeason(event.season)
            MetaDetailsEvent.OnToggleLibrary -> toggleLibrary()
            MetaDetailsEvent.OnRetry -> loadMeta()
            MetaDetailsEvent.OnUserInteraction -> handleUserInteraction()
            MetaDetailsEvent.OnPlayButtonFocused -> handlePlayButtonFocused()
            is MetaDetailsEvent.OnArtworkPanel -> handleArtworkPanel(event.open)
            MetaDetailsEvent.OnTrailerButtonClick -> handleTrailerButtonClick()
            MetaDetailsEvent.OnTrailerEnded -> handleTrailerEnded()
            is MetaDetailsEvent.OnSharedTrailerSelected -> handleSharedTrailerSelected(event.trailer)
            MetaDetailsEvent.OnDismissSharedTrailer -> dismissSharedTrailerOverlay()
            MetaDetailsEvent.OnRetrySharedTrailer -> retrySharedTrailer()
            MetaDetailsEvent.OnToggleMovieWatched -> toggleMovieWatched()
            is MetaDetailsEvent.OnToggleEpisodeWatched -> toggleEpisodeWatched(event.video)
            is MetaDetailsEvent.OnMarkSeasonWatched -> markSeasonWatched(event.season)
            is MetaDetailsEvent.OnMarkSeasonUnwatched -> markSeasonUnwatched(event.season)
            is MetaDetailsEvent.OnMarkPreviousEpisodesWatched -> markPreviousEpisodesWatched(event.video)
            is MetaDetailsEvent.OnMarkPreviousSeasonsWatched -> markPreviousSeasonsWatched(event.season)
            MetaDetailsEvent.OnLibraryLongPress -> openListPicker()
            is MetaDetailsEvent.OnPickerMembershipToggled -> togglePickerMembership(event.listKey)
            MetaDetailsEvent.OnPickerSave -> savePickerMembership()
            MetaDetailsEvent.OnPickerDismiss -> dismissListPicker()
            is MetaDetailsEvent.OnSimklListPicked -> pickSimklList(event.list)
            MetaDetailsEvent.OnSimklRemove -> removeFromSimkl()
            MetaDetailsEvent.OnSimklRemoveConfirmed -> confirmSimklRemoval()
            MetaDetailsEvent.OnSimklRemoveCancelled -> _uiState.update { state ->
                state.copy(simklPicker = state.simklPicker?.copy(confirmingRemoval = false, focusRemove = true))
            }
            MetaDetailsEvent.OnSimklPickerDismiss -> _uiState.update { it.copy(simklPicker = null) }
            MetaDetailsEvent.OnListsClick -> openListsPanel()
            is MetaDetailsEvent.OnMdbListRowToggled -> toggleMdbListRow(event.rowId)
            is MetaDetailsEvent.OnWeTrakrListToggled -> toggleWeTrakrList(event.listId)
            MetaDetailsEvent.OnListsPanelDismiss -> _uiState.update {
                it.copy(mdbList = it.mdbList.copy(panel = null), weTrakrLists = it.weTrakrLists.copy(panel = null))
            }
            MetaDetailsEvent.OnClearMessage -> clearMessage()
            MetaDetailsEvent.OnLifecyclePause -> handleLifecyclePause()
            MetaDetailsEvent.OnLifecycleResume -> handleLifecycleResume()
            MetaDetailsEvent.OnAboutOpened -> loadAboutExtras()
            MetaDetailsEvent.OnRatingLimitedLink -> showRatingLimitedLinkMessage()
        }
    }

    /** Spec 64 D12: cast and studio pages are off under a rating limit; OK on one says so. */
    private fun showRatingLimitedLinkMessage() {
        val limit = _uiState.value.ratingLimit ?: return
        val name = limit.profileName ?: localizedContext.getString(R.string.rating_limit_profile_fallback)
        showMessage(localizedContext.getString(R.string.detail_rating_limit_links_off, name))
    }

    /**
     * The About sheet's extras, once per title: the release-region order and the genres
     * Discover can open first, then the parents guide (a network fetch, cached by its
     * repository). Nothing here blocks the sheet; each fills its rows when it lands.
     */
    private fun loadAboutExtras() {
        val meta = _uiState.value.meta ?: return
        if (_uiState.value.about.metaId == meta.id || aboutJob?.isActive == true) return
        aboutJob = viewModelScope.launch {
            val regions = tmdbMetadataService.preferredReleaseRegions(tmdbSettingsDataStore.settings.first().language)
            val genres = discoverGenres(meta.apiType)
            _uiState.update { state ->
                if (state.meta?.id != meta.id) state
                else state.copy(about = DetailAboutExtras(metaId = meta.id, releaseRegions = regions, discoverGenres = genres))
            }
            val imdbId = (meta.imdbId ?: meta.id).substringBefore(':').takeIf { it.startsWith("tt") } ?: return@launch
            val warnings = parentalGuideRepository.getParentalGuide(imdbId)
                ?.toParentalWarnings(context::getString)
                .orEmpty()
            if (warnings.isEmpty()) return@launch
            _uiState.update { state ->
                if (state.about.metaId != meta.id) state
                else state.copy(about = state.about.copy(parentalWarnings = warnings))
            }
        }
    }

    /** Lowercased genre options of the enabled addons' Discover catalogs of [type]; empty with Discover off. */
    private suspend fun discoverGenres(type: String): Set<String> {
        if (layoutPreferenceDataStore.discoverLocation.first() == DiscoverLocation.OFF) return emptySet()
        val addons = try {
            addonRepository.getInstalledAddons().first().enabledAddons()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "About sheet: installed addons unavailable", e)
            return emptySet()
        }
        return addons.toDiscoverCatalogs()
            .filter { it.type.equals(type, ignoreCase = true) }
            .flatMap { it.genres }
            .mapTo(mutableSetOf()) { it.trim().lowercase(Locale.ROOT) }
    }

    private fun observeLibraryState() {
        // Observe library membership on the *same* (id, type) pair that
        // `toggleLibrary` writes via `meta.toLibraryEntryInput()`. Falling back
        // to navigation (itemId, itemType) until meta loads keeps the button
        // responsive but pre-meta (when toggle is unavailable anyway).
        val canonicalKey = _uiState
            .map { state ->
                val id = state.meta?.id?.takeIf { it.isNotBlank() } ?: itemId
                val type = state.meta?.apiType?.takeIf { it.isNotBlank() } ?: itemType
                id to type
            }
            .distinctUntilChanged()

        viewModelScope.launch {
            canonicalKey
                .flatMapLatest { (id, type) -> libraryRepository.isInLibrary(itemId = id, itemType = type) }
                .distinctUntilChanged()
                .collectLatest { inLibrary ->
                    _uiState.update { state ->
                        if (state.isInLibrary == inLibrary) state else state.copy(isInLibrary = inLibrary)
                    }
                }
        }
    }

    private fun observeWatchProgress() {
        if (itemType.lowercase() == "movie") return
        viewModelScope.launch {
            _effectiveContentId.flatMapLatest { cid ->
                if (itemType.equals("other", ignoreCase = true)) {
                    // For "other" type, videos lack season/episode.
                    // Build progress map by matching video IDs to their
                    // position in the meta video list. Combined with the
                    // video list so a meta that loads after the progress
                    // emission still gets its map.
                    combine(
                        watchProgressRepository.allProgress,
                        metaVideos,
                    ) { allProgress, videoList ->
                        val videos = videoList ?: emptyList()
                        val progressByVideoId = allProgress
                            .filter { it.contentId == cid }
                            .associateBy { it.videoId }
                        val result = mutableMapOf<Pair<Int, Int>, WatchProgress>()
                        videos.forEachIndexed { index, video ->
                            val progress = progressByVideoId[video.id]
                            if (progress != null) {
                                // Use synthetic season=1, episode=index+1 as key
                                result[1 to (index + 1)] = progress
                            }
                        }
                        result as Map<Pair<Int, Int>, WatchProgress>
                    }
                } else {
                    watchProgressRepository.getAllEpisodeProgress(cid)
                }
            }
                .distinctUntilChanged()
                .collectLatest { progressMap ->
                _uiState.update { state ->
                    if (state.episodeProgressMap == progressMap) {
                        state
                    } else {
                        state.copy(episodeProgressMap = progressMap)
                    }
                }
                // Recalculate next to watch when progress changes
                reevaluateSeriesWatchedBadge()
                calculateNextToWatch()
            }
        }
    }

    private fun observeWatchedEpisodes() {
        if (itemType.lowercase() == "movie") return
        viewModelScope.launch {
            _effectiveContentId.flatMapLatest { cid ->
                combine(
                    watchedItemsPreferences.getWatchedEpisodesForContent(cid),
                    watchProgressRepository.getAllEpisodeProgress(cid),
                    // Re-evaluates the optimistic sets when the episode list changes.
                    metaVideos,
                ) { localWatched, progressMap, _ ->
                    val fromProgress = progressMap.filterValues { it.isCompleted() }.keys
                    val merged = (localWatched + fromProgress).toMutableSet()
                    // Remove optimistic unmarks — episodes the user just batch-unmarked
                    // that may still linger in localWatched/fromProgress briefly.
                    merged -= _optimisticUnmarks
                    merged as Set<Pair<Int, Int>>
                }
            }
                .distinctUntilChanged()
                .collectLatest { watchedSet ->
                _uiState.update { state ->
                    if (state.watchedEpisodes == watchedSet) {
                        state
                    } else {
                        state.copy(watchedEpisodes = watchedSet)
                    }
                }
                reevaluateSeriesWatchedBadge()
                calculateNextToWatch()
            }
        }
        // Re-calculate next-to-watch when "furthest episode" preference changes
        viewModelScope.launch {
            layoutPreferenceDataStore.nextUpFromFurthestEpisode
                .collectLatest {
                    calculateNextToWatch()
                }
        }
    }

    /**
     * Spec 48 P3 (upstream NM f81a93426): this ViewModel stays alive under the player, so a
     * movie's Resume line and button follow its saved progress instead of the state from
     * before Play. Series take theirs from [observeWatchProgress].
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeMovieResumeProgress() {
        if (itemType.lowercase() != "movie") return
        viewModelScope.launch {
            _effectiveContentId.flatMapLatest { cid -> watchProgressRepository.getProgress(cid) }
                .distinctUntilChanged()
                .collectLatest { calculateNextToWatch() }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeMovieWatched() {
        if (itemType.lowercase() != "movie") return
        viewModelScope.launch {
            _effectiveContentId.flatMapLatest { cid -> watchProgressRepository.isWatched(cid) }
                .distinctUntilChanged()
                .collectLatest { watched ->
                _uiState.update { state ->
                    if (state.isMovieWatched == watched) state else state.copy(isMovieWatched = watched)
                }
            }
        }
    }

    private fun observeBlurUnwatchedEpisodes() {
        viewModelScope.launch {
            layoutPreferenceDataStore.blurUnwatchedEpisodes
                .distinctUntilChanged()
                .collectLatest { enabled ->
                _uiState.update { state ->
                    if (state.blurUnwatchedEpisodes == enabled) state else state.copy(blurUnwatchedEpisodes = enabled)
                }
                }
        }
    }

    private fun observeDetailImdbRatingsVisibility() {
        viewModelScope.launch {
            layoutPreferenceDataStore.detailImdbRatingsVisibility
                .distinctUntilChanged()
                .collectLatest { visibility ->
                    _uiState.update { state ->
                        if (state.detailImdbRatingsVisibility == visibility) {
                            state
                        } else {
                            state.copy(detailImdbRatingsVisibility = visibility)
                        }
                    }
                }
        }
    }

    private fun observeOverallRatingsVisibility() {
        viewModelScope.launch {
            layoutPreferenceDataStore.homeImdbRatingsVisibility
                .distinctUntilChanged()
                .collectLatest { visibility ->
                    _uiState.update { state ->
                        if (state.overallRatingsVisibility == visibility) {
                            state
                        } else {
                            state.copy(overallRatingsVisibility = visibility)
                        }
                    }
                }
        }
    }

    private fun observeRelatedWatchedStatus() {
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                watchProgressRepository.observeWatchedMovieIds(),
                watchedSeriesStateHolder.fullyWatchedSeriesIds
            ) { movieIds, seriesIds ->
                buildMap {
                    movieIds.forEach { id -> put("${id}|movie", true) }
                    seriesIds.forEach { id -> put("${id}|series", true) }
                }
            }.distinctUntilChanged().collect { status ->
                _uiState.update { state ->
                    if (state.relatedWatchedStatus == status) state else state.copy(relatedWatchedStatus = status)
                }
            }
        }
    }

    private fun observeShowFullReleaseDate() {
        viewModelScope.launch {
            layoutPreferenceDataStore.showFullReleaseDate
                .distinctUntilChanged()
                .collectLatest { enabled ->
                _uiState.update { state ->
                    if (state.showFullReleaseDate == enabled) state else state.copy(showFullReleaseDate = enabled)
                }
            }
        }
    }

    private fun loadMeta() {
        loadMetaJob?.cancel()
        loadMetaJob = viewModelScope.launch {
            // Metadata timing instrument. Grep anchor: MetaTiming. metaLoadStartMs
            // is read in applyLoadedMeta (always the next step on the
            // meta) to measure addon-meta-ready and total text-ready latency.
            // Logging only.
            metaLoadStartMs = android.os.SystemClock.elapsedRealtime()
            _uiState.update {
                it.copy(
                    isLoading = true,
                    error = null,
                    episodeImdbRatings = emptyMap(),
                    isEpisodeRatingsLoading = false,
                    episodeRatingsError = null,
                    moreLikeThis = emptyList(),
                    moreLikeThisSource = null,
                    collection = emptyList(),
                    collectionName = null,
                    isSharedTrailerOverlayVisible = false,
                    isSharedTrailerLoading = false,
                    sharedTrailerUrl = null,
                    sharedTrailerAudioUrl = null,
                    sharedTrailerErrorMessage = null,
                    selectedSharedTrailer = null,
                    ratingBlock = null,
                    filterBlock = null,
                    filterMayHide = true
                )
            }
            // Spec 64: read before any meta arrives, so applyLoadedMeta's gate and the screen's
            // cast/studio rule always see this load's limit.
            val ratingLimit = activeRatingCap.currentLimit()
            _uiState.update { it.copy(ratingLimit = ratingLimit) }
            filterGate = openFilterGate()
            _uiState.update { it.copy(filterMayHide = filterGate.mayHide) }

            val metaLookupId = tmdbService.metaLookupId(itemId = itemId, itemType = itemType)
            // Update effective content ID as early as possible so watch-progress
            // observers use the canonical (usually IMDB) ID, not the navigation ID.
            if (metaLookupId != itemId) {
                _effectiveContentId.value = metaLookupId
            }
            val preferExternal = layoutPreferenceDataStore.preferExternalMetaAddonDetail.first()

            if (preferExternal) {
                // 1) Try meta addons first
                metaRepository.getMetaFromAllAddons(type = itemType, id = metaLookupId).collect { result ->
                    when (result) {
                        is NetworkResult.Success -> {
                            applyLoadedMeta(result.data)
                        }
                        is NetworkResult.Error -> {
                            // 2) Fallback: try originating addon if meta addons failed
                            val preferred = preferredAddonBaseUrl?.takeIf { it.isNotBlank() }
                            val preferredMeta: Meta? = preferred?.let { baseUrl ->
                                when (val fallbackResult = metaRepository.getMeta(addonBaseUrl = baseUrl, type = itemType, id = metaLookupId)
                                    .first { it !is NetworkResult.Loading }) {
                                    is NetworkResult.Success -> fallbackResult.data
                                    else -> null
                                }
                            }

                            if (preferredMeta != null) {
                                applyLoadedMeta(preferredMeta)
                            } else if (!tryApplyTmdbFallbackMeta()) {
                                val errorMsg = buildMetaLoadErrorMessage(result.message, metaLookupId)
                                _uiState.update { it.copy(isLoading = false, error = errorMsg) }
                            }
                        }
                        NetworkResult.Loading -> {
                            _uiState.update { it.copy(isLoading = true) }
                        }
                    }
                }
            } else {
                // Original: prefer catalog addon
                val preferred = preferredAddonBaseUrl?.takeIf { it.isNotBlank() }
                val preferredMeta: Meta? = preferred?.let { baseUrl ->
                    when (val result = metaRepository.getMeta(addonBaseUrl = baseUrl, type = itemType, id = metaLookupId)
                        .first { it !is NetworkResult.Loading }) {
                        is NetworkResult.Success -> result.data
                        else -> null
                    }
                }

                if (preferredMeta != null) {
                    applyLoadedMeta(preferredMeta)
                } else {
                    metaRepository.getMetaFromAllAddons(
                        type = itemType,
                        id = metaLookupId,
                        alreadyAskedBaseUrl = preferred
                    ).collect { result ->
                        when (result) {
                            is NetworkResult.Success -> applyLoadedMeta(result.data)
                            is NetworkResult.Error -> {
                                if (!tryApplyTmdbFallbackMeta()) {
                                    val errorMsg = buildMetaLoadErrorMessage(result.message, metaLookupId)
                                    _uiState.update { it.copy(isLoading = false, error = errorMsg) }
                                }
                            }
                            NetworkResult.Loading -> {
                                _uiState.update { it.copy(isLoading = true) }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun tryApplyTmdbFallbackMeta(): Boolean {
        val tmdbId = itemId
            .takeIf { it.startsWith("tmdb:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.substringBefore(':')
            ?.toIntOrNull()
            ?: return false
        val type = ContentType.fromString(itemType)
        val settings = tmdbSettingsDataStore.settings.first()
        val enrichment = tmdbMetadataService.fetchEnrichment(
            tmdbId = tmdbId.toString(),
            contentType = type,
            language = settings.language
        ) ?: return false
        val meta = Meta(
            id = itemId,
            type = type,
            rawType = itemType,
            name = enrichment.localizedTitle ?: enrichment.originalTitle
                ?: localizedContext.getString(R.string.detail_tmdb_fallback_title, tmdbId),
            poster = enrichment.poster,
            posterShape = com.nuvio.tv.domain.model.PosterShape.POSTER,
            background = enrichment.backdrop,
            logo = enrichment.logo,
            description = enrichment.description,
            releaseInfo = enrichment.releaseInfo,
            status = enrichment.status,
            imdbRating = null,
            tmdbRating = enrichment.rating?.toFloat(),
            genres = enrichment.genres,
            runtime = enrichment.runtimeMinutes?.toString(),
            director = enrichment.director,
            writer = enrichment.writer,
            cast = enrichment.castMembers.map { it.name },
            castMembers = enrichment.castMembers,
            videos = emptyList(),
            productionCompanies = enrichment.productionCompanies,
            networks = enrichment.networks,
            ageRating = enrichment.ageRating,
            ageRatingDescriptors = enrichment.ageRatingDescriptors,
            country = enrichment.countries?.joinToString(", "),
            awards = null,
            language = enrichment.language,
            links = emptyList(),
            // Honor the TMDB "Trailers" toggle on this synthetic fallback meta
            // (issue #1647), the same gate TrailerService applies to its
            // TMDB->YouTube path; without it the fallback path would smuggle
            // TMDB trailers in unconditionally.
            trailers = if (settings.useTrailers) enrichment.trailers else emptyList()
        )
        applyLoadedMeta(meta, fromTmdbFallback = true)
        return true
    }

    private fun buildMetaLoadErrorMessage(originalMessage: String?, lookupId: String): String {
        val text = localizedContext
        val base = originalMessage ?: text.getString(R.string.error_meta_load_failed)
        return text.getString(R.string.error_meta_load_with_id, base, lookupId)
    }

    /**
     * Render-raw-first (0.8.4-nt1): publishes meta to the UI state only — the
     * part that makes the details screen appear. Split out of applyMeta so the
     * addon meta can be painted immediately, before the progress reads in
     * applyLoadedMeta, then re-published by applyMeta. Side effects run once,
     * on applyMeta below.
     */
    private fun publishMetaToUi(addonMeta: Meta) {
        val meta = addonMeta.withTmdbFacts(tmdbDetailFacts?.takeIf { it.metaId == addonMeta.id }?.facts)
        // Update the effective content ID so watch-progress observers pick up
        // the canonical ID (e.g. IMDB "tt0396375") instead of the navigation ID
        // (which may be "tmdb:13836").  Don't downgrade from an IMDB ID to a
        // less canonical one (e.g. tmdb:) — progress is usually keyed by IMDB.
        if (meta.id.isNotBlank() && meta.id != itemId) {
            val currentIsImdb = _effectiveContentId.value.startsWith("tt")
            val newIsImdb = meta.id.startsWith("tt")
            if (!currentIsImdb || newIsImdb) {
                _effectiveContentId.value = meta.id
            }
        }

        val seasons = meta.videos
            .mapNotNull { it.season }
            .distinct()
            .sorted()
            .ifEmpty {
                // For "other" type content videos lack season/episode numbers.  
                // Treat them as a single virtual season so the episodes UI can display them.
                if (meta.videos.isNotEmpty()) listOf(1) else emptyList()
            }

        val defaultEpisodeSeason = findPreferredDefaultEpisode(meta)?.season
        // Prefer addon-specified default episode season, otherwise first regular season (> 0), fallback to season 0 (specials)
        val selectedSeason = defaultEpisodeSeason
            ?.takeIf { it in seasons }
            ?: seasons.firstOrNull { it > 0 }
            ?: seasons.firstOrNull()
            ?: 1
        val episodesForSeason = getEpisodesForSeason(meta.videos, selectedSeason)

        _uiState.update {
            // If nextToWatch already set a season (from pre-computed remap), prefer it
            // over the default season selection.
            val effectiveSeason = it.nextToWatch?.nextSeason
                ?.takeIf { s -> s in seasons }
                ?: selectedSeason
            val effectiveEpisodes = if (effectiveSeason != selectedSeason) {
                getEpisodesForSeason(meta.videos, effectiveSeason)
            } else {
                episodesForSeason
            }
            it.copy(
                isLoading = false,
                meta = meta,
                seasons = seasons,
                selectedSeason = effectiveSeason,
                episodesForSeason = effectiveEpisodes,
                error = null
            )
        }

    }

    private fun applyMeta(meta: Meta) {
        publishMetaToUi(meta)
        // Calculate next to watch after meta is loaded
        reevaluateSeriesWatchedBadge()
        calculateNextToWatch()

        // Start fetching trailer after meta is loaded
        fetchTrailerUrl()
    }

    /** Metadata timing instrument (grep anchor: MetaTiming). Set in loadMeta. */
    @Volatile
    private var metaLoadStartMs: Long = 0L

    private suspend fun applyLoadedMeta(meta: Meta, fromTmdbFallback: Boolean = false) {
        // MetaTiming: addon meta is in hand here (cache hit or network); this
        // line and META_APPLY bracket the progress reads before applyMeta.
        android.util.Log.i(
            "MetaTiming",
            "META_FETCH ms=${android.os.SystemClock.elapsedRealtime() - metaLoadStartMs} id=${meta.id}"
        )
        // Spec 64 D13: a title outside the rating limit gets the block instead of the page, before
        // anything starts for it (stream prefetch, rows, TMDB facts, trailer). INVARIANT: this
        // must stay the first step here; no test guards the order (no ViewModel harness). Sticky
        // for the load: a later meta emission cannot reopen a blocked title (fail closed, D1).
        // Spec 190: a title its ratings cannot place waits (bounded, loading state up) for MDBList's age first.
        val ratingLimit = _uiState.value.ratingLimit
        val mdbListTier = if (_uiState.value.ratingBlock == null && asksMdbListAge(meta, ratingLimit, fromTmdbFallback)) {
            val askedAtMs = android.os.SystemClock.elapsedRealtime()
            withTimeoutOrNull(MDBLIST_AGE_BUDGET_MS) { mdbListAgeTier.of(meta.id, meta.apiType) }
                // The wait is MDBList's, not the addon's: kept out of MetaTiming, as the filter gate's below.
                .also { metaLoadStartMs += android.os.SystemClock.elapsedRealtime() - askedAtMs }
        } else {
            null
        }
        val block = _uiState.value.ratingBlock
            ?: detailRatingBlock(meta, ratingLimit, fromTmdbFallback, mdbListTier)
        if (block != null) {
            _uiState.update { it.copy(isLoading = false, meta = null, error = null, ratingBlock = block) }
            return
        }
        // Spec 117 P8: then the content filters, likewise before anything starts and sticky for the load.
        // May wait (up to 8 s) for the title's TMDB tags; the loading state stays up meanwhile.
        val gateStartMs = android.os.SystemClock.elapsedRealtime()
        val filterBlock = _uiState.value.filterBlock ?: filterGate.judge(meta, titleTagLookup)
        // The tag wait is the filter's, not the addon's: kept out of MetaTiming and the metadata health record.
        metaLoadStartMs += android.os.SystemClock.elapsedRealtime() - gateStartMs
        if (filterBlock != null) {
            _uiState.update { it.copy(isLoading = false, meta = null, error = null, filterBlock = filterBlock) }
            return
        }
        // nt4: fire the stream prefetch off the meta NOW, before the progress
        // reads below. The play target is already determined here (a movie's id,
        // or the series nextToWatch computed from the addon episode list), so this
        // is the same target the post-applyMeta observer would compute, sooner -
        // giving the prewarm more head start to complete before the press. The
        // observer's later fire dedups on lastStreamPrefetchKey, so this does not
        // double-scrape.
        launchEarlyStreamPrefetch(meta)
        // Fire all independent async jobs immediately — they run in parallel. Under a rating
        // limit there is no More like this (Spec 64 D11: TMDB titles carry no US rating).
        if (ratingLimit == null) loadMoreLikeThisAsync(meta)
        // Render-raw-first (0.8.4-nt1): paint the meta NOW so the details screen
        // appears immediately; applyMeta below re-publishes it and runs the side
        // effects once.
        publishMetaToUi(meta)
        loadTmdbDetailsIfEnabled(meta, loadCollection = ratingLimit == null)

        // Pre-compute nextToWatch before applyMeta so the PlayButton text is stable
        // from the first composition — prevents focus invalidation from late recomposition.
        updateNextToWatch(computeNextToWatchFromStore(meta))

        android.util.Log.i(
            "MetaTiming",
            "META_APPLY total_ms=${android.os.SystemClock.elapsedRealtime() - metaLoadStartMs}"
        )
        viewModelScope.launch {
            healthStore.record(
                AddonHealthStore.METADATA_KEY,
                HealthOutcome.SUCCESS,
                android.os.SystemClock.elapsedRealtime() - metaLoadStartMs
            )
        }
        // 0.8.4 merge (#3): first paint stays fast (above); after it, wait up to
        // 150 ms for a non-empty local progress map, then re-read and refine
        // nextToWatch, so progress that lands in local storage just after first
        // paint replaces a stale "Play S1E1" with "Resume". There is no
        // remote-loaded wait. updateNextToWatch no-ops when the value is unchanged.
        // Launched (and tracked) before applyMeta so calculateNextToWatch's
        // empty-state guard already covers applyMeta's own recompute; a newer
        // meta supersedes an older refine.
        refineNextToWatchJob?.cancel()
        refineNextToWatchJob = viewModelScope.launch {
            val cid = _effectiveContentId.value
            val refreshedProgress = withTimeoutOrNull(150L) {
                watchProgressRepository.getAllEpisodeProgress(cid).first { it.isNotEmpty() }
            } ?: watchProgressRepository.getAllEpisodeProgress(cid).first()
            val refreshedWatched = watchedItemsPreferences
                .getWatchedEpisodesForContent(cid)
                .first()
            val refined = computeNextToWatch(meta, refreshedProgress, refreshedWatched)
            updateNextToWatch(refined)
        }
        applyMeta(meta)
        loadEpisodeRatingsAsync(meta)
    }

    /**
     * Spec 117 P8: the active profile's content filter for this load, with the name its messages use
     * (the previewed profile's while the primary previews). A broken pack file (a build defect,
     * PackFileTest) checks nothing, so every title reads "Couldn't check this title" (fails closed).
     */
    private suspend fun openFilterGate(): DetailFilterGate {
        val active = try {
            activeContentFilter.current()
        } catch (e: IOException) {
            return brokenFilterGate(e)
        } catch (e: IllegalArgumentException) {
            return brokenFilterGate(e)
        }
        return DetailFilterGate.of(active, profileNameOf(active?.previewProfileId))
    }

    private suspend fun brokenFilterGate(e: Exception): DetailFilterGate {
        Log.w(TAG, "Content filter unreadable, titles unchecked: ${e.javaClass.simpleName}")
        return DetailFilterGate.broken(profileNameOf(null))
    }

    /** Profile [profileId]'s name, else the active profile's; null when unreadable. */
    private suspend fun profileNameOf(profileId: Int?): String? =
        (profileId ?: profileDataStore.activeProfileIdOrNull())?.let { profileDataStore.profileNameOrNull(it) }

    /**
     * More like this: the tracker's list (Simkl's, Spec 106 S4b; WeTrakr's, Spec 166 W3b) when it is the profile's
     * effective source (E6/A6; TMDB's switch governs TMDB only), falling back to TMDB's when it has nothing; else TMDB's,
     * behind its switch. TMDB is asked only then, so a tracker source never adds a request (Spec 166 D19).
     */
    private fun loadMoreLikeThisAsync(meta: Meta) {
        moreLikeThisJob?.cancel()
        moreLikeThisJob = viewModelScope.launch {
            // The tracker unreachable, refused or slow -> empty (then TMDB's list); cancellation rethrown (KT-CONC-03).
            val fromTracker = detailSimklRelated.load(meta)
            val shown = fromTracker?.items?.let { shownRelated(it) }.orEmpty()
            if (fromTracker != null && shown.isNotEmpty()) {
                publishMoreLikeThis(meta, shown, fromTracker.source)
                return@launch
            }
            val settings = tmdbSettingsDataStore.settings.first()
            val tmdbId = if (shouldLoadMoreLikeThis(settings)) resolveTmdbIdFor(meta) else null
            if (tmdbId.isNullOrBlank()) {
                publishMoreLikeThis(meta, emptyList(), MoreLikeThisSource.TMDB)
                return@launch
            }

            // The service owns the guarantee: failure -> empty list, cancellation rethrown (KT-CONC-03).
            val rawRecommendations = tmdbMetadataService.fetchMoreLikeThis(
                tmdbId = tmdbId,
                contentType = resolveTmdbContentType(meta),
                language = settings.language
            )
            publishMoreLikeThis(meta, shownRelated(rawRecommendations), MoreLikeThisSource.TMDB)
        }
    }

    /** Unreleased titles out when that setting is on, then the content filter (Spec 117). */
    private suspend fun shownRelated(items: List<MetaPreview>): List<MetaPreview> {
        val released = if (hideUnreleasedContent) {
            val today = LocalDate.now()
            items.filterNot { it.isUnreleased(today) }
        } else {
            items
        }
        return filterDetailRow(released, contentFilter::open)
    }

    /** The row for [meta], unless another title opened meanwhile; no source label on an empty row. */
    private fun publishMoreLikeThis(meta: Meta, items: List<MetaPreview>, source: MoreLikeThisSource) {
        _uiState.update { state ->
            if (state.meta == null || state.meta.id == meta.id) {
                state.copy(moreLikeThis = items, moreLikeThisSource = source.takeIf { items.isNotEmpty() })
            } else {
                state
            }
        }
    }

    private fun shouldLoadMoreLikeThis(settings: TmdbSettings): Boolean {
        return settings.enabled && settings.useMoreLikeThis
    }

    /**
     * Behind the TMDB master flag: the facts addon metas lack (Spec 26e: studios/networks,
     * original title, TMDB score and votes, the local certification), filled only where
     * the addon meta is empty, then the franchise/collection row (plus the Collections
     * toggle; series have no TMDB collection). The facts fetch caches the movie's
     * collection ref, so the row costs no second details request. Settings are read
     * inside the job so the render path never waits on them.
     */
    private fun loadTmdbDetailsIfEnabled(meta: Meta, loadCollection: Boolean) {
        tmdbDetailsJob?.cancel()
        tmdbDetailsJob = viewModelScope.launch {
            val settings = tmdbSettingsDataStore.settings.first()
            if (!settings.enabled) {
                tmdbDetailFacts = null
                return@launch
            }
            val tmdbContentType = resolveTmdbContentType(meta)
            val tmdbId = resolveTmdbIdFor(meta) ?: return@launch
            tmdbMetadataService.fetchDetailFacts(
                tmdbId = tmdbId,
                contentType = tmdbContentType,
                language = settings.language
            )?.let { facts ->
                tmdbDetailFacts = TmdbFactsFor(meta.id, facts)
                _uiState.update { state ->
                    val shown = state.meta
                    if (shown == null || shown.id != meta.id) state else state.copy(meta = shown.withTmdbFacts(facts))
                }
            }
            // [loadCollection] false under a rating limit (Spec 64 D11), as for More like this.
            if (settings.useCollections && loadCollection) {
                loadTmdbCollection(tmdbId, tmdbContentType, settings.language)
            }
        }
    }

    private suspend fun loadTmdbCollection(tmdbId: String, tmdbContentType: ContentType, language: String) {
        val collectionRef = tmdbMetadataService.fetchCollectionRef(
            tmdbId = tmdbId,
            contentType = tmdbContentType,
            language = language
        ) ?: return

        // The service owns the guarantee: failure -> empty list, cancellation rethrown (KT-CONC-03).
        val items = tmdbMetadataService.fetchMovieCollection(
            collectionId = collectionRef.id,
            language = language
        )

        val released = if (hideUnreleasedContent) {
            val today = LocalDate.now()
            items.filterNot { it.isUnreleased(today) }
        } else {
            items
        }
        val filteredItems = filterDetailRow(released, contentFilter::open)

        _uiState.update { state ->
            state.copy(collection = filteredItems, collectionName = collectionRef.name)
        }
    }

    private fun loadEpisodeRatingsAsync(meta: Meta) {
        episodeRatingsJob?.cancel()

        if (!meta.isSeriesApiType()) {
            _uiState.update {
                it.copy(
                    episodeImdbRatings = emptyMap(),
                    isEpisodeRatingsLoading = false,
                    episodeRatingsError = null
                )
            }
            return
        }

        episodeRatingsJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    episodeImdbRatings = emptyMap(),
                    isEpisodeRatingsLoading = true,
                    episodeRatingsError = null
                )
            }

            // Ratings the addon supplied on meta.videos[].rating. The repository below
            // still wins wherever it has an entry.
            val addonRatings: Map<Pair<Int, Int>, Double> = meta.videos.mapNotNull { video ->
                val season = video.season ?: return@mapNotNull null
                val episode = video.episode ?: return@mapNotNull null
                val rating = video.rating ?: return@mapNotNull null
                (season to episode) to rating
            }.toMap()

            try {
                val tmdbContentType = resolveTmdbContentType(meta)
                if (tmdbContentType !in listOf(ContentType.SERIES, ContentType.TV)) {
                    _uiState.update {
                        it.copy(
                            episodeImdbRatings = addonRatings,
                            isEpisodeRatingsLoading = false,
                            episodeRatingsError = null
                        )
                    }
                    return@launch
                }

                val tmdbId = resolveTmdbIdFor(meta)?.toIntOrNull()

                // Ratings come from SeriesGraph alone, which needs a TMDB id.
                if (tmdbId == null) {
                    _uiState.update { state ->
                        if (state.meta == null || state.meta.id != meta.id) {
                            state
                        } else {
                            state.copy(
                                episodeImdbRatings = addonRatings,
                                isEpisodeRatingsLoading = false,
                                episodeRatingsError = if (addonRatings.isEmpty()) {
                                    localizedContext.getString(R.string.ratings_unavailable)
                                } else {
                                    null
                                }
                            )
                        }
                    }
                    return@launch
                }

                val ratings = imdbEpisodeRatingsRepository.getEpisodeRatings(tmdbId = tmdbId)

                _uiState.update { state ->
                    if (state.meta == null || state.meta.id != meta.id) {
                        state
                    } else {
                        state.copy(
                            episodeImdbRatings = addonRatings + ratings,
                            isEpisodeRatingsLoading = false,
                            episodeRatingsError = null
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Failed to load episode ratings for ${meta.id}: ${error.message}")
                _uiState.update { state ->
                    if (state.meta == null || state.meta.id != meta.id) {
                        state
                    } else {
                        state.copy(
                            episodeImdbRatings = addonRatings,
                            isEpisodeRatingsLoading = false,
                            episodeRatingsError = if (addonRatings.isEmpty()) {
                                localizedContext.getString(R.string.ratings_load_error)
                            } else {
                                null
                            }
                        )
                    }
                }
            }
        }
    }

    /** TMDB id for [meta], falling back to the navigation id when the meta id resolves none. */
    private suspend fun resolveTmdbIdFor(meta: Meta): String? =
        tmdbService.ensureTmdbId(meta.id, resolveTmdbContentType(meta).toApiString())
            ?: tmdbService.ensureTmdbId(itemId, itemType)

    private fun resolveTmdbContentType(meta: Meta): ContentType {
        val fromRoute = parseApiTypeToContentType(itemType)
        if (fromRoute != null) return fromRoute

        val fromMetaApi = parseApiTypeToContentType(meta.apiType)
        if (fromMetaApi != null) return fromMetaApi

        return when (meta.type) {
            ContentType.SERIES, ContentType.TV -> ContentType.SERIES
            ContentType.MOVIE -> ContentType.MOVIE
            else -> ContentType.MOVIE
        }
    }

    private fun parseApiTypeToContentType(apiType: String?): ContentType? {
        val normalized = apiType?.trim()?.lowercase().orEmpty()
        return when (normalized) {
            "movie", "film" -> ContentType.MOVIE
            "series", "tv", "show", "tvshow" -> ContentType.SERIES
            else -> null
        }
    }

    private fun selectSeason(season: Int) {
        val meta = _uiState.value.meta ?: return
        val episodes = getEpisodesForSeason(meta.videos, season)
        _uiState.update {
            it.copy(
                selectedSeason = season,
                episodesForSeason = episodes
            )
        }
    }

    private fun getEpisodesForSeason(videos: List<Video>, season: Int): List<Video> {
        val filtered = videos.filter { it.season == season }
        if (filtered.isNotEmpty()) return filtered.sortedBy { it.episode }
        // Fallback: if no videos match the season (e.g. "other" type with
        // null seasons), return all videos with synthetic season/episode
        // numbers so the episode UI can track watched state.
        if (videos.isNotEmpty() && videos.all { it.season == null }) {
            return videos.mapIndexed { index, video ->
                video.copy(season = 1, episode = index + 1)
            }
        }
        return emptyList()
    }

    private fun reevaluateSeriesWatchedBadge() {
        val contentId = _effectiveContentId.value
        val meta = _uiState.value.meta ?: return
        val isSeries = meta.apiType.equals("series", ignoreCase = true) ||
            meta.apiType.equals("tv", ignoreCase = true)
        if (!isSeries) return

        val episodes = meta.watchableEpisodes()
        if (episodes.isEmpty()) return

        val state = _uiState.value
        val allWatched = episodes.all { video ->
            isEpisodeWatched(state.episodeProgressMap, state.watchedEpisodes, video.season!!, video.episode!!)
        }

        val allIds = buildSet {
            add(contentId)
            meta.id.takeIf { it.isNotBlank() && it != contentId }?.let { add(it) }
            itemId.takeIf { it.isNotBlank() && it != contentId }?.let { add(it) }
        }
        watchedSeriesStateHolder.setSeriesFullyWatched(allIds, fullyWatched = allWatched)
    }

    private fun calculateNextToWatch() {
        val meta = _uiState.value.meta ?: return
        val progressMap = _uiState.value.episodeProgressMap
        val watchedEpisodes = _uiState.value.watchedEpisodes
        // 0.8.4 merge (#3) / L5-79: see shouldKeepPrecomputedNextToWatch.
        if (shouldKeepPrecomputedNextToWatch(
                refineInFlight = refineNextToWatchJob?.isActive == true,
                progressMap = progressMap,
                watchedEpisodes = watchedEpisodes,
                hasNextToWatch = _uiState.value.nextToWatch != null
            )
        ) {
            return
        }
        nextToWatchJob?.cancel()

        nextToWatchJob = viewModelScope.launch {
            val nextToWatch = computeNextToWatch(meta, progressMap, watchedEpisodes)
            updateNextToWatch(nextToWatch)
        }
    }

    private suspend fun computeNextToWatch(
        meta: Meta,
        progressMap: Map<Pair<Int, Int>, WatchProgress> = emptyMap(),
        watchedEpisodes: Set<Pair<Int, Int>> = emptySet()
    ): NextToWatch {
        if (!meta.isSeriesApiType()) {
            val progress = watchProgressRepository.getProgress(_effectiveContentId.value).first()
            return if (progress != null && progress.canResume()) {
                NextToWatch(
                    watchProgress = progress,
                    isResume = true,
                    nextVideoId = meta.id,
                    nextSeason = null,
                    nextEpisode = null,
                    displayText = localizedContext.getString(R.string.detail_btn_resume)
                )
            } else {
                NextToWatch(
                    watchProgress = null,
                    isResume = false,
                    nextVideoId = meta.id,
                    nextSeason = null,
                    nextEpisode = null,
                    displayText = localizedContext.getString(R.string.detail_btn_play)
                )
            }
        }

        val listedEpisodes = meta.videos.filter { it.season != null && it.episode != null }
        val allEpisodes = listedEpisodes
            .filter { it.available != false }
            .sortedWith(compareBy({ it.season }, { it.episode }))

        if (allEpisodes.isEmpty()) {
            return NextToWatch(
                watchProgress = null,
                isResume = false,
                nextVideoId = meta.id,
                nextSeason = null,
                nextEpisode = null,
                displayText = localizedContext.getString(R.string.detail_btn_play)
            )
        }

        val nonSpecialEpisodes = allEpisodes.filter { (it.season ?: 0) > 0 }
        val episodePool = if (nonSpecialEpisodes.isNotEmpty()) nonSpecialEpisodes else allEpisodes
        val useFurthestEpisode = layoutPreferenceDataStore.nextUpFromFurthestEpisode.first()
        val latestSeriesProgress = if (useFurthestEpisode) {
            // When using furthest episode mode, consider both progressMap entries
            // AND watchedEpisodes (batch marks) to find the furthest watched episode.
            val furthestFromProgress = progressMap.values
                .filter { it.isCompleted() || it.canResume() }
                .maxWithOrNull(
                    compareBy<WatchProgress> { it.season ?: 0 }
                        .thenBy { it.episode ?: 0 }
                )
            val furthestFromWatched = watchedEpisodes
                .maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
                ?.let { (s, e) ->
                    // Only use watchedEpisodes entry if it's further than progressMap
                    val progressFurthest = furthestFromProgress?.let { (it.season ?: 0) to (it.episode ?: 0) }
                    if (progressFurthest == null || s > progressFurthest.first || (s == progressFurthest.first && e > progressFurthest.second)) {
                        episodePool.firstOrNull { it.season == s && it.episode == e }?.let { video ->
                            syntheticCompletedProgress(video, lastWatched = System.currentTimeMillis())
                        }
                    } else null
                }
            furthestFromWatched ?: furthestFromProgress
        } else {
            progressMap.values
                .sortedWith(
                    compareByDescending<WatchProgress> { it.lastWatched }
                        .thenByDescending { it.season ?: 0 }
                        .thenByDescending { it.episode ?: 0 }
                )
                .firstOrNull()
        }
        val effectiveLatestProgress = latestSeriesProgress ?: run {
            if (watchedEpisodes.isEmpty()) null
            else {
                val watchedWithTimestamps = watchedItemsPreferences
                    .getWatchedEpisodesWithTimestamps(_effectiveContentId.value)
                    .first()
                val highest = watchedWithTimestamps.entries
                    .maxWithOrNull(compareBy<Map.Entry<Pair<Int, Int>, Long>> { it.value }
                        .thenBy { it.key.first }
                        .thenBy { it.key.second })
                highest?.let { (key, watchedAt) ->
                    val (s, e) = key
                    episodePool.firstOrNull { it.season == s && it.episode == e }?.let { video ->
                        syntheticCompletedProgress(video, lastWatched = watchedAt)
                    }
                }
            }
        }
        val defaultEpisode = findPreferredDefaultEpisode(meta)?.takeIf { preferred ->
            episodePool.any { it.id == preferred.id }
        }

        return buildNextToWatchFromLatestProgress(
            context = localizedContext,
            latestProgress = effectiveLatestProgress,
            episodes = episodePool,
            isAired = listedEpisodes.airedRule(),
            fallbackProgressMap = progressMap,
            watchedEpisodes = watchedEpisodes,
            metaId = meta.id,
            defaultEpisode = defaultEpisode,
            isRewatchMode = !useFurthestEpisode
        )
    }

    /** Completed-progress stand-in for a watched-set entry, so it can anchor next-to-watch. */
    private fun syntheticCompletedProgress(video: Video, lastWatched: Long): WatchProgress =
        WatchProgress(
            contentId = _effectiveContentId.value,
            contentType = "series",
            name = "",
            poster = null, backdrop = null, logo = null,
            videoId = video.id,
            season = video.season,
            episode = video.episode,
            episodeTitle = video.title,
            position = 1L, duration = 1L,
            lastWatched = lastWatched,
            progressPercent = 100f
        )

    /** Next-to-watch for [meta] from the stored progress and watched sets (not the observed UI state). */
    private suspend fun computeNextToWatchFromStore(meta: Meta): NextToWatch {
        val progressMap = watchProgressRepository
            .getAllEpisodeProgress(_effectiveContentId.value)
            .first()
        val watchedEpisodes = watchedItemsPreferences
            .getWatchedEpisodesForContent(_effectiveContentId.value)
            .first()
        return computeNextToWatch(meta, progressMap, watchedEpisodes)
    }

    private fun findPreferredDefaultEpisode(meta: Meta): Video? {
        val defaultVideoId = meta.behaviorHints?.defaultVideoId ?: return null
        return meta.videos.firstOrNull { it.id == defaultVideoId && it.available != false }
    }

    private fun toggleLibrary() {
        if (_uiState.value.defaultLibraryTogglePending) return
        val meta = _uiState.value.meta ?: return
        viewModelScope.launch {
            if (detailSimklLists.isLibrarySource()) return@launch openSimklPicker(meta)
            val input = meta.toLibraryEntryInput()
            val wasInLibrary = _uiState.value.isInLibrary
            _uiState.update { it.copy(defaultLibraryTogglePending = true) }
            runCatching {
                libraryRepository.toggleDefault(input)
            }.onSuccess {
                _uiState.update { it.copy(defaultLibraryTogglePending = false) }
                val message = if (wasInLibrary) {
                    localizedContext.getString(R.string.detail_removed_from_library)
                } else {
                    localizedContext.getString(R.string.detail_added_to_library)
                }
                showMessage(message)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update { it.copy(defaultLibraryTogglePending = false) }
                showMessage(
                    message = error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_update_library_failed),
                    isError = true
                )
            }
        }
    }

    /**
     * Spec 106 D2, F1/F2: Simkl (or WeTrakr, Spec 166 W2b) as the Library source opens its list picker on what this TV
     * shows (no call); Simkl's link back fills in when Simkl answers (once per page). A pick closes it and writes.
     */
    private suspend fun openSimklPicker(meta: Meta) {
        val input = meta.toLibraryEntryInput()
        val known = simklPageAddress?.takeIf { it.first == input.itemId }?.second
        val picker = try {
            detailSimklLists.picker(input)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            showMessage(error.message ?: localizedContext.getString(R.string.detail_error_update_library_failed), isError = true)
            return
        } ?: return
        _uiState.update { it.copy(simklPicker = picker.copy(pageAddress = known)) }
        if (known != null || picker.isWeTrakr) return
        // Network failures come back as null; anything else only costs the link line.
        val address = try {
            detailSimklLists.pageAddress(input)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        } ?: return
        simklPageAddress = input.itemId to address
        _uiState.update { state -> state.copy(simklPicker = state.simklPicker?.copy(pageAddress = address)) }
    }

    /** F3: closes the picker, then "Added to"/"Moved to" the list; OK on the current list only closes it. */
    private fun pickSimklList(list: TrackingListStatus) {
        val picker = _uiState.value.simklPicker ?: return
        _uiState.update { it.copy(simklPicker = null) }
        if (list == picker.listing.list || !picker.isPickable(list)) return
        simklWrite { input ->
            val before = detailSimklLists.move(picker, input, list)
            val name = libraryTrackerListLabel(localizedContext, list, picker.tracker)
            val message = when {
                picker.isWeTrakr -> if (before == null) R.string.detail_wetrakr_added else R.string.detail_wetrakr_moved
                else -> if (before == null) R.string.detail_simkl_added else R.string.detail_simkl_moved
            }
            showMessage(localizedContext.getString(message, name))
        }
    }

    /**
     * F1b: asks first when the removal would lose something (Simkl: unless it lists the title twice, which refuses anyway;
     * WeTrakr: when it deletes plays, D13).
     */
    private fun removeFromSimkl() {
        val picker = _uiState.value.simklPicker ?: return
        if (picker.removalNeedsConfirm) {
            _uiState.update { it.copy(simklPicker = picker.copy(confirmingRemoval = true)) }
            return
        }
        sendSimklRemoval(picker, agreed = null)
    }

    private fun confirmSimklRemoval() {
        val picker = _uiState.value.simklPicker?.takeIf { it.confirmingRemoval } ?: return
        sendSimklRemoval(picker, agreed = picker.listing, agreedWeTrakr = picker.weTrakr)
    }

    /** Removal refused because the tracker now holds more than was agreed: the confirm shows again with what it holds now. */
    private fun sendSimklRemoval(picker: SimklListPickerUi, agreed: SimklListing?, agreedWeTrakr: WeTrakrListing? = null) {
        _uiState.update { it.copy(simklPicker = null) }
        simklWrite(
            onRefused = { error ->
                when (error) {
                    is SimklRemovalNeedsConfirmException -> {
                        _uiState.update {
                            it.copy(simklPicker = picker.copy(listing = error.listing, confirmingRemoval = true, focusRemove = false))
                        }
                        true
                    }
                    is WeTrakrRemovalNeedsConfirmException -> {
                        _uiState.update {
                            it.copy(
                                simklPicker = weTrakrPickerUi(picker.isMovie, error.listing, picker)
                                    .copy(confirmingRemoval = true, focusRemove = false)
                            )
                        }
                        true
                    }
                    is SimklDuplicateEntriesException -> {
                        showMessage(localizedContext.getString(R.string.detail_simkl_remove_duplicate), isError = true)
                        true
                    }
                    // Off its list, plays kept (the `remove/all` call failed): say so, not "nothing changed" (450955cc Q2).
                    is WeTrakrHistoryNotRemovedException -> {
                        showMessage(localizedContext.getString(R.string.detail_wetrakr_remove_history_failed), isError = true)
                        true
                    }
                    else -> false
                }
            }
        ) { input ->
            if (picker.isWeTrakr) {
                detailSimklLists.removeFromWeTrakr(input, agreedWeTrakr)
                showMessage(localizedContext.getString(R.string.detail_wetrakr_removed))
            } else {
                detailSimklLists.remove(input, agreed)
                showMessage(localizedContext.getString(R.string.detail_simkl_removed))
            }
        }
    }

    /**
     * One Simkl list write, one at a time (the Library button's pending flag). A failure [onRefused] does not handle
     * shows the detail page's error message; nothing changed.
     */
    private fun simklWrite(onRefused: (Exception) -> Boolean = { false }, write: suspend (LibraryEntryInput) -> Unit) {
        if (_uiState.value.defaultLibraryTogglePending) return
        val meta = _uiState.value.meta ?: return
        _uiState.update { it.copy(defaultLibraryTogglePending = true) }
        viewModelScope.launch {
            try {
                write(meta.toLibraryEntryInput())
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (!onRefused(error)) {
                    showMessage(error.message ?: localizedContext.getString(R.string.detail_error_update_library_failed), isError = true)
                }
            } finally {
                _uiState.update { it.copy(defaultLibraryTogglePending = false) }
            }
        }
    }

    /**
     * Spec 105 S3b: the page's MDBList state follows the loaded title (key session, watchlist, pause). Membership is read
     * once per session (each working key: connect, reconnect or a key replaced in place); a new session drops what the
     * old one knew ([DetailMdbListUi.withLive]).
     */
    private fun observeMdbListLists() {
        viewModelScope.launch {
            _uiState.map { state -> state.meta?.let { it.id to it.apiType } }
                .distinctUntilChanged()
                .flatMapLatest { key ->
                    val input = _uiState.value.meta?.takeIf { key != null }?.toLibraryEntryInput()
                    if (input == null) flowOf(null) else detailMdbListLists.observe(input).map { input to it }
                }
                .collect { pair ->
                    val (input, live) = pair ?: (null to DetailMdbListLive())
                    val newSession = live.session != _uiState.value.mdbList.live.session
                    _uiState.update { state -> state.copy(mdbList = state.mdbList.withLive(live)) }
                    if (newSession) {
                        mdbListMembershipJob?.cancel()
                        if (live.connected && input != null) loadMdbListMembership(input, live.session)
                    }
                }
        }
    }

    /**
     * Spec 105 S4 C1: the line's sources follow the profile's switch, sources and key (the skeleton reserves the line
     * before the title loads); each title's scores load once (the cache, else one call), and again only after a
     * failure, when the sources change ([DetailMdbListRatingsUi.loaded]). A failure, the daily pause or no scores leaves the line empty (D1: the facts
     * line keeps its IMDb then).
     */
    private fun observeMdbListRatings() {
        viewModelScope.launch {
            combine(
                detailMdbListRatings.sources(),
                _uiState.map { state -> state.meta?.let { it.id to it.apiType } }.distinctUntilChanged()
            ) { sources, titleKey -> sources to titleKey }
                .collectLatest { (sources, titleKey) ->
                    _uiState.update { it.copy(mdbListRatings = it.mdbListRatings.withSources(sources, titleKey)) }
                    if (sources.isEmpty() || titleKey == null || _uiState.value.mdbListRatings.loaded) return@collectLatest
                    val scores = try {
                        detailMdbListRatings.scores(titleKey.first, titleKey.second)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        Log.w(TAG, "MDBList ratings unavailable: ${error.javaClass.simpleName}")
                        return@collectLatest
                    }
                    _uiState.update { it.copy(mdbListRatings = it.mdbListRatings.withScores(titleKey, scores)) }
                }
        }
    }

    private var mdbListMembershipJob: Job? = null

    private fun loadMdbListMembership(input: LibraryEntryInput, session: Long) {
        mdbListMembershipJob = viewModelScope.launch {
            val membership = try {
                detailMdbListLists.membership(input)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "MDBList membership unavailable: ${error.javaClass.simpleName}")
                return@launch
            }
            _uiState.update { it.copy(mdbList = it.mdbList.withLoadedMembership(session, membership)) }
        }
    }

    /**
     * Spec 166 W3d: the page's WeTrakr connection follows the loaded title and the profile's sign-in. Each connect is a
     * new session; a disconnect or a new session drops the open panel's read (it belonged to the old grant).
     */
    private fun observeWeTrakrLists() {
        viewModelScope.launch {
            _uiState.map { state -> state.meta?.let { it.id to it.apiType } }
                .distinctUntilChanged()
                .flatMapLatest { key ->
                    val input = _uiState.value.meta?.takeIf { key != null }?.toLibraryEntryInput()
                    if (input == null) flowOf(null) else detailWeTrakrLists.connection(input)
                }
                .collect { connection ->
                    val session = if (connection != null) ++weTrakrListsSessions else 0L
                    _uiState.update { state ->
                        if (state.weTrakrLists.session == session) state
                        else state.copy(weTrakrLists = DetailWeTrakrListsUi(session))
                    }
                }
        }
    }

    private var weTrakrListsSessions = 0L
    private var listsPanelOpening = false

    /** A Lists panel section's open-time toast; [order] = the section's place in the panel. */
    private class ListsPanelNotice(val order: Int, val text: String, val isError: Boolean)

    /**
     * The Lists button: every connected section loads at once (MDBList C3, WeTrakr F4) and the panel opens when both
     * are done, so a late section never moves focus; a section that fails stays out, and with none loaded no panel
     * opens. Their toasts show together once both are done (one slot: shown one by one, the first would be lost).
     */
    private fun openListsPanel() {
        val state = _uiState.value
        val meta = state.meta ?: return
        val mdbListSession = state.mdbList.live.session
        val weTrakrSession = state.weTrakrLists.session
        if (listsPanelOpening || state.mdbList.panel != null || state.weTrakrLists.panel != null) return
        if (mdbListSession == 0L && weTrakrSession == 0L) return
        listsPanelOpening = true
        val input = meta.toLibraryEntryInput()
        viewModelScope.launch {
            try {
                coroutineScope {
                    val notices = java.util.concurrent.ConcurrentLinkedQueue<ListsPanelNotice>()
                    val mdbList = if (mdbListSession != 0L) async { loadMdbListPanel(input, mdbListSession, notices::add) } else null
                    val weTrakr = if (weTrakrSession != 0L) async { loadWeTrakrPanel(input, notices::add) } else null
                    val mdbListPanel = mdbList?.await()
                    val weTrakrRead = weTrakr?.await()
                    // MDBList's first, as the sections stand.
                    val shown = notices.sortedBy { it.order }
                    if (shown.isNotEmpty()) showMessage(shown.joinToString("\n") { it.text }, isError = shown.any { it.isError })
                    _uiState.update { current ->
                        val mdbListUi = current.mdbList
                        val weTrakrUi = current.weTrakrLists
                        current.copy(
                            mdbList = if (mdbListPanel == null || mdbListUi.live.session != mdbListSession || mdbListUi.membership == null) {
                                mdbListUi
                            } else {
                                mdbListUi.copy(panel = mdbListPanel)
                            },
                            weTrakrLists = if (weTrakrRead == null || weTrakrUi.session != weTrakrSession) weTrakrUi
                                else weTrakrUi.copy(panel = weTrakrRead)
                        )
                    }
                }
            } finally {
                listsPanelOpening = false
            }
        }
    }

    /**
     * C3: the lists and the title's membership; either missing = D22's toast and null. The page's own membership read is
     * awaited first, so an open never sends a second one while it runs.
     */
    private suspend fun loadMdbListPanel(
        input: LibraryEntryInput,
        session: Long,
        notify: (ListsPanelNotice) -> Unit
    ): MdbListPanelUi? = try {
        mdbListMembershipJob?.join()
        if (_uiState.value.mdbList.membership == null) {
            val membership = detailMdbListLists.membership(input)
            _uiState.update { it.copy(mdbList = it.mdbList.withLoadedMembership(session, membership)) }
        }
        MdbListPanelUi(detailMdbListLists.panelLists(input), detailMdbListLists.watchlistIsLibrary())
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        Log.w(TAG, "MDBList lists unavailable: ${error.javaClass.simpleName}")
        notify(ListsPanelNotice(0, localizedContext.getString(R.string.detail_mdblist_load_failed), isError = true))
        null
    }

    /**
     * F4: the own lists and which hold the title, in one read; a failure (offline, paused, key off, a title WeTrakr does
     * not know) gives its toast and null. No own list = a toast instead of an empty section (D22 Q3).
     */
    private suspend fun loadWeTrakrPanel(input: LibraryEntryInput, notify: (ListsPanelNotice) -> Unit): WeTrakrListsRead? {
        val read = try {
            detailWeTrakrLists.read(input)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "WeTrakr lists unavailable: ${error.javaClass.simpleName}")
            notify(ListsPanelNotice(1, localizedContext.getString(R.string.detail_wetrakr_lists_load_failed), isError = true))
            return null
        }
        if (read.lists.isEmpty()) {
            notify(ListsPanelNotice(1, localizedContext.getString(R.string.detail_wetrakr_no_lists), isError = false))
            return null
        }
        return read
    }

    /**
     * F4's OK on a WeTrakr list: one write; the check and the count flip when WeTrakr confirms. F5: a full list (`420`)
     * or a VIP-only refusal (`426`) changes nothing and says so in amber; any other failure keeps the check and names
     * the list.
     */
    private fun toggleWeTrakrList(listId: Long) {
        val state = _uiState.value.weTrakrLists
        val read = state.panel ?: return
        if (listId in state.pending) return
        val list = read.lists.firstOrNull { it.id == listId } ?: return
        val on = listId !in read.membership
        val session = state.session
        _uiState.update { it.copy(weTrakrLists = it.weTrakrLists.copy(pending = it.weTrakrLists.pending + listId)) }
        viewModelScope.launch {
            try {
                detailWeTrakrLists.setOnList(read, listId, on)
                _uiState.update { it.copy(weTrakrLists = it.weTrakrLists.withListChange(session, listId, on)) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "WeTrakr list write failed: ${error.javaClass.simpleName}")
                when ((error as? WeTrakrApiException)?.status) {
                    420 -> showMessage(
                        localizedContext.getString(R.string.detail_wetrakr_list_full, list.name, list.itemLimit ?: WETRAKR_FREE_LIST_ITEMS),
                        isWarning = true
                    )
                    426 -> showMessage(localizedContext.getString(R.string.detail_wetrakr_vip_required), isWarning = true)
                    else -> showMessage(localizedContext.getString(R.string.detail_mdblist_update_failed, list.name), isError = true)
                }
            } finally {
                // A new session started with nothing pending: its own write of the same list must stay guarded.
                _uiState.update {
                    if (it.weTrakrLists.session != session) it
                    else it.copy(weTrakrLists = it.weTrakrLists.copy(pending = it.weTrakrLists.pending - listId))
                }
            }
        }
    }

    /**
     * C3's OK on a row: one write; the check flips when MDBList confirms (the watchlist through S3a's view, a list here,
     * with its count). Paused (D5) or already running: nothing. A failure keeps the check and names the list.
     */
    private fun toggleMdbListRow(rowId: Long) {
        val meta = _uiState.value.meta ?: return
        val state = _uiState.value.mdbList
        val panel = state.panel ?: return
        if (rowId in state.pending || state.isPaused(System.currentTimeMillis())) return
        val watchlist = rowId == MDBLIST_WATCHLIST_ROW
        val name = if (watchlist) localizedContext.getString(R.string.detail_mdblist_watchlist)
            else panel.lists.firstOrNull { it.id == rowId }?.name ?: return
        val membership = state.membership ?: return
        val on = if (watchlist) !state.live.onWatchlist else rowId !in membership
        val input = meta.toLibraryEntryInput()
        val session = state.live.session
        _uiState.update { it.copy(mdbList = it.mdbList.copy(pending = it.mdbList.pending + rowId)) }
        viewModelScope.launch {
            try {
                if (watchlist) {
                    detailMdbListLists.setOnWatchlist(input, on)
                } else {
                    detailMdbListLists.setOnList(rowId, input, on)
                    _uiState.update { it.copy(mdbList = it.mdbList.withListChange(session, rowId, on)) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "MDBList list write failed: ${error.javaClass.simpleName}")
                showMessage(localizedContext.getString(R.string.detail_mdblist_update_failed, name), isError = true)
            } finally {
                _uiState.update { it.copy(mdbList = it.mdbList.copy(pending = it.mdbList.pending - rowId)) }
            }
        }
    }

    // Long-press list picker: the app's own library is its only row (with Simkl or WeTrakr as the source, its picker, D2).
    private fun openListPicker() {
        val meta = _uiState.value.meta ?: return
        viewModelScope.launch {
            if (detailSimklLists.isLibrarySource()) {
                // As OK does: no picker while a tracker write is still out (its pick would be dropped).
                if (!_uiState.value.defaultLibraryTogglePending) openSimklPicker(meta)
                return@launch
            }
            _uiState.update { it.copy(pickerPending = true, pickerError = null) }
            runCatching {
                val input = meta.toLibraryEntryInput()
                val inLibrary = libraryRepository.isInLibrary(input.itemId, input.itemType).first()
                _uiState.update {
                    it.copy(
                        showListPicker = true,
                        pickerMembership = mapOf(LOCAL_LIBRARY_LIST_KEY to inLibrary),
                        pickerPending = false,
                        pickerError = null
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update {
                    it.copy(
                        pickerPending = false,
                        pickerError = error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_load_lists_failed),
                        showListPicker = false
                    )
                }
                showMessage(error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_load_lists_failed), isError = true)
            }
        }
    }

    private fun togglePickerMembership(listKey: String) {
        if (listKey != LOCAL_LIBRARY_LIST_KEY) return
        _uiState.update { current ->
            current.copy(
                pickerMembership = current.pickerMembership +
                    (listKey to (current.pickerMembership[listKey] != true)),
                pickerError = null
            )
        }
    }

    private fun savePickerMembership() {
        if (_uiState.value.pickerPending) return
        val meta = _uiState.value.meta ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(pickerPending = true, pickerError = null) }
            runCatching {
                val input = meta.toLibraryEntryInput()
                val desired = _uiState.value.pickerMembership[LOCAL_LIBRARY_LIST_KEY] == true
                libraryRepository.setInLibrary(input, inLibrary = desired)
            }.onSuccess {
                completePickerSave()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _uiState.update {
                    it.copy(
                        pickerPending = false,
                        pickerError = error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_update_lists_failed)
                    )
                }
                showMessage(error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_update_lists_failed), isError = true)
            }
        }
    }

    private fun dismissListPicker() {
        _uiState.update {
            it.copy(
                showListPicker = false,
                pickerPending = false,
                pickerError = null,
                defaultLibraryTogglePending = false
            )
        }
    }

    private fun completePickerSave() {
        _uiState.update {
            it.copy(
                pickerPending = false,
                showListPicker = false,
                pickerError = null,
                defaultLibraryTogglePending = false
            )
        }
        showMessage(localizedContext.getString(R.string.detail_lists_updated))
    }

    private fun toggleMovieWatched() {
        val meta = _uiState.value.meta ?: return
        if (meta.apiType != "movie") return
        if (_uiState.value.isMovieWatchedPending) return

        viewModelScope.launch {
            _uiState.update { it.copy(isMovieWatchedPending = true) }
            runCatching {
                if (_uiState.value.isMovieWatched) {
                    watchProgressRepository.removeFromHistory(_effectiveContentId.value, contentType = "movie")
                    showMessage(localizedContext.getString(R.string.detail_movie_marked_unwatched))
                } else {
                    watchProgressRepository.markAsCompleted(buildCompletedMovieProgress(meta))
                    showMessage(localizedContext.getString(R.string.detail_movie_marked_watched))
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                showMessage(
                    message = error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_update_watched_failed),
                    isError = true
                )
            }
            _uiState.update { it.copy(isMovieWatchedPending = false) }
        }
    }

    private fun toggleEpisodeWatched(video: Video) {
        val meta = _uiState.value.meta ?: return
        val season = video.season ?: return
        val episode = video.episode ?: return
        val pendingKey = episodePendingKey(video)
        if (_uiState.value.episodeWatchedPendingKeys.contains(pendingKey)) return

        // The focused card is in this season's row: moving to the next season would dispose it.
        suppressSeasonAutoSwitch = true
        viewModelScope.launch {
            _uiState.update {
                it.copy(episodeWatchedPendingKeys = it.episodeWatchedPendingKeys + pendingKey)
            }

            val state = _uiState.value
            val isWatched = isEpisodeWatched(state.episodeProgressMap, state.watchedEpisodes, season, episode)
            runCatching {
                if (isWatched) {
                    _optimisticUnmarks += season to episode
                    // The video id and type this screen marks with (buildCompletedEpisodeProgress): trackers use them when no stored
                    // progress names the episode (Spec 106 S5b).
                    watchProgressRepository.removeFromHistory(
                        _effectiveContentId.value,
                        season = season,
                        episode = episode,
                        contentType = meta.apiType,
                        videoId = video.id
                    )
                    showMessage(localizedContext.getString(R.string.detail_episode_marked_unwatched))
                } else {
                    _optimisticUnmarks -= season to episode
                    watchProgressRepository.markAsCompleted(buildCompletedEpisodeProgress(meta, video))
                    showMessage(localizedContext.getString(R.string.detail_episode_marked_watched))
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                showMessage(
                    message = error.message ?: localizedContext.getString(com.nuvio.tv.R.string.detail_error_update_episode_watched_failed),
                    isError = true
                )
            }

            _uiState.update {
                it.copy(episodeWatchedPendingKeys = it.episodeWatchedPendingKeys - pendingKey)
            }
        }
    }

    fun isSeasonFullyWatched(season: Int): Boolean {
        val state = _uiState.value
        val meta = state.meta ?: return false
        return isSeasonFullyWatched(season, meta.apiType, meta.videos, state)
    }

    private fun markSeasonWatched(season: Int) {
        val meta = _uiState.value.meta ?: return
        suppressSeasonAutoSwitch = true
        viewModelScope.launch {
            applyBatchWatched(
                meta = meta,
                request = BatchWatchedRequest.MarkSeason(season),
                nothingToDoRes = R.string.detail_all_episodes_watched,
                doneRes = R.string.detail_marked_episodes_watched,
                failureLog = "Failed to batch mark season $season as watched"
            )
        }
    }

    private fun markSeasonUnwatched(season: Int) {
        val meta = _uiState.value.meta ?: return
        suppressSeasonAutoSwitch = true
        viewModelScope.launch {
            applyBatchWatched(
                meta = meta,
                request = BatchWatchedRequest.UnmarkSeason(season),
                nothingToDoRes = R.string.detail_no_watched_episodes,
                doneRes = R.string.detail_marked_episodes_unwatched,
                failureLog = "Failed to batch unmark season $season"
            )
        }
    }

    // Unlike the season actions, this one does not set suppressSeasonAutoSwitch.
    private fun markPreviousEpisodesWatched(video: Video) {
        val meta = _uiState.value.meta ?: return
        val targetSeason = video.season ?: return
        val targetEpisode = video.episode ?: return

        viewModelScope.launch {
            applyBatchWatched(
                meta = meta,
                request = BatchWatchedRequest.MarkPreviousEpisodes(targetSeason, targetEpisode),
                nothingToDoRes = R.string.detail_all_previous_watched,
                doneRes = R.string.detail_marked_previous_watched,
                failureLog = "Failed to batch mark previous episodes as watched"
            )
        }
    }

    private fun markPreviousSeasonsWatched(targetSeason: Int) {
        val meta = _uiState.value.meta ?: return
        suppressSeasonAutoSwitch = true
        viewModelScope.launch {
            applyBatchWatched(
                meta = meta,
                request = BatchWatchedRequest.MarkPreviousSeasons(targetSeason),
                nothingToDoRes = R.string.detail_all_previous_seasons_watched,
                doneRes = R.string.detail_marked_episodes_watched,
                failureLog = "Failed to batch mark previous seasons as watched"
            )
        }
    }

    /**
     * Shared body of the batch watched actions. Marks the [batchWatchedTargets] of [request]
     * watched (or unwatched, for an unmark) in one repository call, with optimistic unmarks
     * and pending keys around it, then re-evaluates the series badge and reports the count.
     * A failed write is logged only, as before.
     */
    private suspend fun applyBatchWatched(
        meta: Meta,
        request: BatchWatchedRequest,
        @StringRes nothingToDoRes: Int,
        @StringRes doneRes: Int,
        failureLog: String
    ) {
        val markWatched = request.markWatched
        val targets = batchWatchedTargets(request, meta.apiType, meta.videos, _uiState.value)
        if (targets.isEmpty()) {
            // "Already watched" would be false when the only episodes left have not aired (Spec 203 D6).
            if (!markWatched || !leavesUnairedUnwatched(request, meta.apiType, meta.videos, _uiState.value)) {
                showMessage(localizedContext.getString(nothingToDoRes))
            }
            return
        }

        val episodeKeys = targets.map { it.season!! to it.episode!! }
        if (markWatched) {
            _optimisticUnmarks -= episodeKeys
        } else {
            _optimisticUnmarks += episodeKeys
        }

        val pendingKeys = targets.map { episodePendingKey(it) }.toSet()
        _uiState.update {
            it.copy(episodeWatchedPendingKeys = it.episodeWatchedPendingKeys + pendingKeys)
        }

        runCatching {
            if (markWatched) {
                watchProgressRepository.markAsCompletedBatch(targets.map { buildCompletedEpisodeProgress(meta, it) })
            } else {
                watchProgressRepository.removeFromHistoryBatch(
                    contentId = _effectiveContentId.value,
                    episodes = episodeKeys,
                    videoIds = targets.associate { (it.season!! to it.episode!!) to it.id },
                    contentType = meta.apiType
                )
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "$failureLog: ${error.message}")
        }

        _uiState.update {
            it.copy(episodeWatchedPendingKeys = it.episodeWatchedPendingKeys - pendingKeys)
        }
        reevaluateSeriesWatchedBadge()
        showMessage(localizedContext.getString(doneRes, targets.size))
    }

    private fun buildCompletedMovieProgress(meta: Meta): WatchProgress {
        return WatchProgress(
            contentId = _effectiveContentId.value,
            contentType = meta.apiType,
            name = meta.name,
            poster = meta.poster,
            backdrop = meta.backdropUrl,
            logo = meta.logo,
            videoId = meta.id,
            season = null,
            episode = null,
            episodeTitle = null,
            position = 1L,
            duration = 1L,
            lastWatched = System.currentTimeMillis(),
            progressPercent = 100f
        )
    }

    private fun buildCompletedEpisodeProgress(meta: Meta, video: Video): WatchProgress {
        val runtimeMs = video.runtime?.toLong()?.times(60_000L) ?: 1L
        return WatchProgress(
            contentId = _effectiveContentId.value,
            contentType = meta.apiType,
            name = meta.name,
            poster = meta.poster,
            backdrop = video.thumbnail ?: meta.backdropUrl,
            logo = meta.logo,
            videoId = video.id,
            season = video.season,
            episode = video.episode,
            episodeTitle = video.title,
            position = runtimeMs,
            duration = runtimeMs,
            lastWatched = System.currentTimeMillis(),
            progressPercent = 100f
        )
    }

    private fun episodePendingKey(video: Video): String {
        return "${video.id}:${video.season ?: -1}:${video.episode ?: -1}"
    }

    private fun showMessage(message: String, isError: Boolean = false, isWarning: Boolean = false) {
        _uiState.update { state ->
            if (state.userMessage == message && state.userMessageIsError == isError && state.userMessageIsWarning == isWarning) {
                state
            } else {
                state.copy(
                    userMessage = message,
                    userMessageIsError = isError,
                    userMessageIsWarning = isWarning
                )
            }
        }
    }

    private fun clearMessage() {
        _uiState.update { state ->
            if (state.userMessage == null && !state.userMessageIsError && !state.userMessageIsWarning) {
                state
            } else {
                state.copy(userMessage = null, userMessageIsError = false, userMessageIsWarning = false)
            }
        }
    }

    private fun Meta.toLibraryEntryInput(): LibraryEntryInput {
        return LibraryEntryInput(
            itemId = id,
            itemType = apiType,
            title = name,
            poster = poster,
            posterShape = posterShape,
            background = background,
            logo = logo,
            description = description,
            releaseInfo = releaseInfo,
            imdbRating = imdbRating,
            genres = genres,
            addonBaseUrl = preferredAddonBaseUrl
        )
    }

    // --- Trailer ---

    private fun fetchTrailerUrl() {
        val meta = _uiState.value.meta ?: return

        trailerFetchJob?.cancel()
        trailerFetchJob = viewModelScope.launch {
            // Only the Trailer button and the autoplay use it; the Trailers tab resolves on press.
            if (!layoutPreferenceDataStore.detailPageTrailerButtonEnabled.first() &&
                !trailerSettingsDataStore.settings.first().enabled
            ) return@launch
            val source = trailerService.getTrailerPlaybackSourceForItem(
                itemId = meta.id,
                title = meta.name,
                releaseInfo = meta.releaseInfo,
                apiType = meta.apiType
            ) ?: meta.trailerYtIds.firstOrNull()?.let { ytId ->
                trailerService.getTrailerPlaybackSourceFromYouTubeUrl(
                    youtubeUrl = "https://www.youtube.com/watch?v=$ytId"
                )
            }
            val url = source?.videoUrl
            val audioUrl = source?.audioUrl

            _uiState.update { state ->
                if (state.trailerUrl == url && state.trailerAudioUrl == audioUrl) {
                    state
                } else {
                    state.copy(
                        trailerUrl = url,
                        trailerAudioUrl = audioUrl
                    )
                }
            }

            if (url != null && isPlayButtonFocused) {
                startIdleTimer()
            }
        }
    }

    /** A trailer setting turned on while the page is open: its load skipped the lookup when both were off. */
    private fun fetchTrailerUrlIfMissing() {
        if (_uiState.value.trailerUrl == null && trailerFetchJob?.isActive != true) fetchTrailerUrl()
    }

    private fun startIdleTimer() {
        idleTimerJob?.cancel()

        val state = _uiState.value
        if (state.trailerUrl == null || state.isTrailerPlaying) return
        if (!trailerAutoplayEnabled) return
        if (trailerHasPlayed) return
        if (!isPlayButtonFocused || artworkPanelOpen) return

        idleTimerJob = viewModelScope.launch {
            delay(trailerDelayMs)
            setTrailerPlaybackState(
                isPlaying = true,
                showControls = false,
                hideLogo = false
            )
        }
    }

    private fun handlePlayButtonFocused() {
        if (isPlayButtonFocused) return
        isPlayButtonFocused = true
        startIdleTimer()
    }

    private fun handleArtworkPanel(open: Boolean) {
        artworkPanelOpen = open
        if (!open) return
        idleTimerJob?.cancel()
        isPlayButtonFocused = false
        if (_uiState.value.isTrailerPlaying) handleTrailerEnded()
    }

    private fun handleUserInteraction() {
        val state = _uiState.value
        val shouldStopAutoTrailer = state.isTrailerPlaying && !state.showTrailerControls
        val hasActiveIdleTimer = idleTimerJob?.isActive == true
        if (!isPlayButtonFocused && !hasActiveIdleTimer && !shouldStopAutoTrailer) {
            return
        }

        idleTimerJob?.cancel()
        isPlayButtonFocused = false

        if (shouldStopAutoTrailer) {
            trailerHasPlayed = true
            setTrailerPlaybackState(
                isPlaying = false,
                showControls = false,
                hideLogo = false
            )
        }
    }

    private fun handleLifecycleResume() {
        detailsOnTop = true
        if (trailerHoldsDimOff(_uiState.value)) {
            screensaverController.setTrailerWatched(true)
        }
        heroLinkRefresh.value++
        val (target, source) = heroPrefetchSkippedWhileAway ?: return
        heroPrefetchSkippedWhileAway = null
        onStreamPrefetchTarget(target.type, target.videoId, target.season, target.episode, target.contentId, source)
    }

    private fun handleLifecyclePause() {
        detailsOnTop = false
        idleTimerJob?.cancel()
        isPlayButtonFocused = false
        dismissSharedTrailerOverlay()
        val state = _uiState.value
        if (trailerHoldsDimOff(state)) {
            screensaverController.setTrailerWatched(false)
        }
        if (state.isTrailerPlaying && !state.showTrailerControls) {
            trailerHasPlayed = true
            setTrailerPlaybackState(isPlaying = false, showControls = false, hideLogo = false)
        }
    }

    private fun handleTrailerButtonClick() {
        val state = _uiState.value
        if (state.trailerUrl.isNullOrBlank()) return
        idleTimerJob?.cancel()
        isPlayButtonFocused = false
        setTrailerPlaybackState(
            isPlaying = true,
            showControls = true,
            hideLogo = true
        )
    }

    private fun handleTrailerEnded() {
        trailerHasPlayed = true
        isPlayButtonFocused = false
        setTrailerPlaybackState(
            isPlaying = false,
            showControls = false,
            hideLogo = false
        )
    }

    private fun handleSharedTrailerSelected(trailer: MetaTrailer) {
        sharedTrailerJob?.cancel()
        val ytId = trailer.ytId?.trim().orEmpty()
        if (ytId.isBlank()) {
            _uiState.update { state ->
                state.copy(
                    isSharedTrailerOverlayVisible = true,
                    isSharedTrailerLoading = false,
                    sharedTrailerUrl = null,
                    sharedTrailerAudioUrl = null,
                    sharedTrailerErrorMessage = localizedContext.getString(R.string.detail_trailer_error),
                    selectedSharedTrailer = trailer
                )
            }
            return
        }

        idleTimerJob?.cancel()
        isPlayButtonFocused = false
        if (_uiState.value.isTrailerPlaying) {
            setTrailerPlaybackState(
                isPlaying = false,
                showControls = false,
                hideLogo = false
            )
        }

        _uiState.update { state ->
            state.copy(
                isSharedTrailerOverlayVisible = true,
                isSharedTrailerLoading = true,
                sharedTrailerUrl = null,
                sharedTrailerAudioUrl = null,
                sharedTrailerErrorMessage = null,
                selectedSharedTrailer = trailer
            )
        }

        sharedTrailerJob = viewModelScope.launch {
            val source = trailerService.getTrailerPlaybackSourceFromYouTubeUrl(
                youtubeUrl = "https://www.youtube.com/watch?v=$ytId"
            )

            _uiState.update { state ->
                if (state.selectedSharedTrailer?.ytId != trailer.ytId) {
                    state
                } else {
                    state.copy(
                        isSharedTrailerOverlayVisible = true,
                        isSharedTrailerLoading = false,
                        sharedTrailerUrl = source?.videoUrl,
                        sharedTrailerAudioUrl = source?.audioUrl,
                        sharedTrailerErrorMessage = if (source == null) {
                            localizedContext.getString(R.string.detail_trailer_error)
                        } else {
                            null
                        }
                    )
                }
            }
        }
    }

    private fun retrySharedTrailer() {
        _uiState.value.selectedSharedTrailer?.let(::handleSharedTrailerSelected)
    }

    private fun dismissSharedTrailerOverlay() {
        sharedTrailerJob?.cancel()
        _uiState.update { state ->
            state.copy(
                isSharedTrailerOverlayVisible = false,
                isSharedTrailerLoading = false,
                sharedTrailerUrl = null,
                sharedTrailerAudioUrl = null,
                sharedTrailerErrorMessage = null
            )
        }
    }
}

/** Series per the API type (SERIES/TV metas resolve to exactly "series"/"tv"). */
private fun Meta.isSeriesApiType(): Boolean = apiType == "series" || apiType == "tv"

/**
 * 0.8.4 merge (#3): true while the applyLoadedMeta refine is in flight and an observer-driven
 * recompute would run from not-yet-loaded (empty) progress over a precomputed nextToWatch.
 * Once the refine is done, empty sets are real (e.g. the only watched episode was unmarked)
 * and must recompute (L5-79).
 */
internal fun shouldKeepPrecomputedNextToWatch(
    refineInFlight: Boolean,
    progressMap: Map<Pair<Int, Int>, WatchProgress>,
    watchedEpisodes: Set<Pair<Int, Int>>,
    hasNextToWatch: Boolean
): Boolean = refineInFlight && progressMap.isEmpty() && watchedEpisodes.isEmpty() && hasNextToWatch

internal data class StreamPrefetchTarget(
    val type: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    /** The meta id, for the binge-group cache the stream screen reads. */
    val contentId: String?
)

/** What the hero source line previews: exactly the id and episode Play requests, or null for none. */
internal fun heroPrefetchTarget(meta: Meta, ntw: NextToWatch?, hasSeasons: Boolean): StreamPrefetchTarget? {
    val nextId = ntw?.nextVideoId
    return when {
        // Fork (caught-up fix, A2): checked BEFORE nextId - the
        // caught-up target is the non-null LAST episode, which
        // would otherwise match the branch below and key the hero
        // line to a replay the user did not ask to preview.
        ntw?.isCaughtUp == true -> null
        // Series: the hero button plays this exact video id.
        nextId != null && (ntw.nextSeason != null || hasSeasons) ->
            StreamPrefetchTarget(meta.apiType, nextId, ntw.nextSeason, ntw.nextEpisode, meta.id)
        // Movie: the hero button requests the meta's default video
        // (behaviorHints.defaultVideoId, else the meta id itself). Its nextVideoId is
        // the progress identity (meta.id), not the id Play requests.
        !hasSeasons -> StreamPrefetchTarget(meta.apiType, meta.playRequestVideoId(), null, null, meta.id)
        else -> null
    }
}

/**
 * What Play targets, from the latest progress and the watched sets. [episodes] is every available
 * episode in order, unaired ones included; [isAired] is the [airedRule] of the whole list, which also
 * sees a season's first episode when that one is flagged unavailable.
 */
internal fun buildNextToWatchFromLatestProgress(
    context: Context,
    latestProgress: WatchProgress?,
    episodes: List<Video>,
    isAired: (Video) -> Boolean,
    fallbackProgressMap: Map<Pair<Int, Int>, WatchProgress>,
    watchedEpisodes: Set<Pair<Int, Int>> = emptySet(),
    metaId: String,
    defaultEpisode: Video? = null,
    isRewatchMode: Boolean = false
): NextToWatch {
    if (episodes.isEmpty()) {
        return NextToWatch(
            watchProgress = null,
            isResume = false,
            nextVideoId = metaId,
            nextSeason = null,
            nextEpisode = null,
            displayText = context.getString(R.string.detail_btn_play)
        )
    }

    // Only an aired episode is offered next; the full list still matches the latest watched one.
    // A series with nothing aired yet keeps its first episode as the target.
    val canOffer: (Video) -> Boolean = if (episodes.any(isAired)) isAired else { _ -> true }

    if (latestProgress?.season != null && latestProgress.episode != null) {
        val season = latestProgress.season
        val episode = latestProgress.episode
        val matchedIndex = episodes.indexOfFirst { it.season == season && it.episode == episode }

        if (latestProgress.canResume()) {
            val matchedEpisode = if (matchedIndex >= 0) episodes[matchedIndex] else null
            return NextToWatch(
                watchProgress = latestProgress,
                isResume = true,
                nextVideoId = matchedEpisode?.id ?: latestProgress.videoId,
                nextSeason = season,
                nextEpisode = episode,
                displayText = context.getString(R.string.detail_btn_resume_episode, season, episode)
            )
        }

        if (latestProgress.isCompleted() && matchedIndex >= 0) {
            // Rewatch mode takes the next episode whether or not it is watched already.
            val next = episodes.drop(matchedIndex + 1).firstOrNull { candidate ->
                val s = candidate.season ?: return@firstOrNull false
                val e = candidate.episode ?: return@firstOrNull false
                (isRewatchMode || !isEpisodeWatched(fallbackProgressMap, watchedEpisodes, s, e)) && canOffer(candidate)
            }
            if (next != null) {
                return NextToWatch(
                    watchProgress = null,
                    isResume = false,
                    nextVideoId = next.id,
                    nextSeason = next.season,
                    nextEpisode = next.episode,
                    displayText = context.getString(R.string.detail_btn_next_episode, next.season, next.episode)
                )
            }
        }
    }

    var resumeEpisode: Video? = null
    var resumeProgress: WatchProgress? = null
    var nextUnwatchedEpisode: Video? = null

    for (episode in episodes) {
        val season = episode.season ?: continue
        val ep = episode.episode ?: continue
        val progress = fallbackProgressMap[season to ep]

        if (progress != null) {
            if (progress.canResume()) {
                resumeEpisode = episode
                resumeProgress = progress
                break
            } else if (progress.isCompleted()) {
                continue
            }
        }
        // Check watchedEpisodes — covers both batch marks and episodes
        // that haven't propagated to episodeProgressMap yet.
        if (progress == null && (season to ep) in watchedEpisodes) {
            continue
        }
        if (progress == null) {
            if (!canOffer(episode)) continue
            nextUnwatchedEpisode = episode
            break
        }
    }

    return when {
        resumeEpisode != null && resumeProgress != null -> {
            NextToWatch(
                watchProgress = resumeProgress,
                isResume = true,
                nextVideoId = resumeEpisode.id,
                nextSeason = resumeEpisode.season,
                nextEpisode = resumeEpisode.episode,
                displayText = context.getString(R.string.detail_btn_resume_episode, resumeEpisode.season, resumeEpisode.episode)
            )
        }
        nextUnwatchedEpisode != null -> {
            val hasWatchedSomething = fallbackProgressMap.isNotEmpty()
            val preferredEpisode = if (hasWatchedSomething) nextUnwatchedEpisode else (defaultEpisode?.takeIf(canOffer) ?: nextUnwatchedEpisode)
            val s = preferredEpisode.season
            val e = preferredEpisode.episode
            NextToWatch(
                watchProgress = null,
                isResume = false,
                nextVideoId = preferredEpisode.id,
                nextSeason = s,
                nextEpisode = e,
                displayText = if (hasWatchedSomething) {
                    context.getString(R.string.detail_btn_next_episode, s, e)
                } else {
                    context.getString(R.string.detail_btn_play_episode, s, e)
                }
            )
        }
        else -> {
            // Fork (caught-up fix): this branch is reached only when every
            // aired episode is watched and none is resumable - e.g.
            // the newest aired episode of an ongoing series was just
            // finished and the next is unreleased. It previously targeted
            // episodes.firstOrNull(), resetting the Play button to S1E1.
            // Target the LAST aired episode instead (an honest replay) and flag
            // the state so the hero source line suppresses itself (A2).
            val lastEpisode = episodes.lastOrNull(canOffer)
            NextToWatch(
                watchProgress = null,
                isResume = false,
                nextVideoId = lastEpisode?.id ?: metaId,
                nextSeason = lastEpisode?.season,
                nextEpisode = lastEpisode?.episode,
                displayText = if (lastEpisode != null) {
                    context.getString(R.string.detail_btn_play_episode, lastEpisode.season, lastEpisode.episode)
                } else {
                    context.getString(R.string.detail_btn_play)
                },
                isCaughtUp = true
            )
        }
    }
}

/**
 * Episodes the season/batch actions pick from. For "other" type, episodesForSeason
 * (synthetic season/episode numbers); for regular series, the meta's videos so any season
 * can be addressed.
 */
private fun episodeSource(apiType: String, videos: List<Video>, state: MetaDetailsUiState): List<Video> =
    if (apiType.equals("other", ignoreCase = true)) state.episodesForSeason else videos

/** A batch watched action from the season and episode menus. */
internal sealed interface BatchWatchedRequest {
    data class MarkSeason(val season: Int) : BatchWatchedRequest
    data class UnmarkSeason(val season: Int) : BatchWatchedRequest
    /** Episodes of [season] before [episode]. */
    data class MarkPreviousEpisodes(val season: Int, val episode: Int) : BatchWatchedRequest
    /** Every regular season (> 0, so not specials) before [season]. */
    data class MarkPreviousSeasons(val season: Int) : BatchWatchedRequest
}

/** False only for an unmark: the other requests mark episodes watched. */
internal val BatchWatchedRequest.markWatched: Boolean
    get() = this !is BatchWatchedRequest.UnmarkSeason

/**
 * Whether every aired episode of [season] is watched, so its menu offers unmark. Unaired ones count
 * only once marked, so marks a season got before it aired can still be cleared.
 */
internal fun isSeasonFullyWatched(
    season: Int,
    apiType: String,
    videos: List<Video>,
    state: MetaDetailsUiState
): Boolean {
    val source = episodeSource(apiType, videos, state)
    val episodes = source.filter { it.season == season && it.episode != null }
    val unwatched = episodes.filterNot { video ->
        val episode = video.episode ?: return@filterNot false
        isEpisodeWatched(state.episodeProgressMap, state.watchedEpisodes, season, episode)
    }
    // Runs in composition: with nothing watched or nothing left, no date is parsed.
    if (unwatched.size == episodes.size) return false
    return unwatched.isEmpty() || unwatched.none(episodes.airedRule())
}

/**
 * Episodes [request] changes: those it covers in the [episodeSource] (all carry season and
 * episode) that are not already in the requested state per [state]'s progress and watched set. A mark
 * skips episodes that have not aired; an unmark covers them.
 */
internal fun batchWatchedTargets(
    request: BatchWatchedRequest,
    apiType: String,
    videos: List<Video>,
    state: MetaDetailsUiState
): List<Video> {
    val source = episodeSource(apiType, videos, state)
    val covered = source.filter { video -> request.changes(video, state) }
    return if (request.markWatched) covered.filter(source.airedRule()) else covered
}

/** With no [batchWatchedTargets] for a mark: whether episodes were left out because they have not aired. */
internal fun leavesUnairedUnwatched(
    request: BatchWatchedRequest,
    apiType: String,
    videos: List<Video>,
    state: MetaDetailsUiState
): Boolean = episodeSource(apiType, videos, state).any { request.changes(it, state) }

private fun BatchWatchedRequest.changes(video: Video, state: MetaDetailsUiState): Boolean {
    val season = video.season ?: return false
    val episode = video.episode ?: return false
    val covered = when (this) {
        is BatchWatchedRequest.MarkSeason -> season == this.season
        is BatchWatchedRequest.UnmarkSeason -> season == this.season
        is BatchWatchedRequest.MarkPreviousEpisodes -> season == this.season && episode < this.episode
        is BatchWatchedRequest.MarkPreviousSeasons -> season < this.season && season > 0
    }
    return covered && isEpisodeWatched(state.episodeProgressMap, state.watchedEpisodes, season, episode) != markWatched
}

/**
 * Whether Details' Trailer-button dim hold applies: a trailer the viewer opened with the Trailer
 * button is watched like a film. ON_PAUSE releases it so a pushed destination cannot leave the
 * singleton hold on app-wide, and ON_RESUME re-acquires it; auto-previews never set it.
 */
internal fun trailerHoldsDimOff(state: MetaDetailsUiState): Boolean =
    state.isTrailerPlaying && state.showTrailerControls
