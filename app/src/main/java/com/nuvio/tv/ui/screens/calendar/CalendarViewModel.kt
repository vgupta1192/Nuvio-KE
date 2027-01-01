package com.nuvio.tv.ui.screens.calendar

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.calendar.CalendarAgenda
import com.nuvio.tv.core.calendar.CalendarCacheSnapshot
import com.nuvio.tv.core.calendar.CalendarLoadResult
import com.nuvio.tv.core.calendar.CalendarRepository
import com.nuvio.tv.core.calendar.FollowedSeries
import com.nuvio.tv.core.calendar.buildCalendarAgenda
import com.nuvio.tv.core.calendar.buildCalendarFollowSet
import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.screens.home.ContinueWatchingRatingGate
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@HiltViewModel
class CalendarViewModel internal constructor(
    private val calendarRepository: CalendarRepository,
    private val libraryRepository: LibraryRepository,
    private val watchProgressRepository: WatchProgressRepository,
    private val profileManager: ProfileManager,
    private val metaRepository: MetaRepository,
    private val activeRatingCap: ActiveRatingCap,
    private val activeContentFilter: ActiveContentFilter,
    private val titleTagLookup: TitleTagLookup,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault
) : ViewModel() {

    @Inject
    constructor(
        calendarRepository: CalendarRepository,
        libraryRepository: LibraryRepository,
        watchProgressRepository: WatchProgressRepository,
        profileManager: ProfileManager,
        metaRepository: MetaRepository,
        activeRatingCap: ActiveRatingCap,
        activeContentFilter: ActiveContentFilter,
        titleTagLookup: TitleTagLookup
    ) : this(
        calendarRepository = calendarRepository,
        libraryRepository = libraryRepository,
        watchProgressRepository = watchProgressRepository,
        profileManager = profileManager,
        metaRepository = metaRepository,
        activeRatingCap = activeRatingCap,
        activeContentFilter = activeContentFilter,
        titleTagLookup = titleTagLookup,
        computeDispatcher = Dispatchers.Default,
        nowProvider = System::currentTimeMillis,
        zoneIdProvider = ZoneId::systemDefault
    )

    private val _uiState = MutableStateFlow<CalendarUiState>(CalendarUiState.Loading)
    val uiState: StateFlow<CalendarUiState> = _uiState.asStateFlow()

    /** [force] is Retry; otherwise the page is brought up to date behind what it shows. */
    private data class LoadRequest(val profileId: Int, val nonce: Int, val force: Boolean)

    private val loadRequest = MutableStateFlow<LoadRequest?>(null)
    private var handledNonce = 0

    /** The schedule last loaded, for a rebuild that must not wait for it. */
    private var loaded: Pair<Int, CalendarCacheSnapshot>? = null
    private var limits: CalendarLimits? = null

    /** Kept across rebuilds under the same limits, so a series already let through does not blink. */
    private var titleGate: CalendarTitleGate? = null
    private var titleGateJob: Job? = null

    init {
        viewModelScope.launch {
            combine(profileManager.activeProfileId, loadRequest) { profileId, request ->
                profileId to request
            }.collectLatest { (profileId, request) ->
                val pending = request?.takeIf { it.nonce > handledNonce }
                if (pending != null) handledNonce = pending.nonce
                val own = pending?.takeIf { it.profileId == profileId }
                loadForProfile(
                    profileId = profileId,
                    force = own?.force == true,
                    keepShown = own?.force == false
                )
            }
        }
        // The page stays alive behind other screens: a title hidden there is gone before it returns.
        viewModelScope.launch {
            activeContentFilter.settingsChanges().drop(1).collect { request(force = false) }
        }
    }

    fun retry() = request(force = true)

    /**
     * The page is back in view: what has aired, Today and the schedule may be out of date. A first
     * load still running does all that itself.
     */
    fun onResume() {
        if (_uiState.value != CalendarUiState.Loading) request(force = false)
    }

    private fun request(force: Boolean) {
        loadRequest.update { LoadRequest(profileManager.activeProfileId.value, (it?.nonce ?: 0) + 1, force) }
    }

    /** With [keepShown] the shown page stays until its replacement is ready, unless the limits changed. */
    private suspend fun loadForProfile(profileId: Int, force: Boolean, keepShown: Boolean): Unit = coroutineScope {
        if (!keepShown) _uiState.value = CalendarUiState.Loading
        val gate = try {
            gateFor(CalendarLimits(activeRatingCap.current(), activeContentFilter.current()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Profile limits read failed: ${e::class.simpleName}")
            _uiState.value = CalendarUiState.Error(null)
            return@coroutineScope
        }

        val known = loaded?.takeIf { keepShown && it.first == profileId }?.second
        val snapshot = known ?: load(profileId, force) ?: return@coroutineScope
        val snapshots = MutableStateFlow(snapshot)
        if (known != null && !known.isFresh(nowProvider())) {
            launch {
                // A failed refresh hands back the snapshot already shown.
                calendarRepository.getOrRefresh(profileId).snapshotOrNull()?.let {
                    loaded = profileId to it
                    snapshots.value = it
                }
            }
        }

        combine(
            snapshots,
            libraryRepository.libraryItems,
            watchProgressRepository.allProgress,
            watchProgressRepository.watchedItems,
            ::AgendaInputs
        ).collectLatest { showAgenda(it, gate) }
    }

    /** The schedule for a first load or Retry; null after showing the error. */
    private suspend fun load(profileId: Int, force: Boolean): CalendarCacheSnapshot? {
        val result = if (force) {
            calendarRepository.refresh(profileId, force = true)
        } else {
            calendarRepository.getOrRefresh(profileId)
        }
        val snapshot = result.snapshotOrNull()
        if (snapshot == null) {
            _uiState.value = CalendarUiState.Error((result as? CalendarLoadResult.Error)?.cause?.message)
            return null
        }
        loaded = profileId to snapshot
        return snapshot
    }

    private fun CalendarLoadResult.snapshotOrNull(): CalendarCacheSnapshot? = when (this) {
        is CalendarLoadResult.Ready -> snapshot
        is CalendarLoadResult.Error -> cachedSnapshot
    }

    /** The gate for [current], null when nothing can be hidden. New limits hide the page until it is checked again. */
    private fun gateFor(current: CalendarLimits): CalendarTitleGate? {
        if (current == limits) return titleGate
        if (limits != null) _uiState.value = CalendarUiState.Loading
        limits = current
        titleGateJob?.cancel()
        titleGate = null
        if (!current.hidesNothing) {
            val job = SupervisorJob(viewModelScope.coroutineContext[Job])
            titleGateJob = job
            titleGate = CalendarTitleGate(
                scope = viewModelScope + job,
                limits = current,
                lookUpRating = ContinueWatchingRatingGate.metaRepositoryLookup(metaRepository),
                tagLookup = titleTagLookup,
                verdictDispatcher = computeDispatcher
            )
        }
        return titleGate
    }

    private suspend fun showAgenda(inputs: AgendaInputs, gate: CalendarTitleGate?) {
        val followed = withContext(computeDispatcher) {
            buildCalendarFollowSet(inputs.libraryItems, inputs.allProgress, inputs.watchedItems)
        }
        if (followed.isEmpty()) {
            _uiState.value = CalendarUiState.EmptyNoSeries
            return
        }
        val watchedShowEpisodes = watchProgressRepository.getWatchedShowEpisodes()
        val now = nowProvider()
        suspend fun agendaOf(series: List<FollowedSeries>): CalendarAgenda = withContext(computeDispatcher) {
            buildCalendarAgenda(
                followed = series,
                entries = inputs.snapshot.entries,
                watchedEpisodesByContentId = watchedShowEpisodes,
                nowEpochMs = now,
                horizonEndEpochMs = inputs.snapshot.horizonEndEpochMs,
                zoneId = zoneIdProvider()
            )
        }

        val everything = agendaOf(followed)
        if (gate == null) return show(everything)
        // Only series with an episode on the page are checked: each may cost a lookup.
        val shownNames = everything.days.flatMap { it.episodes }.groupBy({ it.contentId }, { it.seriesName })
        val scheduledIds = shownNames.keys
        if (scheduledIds.isEmpty()) return show(everything)
        val allowedIds = gate.allowed(
            followed.mapNotNull { series ->
                // Judged on every name its cards show: a synced series can have none of its own.
                shownNames[series.contentId]?.let { names ->
                    series.copy(name = (listOf(series.name) + names).filter(String::isNotBlank).distinct().joinToString(" "))
                }
            }
        )
        if (_uiState.value !is CalendarUiState.Content) {
            // Opens on a whole page where it can: the list takes its start position from the first one.
            withTimeoutOrNull(FIRST_CHECK_MS) { allowedIds.first { it.containsAll(scheduledIds) } }
                ?: withTimeoutOrNull(NOTHING_YET_MS) { allowedIds.first { it.isNotEmpty() } }
        }
        allowedIds.collect { ids -> show(agendaOf(followed.filter { it.contentId in ids })) }
    }

    private fun show(agenda: CalendarAgenda) {
        _uiState.value = if (agenda.days.isEmpty()) {
            CalendarUiState.EmptyNothingAhead
        } else {
            CalendarUiState.Content(agenda)
        }
    }

    private data class AgendaInputs(
        val snapshot: CalendarCacheSnapshot,
        val libraryItems: List<LibraryEntry>,
        val allProgress: List<WatchProgress>,
        val watchedItems: List<WatchedItem>
    )

    private companion object {
        const val TAG = "CalendarViewModel"

        /** How long a first page waits for every series to be checked, then for any one to be let through. */
        const val FIRST_CHECK_MS = 2_000L
        const val NOTHING_YET_MS = 8_000L
    }
}
