package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.util.TtffTrace
import com.nuvio.tv.core.util.appLanguageContext
import com.nuvio.tv.core.util.extractReleaseYear
import android.content.Context
import android.util.Log
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.torrent.TorrentSettings
import com.nuvio.tv.core.player.AutoPlaySelection
import com.nuvio.tv.core.player.DecodeCapability
import com.nuvio.tv.core.stream.ContentIdentity
import com.nuvio.tv.core.player.PrefetchedSelectionGate
import com.nuvio.tv.core.player.SelectionOutcome
import com.nuvio.tv.core.player.SelectionSnapshot
import com.nuvio.tv.core.player.isHttpLinkAlive
import com.nuvio.tv.core.player.StreamAutoPlayPolicy
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.network.NetworkTransportReader
import com.nuvio.tv.core.stream.StreamLimitInputs
import com.nuvio.tv.core.stream.HiddenStream
import com.nuvio.tv.core.stream.FacetFilter
import com.nuvio.tv.core.stream.PreferredSource
import com.nuvio.tv.core.stream.ReleaseFactsMemo
import com.nuvio.tv.core.stream.StreamPin
import com.nuvio.tv.core.stream.StreamFacetMemo
import com.nuvio.tv.core.stream.StreamListSelection
import com.nuvio.tv.core.stream.StreamListView
import com.nuvio.tv.core.stream.StreamTextSizeParser
import com.nuvio.tv.core.stream.deriveStreamList
import com.nuvio.tv.core.stream.hiddenStreamVerdicts
import com.nuvio.tv.core.stream.keptIn
import com.nuvio.tv.core.stream.limitKey
import com.nuvio.tv.core.stream.sourceChipAddonNames
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.SavedStreamFiltersDataStore
import com.nuvio.tv.data.repository.awaitInstalledAddons
import com.nuvio.tv.data.repository.streamRequestType
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.domain.model.SourceChipItem
import com.nuvio.tv.domain.model.SourceChipStatus
import com.nuvio.tv.ui.components.sources.toLastPlayed
import com.nuvio.tv.ui.util.localizedGenreLabel
import com.nuvio.tv.core.util.parseRuntimeMinutes
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "StreamScreenViewModel"
private const val DIRECT_AUTOPLAY_HARD_TIMEOUT_MS = 60_000L
// Stream auto refresh: every 10 s the addons are asked again while the sources screen is open,
// and links that were not there before are added to the list (no spinner, no focus reset).
private const val AUTO_REFRESH_INTERVAL_MS = 10_000L
private const val AUTO_REFRESH_TIMEOUT_MS = 45_000L
private const val P2P_SETTING_WAIT_MS = 2_000L

@HiltViewModel
class StreamScreenViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val streamRepository: StreamRepository,
    private val addonRepository: AddonRepository,
    private val metaRepository: MetaRepository,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val streamLinkCacheDataStore: StreamLinkCacheDataStore,
    private val streamBadgePresentation: StreamBadgePresentation,
    streamBadgeSettingsDataStore: StreamBadgeSettingsDataStore,
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore,
    private val savedStreamFiltersDataStore: SavedStreamFiltersDataStore,
    private val preferredSourceDataStore: com.nuvio.tv.data.local.PreferredSourceDataStore,
    savedFiltersServerStarter: SavedFiltersServerStarter,
    private val failedReleases: com.nuvio.tv.core.stream.FailedReleases,
    private val torrentSettings: TorrentSettings,
    private val externalPlaybackTracker: com.nuvio.tv.core.player.ExternalPlaybackTracker,
    layoutPreferenceDataStore: LayoutPreferenceDataStore,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private var autoPlayHandledForSession = false
    private var ttffSourcesReadyMarked = false
    // Spec 75: when this load started and how long until every addon answered (Finding sources).
    private var streamsLoadStartedAtMs = 0L
    private var sourcesFoundMs: Long? = null
    // Spec 75: how long until the latest list arrived, for a pick made before the search ended.
    private var sourcesArrivedMs: Long? = null
    private var directAutoPlayModeInitializedForSession = false
    private var directAutoPlayFlowEnabledForSession = false
    private var streamLoadJob: Job? = null
    private var streamLoadScope: kotlinx.coroutines.CoroutineScope? = null
    private var streamLoadCompleted = false
    // Stream auto refresh: the last load's addon order, reused when a refresh round adds links.
    private var installedAddonOrder: List<String> = emptyList()
    // Retry repeats the last load's kind: after a failed Refresh, a plain reload would keep
    // isLoading false over the stale allStreams and flash the empty message before results.
    private var lastLoadForcedRefresh = false
    private var sourceChipErrorDismissJob: Job? = null
    private var sessionFillJob: Job? = null
    private var pendingCacheSaveJob: Job? = null
    private var streamBadgePresentationJob: Job? = null
    // Spec 169 D3: the latest list's background facts parse; a newer list or a play stops it.
    private var factsWarmJob: Job? = null
    // Main-thread only: read by scheduleStreamBadgePresentation and written by the badge
    // job's bookkeeping, both on Main, so the job's final pending check and the
    // isActive early-return cannot interleave (no lost wake-up).
    private var badgedAddonNames: Set<String> = emptySet()

    private val embeddedStreamGroupName: String by lazy {
        context.appLanguageContext().getString(R.string.stream_embedded_group)
    }
    private val embeddedStreamFallbackName: String by lazy {
        context.appLanguageContext().getString(R.string.stream_embedded_fallback_name)
    }

    private val videoId: String = savedStateHandle["videoId"] ?: ""
    // Id the addon stream/subtitle requests use. Differs from videoId only for a
    // meta-level play whose meta names a behaviorHints.defaultVideoId; videoId stays
    // the playback identity (player, watch progress, link cache).
    private val streamRequestId: String =
        resolveStreamRequestId(savedStateHandle.get<String>("streamRequestId"), videoId)
    private val contentType: String = savedStateHandle["contentType"] ?: ""
    private val title: String = savedStateHandle["title"] ?: ""
    private val poster: String? = savedStateHandle.getOptionalString("poster")
    private val backdrop: String? = savedStateHandle.getOptionalString("backdrop")
    private val logo: String? = savedStateHandle.getOptionalString("logo")
    private val season: Int? = savedStateHandle.get<String>("season")?.toIntOrNull()
    private val episode: Int? = savedStateHandle.get<String>("episode")?.toIntOrNull()
    private val episodeName: String? = savedStateHandle.getOptionalString("episodeName")
    private val runtime: Int? = savedStateHandle.get<String>("runtime")?.toIntOrNull()
    private val genres: String? = savedStateHandle.getOptionalString("genres")
    private val year: String? = savedStateHandle.getOptionalString("year")
    private val contentId: String? = savedStateHandle.getOptionalString("contentId")
    private val contentName: String? = savedStateHandle.getOptionalString("contentName")
    private val contentLanguage: String? = savedStateHandle.getOptionalString("contentLanguage")
    private val manualSelection: Boolean = savedStateHandle.get<String>("manualSelection")
        ?.toBooleanStrictOrNull()
        ?: false
    private val streamCacheKey: String = streamLinkCacheKey(contentType, videoId)

    private val _uiState = MutableStateFlow(
        StreamScreenUiState(
            videoId = videoId,
            contentId = contentId ?: videoId,
            contentType = contentType,
            title = title,
            poster = poster,
            backdrop = backdrop,
            logo = logo,
            season = season,
            episode = episode,
            episodeName = episodeName,
            runtime = runtime,
            genres = genres,
            year = year
        )
    )
    val uiState: StateFlow<StreamScreenUiState> = _uiState.asStateFlow()
    val streamBadgeSettings = streamBadgeSettingsDataStore.settings

    /** The profile's saved filters and Sources-row pins (Spec 65 P2). */
    val savedStreamFilters = savedStreamFiltersDataStore.state

    /** Spec 97 X6: stream rows and sheets show no addon or service names. */
    val hideSourceNames = playerSettingsDataStore.hideSourceNames

    fun saveStreamFilter(filter: FacetFilter, name: String) {
        viewModelScope.launch { savedStreamFiltersDataStore.save(filter, name) }
    }

    fun toggleStreamPin(pin: StreamPin) {
        viewModelScope.launch { savedStreamFiltersDataStore.togglePin(pin) }
    }

    /** The filters sheet's phone page (Spec 65 S9): rename, reorder and delete saved filters from a phone. */
    private val savedFiltersPhonePage = SavedFiltersPhonePage(
        scope = viewModelScope,
        start = savedFiltersServerStarter::start,
        saved = { savedStreamFiltersDataStore.state.first() },
        store = savedStreamFiltersDataStore::applyEdits,
        summary = savedFiltersServerStarter::summary
    )

    /** The phone dialog to show; null while none is open. */
    internal val savedFiltersPhone = savedFiltersPhonePage.state

    fun openSavedFiltersPhonePage() = savedFiltersPhonePage.open()

    fun closeSavedFiltersPhonePage() = savedFiltersPhonePage.close()

    /** The IMDb mark beside the meta line follows the overall ratings setting (as Home and Detail). */
    val showImdbRatings = layoutPreferenceDataStore.homeImdbRatingsVisibility
        .map { it.showRatings }
        .distinctUntilChanged()

    val p2pEnabled = torrentSettings.settings
        .map { it.p2pEnabled }
        .distinctUntilChanged()

    /**
     * Turns P2P on, then runs [onEnabled] once the setting reads on: the torrent start checks it again
     * (`TorrentService.startStream`) and would refuse a play that beat the write (Spec 219 L8-06). A
     * write that never lands runs it too: that check then says why nothing plays.
     */
    fun enableP2p(onEnabled: () -> Unit) {
        torrentSettings.setP2pEnabled(true)
        viewModelScope.launch {
            withTimeoutOrNull(P2P_SETTING_WAIT_MS) { p2pEnabled.first { it } }
            onEnabled()
        }
    }

    private inline fun updateUiStateIfChanged(
        transform: (StreamScreenUiState) -> StreamScreenUiState
    ) {
        _uiState.update { state ->
            val next = transform(state)
            if (next == state) state else next
        }
    }

    private fun scheduleStreamBadgePresentation(groups: List<AddonStreams>) {
        // Only process addon groups that haven't been badged yet
        val newGroups = groups.filter { it.addonName !in badgedAddonNames }
        if (newGroups.isEmpty()) return

        // Don't cancel a running job — let it finish its current addons.
        // After it completes, it will check for any new addons that arrived.
        if (streamBadgePresentationJob?.isActive == true) return

        // Runs on Main (viewModelScope); only the badge parse and state merge hop to
        // Default, so the bookkeeping below stays on Main (see badgedAddonNames).
        streamBadgePresentationJob = viewModelScope.launch {
            var pending = newGroups
            while (pending.isNotEmpty()) {
                withContext(Dispatchers.Default) {
                    // Spec 169 P2: one publish (and one list derive) per addon group, not per chunk:
                    // chunks of 5 only keep the match cancellable.
                    for (group in pending) {
                        // Keyed by limitKey, not badgeMergeKey: two services' copies of one torrent
                        // file share the merge key, and the whole badged stream replaces the row,
                        // so a merge-key match would give copy B copy A's URL (Spec 51 R5-7).
                        val badgedByKey = HashMap<String, Stream>()
                        for (chunk in group.streams.chunked(5)) {
                            ensureActive()
                            val chunkGroup = AddonStreams(addonName = "", addonLogo = null, streams = chunk)
                            val badgedChunk = streamBadgePresentation.apply(listOf(chunkGroup))
                                .firstOrNull()?.streams ?: chunk
                            // apply changes only badges; a row whose badges stay the same (no match, or
                            // a refresh re-badging what applySuccess merged) has nothing to publish.
                            chunk.zip(badgedChunk).forEach { (before, after) ->
                                if (after.badges != before.badges) badgedByKey[after.limitKey()] = after
                            }
                        }
                        ensureActive()
                        if (badgedByKey.isEmpty()) continue
                        updateUiStateIfChanged { state ->
                            val updatedAddonStreams = state.addonStreams.map { shown ->
                                shown.copy(
                                    streams = shown.streams.map { stream ->
                                        badgedByKey[stream.limitKey()] ?: stream
                                    }
                                )
                            }
                            // Badges change no stream's size or limit key: the hidden set stands.
                            state.copy(
                                addonStreams = updatedAddonStreams,
                                allStreams = updatedAddonStreams.flatMap { it.streams }
                            ).withListView(state.listView.hiddenVerdicts)
                        }
                    }
                }
                // Back on Main; withContext rethrows if cancelled meanwhile, so a
                // cancelled job never writes after loadStreams resets the set.
                // Mark processed addons as done
                badgedAddonNames = badgedAddonNames + pending.map { it.addonName }.toSet()
                // Check if new addons arrived while we were processing
                val currentAddons = _uiState.value.addonStreams
                pending = currentAddons.filter { it.addonName !in badgedAddonNames }
            }
        }
    }

    // Main only (written by the collector below and loadStreams' first read; read through
    // hiddenVerdictsFor by applySuccess, loadMetaDetails and rederiveList); null until the first
    // read: nothing is hidden until then.
    private var limitInputs: StreamLimitInputs? = null
    private val isEpisodeList = season != null && episode != null

    /**
     * The limit's hidden set over [streams] (Spec 51 P4), with the held limit and the link now. It
     * reads no full release facts; one that starts to must be counted in [warmReleaseFacts]' wait.
     */
    private fun hiddenVerdictsFor(streams: List<Stream>, runtimeMinutes: Int?): Map<String, HiddenStream> =
        hiddenStreamVerdicts(
            streams = streams,
            limit = limitInputs,
            transport = { NetworkTransportReader.current(context) },
            runtimeMinutes = runtimeMinutes,
            episode = isEpisodeList
        )

    /** Re-derives the list under the current streams, runtime and limit (M3). Main. */
    private fun rederiveList() {
        updateUiStateIfChanged { it.withListView(hiddenVerdictsFor(it.allStreams, it.runtime)) }
    }

    /**
     * Whether a row here can be preferred for its show (Spec 65 P6, D16): an episode of a show the
     * preference can be kept under. Films get no row menu.
     */
    val canPreferSource: Boolean = contentId != null && season != null && episode != null

    /**
     * Prefers [stream]'s source for this show, or stops preferring one (null). The viewer is
     * choosing in the open list, so auto-play is over for this visit: a Refresh after it must not
     * start the newly preferred source under them.
     */
    fun preferSource(stream: Stream?) {
        val id = contentId?.takeIf { canPreferSource } ?: return
        autoPlayHandledForSession = true
        viewModelScope.launch { preferredSourceDataStore.set(id, stream?.let(PreferredSource::of)) }
    }

    init {
        viewModelScope.launch {
            playerSettingsDataStore.streamLimitInputs.collect { inputs ->
                limitInputs = inputs
                rederiveList()
            }
        }
        if (contentId != null) {
            viewModelScope.launch {
                preferredSourceDataStore.observe(contentId).collect { preferred ->
                    updateUiStateIfChanged { it.copy(preferredSource = preferred).withListView(it.listView.hiddenVerdicts) }
                }
            }
        }
        viewModelScope.launch {
            _uiState
                .map { state -> state.directAutoPlayMessage }
                .distinctUntilChanged()
                .collectLatest { message ->
                    externalPlaybackTracker.updateAutoNextOverlayStatus(message)
                }
        }
        if (manualSelection) {
            // Returning from a playback error: keep the user on stream selection.
            autoPlayHandledForSession = true
            directAutoPlayModeInitializedForSession = true
            directAutoPlayFlowEnabledForSession = false
            _uiState.update {
                it.copy(
                    isDirectAutoPlayFlow = false,
                    showDirectAutoPlayOverlay = false,
                    autoPlayDecided = true,
                    autoPlayStream = null,
                    autoPlayPlaybackInfo = null,
                    directAutoPlayMessage = null
                )
            }
        }
        loadMetaDetails()
        loadStreams()
        startAutoRefresh()
    }

    /**
     * While the sources screen is open, asks every addon again every few seconds and adds links
     * that were not there before. Keeps going during playback and auto-play; a failed round keeps
     * the list as it is and the next round tries again.
     */
    private fun startAutoRefresh() {
        viewModelScope.launch {
            while (true) {
                delay(AUTO_REFRESH_INTERVAL_MS)
                val idle = streamLoadCompleted
                if (!idle) {
                    updateUiStateIfChanged { it.copy(autoRefreshPhase = 0) }
                    continue
                }
                updateUiStateIfChanged { it.copy(autoRefreshPhase = 1) }
                var roundOk = false
                var roundAdded = 0
                try {
                    roundOk = kotlinx.coroutines.withTimeoutOrNull(AUTO_REFRESH_TIMEOUT_MS) {
                        streamRepository.getStreamsFromAllAddons(
                            type = contentType,
                            videoId = streamRequestId,
                            season = season,
                            episode = episode,
                            forceRefresh = true
                        ).collect { result ->
                            if (result is NetworkResult.Success) roundAdded += mergeRefreshedStreams(result.data)
                        }
                        true
                    } == true
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed refresh keeps the list as it is; the next round tries again.
                }
                updateUiStateIfChanged {
                    it.copy(
                        autoRefreshPhase = 2,
                        autoRefreshRounds = it.autoRefreshRounds + 1,
                        // Rounds in a row that added no links; lives in the state so it survives a
                        // visit to the player. New links start it over.
                        autoRefreshDryRounds = if (roundAdded > 0) 0 else it.autoRefreshDryRounds + 1,
                        // Never more than the list holds: the count is net growth since the screen opened.
                        autoRefreshAdded = (it.autoRefreshAdded + roundAdded).coerceAtMost(it.allStreams.size),
                        autoRefreshLastAtMs = System.currentTimeMillis(),
                        autoRefreshLastOk = roundOk
                    )
                }
            }
        }
    }

    /** Merges one refresh round's results into the list. Returns how many links were new to it. */
    private fun mergeRefreshedStreams(fresh: List<AddonStreams>): Int {
        val current = _uiState.value
        val byName = LinkedHashMap<String, AddonStreams>()
        current.addonStreams.forEach { byName[it.addonName] = it }
        var changed = false
        var added = 0
        val badged = current.allStreams.filter { it.badges.isNotEmpty() }.associateBy { it.limitKey() }
        fresh.forEach { group ->
            if (group.streams.isEmpty()) return@forEach
            val old = byName[group.addonName]
            val newKeys = group.streams.map { it.limitKey() }.toSet()
            val oldKeys = old?.streams?.map { it.limitKey() }?.toSet().orEmpty()
            // Take the new list only when it holds something new and does not lose links.
            if (old == null || (newKeys.size >= oldKeys.size && newKeys != oldKeys)) {
                byName[group.addonName] = group.copy(
                    streams = group.streams.map { stream ->
                        val known = badged[stream.limitKey()]
                        if (known != null && stream.badges.isEmpty()) stream.copy(badges = known.badges) else stream
                    }
                )
                changed = true
                added += newKeys.count { it !in oldKeys }
            }
        }
        if (!changed) return 0
        val groups = byName.values.toList().let {
            StreamAutoPlaySelector.orderAddonStreams(it, installedAddonOrder)
        }
        val allStreams = groups.flatMap { it.streams }
        updateUiStateIfChanged {
            it.copy(
                addonStreams = groups,
                allStreams = allStreams,
                availableAddons = groups.map { g -> g.addonName },
                sourceChips = mergeSourceChipStatuses(
                    existing = it.sourceChips,
                    succeededNames = groups.map { g -> g.addonName }
                )
            ).withListView(hiddenVerdictsFor(allStreams, it.runtime))
        }
        scheduleStreamBadgePresentation(groups)
        return added
    }

    private fun SavedStateHandle.getOptionalString(key: String): String? {
        return get<String>(key)?.takeIf { it.isNotBlank() }
    }

    fun onEvent(event: StreamScreenEvent) {
        when (event) {
            is StreamScreenEvent.OnListSelected -> selectList(event.selection)
            is StreamScreenEvent.OnFilterChanged -> updateUiStateIfChanged { state ->
                if (state.facetFilter == event.filter) state
                else state.copy(facetFilter = event.filter).withListView(state.listView.hiddenVerdicts)
            }
            StreamScreenEvent.OnAutoPlayConsumed -> {
                if (autoPlayHandledForSession &&
                    _uiState.value.autoPlayStream == null &&
                    _uiState.value.autoPlayPlaybackInfo == null
                ) {
                    return
                }
                autoPlayHandledForSession = true
                directAutoPlayFlowEnabledForSession = false
                // Don't dismiss overlay if external player is active - it should
                // stay visible until user returns from external player.
                val keepOverlay = externalPlaybackTracker.isTracking
                updateUiStateIfChanged {
                    it.copy(
                        autoPlayStream = null,
                        autoPlayPlaybackInfo = null,
                        isDirectAutoPlayFlow = false,
                        showDirectAutoPlayOverlay = if (keepOverlay) true else false,
                        directAutoPlayMessage = null
                    )
                }
            }
            StreamScreenEvent.OnP2pDeclined -> {
                // First, so the resumed search cannot auto-play.
                onEvent(StreamScreenEvent.OnAutoPlayConsumed)
                resumeIncompleteLoad()
            }
            StreamScreenEvent.OnRefresh -> {
                updateUiStateIfChanged {
                    // The rows clear until the refresh lands; the hidden set stays, so a pick or a
                    // badge pass before then cannot show over-limit rows.
                    it.copy(
                        isLoading = true,
                        error = null,
                        listSelection = StreamListSelection.All,
                        facetFilter = FacetFilter.NONE,
                        listView = StreamListView(hiddenVerdicts = it.listView.hiddenVerdicts)
                    )
                }
                loadStreams(forceRefresh = true)
            }
            StreamScreenEvent.OnRetry -> loadStreams(forceRefresh = lastLoadForcedRefresh)
            StreamScreenEvent.OnResume -> {
                hostInForeground.value = true
                refreshLastPlayed()
                refreshFailureMarks()
                resumeIncompleteLoad()
            }
        }
    }

    /**
     * Reattaches to the repository-owned session if a pick stopped this screen's collector (or its
     * capped-session fill, see [cancelStreamsLoad]) before every source finished.
     */
    private fun resumeIncompleteLoad() {
        if (!streamLoadCompleted && streamLoadJob == null) loadStreams()
    }

    fun cancelStreamsLoad() {
        streamLoadScope?.cancel()
        streamLoadScope = null
        streamLoadJob = null
        streamBadgePresentationJob?.cancel()
        factsWarmJob?.cancel()
        // Stop the capped-session fill too so it doesn't compete with player startup.
        // A fill cut short leaves the manual list incomplete, so mark the load
        // incomplete: OnResume then reattaches via loadStreams, which refills.
        if (sessionFillJob?.isActive == true) streamLoadCompleted = false
        sessionFillJob?.cancel()
        updateUiStateIfChanged { it.copy(isLoading = false) }
    }

    private fun shouldUseDirectAutoPlayFlow(
        streamAutoPlayMode: StreamAutoPlayMode
    ): Boolean {
        return streamAutoPlayMode != StreamAutoPlayMode.MANUAL
    }

    private fun loadStreams(forceRefresh: Boolean = false) {
        TtffTrace.begin("streams_load_start")
        streamsLoadStartedAtMs = SystemClock.elapsedRealtime()
        sourcesFoundMs = null
        sourcesArrivedMs = null
        lastLoadForcedRefresh = forceRefresh
        ttffSourcesReadyMarked = false
        streamLoadScope?.cancel()
        streamLoadScope = null
        streamLoadJob = null
        streamBadgePresentationJob?.cancel()
        factsWarmJob?.cancel()
        if (forceRefresh || _uiState.value.addonStreams.isEmpty()) {
            badgedAddonNames = emptySet()
        }
        sourceChipErrorDismissJob?.cancel()
        sessionFillJob?.cancel()
        val newScope = kotlinx.coroutines.CoroutineScope(viewModelScope.coroutineContext + kotlinx.coroutines.SupervisorJob())
        streamLoadScope = newScope
        streamLoadJob = newScope.launch {
            streamLoadCompleted = false
            // LOAD_SPLIT: on a StreamPrefetchCache hit the addon scrape is already
            // done, yet sources_ready still measured 1,049 ms (24 Jul 2026). These
            // marks attribute that residual: three sequential DataStore reads run
            // before the scrape is even built, and applySuccess does ordering,
            // badge-merge and chip-merge work on Main afterwards. Logging only.
            val loadSplitT0 = SystemClock.elapsedRealtime()
            val playerSettings = playerSettingsDataStore.playerSettings.first()
            // Spec 51 P5: auto-play reads the held limit at its select; the collector keeps it
            // current, so this read only fills it before the collector's first value (never
            // overwriting a newer one the collector applied while it ran).
            if (limitInputs == null) {
                val read = playerSettingsDataStore.streamLimitInputs.first()
                if (limitInputs == null) limitInputs = read
            }
            android.util.Log.i(TAG, "LOAD_SPLIT playerSettings=${SystemClock.elapsedRealtime() - loadSplitT0}ms")
            // Spec 65 P6: the show's preferred source, once per load like every other auto-play input;
            // read by content id alone, as the prefetch reads it, so both rank under the same one.
            val preferredSource = contentId?.let { preferredSourceDataStore.get(it) }
            // Spec 165 S1: once per load, like the settings above. Off, auto-play never picks a torrent
            // (cached link or ranked row), so it falls back to the list rather than the consent dialog.
            val p2pEnabledForLoad = torrentSettings.settings.first().p2pEnabled
            if (manualSelection) {
                directAutoPlayModeInitializedForSession = true
                directAutoPlayFlowEnabledForSession = false
                autoPlayHandledForSession = true
            } else if (!directAutoPlayModeInitializedForSession) {
                directAutoPlayFlowEnabledForSession = shouldUseDirectAutoPlayFlow(
                    streamAutoPlayMode = playerSettings.streamAutoPlayMode
                )
                // In MANUAL mode, still enable direct auto-play if a persisted
                // binge group exists - same behavior as playNextEpisode in the player.
                if (!directAutoPlayFlowEnabledForSession &&
                    playerSettings.streamAutoPlayPreferBingeGroupForNextEpisode &&
                    playerSettings.streamAutoPlayReuseBingeGroup
                ) {
                    val bingeSplitT0 = SystemClock.elapsedRealtime()
                    val hasBingeGroup = contentId?.let { bingeGroupCacheDataStore.get(it) } != null
                    android.util.Log.i(TAG, "LOAD_SPLIT bingeGroup=${SystemClock.elapsedRealtime() - bingeSplitT0}ms")
                    if (hasBingeGroup) {
                        directAutoPlayFlowEnabledForSession = true
                    }
                }
                // A preferred source plays in MANUAL mode like the binge match (Spec 65 D20).
                if (preferredSource != null) directAutoPlayFlowEnabledForSession = true
                directAutoPlayModeInitializedForSession = true
            }

            if (
                playerSettings.streamAutoPlayMode == StreamAutoPlayMode.REGEX_MATCH &&
                !StreamAutoPlayPolicy.isRegexSelectionConfigured(playerSettings.streamAutoPlayRegex)
            ) {
                directAutoPlayFlowEnabledForSession = false
                autoPlayHandledForSession = true
            }

            val directFlowActive = directAutoPlayFlowEnabledForSession
            var resolvedAutoPlayTarget = false

            if (directFlowActive) {
                updateUiStateIfChanged {
                    it.copy(
                        isDirectAutoPlayFlow = true,
                        showDirectAutoPlayOverlay = true,
                        autoPlayDecided = true,
                        directAutoPlayMessage = if (playerSettings.showPlayerLoadingStatus) {
                            context.appLanguageContext().getString(R.string.stream_finding_source)
                        } else {
                            null
                        }
                    )
                }
            } else {
                updateUiStateIfChanged {
                    it.copy(autoPlayDecided = true)
                }
            }

            if (!autoPlayHandledForSession && playerSettings.streamReuseLastLinkEnabled) {
                var cached = streamLinkCacheDataStore.getValid(
                    contentKey = streamCacheKey,
                    maxAgeMs = playerSettings.streamReuseLastLinkCacheHours * 60L * 60L * 1000L
                )
                // Self-heal (2026-08-30, Arshad's expired-link report): resolved debrid
                // links can die inside the reuse window. A positively-dead check evicts the entry
                // and falls through to a fresh resolve instead of 404ing into the error
                // screen on re-entry.
                if (cached != null && cached.url.isNotBlank() && !withContext(Dispatchers.IO) { isHttpLinkAlive(cached.url, cached.headers) }) {
                    streamLinkCacheDataStore.evict(streamCacheKey)
                    cached = null
                }
                // A torrent link kept from a play with P2P on: not reused while it is off (kept for later).
                if (cached != null && !p2pEnabledForLoad && cached.isTorrentLink()) {
                    cached = null
                }
                if (cached != null) {
                    autoPlayHandledForSession = true
                    resolvedAutoPlayTarget = true
                    val isCachedTorrent = cached.isTorrentLink()
                    updateUiStateIfChanged {
                        it.copy(
                            autoPlayPlaybackInfo = StreamPlaybackInfo(
                                url = cached.url.takeIf { u -> u.isNotBlank() },
                                title = title,
                                streamName = cached.streamName,
                                year = cached.year ?: year,
                                isExternal = false,
                                isTorrent = isCachedTorrent,
                                infoHash = cached.infoHash,
                                ytId = null,
                                headers = cached.headers,
                                contentId = contentId ?: videoId.substringBefore(":"),
                                contentType = contentType,
                                contentName = contentName ?: title,
                                poster = poster,
                                backdrop = backdrop,
                                logo = logo,
                                videoId = videoId,
                                season = season,
                                episode = episode,
                                episodeTitle = episodeName,
                                bingeGroup = cached.bingeGroup,
                                filename = cached.filename,
                                videoHash = cached.videoHash,
                                videoSize = cached.videoSize,
                                fileIdx = cached.fileIdx,
                                sources = cached.sources,
                                contentLanguage = cached.contentLanguage ?: contentLanguage
                            )
                        )
                    }
                }
            }

            updateUiStateIfChanged {
                it.copy(
                    isLoading = forceRefresh || it.allStreams.isEmpty(),
                    error = null,
                    showDirectAutoPlayOverlay = if (directFlowActive) true else it.showDirectAutoPlayOverlay
                )
            }

            val addonsSplitT0 = SystemClock.elapsedRealtime()
            // Not first(): a cold launch straight into Stream reads the empty StateFlow seed (Spec 84 A7).
            val installedAddons = awaitInstalledAddons(addonRepository.getInstalledAddons())
            android.util.Log.i(
                TAG,
                "LOAD_SPLIT installedAddons=${SystemClock.elapsedRealtime() - addonsSplitT0}ms " +
                    "preScrapeTotal=${SystemClock.elapsedRealtime() - loadSplitT0}ms"
            )
            val installedAddonOrder = installedAddons.map { it.displayName }
            // Stream auto refresh merges later rounds under this same order.
            this@StreamScreenViewModel.installedAddonOrder = installedAddonOrder
            val persistedBingeGroup = AutoPlaySelection.persistedBingeGroup(
                playerSettings, contentId, bingeGroupCacheDataStore::get
            )

            // One argument assembly for both selection call sites below, shared
            // with the prefetch ranking (PrefetchSelectionSupplier), which must
            // predict the same winner. Every field but the hidden set is a snapshot:
            // playerSettings from one .first(), installedAddonOrder from one
            // awaitInstalledAddons read, persistedBingeGroup from one cache read.
            // [hiddenKeys] is the limit's set over the candidates being ranked, under
            // the runtime known at that select (Spec 51 D8: nothing waits for one).
            val failures = failedReleases.snapshot()
            // Spec 65 P8: what this device decodes in software, as the prefetch read it.
            val softwareOnly = DecodeCapability.softwareOnly()
            // Spec 65 S3: what this screen was asked to play, for the identity guard and film floors.
            val identity = ContentIdentity.of(
                type = contentType,
                title = contentName ?: title,
                year = year,
                season = season,
                episode = episode,
                videoId = videoId
            )
            fun inputsFor(hiddenKeys: Set<String>) = AutoPlaySelection.Inputs.fromSettings(
                settings = playerSettings,
                installedAddonOrder = installedAddonOrder,
                preferredBingeGroup = persistedBingeGroup,
                failures = failures,
                hiddenKeys = hiddenKeys,
                p2pEnabled = p2pEnabledForLoad,
                identity = identity,
                preferred = preferredSource,
                softwareOnly = softwareOnly
            )

            // Spec 219 L8-08: a reload over a list that is already up keeps the groups of addons that
            // have not answered this load yet, so Back from a film does not shrink the list to the
            // fastest addon and lose the played row. Emptied when the search ends (dropCarriedGroups).
            var carriedGroups: List<AddonStreams> = if (forceRefresh) emptyList() else _uiState.value.addonStreams
            // The limit's hidden set over this load's answers, as the last applySuccess derived it.
            var answeredHiddenKeys: Set<String> = emptySet()

            fun applySuccess(addonStreamGroups: List<AddonStreams>, isAllLoaded: Boolean) {
                val applyT0 = SystemClock.elapsedRealtime()
                val answeredNames = addonStreamGroups.mapTo(HashSet()) { it.addonName }
                val stillCarried = carriedGroups.filter { it.addonName !in answeredNames }
                val orderedAddonStreams = StreamAutoPlaySelector.orderAddonStreams(
                    addonStreamGroups + stillCarried,
                    installedAddonOrder
                )
                val applyOrderMs = SystemClock.elapsedRealtime() - applyT0

                // Preserve badges already computed by prior badge jobs so they
                // don't vanish when repository emits fresh (badge-less) streams.
                val existingBadgedStreams = _uiState.value.allStreams
                    .filter { it.badges.isNotEmpty() }
                    .associateBy { it.limitKey() }

                val mergedAddonStreams = if (existingBadgedStreams.isEmpty()) {
                    orderedAddonStreams
                } else {
                    orderedAddonStreams.map { group ->
                        group.copy(
                            streams = group.streams.map { stream ->
                                val existing = existingBadgedStreams[stream.limitKey()]
                                if (existing != null && stream.badges.isEmpty()) {
                                    stream.copy(badges = existing.badges)
                                } else {
                                    stream
                                }
                            }
                        )
                    }
                }

                val allStreams = mergedAddonStreams.flatMap { it.streams }
                val applyBadgeMs = SystemClock.elapsedRealtime() - applyT0 - applyOrderMs
                // One hidden set for the list and the select below (Spec 51 P4/P5); timed
                // inside APPLY_SPLIT's select segment.
                val hidden = hiddenVerdictsFor(allStreams, _uiState.value.runtime)
                val availableAddons = mergedAddonStreams.map { it.addonName }
                // Auto-select only after all addons have responded or the
                // configured timeout has elapsed. This gives slower addons a
                // chance to return higher-quality streams before the selector
                // picks from whatever is available.
                val shouldAutoSelect = !autoPlayHandledForSession && !resolvedAutoPlayTarget && isAllLoaded
                // Auto-play ranks this load's answers only: a carried row's link may have expired.
                val candidates = if (stillCarried.isEmpty()) {
                    allStreams
                } else {
                    mergedAddonStreams.filter { it.addonName in answeredNames }.flatMap { it.streams }
                }
                answeredHiddenKeys = if (stillCarried.isEmpty()) {
                    hidden.keys
                } else {
                    hiddenVerdictsFor(candidates, _uiState.value.runtime).keys
                }
                val autoPlayInputs = inputsFor(answeredHiddenKeys)
                // R2: the rank normally happened here, on Main.immediate, and
                // measured 398/341/379/367 ms across four runs (24 Jul 2026),
                // 94% of it inside ReleaseFactsParser.factsFor. The
                // prefetch now does it 2.6-7.6 s early. The gate below discards
                // the cached winner unless every setting that decided it still
                // holds, so a divergent pick is structurally excluded rather
                // than detected. src=live with a reason is the honest fallback
                // and must not be read as a win.
                val selectedAutoPlayStream = if (!shouldAutoSelect) {
                    null
                } else {
                    val gateT0 = SystemClock.elapsedRealtime()
                    val outcome = PrefetchedSelectionGate.resolve(
                        prefetched = com.nuvio.tv.core.stream.StreamPrefetchCache.selectionFor(
                            type = contentType,
                            videoId = streamRequestId,
                            season = season,
                            episode = episode
                        ),
                        snapshot = SelectionSnapshot(
                            inputs = autoPlayInputs,
                            installedAddonOrder = installedAddonOrder
                        ),
                        streams = candidates
                    )
                    when (outcome) {
                        is SelectionOutcome.Hit -> {
                            android.util.Log.i(
                                TAG,
                                "R2_SELECT src=prefetch " +
                                    "ms=${SystemClock.elapsedRealtime() - gateT0}"
                            )
                            outcome.stream
                        }
                        is SelectionOutcome.Live -> {
                            val live = AutoPlaySelection.select(
                                streams = candidates,
                                inputs = autoPlayInputs
                            )
                            android.util.Log.i(
                                TAG,
                                "R2_SELECT src=live reason=${outcome.reason} " +
                                    "ms=${SystemClock.elapsedRealtime() - gateT0}"
                            )
                            live
                        }
                    }
                }
                // APPLY_SPLIT: the 615-874 ms residual (24 Jul 2026) sits between the
                // stream list arriving and the sources_ready mark below. Everything
                // timed here runs on Dispatchers.Main.immediate via viewModelScope,
                // and applySuccess runs twice -- once at isAllLoaded=false and again
                // on flow completion -- so order and badge work is paid twice while
                // the ranking is paid once. selectAutoPlayStream fans out to
                // StreamQualityRank.rank, which derives facts from every stream name.
                // Logging only.
                val applySelectMs = SystemClock.elapsedRealtime() - applyT0 - applyOrderMs - applyBadgeMs
                android.util.Log.i(
                    TAG,
                    "APPLY_SPLIT allLoaded=$isAllLoaded groups=${mergedAddonStreams.size} " +
                        "streams=${allStreams.size} order=${applyOrderMs}ms badge=${applyBadgeMs}ms " +
                        "select=${applySelectMs}ms ranked=$shouldAutoSelect " +
                        "total=${SystemClock.elapsedRealtime() - applyT0}ms"
                )
                if (shouldAutoSelect && !ttffSourcesReadyMarked) {
                    ttffSourcesReadyMarked = true
                    TtffTrace.mark("sources_ready")
                }
                if (selectedAutoPlayStream != null) {
                    TtffTrace.mark("auto_selected")
                    resolvedAutoPlayTarget = true
                }

                updateUiStateIfChanged {
                    it.copy(
                        isLoading = false,
                        addonStreams = mergedAddonStreams,
                        allStreams = allStreams,
                        availableAddons = availableAddons,
                        sourceChips = mergeSourceChipStatuses(
                            existing = _uiState.value.sourceChips,
                            succeededNames = mergedAddonStreams.map { it.addonName }.filter { it in answeredNames }
                        ),
                        // Preserve an already-resolved stream: the post-collect
                        // "isAllLoaded=true" pass re-runs the selector with
                        // shouldAutoSelect=false once a target is resolved, and
                        // would otherwise clobber the real pick with null before
                        // Compose observes it.
                        autoPlayStream = selectedAutoPlayStream ?: it.autoPlayStream,
                        error = null,
                        showDirectAutoPlayOverlay = if (directAutoPlayFlowEnabledForSession || it.autoPlayPlaybackInfo != null) {
                            true
                        } else {
                            false
                        }
                    ).withListView(hidden)
                }
                scheduleStreamBadgePresentation(mergedAddonStreams)
            }

            /**
             * The search ended with [results]: carried groups it did not bring back leave the list,
             * and their chips end as failed.
             */
            fun dropCarriedGroups(results: List<AddonStreams>) {
                val answeredNames = results.mapTo(HashSet()) { it.addonName }
                val dropped = carriedGroups.map { it.addonName }.filterNot { it in answeredNames }
                carriedGroups = emptyList()
                if (dropped.isEmpty()) return
                updateUiStateIfChanged { state ->
                    state.copy(
                        sourceChips = state.sourceChips.map { chip ->
                            if (chip.name in dropped) chip.copy(status = SourceChipStatus.LOADING) else chip
                        }
                    )
                }
                applySuccess(results, isAllLoaded = false)
            }

            /** Shows the streams the meta's own video carries; false when it has none. */
            suspend fun showEmbeddedStreams(): Boolean {
                val embeddedAddonStreams = getEmbeddedStreamsFromMeta() ?: return false
                carriedGroups = emptyList()
                Log.d(
                    TAG,
                    "Using embedded video streams for videoId=$videoId count=${embeddedAddonStreams.streams.size}"
                )
                applySuccess(listOf(embeddedAddonStreams), isAllLoaded = true)
                markSourcesFound()
                updateSourceChipsForEmbedded(embeddedAddonStreams.addonName)
                if (directAutoPlayFlowEnabledForSession && !resolvedAutoPlayTarget) {
                    directAutoPlayFlowEnabledForSession = false
                    updateUiStateIfChanged {
                        it.copy(
                            isDirectAutoPlayFlow = false,
                            showDirectAutoPlayOverlay = false,
                            directAutoPlayMessage = null
                        )
                    }
                }
                return true
            }

            val embeddedLookup = embeddedMetaStreamLookup(contentId, contentType, streamRequestId)
            if (embeddedLookup == EmbeddedLookup.BEFORE_SEARCH && showEmbeddedStreams()) return@launch

            val alreadySucceededNames = if (forceRefresh) {
                emptySet()
            } else {
                _uiState.value.addonStreams.mapTo(linkedSetOf()) { it.addonName }
            }
            updateSourceChipsForFetchStart(
                installedAddons = installedAddons,
                alreadySucceededNames = alreadySucceededNames
            )

            var lastSuccessData: List<AddonStreams>? = null
            var autoSelectTriggered = false
            var timeoutElapsed = false
            val isUnlimitedTimeout = playerSettings.streamAutoPlayTimeoutSeconds == PlayerSettings.STREAM_AUTOPLAY_TIMEOUT_UNLIMITED

            val streamLoadInner = launch {
                // S4a: a completed details-page prefetch is emitted here as one
                // Success followed by completion -- exactly the shape of a very
                // fast scrape -- so the collect below and the post-collect
                // isAllLoaded=true pass behave identically. A join onto a running
                // prefetch emits the scrape's partial pools first, so the timeout
                // below picks from what arrived (Spec 141 D2). A miss returns the
                // live repository flow unchanged.
                com.nuvio.tv.core.stream.StreamPrefetchCache.streamsFor(
                    repository = streamRepository,
                    type = contentType,
                    videoId = streamRequestId,
                    season = season,
                    episode = episode,
                    forceRefresh = forceRefresh
                )
                    // Main review F2: each emission carries the FULL accumulated
                    // list and applySuccess reprocesses all of it (ordering,
                    // badge merge, chip merge) on Main. conflate() drops
                    // intermediate emissions that arrive while a presentation
                    // pass is still running — zero added latency for a lone
                    // addon, and burst arrivals from many addons collapse to
                    // one pass over the latest accumulation. The final
                    // emission is always delivered.
                    .conflate()
                    .collect { result ->
                    when (result) {
                        is NetworkResult.Success -> {
                            // Before the warm: a timeout pass that runs while it suspends applies this
                            // list, not the one before it (Spec 169 S1 red team).
                            lastSuccessData = result.data
                            sourcesArrivedMs = SystemClock.elapsedRealtime() - streamsLoadStartedAtMs
                            warmReleaseFacts(result.data)
                            applySuccess(result.data, isAllLoaded = false)

                            if (autoSelectTriggered || resolvedAutoPlayTarget || autoPlayHandledForSession) {
                                // Already resolved — nothing more to do.
                            } else if (timeoutElapsed) {
                                // Timeout elapsed: run full auto-select (binge
                                // group preferred, then fallback to mode).
                                applySuccess(result.data, isAllLoaded = true)
                                if (resolvedAutoPlayTarget) {
                                    autoSelectTriggered = true
                                } else if (directAutoPlayFlowEnabledForSession && !isUnlimitedTimeout) {
                                    // Bounded/instant timeout: no match found,
                                    // show the picker.
                                    autoPlayHandledForSession = true
                                    directAutoPlayFlowEnabledForSession = false
                                    updateUiStateIfChanged {
                                        it.copy(
                                            isDirectAutoPlayFlow = false,
                                            showDirectAutoPlayOverlay = false,
                                            directAutoPlayMessage = null
                                        )
                                    }
                                }
                            } else if (directFlowActive && (persistedBingeGroup != null || preferredSource != null)) {
                                // Before timeout: eagerly check the preferred source and the
                                // binge group only (no fallback to FIRST_STREAM/REGEX yet). If a
                                // match is found we can start playback immediately
                                // without waiting for the full timeout.
                                val orderedStreams = StreamAutoPlaySelector.orderAddonStreams(
                                    result.data, installedAddonOrder
                                )
                                val allStreams = orderedStreams.flatMap { it.streams }
                                // The set applySuccess just derived over this same data (limitKey
                                // ignores its badge merge).
                                val earlyMatch = AutoPlaySelection.select(
                                    streams = allStreams,
                                    inputs = inputsFor(answeredHiddenKeys),
                                    bingeGroupOnly = true
                                )
                                if (earlyMatch != null) {
                                    resolvedAutoPlayTarget = true
                                    autoSelectTriggered = true
                                    updateUiStateIfChanged {
                                        it.copy(
                                            autoPlayStream = earlyMatch,
                                            showDirectAutoPlayOverlay = true
                                        )
                                    }
                                }
                            }
                        }
                        is NetworkResult.Error -> if (
                            embeddedLookup != EmbeddedLookup.IF_SEARCH_EMPTY || lastSuccessData != null ||
                            !showEmbeddedStreams()
                        ) {
                            if (directAutoPlayFlowEnabledForSession) {
                                directAutoPlayFlowEnabledForSession = false
                            }
                            // Before the error: applySuccess clears it.
                            dropCarriedGroups(lastSuccessData.orEmpty())
                            updateUiStateIfChanged {
                                it.copy(
                                    isLoading = false,
                                    error = result.message,
                                    isDirectAutoPlayFlow = false,
                                    showDirectAutoPlayOverlay = false,
                                    directAutoPlayMessage = null
                                )
                            }
                        }
                        NetworkResult.Loading -> {
                            updateUiStateIfChanged {
                                it.copy(
                                    isLoading = forceRefresh || it.allStreams.isEmpty(),
                                    showDirectAutoPlayOverlay = if (directAutoPlayFlowEnabledForSession) {
                                        true
                                    } else {
                                        it.showDirectAutoPlayOverlay
                                    }
                                )
                            }
                        }
                    }
                }
                // All addons finished — run auto-select if not yet triggered
                markSourcesFound()
                if (!autoSelectTriggered) {
                    autoSelectTriggered = true
                    lastSuccessData?.let { applySuccess(it, isAllLoaded = true) }
                }
                // Shape 2: if this collect's pool was cut short by the prefetch
                // completion cap (capHit) and chips are still loading, the missing
                // sources are alive in the session, not dead. Fill the manual list
                // from the session in the background WITHOUT gating auto-select
                // (already resolved above), then mark ERROR only for genuinely dead
                // addons. Non-capHit / fully-loaded collects mark immediately, as
                // before. Detached on viewModelScope so it never defers
                // streamLoadCompleted; cancelled at the next loadStreams and by
                // cancelStreamsLoad (which then marks the load incomplete).
                val hasLoadingChips = _uiState.value.sourceChips.any {
                    it.status == SourceChipStatus.LOADING
                }
                val hasCarriedGroups = carriedGroups.any { carried ->
                    lastSuccessData.orEmpty().none { it.addonName == carried.addonName }
                }
                if ((hasLoadingChips || hasCarriedGroups) &&
                    com.nuvio.tv.core.stream.StreamPrefetchCache.capHitFor(
                        contentType, streamRequestId, season, episode
                    )
                ) {
                    sessionFillJob?.cancel()
                    sessionFillJob = viewModelScope.launch {
                        var filled = lastSuccessData
                        streamRepository.getStreamsFromAllAddons(
                            contentType, streamRequestId, season, episode
                        ).collect { fillResult ->
                            if (fillResult is NetworkResult.Success) {
                                filled = fillResult.data
                                warmReleaseFacts(fillResult.data)
                                applySuccess(fillResult.data, isAllLoaded = false)
                            }
                        }
                        filled?.let { dropCarriedGroups(it) }
                        markRemainingSourceChipsAsError()
                    }
                } else {
                    lastSuccessData?.let { dropCarriedGroups(it) }
                    markRemainingSourceChipsAsError()
                }
                if (directAutoPlayFlowEnabledForSession && !resolvedAutoPlayTarget) {
                    directAutoPlayFlowEnabledForSession = false
                    // All addons finished with no instant stream to auto-play: drop the loader and
                    // reveal the manual picker now instead of holding until the hard timeout. Clear
                    // isLoading too, so an empty result set doesn't leave the screen stuck loading.
                    updateUiStateIfChanged {
                        it.copy(
                            isLoading = false,
                            isDirectAutoPlayFlow = false,
                            showDirectAutoPlayOverlay = false,
                            directAutoPlayMessage = null
                        )
                    }
                    externalPlaybackTracker.releaseAutoNextOverlay(forceRelease = true)
                }
            }

            // Timeout semantics:
            // - 0 (instant): timeoutElapsed immediately, first addon response
            //   triggers auto-select; if no match -> dismiss overlay at once.
            // - 1-30s (bounded): wait the configured delay, then auto-select
            //   from whatever streams arrived; if no match -> dismiss overlay.
            // - unlimited: check each addon response as it arrives; if a match
            //   is found use it immediately; otherwise keep waiting until all
            //   addons finish or the hard timeout (60s) forces a fallback.
            val timeoutMs = playerSettings.streamAutoPlayTimeoutSeconds * 1_000L
            if (PlayerSettings.isBoundedTimeout(playerSettings.streamAutoPlayTimeoutSeconds)) {
                delay(timeoutMs)
            }
            timeoutElapsed = true
            if (!autoSelectTriggered && lastSuccessData != null) {
                applySuccess(lastSuccessData, isAllLoaded = true)
                if (resolvedAutoPlayTarget) {
                    autoSelectTriggered = true
                }
            }

            // For instant/bounded timeout: if streams arrived but no auto-play
            // target was resolved, tear down the overlay immediately so the
            // user sees the stream picker.
            // For unlimited: keep the overlay — we continue checking as more
            // addons respond until the hard timeout below.
            if (directFlowActive && !resolvedAutoPlayTarget && lastSuccessData != null && !isUnlimitedTimeout) {
                autoPlayHandledForSession = true
                directAutoPlayFlowEnabledForSession = false
                updateUiStateIfChanged {
                    it.copy(
                        isDirectAutoPlayFlow = false,
                        showDirectAutoPlayOverlay = false,
                        directAutoPlayMessage = null
                    )
                }
            }

            // Hard wall-clock fallback: if the upstream stream flow never terminates
            // (e.g. a stalled source keeps the stream channel open), the direct
            // autoplay overlay would otherwise stay visible indefinitely. Force a
            // teardown so the user lands in the manual stream list with whatever
            // results have already arrived.
            if (directFlowActive) {
                delay(DIRECT_AUTOPLAY_HARD_TIMEOUT_MS)
                // A resolved target that never actually started playback (e.g. a dead
                // Reuse Last Link) leaves the loader up, since every earlier teardown is
                // gated on !resolvedAutoPlayTarget. Only stuck if still foregrounded: a
                // stopped screen (player on top, app backgrounded) is not a stuck loader.
                val hasResolvedOverlay = resolvedAutoPlayTarget &&
                    _uiState.value.showDirectAutoPlayOverlay
                if (hasResolvedOverlay) {
                    DirectAutoPlayWatchdogPolicy.awaitForeground(hostInForeground)
                }
                val phantomStuck = DirectAutoPlayWatchdogPolicy.shouldTearDownResolvedTarget(
                    resolvedAutoPlayTarget = resolvedAutoPlayTarget,
                    hostInForeground = hostInForeground.value,
                    showDirectAutoPlayOverlay = _uiState.value.showDirectAutoPlayOverlay
                )
                if ((directAutoPlayFlowEnabledForSession && !resolvedAutoPlayTarget) || phantomStuck) {
                    Log.w(TAG, "Direct autoplay hard timeout reached; falling back to manual selection")
                    lastSuccessData?.let {
                        if (!autoSelectTriggered) {
                            autoSelectTriggered = true
                            applySuccess(it, isAllLoaded = true)
                        } else {
                            // A list still waiting on its facts parse (Spec 169 D3) is applied before
                            // the cancel below drops it; selects nothing, keeps the resolved pick.
                            applySuccess(it, isAllLoaded = false)
                        }
                    }
                    if (!resolvedAutoPlayTarget || phantomStuck) {
                        directAutoPlayFlowEnabledForSession = false
                        updateUiStateIfChanged {
                            it.copy(
                                isLoading = false,
                                isDirectAutoPlayFlow = false,
                                showDirectAutoPlayOverlay = false,
                                autoPlayPlaybackInfo = null,
                                directAutoPlayMessage = null
                            )
                        }
                        externalPlaybackTracker.releaseAutoNextOverlay(forceRelease = true)
                        streamLoadInner.cancel()
                        markRemainingSourceChipsAsError()
                    }
                }
            }
            // Wait for the inner collection to actually finish before
            // marking the load as completed.  Without this join the outer
            // coroutine races past the timeout/hard-timeout blocks and
            // sets streamLoadCompleted = true while addons are still
            // being fetched — which makes OnResume think there is nothing
            // left to do when the user returns from the player.
            streamLoadInner.join()
            // Only mark completed if the coroutine was NOT cancelled.
            // ensureActive() throws CancellationException if the scope
            // was cancelled (e.g. user selected a stream and navigated
            // to the player), preventing a false "completed" flag that
            // would block resumption on return.
            ensureActive()
            streamLoadCompleted = true
        }
    }

    /**
     * Spec 169 D3: parses each arriving stream's release facts on Default, so the filter, the rows
     * and a live auto-play rank read [ReleaseFactsMemo] on Main instead of parsing there. Under a
     * facet filter the list derive reads every shown row's facts, so the list waits for the parse.
     * Otherwise the list derive reads none but a preferred source's few matching rows (the hidden set
     * reads only [ReleaseFactsParser.resolutionOf]'s cheap path on a miss), so the list lands at once and the parse runs behind it; rows and a live
     * rank that run meanwhile parse their misses on Main, as before. Not awaited for a rank: a
     * prefetch-gate hit reads no facts, and waiting would add the whole parse to its time to play.
     * Called before applySuccess, never inside it: applySuccess must not suspend (D3-R1), or the
     * timeout pass could apply an older list over a newer one.
     */
    private suspend fun warmReleaseFacts(groups: List<AddonStreams>) {
        val streams = groups.flatMap { it.streams }
        factsWarmJob?.cancel()
        if (!_uiState.value.facetFilter.isEmpty) {
            withContext(Dispatchers.Default) { ReleaseFactsMemo.warm(streams) }
        } else {
            factsWarmJob = viewModelScope.launch(Dispatchers.Default) { ReleaseFactsMemo.warm(streams) }
        }
    }

    private fun updateSourceChipsForFetchStart(
        installedAddons: List<com.nuvio.tv.domain.model.Addon>,
        alreadySucceededNames: Set<String> = emptySet()
    ) {
        val addonNames = installedAddons
            .filter { it.supportsStreamResourceForChip(contentType) }
            .map { it.displayName }

        val orderedNames = addonNames.distinct()
        if (orderedNames.isEmpty()) {
            updateUiStateIfChanged { it.withSourceChips(emptyList()) }
            return
        }

        updateUiStateIfChanged { state ->
            state.withSourceChips(
                orderedNames.map { name ->
                    if (name in alreadySucceededNames) {
                        SourceChipItem(name = name, status = SourceChipStatus.SUCCESS)
                    } else {
                        SourceChipItem(name = name, status = SourceChipStatus.LOADING)
                    }
                }
            )
        }
    }

    private fun updateSourceChipsForEmbedded(name: String) {
        updateUiStateIfChanged { state ->
            val chips = if (state.sourceChips.any { it.name == name }) {
                state.sourceChips.map { chip ->
                    if (chip.name == name) chip.copy(status = SourceChipStatus.SUCCESS) else chip
                }
            } else {
                listOf(SourceChipItem(name = name, status = SourceChipStatus.SUCCESS))
            }
            state.withSourceChips(chips)
        }
    }

    private fun mergeSourceChipStatuses(
        existing: List<SourceChipItem>,
        succeededNames: List<String>
    ): List<SourceChipItem> {
        if (succeededNames.isEmpty()) return existing
        if (existing.isEmpty()) {
            return succeededNames.distinct().map { name ->
                SourceChipItem(name = name, status = SourceChipStatus.SUCCESS)
            }
        }

        val successSet = succeededNames.toSet()
        val updated = existing.map { chip ->
            if (chip.name in successSet) chip.copy(status = SourceChipStatus.SUCCESS) else chip
        }.toMutableList()

        val knownNames = updated.map { it.name }.toSet()
        succeededNames.forEach { name ->
            if (name !in knownNames) {
                updated += SourceChipItem(name = name, status = SourceChipStatus.SUCCESS)
            }
        }
        return updated
    }

    private fun markRemainingSourceChipsAsError() {
        var markedAnyError = false
        updateUiStateIfChanged { state ->
            val hasPending = state.sourceChips.any { it.status == SourceChipStatus.LOADING }
            if (!hasPending) return@updateUiStateIfChanged state
            markedAnyError = true
            state.copy(
                sourceChips = state.sourceChips.map { chip ->
                    if (chip.status == SourceChipStatus.LOADING) {
                        chip.copy(status = SourceChipStatus.ERROR)
                    } else {
                        chip
                    }
                }
            )
        }
        if (markedAnyError) {
            scheduleErrorChipRemoval()
        }
    }

    private fun scheduleErrorChipRemoval() {
        sourceChipErrorDismissJob?.cancel()
        sourceChipErrorDismissJob = viewModelScope.launch {
            delay(1600L)
            updateUiStateIfChanged { state ->
                val remaining = state.sourceChips.filterNot { it.status == SourceChipStatus.ERROR }
                if (remaining.size == state.sourceChips.size) state else state.withSourceChips(remaining)
            }
        }
    }

    private fun com.nuvio.tv.domain.model.Addon.supportsStreamResourceForChip(type: String): Boolean =
        streamRequestType(type, streamRequestId) != null

    private suspend fun getEmbeddedStreamsFromMeta(): AddonStreams? {
        val metaId = contentId?.takeIf { it.isNotBlank() } ?: return null
        val result = metaRepository.getMetaFromAllAddons(type = contentType, id = metaId)
            .first { it !is NetworkResult.Loading }
        val meta = (result as? NetworkResult.Success)?.data ?: return null
        // Match the request id: a meta-level play with a defaultVideoId names a
        // video other than videoId (= meta id).
        val video = meta.videos.firstOrNull { it.id == streamRequestId } ?: return null
        if (video.streams.isEmpty()) return null

        val streams = video.streams.map { stream ->
            stream.copy(
                name = stream.name ?: stream.title ?: stream.description ?: embeddedStreamFallbackName,
                addonName = embeddedStreamGroupName,
                addonLogo = null
            )
        }

        return AddonStreams(
            addonName = embeddedStreamGroupName,
            addonLogo = null,
            streams = streams
        )
    }

    /** One meta read per entry: the plot and IMDb rating always, the route's missing art and facts when absent. */
    private fun loadMetaDetails() {
        val requiresMetadataLookup = genres.isNullOrBlank() || year.isNullOrBlank() || runtime == null
        val metaId = contentId ?: videoId.substringBefore(":")
        if (metaId.isBlank() || contentType.isBlank()) return

        viewModelScope.launch {
            val result = metaRepository.getMetaFromAllAddons(type = contentType, id = metaId)
                .first { it !is NetworkResult.Loading }

            if (result !is NetworkResult.Success) return@launch

            val meta = result.data
            // The route never carries the plot or the rating: written on every entry.
            val description = streamDescription(meta, season, episode)
            if (!requiresMetadataLookup) {
                updateUiStateIfChanged { it.copy(description = description, imdbRating = meta.imdbRating) }
                return@launch
            }
            val metaGenres = meta.genres.takeIf { it.isNotEmpty() }
                ?.joinToString(" • ") { localizedGenreLabel(context, it) }
            val metaYear = extractReleaseYear(meta.releaseInfo)
            val metaRuntime = streamRuntimeMinutes(meta, season, episode)

            updateUiStateIfChanged { state ->
                val next = state.copy(
                    poster = state.poster ?: meta.poster,
                    backdrop = state.backdrop ?: meta.backdropUrl,
                    logo = state.logo ?: meta.logo,
                    genres = state.genres?.takeIf { it.isNotBlank() } ?: metaGenres,
                    year = state.year?.takeIf { it.isNotBlank() } ?: metaYear,
                    runtime = state.runtime ?: metaRuntime,
                    description = description,
                    imdbRating = meta.imdbRating
                )
                // A runtime landing after the streams re-derives the list (Spec 51 M3).
                if (next.runtime == state.runtime) next
                else next.withListView(hiddenVerdictsFor(next.allStreams, next.runtime))
            }
        }
    }

    /** A user's pick; the hidden set stands (Spec 51 M7). */
    private fun selectList(selection: StreamListSelection) {
        updateUiStateIfChanged { state ->
            if (state.listSelection == selection) state
            else state.copy(listSelection = selection).withListView(state.listView.hiddenVerdicts)
        }
    }

    fun onInternalPlayerLaunching() {
        updateUiStateIfChanged {
            it.copy(showDirectAutoPlayOverlay = false, directAutoPlayMessage = null)
        }
    }

    /** True when this screen was reached by an auto-next that the user has since aborted, so its
     *  pending auto-launch should be skipped (fall back to the source list). */
    fun isAutoNextContinuationAborted(): Boolean = externalPlaybackTracker.isAutoNextContinuationAborted()

    fun consumeAbortedAutoNextContinuation() = externalPlaybackTracker.consumeAbortedAutoNextContinuation()

    /** Release the MainActivity auto-next loader once this Stream screen has settled. Hides the
     *  overlay only; it must not abort the chain, or a fast settle would suppress the next advance. */
    fun dismissExternalAutoNextOverlay() {
        externalPlaybackTracker.releaseAutoNextOverlay(forceRelease = true)
    }

    // Foreground gate for the stuck-loader timeout; set false on ON_STOP (player on top, external
    // stream in another app, app backgrounded). True at init since the screen starts visible.
    private val hostInForeground = MutableStateFlow(true)

    fun onHostStopped() {
        hostInForeground.value = false
    }

    /**
     * Spec 75: the Finding sources step ends when the load's collect completes (every addon answered
     * or gave up), never at an auto-play timeout pass, which also runs while addons are still out.
     */
    private fun markSourcesFound() {
        if (sourcesFoundMs == null && streamsLoadStartedAtMs > 0L) {
            sourcesFoundMs = SystemClock.elapsedRealtime() - streamsLoadStartedAtMs
        }
    }

    /**
     * Press-time entry point: builds the playback info for the selected stream.
     * Nothing is resolved (addon streams arrive playable; a Usenet row's target is
     * resolved by the player); the TTFF marks keep
     * their historical names so traces stay comparable. The source search is
     * cancelled only for a stream that opens something ([StreamPlaybackInfo.hasTarget]):
     * pressing an addon's info row leaves it running (Spec 84 A4).
     */
    fun playbackInfoFor(stream: Stream): StreamPlaybackInfo {
        TtffTrace.mark("resolve_start")
        TtffTrace.mark("resolve_skip_direct")
        val playbackInfo = StreamPlaybackInfo(
            // A built-in Usenet row opens its target; the player resolves it (Spec 163 F7.5).
            url = stream.getStreamUrl() ?: stream.usenet?.targetUrl(),
            title = _uiState.value.title,
            streamName = stream.name ?: stream.addonName,
            year = year,
            isExternal = stream.isExternal(),
            isTorrent = stream.isTorrent(),
            infoHash = stream.getEffectiveInfoHash(),
            ytId = stream.ytId,
            headers = stream.behaviorHints?.proxyHeaders?.request,
            contentId = contentId ?: videoId.substringBefore(":"),  // Use explicit contentId or extract from videoId
            contentType = contentType,
            contentName = contentName ?: title,
            poster = poster,
            backdrop = backdrop,
            logo = logo,
            videoId = videoId,
            season = season,
            episode = episode,
            episodeTitle = episodeName,
            bingeGroup = stream.behaviorHints?.bingeGroup,
            filename = stream.behaviorHints?.filename,
            videoHash = stream.behaviorHints?.videoHash,
            // Structured size first, else the size in the stream text (Spec 33: the per-film
            // network rule needs size / runtime; no addon sends a bitrate).
            videoSize = StreamTextSizeParser.effectiveSizeBytes(stream),
            // Already resolved by loadMetadataIfNeeded, including the per-episode
            // case; the route value is only a seed for it.
            runtimeMinutes = _uiState.value.runtime,
            addonName = stream.addonName,
            addonLogo = stream.addonLogo,
            streamDescription = stream.description,
            fileIdx = stream.getEffectiveFileIdx(),
            sources = stream.sources,
            contentLanguage = contentLanguage,
            subtitles = stream.subtitles,
            launchStartedAtMs = TtffTrace.t0ElapsedMsOrNull(),
            // A pick before every addon answered: the search up to the latest list it arrived with
            // (not the time spent browsing it); none when no list arrived from this load.
            sourcesFoundMs = sourcesFoundMs ?: sourcesArrivedMs
        )
        if (playbackInfo.hasTarget) cancelStreamsLoad()

        val url = playbackInfo.url
        // NonCancellable: auto-play leaves this screen at once, and the write must survive it (Spec 204 X1-04).
        if (stream.usenet != null) {
            // Spec 163 D26: a Usenet target is never saved for reuse (its handle dies with the process; Z13), and the
            // title's saved link goes, so Reuse last link does not jump back to a source the user moved away from.
            pendingCacheSaveJob = viewModelScope.launch(NonCancellable) { streamLinkCacheDataStore.evict(streamCacheKey) }
        } else if (!url.isNullOrBlank() && !playbackInfo.isExternal) {
            pendingCacheSaveJob = viewModelScope.launch(NonCancellable) {
                streamLinkCacheDataStore.save(
                    contentKey = streamCacheKey,
                    url = url,
                    streamName = playbackInfo.streamName,
                    headers = playbackInfo.headers,
                    filename = playbackInfo.filename,
                    videoHash = playbackInfo.videoHash,
                    videoSize = playbackInfo.videoSize,
                    bingeGroup = playbackInfo.bingeGroup,
                    contentLanguage = contentLanguage,
                    year = year
                )
            }
        }
        return playbackInfo
    }

    /**
     * Spec 75 S6: re-reads the failure store's marks (on every resume: entry, and each return, so a
     * source the player just gave up on is marked); the first read loads the store from disk.
     */
    private fun refreshFailureMarks() {
        viewModelScope.launch {
            val recent = withContext(Dispatchers.IO) { failedReleases.recent() }
            _uiState.update { it.copy(recentFailures = recent) }
        }
    }

    /**
     * P10 "Last played", read on every resume: entry, and Back from a player, whose own saves
     * (torrents, source switches) the cache holds too. Any age counts: the marker is not the
     * reuse window.
     */
    private fun refreshLastPlayed() {
        viewModelScope.launch {
            pendingCacheSaveJob?.join()
            val cached = streamLinkCacheDataStore.getValid(streamCacheKey, maxAgeMs = Long.MAX_VALUE)
            updateUiStateIfChanged { it.copy(lastPlayed = cached?.toLastPlayed()) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        savedFiltersPhonePage.close()
        streamLoadScope?.cancel()
        streamLoadScope = null
        streamLoadJob = null
        sourceChipErrorDismissJob?.cancel()
    }
}

/**
 * X17: the id addon stream/subtitle requests use. A meta-level play whose meta names a
 * `behaviorHints.defaultVideoId` carries it as the route's streamRequestId; absent or
 * blank, streams are requested for [videoId] itself. [videoId] stays the playback
 * identity (player, watch progress, link cache: see [streamLinkCacheKey]).
 */
internal fun resolveStreamRequestId(routeStreamRequestId: String?, videoId: String): String =
    routeStreamRequestId?.takeIf { it.isNotBlank() } ?: videoId

/** Reuse-last-link cache key (persisted): keyed by the playback videoId, never the request id. */
internal fun streamLinkCacheKey(contentType: String, videoId: String): String =
    "${contentType.lowercase()}|$videoId"

/** When the streams embedded in the meta's own videos are looked for. */
internal enum class EmbeddedLookup { NEVER, BEFORE_SEARCH, IF_SEARCH_EMPTY }

/**
 * Looks before the search for type "other", and when the requested video is not an id of the meta (e.g. a
 * defaultVideoId or channel video). An ordinary episode or film never waits for the meta (Spec 204 L8-04); under a
 * prefixed id (`kitsu:1:4`, `tmdb:603`) an empty search still looks, for an add-on that serves its streams only in
 * its meta. Compares [streamRequestId] because that is the id the lookup matches the meta's videos against.
 */
internal fun embeddedMetaStreamLookup(
    contentId: String?,
    contentType: String,
    streamRequestId: String
): EmbeddedLookup {
    val metaId = contentId?.takeIf { it.isNotBlank() } ?: return EmbeddedLookup.NEVER
    if (contentType.isBlank()) return EmbeddedLookup.NEVER
    val belongsToMeta = streamRequestId.equals(metaId, ignoreCase = true) ||
        streamRequestId.startsWith("$metaId:", ignoreCase = true)
    return when {
        contentType.equals("other", ignoreCase = true) || !belongsToMeta -> EmbeddedLookup.BEFORE_SEARCH
        ':' in metaId -> EmbeddedLookup.IF_SEARCH_EMPTY
        else -> EmbeddedLookup.NEVER
    }
}

data class StreamPlaybackInfo(
    val url: String?,
    val title: String,
    val streamName: String,
    val year: String?,
    val isExternal: Boolean,
    val isTorrent: Boolean,
    val infoHash: String?,
    val ytId: String?,
    val headers: Map<String, String>?,
    // Watch progress metadata
    val contentId: String?,
    val contentType: String?,
    val contentName: String?,
    val poster: String?,
    val backdrop: String?,
    val logo: String?,
    val videoId: String?,
    val season: Int?,
    val episode: Int?,
    val episodeTitle: String?,
    val bingeGroup: String?,
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val runtimeMinutes: Int? = null,
    val addonName: String? = null,
    val addonLogo: String? = null,
    val streamDescription: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String>? = null,
    val contentLanguage: String? = null,
    /** The selected stream's own subtitles; not persisted, so cached-link replays carry none. */
    val subtitles: List<com.nuvio.tv.domain.model.Subtitle> = emptyList(),
    // TTFF T.1: SystemClock.elapsedRealtime() at the press that started this
    // launch (title press for auto-select, stream selection for manual).
    val launchStartedAtMs: Long? = null,
    /** Spec 75: how long finding sources took (the Finding sources step); null for a reused cached link. */
    val sourcesFoundMs: Long? = null,
    /** Spec 131 D4: the user pressed this row (set by the Stream screen's row press), not an auto-play pick. */
    val handPicked: Boolean = false
) {
    /** Whether a press opens anything: a url (player or browser), or a torrent with its info hash. */
    val hasTarget: Boolean get() = url != null || (isTorrent && infoHash != null)
}

/**
 * [chips] as the source chips, re-derived (Spec 51 m3): a picked addon whose chip left the row
 * (failed and removed, uninstalled before a reload) is dropped back to All, so a later reload that
 * brings its chip back does not reopen an empty view of it. Every writer that can drop a name
 * goes through here; applySuccess only adds names and re-derives itself.
 */
private fun StreamScreenUiState.withSourceChips(chips: List<SourceChipItem>): StreamScreenUiState =
    copy(sourceChips = chips, listSelection = listSelection.keptIn(sourceChipAddonNames(availableAddons, chips)))
        .withListView(listView.hiddenVerdicts)

/** [allStreams] derived under [listSelection], [facetFilter], [hidden] and the addon list (Spec 51 P4). */
private fun StreamScreenUiState.withListView(hidden: Map<String, HiddenStream>): StreamScreenUiState =
    copy(
        listView = deriveStreamList(
            all = allStreams,
            selection = listSelection,
            hidden = hidden,
            chipAddons = sourceChipAddonNames(availableAddons, sourceChips),
            filter = facetFilter,
            facetsOf = StreamFacetMemo::valuesOf,
            preferred = preferredSource
        )
    )

/**
 * A Stream list's runtime from its meta: the episode's for an episode, else the title's. The
 * Stream screen's own lookup and the Details prefetch's (Spec 51 P5), so both rank alike.
 */
internal fun streamRuntimeMinutes(meta: Meta, season: Int?, episode: Int?): Int? =
    if (season != null && episode != null) meta.episodeVideo(season, episode)?.runtime
    else parseRuntimeMinutes(meta.runtime)?.takeIf { it > 0 }

/** The meta's video for [season] / [episode]; null for a movie or an episode the meta lacks. */
internal fun Meta.episodeVideo(season: Int?, episode: Int?): Video? =
    if (season == null || episode == null) null
    else videos.firstOrNull { it.season == season && it.episode == episode }

/** The plot under the Stream screen title: the episode's overview, else the title's description. */
internal fun streamDescription(meta: Meta, season: Int?, episode: Int?): String? =
    meta.episodeVideo(season, episode)?.overview?.takeIf { it.isNotBlank() }
        ?: meta.description?.takeIf { it.isNotBlank() }

/** A cached link that needs TorrServer: a hash and no http url (Stream.isTorrent's rule for a kept link). */
private fun com.nuvio.tv.data.local.CachedStreamLink.isTorrentLink(): Boolean = infoHash != null && url.isNullOrBlank()
