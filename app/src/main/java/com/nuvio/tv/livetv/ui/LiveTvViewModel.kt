package com.nuvio.tv.livetv.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.ScreensaverController
import com.nuvio.tv.core.player.SleepPlay
import com.nuvio.tv.core.player.SleepTarget
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.livetv.data.ChannelRepository
import com.nuvio.tv.livetv.data.GuideCandidate
import com.nuvio.tv.livetv.data.GuideCandidates
import com.nuvio.tv.livetv.data.GuideRepository
import com.nuvio.tv.livetv.data.GuideShift
import com.nuvio.tv.livetv.data.HiddenChannelStore
import com.nuvio.tv.livetv.data.LiveAspectStore
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.data.LiveReminder
import com.nuvio.tv.livetv.data.LiveReminderId
import com.nuvio.tv.livetv.data.LiveReminders
import com.nuvio.tv.livetv.data.LiveTvUserState
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import com.nuvio.tv.livetv.data.localDayStartMs
import com.nuvio.tv.livetv.model.Channel
import com.nuvio.tv.livetv.model.EpgOverride
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.parse.EpgSnapshot
import com.nuvio.tv.livetv.player.LivePlayer
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.livetv.player.StreamHealth
import com.nuvio.tv.livetv.player.StreamHealthRecord
import com.nuvio.tv.livetv.player.StreamHealthStore
import com.nuvio.tv.livetv.source.IptvMetadataRepository
import com.nuvio.tv.livetv.source.LiveSource
import com.nuvio.tv.livetv.source.LiveSourceManager
import com.nuvio.tv.livetv.source.SourceKind
import com.nuvio.tv.livetv.ui.search.LiveChannelSearch
import com.nuvio.tv.livetv.ui.search.LiveChannelSearchIndex
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.ZoneId
import javax.inject.Inject

/** What the Live TV screen draws (D16), minus the tune state ([LivePlayer.state]). */
data class LiveTvUiState(
    /** The stores are loading or the first rows are being derived: the static skeleton. */
    val loading: Boolean = true,
    /** A playlist or `tv` addon exists; false = the "Add a channel source" empty state. */
    val hasChannelSources: Boolean = false,
    val filter: LiveTvFilter = LiveTvFilter.initial,
    /** Favorites and Recents counts (the pickers carry their own, [pickers]). */
    val counts: Map<LiveTvFilter, Int> = emptyMap(),
    /** The pickers' values: [filter] when it is a Browse, else the last one (kept while Favorites or Recents show). */
    val browse: LiveTvFilter.Browse = LiveTvFilter.initial,
    /** The three pickers' options under [browse] (Spec 38 Q1); null while loading. */
    val pickers: Pickers? = null,
    /** Category key -> label as first written ([Lineup.categoryLabels]). */
    val categoryLabels: Map<String, String> = emptyMap(),
    val rows: List<LiveRow> = emptyList(),
    /** The minute the rows were derived at (the info block's minutes left). */
    val nowMs: Long = 0L,
    /** List or the guide grid (Spec 67 D7 Q1); switches together with [guide]. */
    val view: LiveTvView = LiveTvView.LIST,
    /** [rows] laid out for the grid; null in [LiveTvView.LIST] (no layout work there). */
    val guide: GuideRows? = null,
    /** Live search while open (Spec 111): [rows] and [guide] are then its results, not [filter]'s. */
    val search: LiveSearch? = null,
    /** The profile has a channel limit (Spec 220 D10): what changes Live TV for the whole home is not offered. */
    val limited: Boolean = false,
    /** A [limited] profile with nothing to show: no channel, favorite or recent (Spec 220 stage A5). */
    val nothingAllowed: Boolean = false
)

/**
 * Open live search (Spec 111 D8, D9): the [query] as typed and its [hits] in rank order (blank = none
 * yet) out of [total] listable channels (0 while the stores load). [pending] while the index for the
 * rows' lineup is still being made: [hits] are then the last results still listed (none before the
 * first index), so the screen neither says "no match" nor drops the focused row meanwhile. [hit] gives
 * a row's match, for its highlight ([LiveChannelSearchIndex.highlight]).
 */
data class LiveSearch(
    val query: String,
    val hits: List<LiveChannelSearch.Hit<Channel>>,
    val pending: Boolean = false,
    val total: Int = 0
) {
    // Built with the state on the derive dispatcher, not by the first row that reads a mark.
    private val byKey = hits.associateBy { it.item.key }

    fun hit(key: String): LiveChannelSearch.Hit<Channel>? = byKey[key]
}

/**
 * The side panel's guide facts for one channel (D16, L7d), read when the panel opens: [current] is the
 * guide in use (null = none), [pickedNone] the user chose No guide, [currentNow] the current
 * guide's programme now, [guides] how many guides are cached, [candidates] Choose guide's list,
 * [sourceNames] each guide source's name by id. [loading]: the guides are not read and matched yet
 * (Spec 115 D5): the rest is empty and the panel says so.
 */
data class LiveGuidePanel(
    val current: EpgRef?,
    val pickedNone: Boolean,
    val currentNow: String?,
    val guides: Int,
    val candidates: List<GuideCandidate>,
    val sourceNames: Map<String, String>,
    val loading: Boolean = false
)

/** The channel the sleep timer stopped, and when (wall clock; Spec 222 X3-01). */
data class LiveSleepStop(val channel: Channel, val atMs: Long)

/**
 * The Live TV screen's state (Spec 34 L7a): loads the stores, refreshes stale sources off the UI
 * path on open (D14), and derives the rows. Enrichment reruns only when channels, source ids, metadata
 * or hidden keys change, EPG matching also on guide or override changes; now/next re-derives each
 * minute for the shown filter.
 * Owns the screen's [LivePlayer] and releases it with the screen. The preview follows list focus
 * once it rests [PREVIEW_REST_MS] (Q2); the info block ([info]) follows it at once. Full screen
 * (L7c) zaps within the shown filter ([zap]) and swaps to the channel tuned before ([lastChannel]).
 * While a channel tunes or plays the OLED screensaver holds off (the VOD player's rule). The hold-OK
 * side panel (L7d) picks a channel's guide ([guidePanel], [chooseGuide]), steps its stream
 * ([nextStream]), hides it ([hideChannel]) and toggles its favorite ([toggleFavorite], L8).
 * The profile's favorites, recents, last filter and last view live in [LiveTvUserStore] (L8-D1..D3); lost
 * channels (Favorites and Recents only) are never tuned (L8-D4). Right on a row opens its day
 * schedule ([schedule], Spec 67 G2); the profile's view ([selectView], G3) shows the rows as the
 * list or the guide grid ([LiveTvUiState.guide]). [derive] runs the row derivation.
 * Live search (Spec 111: [openSearch], [setSearchQuery], [closeSearch]) swaps the rows for its results
 * while open; the profile's Preview on focus ([previewOnFocus], D10) off stops only the resting tune
 * (D13: the open's first rest still tunes, and return and resume still play the focused row).
 * A profile's channel limit (Spec 220 D10, [channelLimit]) is applied in the lineup, which everything shown
 * comes from, and once more at each tune ([permitted]); a channel that leaves it while playing stops.
 * A later programme can be given a reminder ([toggleReminder], Spec 225 D4), which follows the guide while the
 * screen shows; the reminder card's Watch asks for its channel through [LiveReminderLink] ([openAsked]).
 * The sleep timer (Spec 222 X3-01, [sleepTimer]) stops the channel: none starts by itself after that ([sleepStopped]).
 * A channel's picture shape in full screen ([aspects], [setAspect], Spec 225 D5) is one for the whole TV.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LiveTvViewModel internal constructor(
    private val sourceManager: LiveSourceManager,
    private val channelRepository: ChannelRepository,
    private val guideRepository: GuideRepository,
    private val metadataRepository: IptvMetadataRepository,
    private val hiddenStore: HiddenChannelStore,
    private val health: StreamHealthStore,
    private val userStore: LiveTvUserStore,
    private val screensaver: ScreensaverController,
    val player: LivePlayer,
    profileManager: ProfileManager,
    channelsStore: ProfileLiveChannelsStore,
    private val reminderLink: LiveReminderLink,
    private val aspectStore: LiveAspectStore,
    val sleepTimer: SleepTimer,
    private val derive: CoroutineDispatcher
) : ViewModel() {

    @Inject
    constructor(
        sourceManager: LiveSourceManager,
        channelRepository: ChannelRepository,
        guideRepository: GuideRepository,
        metadataRepository: IptvMetadataRepository,
        hiddenStore: HiddenChannelStore,
        health: StreamHealthStore,
        userStore: LiveTvUserStore,
        screensaver: ScreensaverController,
        player: LivePlayer,
        profileManager: ProfileManager,
        channelsStore: ProfileLiveChannelsStore,
        reminderLink: LiveReminderLink,
        aspectStore: LiveAspectStore,
        sleepTimer: SleepTimer
    ) : this(
        sourceManager, channelRepository, guideRepository, metadataRepository, hiddenStore, health, userStore,
        screensaver, player, profileManager, channelsStore, reminderLink, aspectStore, sleepTimer, Dispatchers.Default
    )

    // The channel side of the stores is read: rows may show (Spec 115 I2). False again after an unload (Spec 146).
    private val loaded = MutableStateFlow(false)

    // The cached guides are read: matching may start. Until then rows show without now/next (D5).
    private val guidesRead = MutableStateFlow(false)

    // The screen is started (between its LifecycleStartEffect's start and stop): a read after an unload waits for it.
    private val shown = MutableStateFlow(false)

    // Counts screen starts: each owes one stale refresh, asked for or not while an earlier one still runs.
    private val visits = MutableStateFlow(0)

    // WhileSubscribed, plus the held values let go once the stores unload (Spec 146): they reach the channels.
    private val whileSubscribedUntilUnload = whileSubscribedResetOn(STOP_TIMEOUT_MS, sourceManager.unloads)

    // The filter shown; null until the opening filter is chosen from the saved one (Q1, L8-D3).
    private val filter = MutableStateFlow<LiveTvFilter?>(null)

    // The pickers' values: the last Browse selected; Favorites and Recents leave it as it was (Spec 38 Q1).
    private val browse = MutableStateFlow(LiveTvFilter.initial)

    // List or grid (Spec 67 D7 Q1); set from the saved one before the first rows show.
    private val view = MutableStateFlow(LiveTvView.LIST)

    // The last row focused (the info block, focus on return); seeded with the last-watched channel (Q1).
    private val _focusedKey = MutableStateFlow<String?>(null)
    val focusedKey: StateFlow<String?> = _focusedKey

    private var previewJob: Job? = null

    // Spec 161 D1: a full-screen zap run's pending tune, the [previewJob] it set while that job is still it; any
    // other tune, focus or cancel of [previewJob] ends the run.
    private var zapRest: Job? = null

    // Spec 111 D14: until the first tune, a resting focus tunes even with Preview on focus off, so Off opens
    // on the row the screen first rests on, as On does. A first focus that cannot tune (a lost row, the pill
    // of an empty filter, a rest cut short) passes it on to the next rest that can, as On's first tune
    // would. Any tune (rest, OK, zap, resume) settles it.
    private var openTuneOwed = true

    private val _sleepStopped = MutableStateFlow<LiveSleepStop?>(null)

    /** Set while Live TV rests after the sleep timer, also across leaving and coming back; any channel press ends it. */
    val sleepStopped: StateFlow<LiveSleepStop?> = _sleepStopped

    /** Live TV as the sleep timer sees it. */
    val sleepTarget: SleepTarget = object : SleepTarget {
        // An unavailable channel can come back by itself.
        override fun sleepPlay() =
            if (player.state.value is LiveTuneState.Idle) SleepPlay.Nothing else SleepPlay.MustStop

        override fun sleepStop() {
            val channel = player.state.value.channel ?: return
            _sleepStopped.value = LiveSleepStop(channel, System.currentTimeMillis())
            previewJob?.cancel()
            player.stop()
        }
    }

    // The channel tuned before the current one (held Back in full screen; the zap banner's "HOLD BACK Last channel"); in memory (L8-D7).
    private val _previousKey = MutableStateFlow<String?>(null)
    val previousKey: StateFlow<String?> = _previousKey

    // Source ids in order and each playlist's header tvg-shift (Spec 94 T2): what the lineup reads of the sources.
    private val sourceFacts = sourceManager.sources
        .map { list -> list.map { it.id } to GuideShift.headerShifts(list.associate { it.id to it.playlistAttrs }) }
        .distinctUntilChanged()
    private val guideCountries = sourceManager.sources.map(LiveTvModel::guideCountries).distinctUntilChanged()

    // The profile this ViewModel opened under; null while loading. It never serves another one.
    private val openedProfileId: StateFlow<Int?> = profileManager.storedActiveProfileId.filterNotNull().take(1)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The profile's channel limit (Spec 220 D10); null while it loads and while another profile is active: then
     * there is no lineup and nothing tunes. Eager, so a gate asked while the screen is away has today's answer.
     */
    private val channelLimit: StateFlow<LiveChannelLimit?> =
        combine(openedProfileId, profileManager.storedActiveProfileId) { opened, active -> opened?.takeIf { it == active } }
            .distinctUntilChanged()
            .flatMapLatest { id -> if (id == null) flowOf(null) else channelsStore.limitFor(id) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private data class SourceKinds(val hasChannels: Boolean, val hasGuides: Boolean)

    // A playlist or `tv` addon exists (else the empty state); a guide source exists (else no loading line, D5).
    private val sourceKinds = sourceManager.sources
        .map { list -> SourceKinds(list.any { it.kind != SourceKind.XMLTV }, hasGuideSource(list)) }
        .distinctUntilChanged()

    // The guide sources' one home is guideCountries (an XMLTV guide, an Xtream login's own guide; Spec 109 S2.2).
    private fun hasGuideSource(sources: List<LiveSource>): Boolean = LiveTvModel.guideCountries(sources).isNotEmpty()

    /**
     * Null until the channel stores have loaded and the first lineup is derived from them, so the
     * screen never shows an empty list on open; the guides may still be reading ([refs]). Keyed on
     * source ids and header shifts only: a source's status writes during refresh do not rerun
     * enrichment. Shared: rows and matching both read it. Null too without a [channelLimit].
     */
    private val lineup: StateFlow<Lineup?> = combine(
        loaded,
        channelRepository.channels,
        sourceFacts,
        combine(metadataRepository.metadata, hiddenStore.keys, ::Pair),
        channelLimit
    ) { loaded, all, (ids, shifts), (meta, hidden), limit ->
        if (loaded && limit != null) LiveTvModel.lineup(all, ids, meta, hidden, shifts, limit) else null
    }
        .flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    /** The profile's favorites, recents and last filter; null until the store has emitted. */
    private val userState: StateFlow<LiveTvUserState?> = userStore.state
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /**
     * The favorite keys as stored: the side panel's toggle (its row snapshot would go stale). Eager,
     * so the panel's first frame has the real set, not an empty one ("Add" flashing on a favorite).
     */
    val favoriteKeys: StateFlow<Set<String>> = userState
        .map { it?.favorites?.toSet().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** The profile's Preview on focus (Spec 111 D10): on until the store says otherwise. */
    val previewOnFocus: StateFlow<Boolean> = userState
        .map { it?.previewOnFocus ?: true }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    private val reminders: StateFlow<List<LiveReminder>> = openedProfileId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else userStore.remindersFor(id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The programmes with a reminder (Spec 225 D4): their bells and the OK hint. */
    val reminderIds: StateFlow<Set<LiveReminderId>> = reminders
        .map { list -> list.mapTo(HashSet()) { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** The channel a reminder card's Watch asked for, until [openAsked]. */
    val reminderAsked: StateFlow<LiveReminderLink.Ask?> = reminderLink.asked

    /** Each source's name by id: a lost row's "<source> no longer lists it" (L8-D4). */
    val sourceNames: StateFlow<Map<String, String>> = sourceManager.sources
        .map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyMap())

    // Recents in the order shown, taken at open and each time Recents is selected again: a live order
    // would re-sort the list under the user 10 s into each channel, and zapping would bounce between
    // its top two rows. The store keeps the live order (L8-D2).
    private val shownRecents = MutableStateFlow<List<String>?>(null)

    /** The lineup with the profile's lists resolved against it; null until both exist. */
    private val listed: StateFlow<Pair<Lineup, UserLists>?> = combine(lineup, userState, shownRecents) { l, user, shown ->
        if (l == null || user == null) null else l to userLists(l, user, shown)
    }.flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    private fun userLists(lineup: Lineup, user: LiveTvUserState, recents: List<String>? = null): UserLists =
        LiveTvModel.userLists(lineup, user.favorites, recents ?: user.recentKeys, user.favoritesOrdered)

    /**
     * Null until the cached guides are read and the first lineup is matched against them (Spec 115 I2):
     * rows show without now/next meanwhile. [guidesRead] turns back only after an unload (Spec 146) and
     * `stateIn` keeps its value through a WhileSubscribed restart, so later changes keep the last refs until
     * rematched: the loading line shows for the first read only (and the first after an unload), never
     * during a refresh or on a plain return to the screen (D5).
     */
    private val refs: StateFlow<Map<String, EpgRef>?> = combine(
        lineup.filterNotNull(),
        guideCountries,
        guideRepository.guides,
        channelRepository.overrides,
        guidesRead
    ) { l, countries, guides, overrides, read ->
        if (read) LiveTvModel.guideRefs(l.channels, countries, guides, overrides) else null
    }
        .flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    /** Whether rows still wait for their first guide match: no [refs] yet and a guide source exists (D5). */
    private fun awaitingFirstMatch(refs: Map<String, EpgRef>?, hasGuideSource: Boolean): Boolean =
        refs == null && hasGuideSource

    /**
     * Wall clock at each minute boundary: now/next and progress move with it. One ticker for rows
     * and info; no replay once it stopped (a reopen derives from the current time, not a stale one).
     */
    private val minute: SharedFlow<Long> = flow {
        while (true) {
            val now = System.currentTimeMillis()
            emit(now)
            delay(MINUTE_MS - now % MINUTE_MS)
        }
    }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS, replayExpirationMillis = 0), replay = 1)

    private val guidesAtMinute = combine(guideRepository.guides, minute, ::Pair)

    // Spec 111: the search query; null = search closed.
    private val searchQuery = MutableStateFlow<String?>(null)

    /**
     * The search index of the rows' lineup (the one [listed] carries), made while search is open (it
     * folds every name) and only when that lineup changes (not for a favorite or a recent). Held and let
     * go like the lineup: released on an unload (Spec 146) and when search closes.
     */
    private val searchIndex: StateFlow<LiveChannelSearchIndex?> = combine(
        listed.map { it?.first }.distinctUntilChanged { a, b -> a === b },
        searchQuery.map { it != null }.distinctUntilChanged()
    ) { lineup, open -> if (open && lineup != null) LiveChannelSearchIndex(lineup) else null }
        .flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    // The query's hits from the index they came from (uiState checks it is the rows' lineup's); null while closed.
    private class SearchResult(val index: LiveChannelSearchIndex?, val query: String) {
        val hits = index?.search(query)
    }

    // Every listable channel, whatever the filter (D8), ranked (D9).
    private val search: Flow<SearchResult?> = combine(searchIndex, searchQuery) { index, query ->
        query?.let { SearchResult(index, it) }
    }

    /**
     * [result] against the rows' [lineup]. An index of another lineup (the frames after a hide or a
     * refresh, until it is made again) gives pending results: its hits that this lineup still lists,
     * matched again against this lineup's names and numbers (a renamed or renumbered channel gets its
     * right tier and highlight, or drops out).
     */
    private fun liveSearch(result: SearchResult, lineup: Lineup): LiveSearch {
        val total = lineup.channels.size
        val index = result.index ?: return LiveSearch(result.query, emptyList(), pending = true, total = total)
        val hits = result.hits.orEmpty()
        if (index.lineup === lineup) return LiveSearch(result.query, hits, total = total)
        if (hits.isEmpty()) return LiveSearch(result.query, emptyList(), pending = true, total = total)
        val listed = lineup.channels.associateBy { it.key }
        val still = hits.mapNotNull { listed[it.item.key] }
        val kept = LiveChannelSearch.search(
            still,
            result.query,
            name = { LiveChannelSearch.prepare(it.shownName) },
            native = { LiveChannelSearch.prepareNative(it.altNames) },
            number = { lineup.numbers[it.key] }
        )
        return LiveSearch(result.query, kept, pending = true, total = total)
    }

    private data class Selection(
        val filter: LiveTvFilter?,
        val browse: LiveTvFilter.Browse,
        val view: LiveTvView,
        val pickers: Pickers?
    )

    // The pickers' options derive with their browse in one step (never a frame of the old counts) and
    // apart from the minute ticker and search, which never change them.
    private val selection = combine(filter, browse, view, listed) { filter, browse, view, listed ->
        Selection(filter, browse, view, listed?.let { (lineup, lists) -> LiveTvModel.pickers(lineup, browse, lists) })
    }

    // The grid's layout inputs: made again only when one of them changes, not each minute (bounds move at
    // local midnight) or on a Guide <-> Compact switch or favorite toggle.
    private class GuideInputs(
        val channels: ShownChannels,
        val refs: Map<String, EpgRef>,
        val guides: Map<String, EpgSnapshot>,
        val bounds: GuideBounds
    ) {
        fun sameAs(o: GuideInputs): Boolean =
            channels.list == o.channels.list && refs == o.refs && guides == o.guides && bounds == o.bounds
    }

    /**
     * What uiState shows apart from the minute (Spec 179 P207): derived when an input changes, never on the tick,
     * which only dates [rows] (a [LiveRows] derives the rows read) and checks the grid's day bounds.
     */
    private class Untimed(
        val state: LiveTvUiState,
        val rows: LiveRows.Base? = null,
        val refs: Map<String, EpgRef> = emptyMap(),
        val guides: Map<String, EpgSnapshot> = emptyMap()
    )

    private val untimed: Flow<Untimed> = combine(
        sourceKinds,
        listed,
        refs,
        combine(selection, search, ::Pair),
        guideRepository.guides
    ) { kinds, listed, refs, (selection, search), guides ->
        val (filter, browse, view, pickers) = selection
        if (listed == null || filter == null) {
            Untimed(
                LiveTvUiState(
                    loading = true, filter = filter ?: LiveTvFilter.initial, browse = browse, view = view,
                    // Open search stays open (pending) while the stores are read again.
                    search = search?.let { LiveSearch(it.query, emptyList(), pending = true) }
                )
            )
        } else {
            val (lineup, lists) = listed
            val liveSearch = search?.let { liveSearch(it, lineup) }
            // Open search shows its results in rank order instead of the filter's channels.
            val channels = liveSearch?.let { s -> s.hits.map { it.item } } ?: LiveTvModel.filtered(lineup, filter, lists)
            val matched = refs.orEmpty()
            Untimed(
                LiveTvUiState(
                    loading = false,
                    hasChannelSources = kinds.hasChannels,
                    filter = filter,
                    counts = LiveTvModel.counts(lists),
                    browse = browse,
                    pickers = pickers,
                    categoryLabels = lineup.categoryLabels,
                    view = view,
                    search = liveSearch,
                    limited = lineup.limit.limited,
                    nothingAllowed = lineup.limit.limited && lineup.channels.isEmpty() &&
                        lists.favorites.isEmpty() && lists.recents.isEmpty()
                ),
                LiveRows.Base(
                    ShownChannels(channels), lineup.numbers, matched, guides, lists.favoriteKeys,
                    awaitingFirstMatch(refs, kinds.hasGuides)
                ),
                matched,
                guides
            )
        }
    }

    val uiState: StateFlow<LiveTvUiState> = flow {
        // Confined to this collection so cancelling the pipeline (unload or stop, Spec 146) drops it
        // without a shared field racing an unload; List view and the loading state also clear it.
        var guideLayout: Pair<GuideInputs, GuideRows>? = null
        combine(untimed, minute, ::Pair).collect { (s, nowMs) ->
            val base = s.rows
            if (base == null) {
                guideLayout = null
                emit(s.state)
            } else {
                val guide = if (!s.state.view.isGrid) {
                    guideLayout = null
                    null
                } else {
                    val zone = ZoneId.systemDefault()
                    val inputs = GuideInputs(base.channels, s.refs, s.guides, LiveTvGuideGrid.bounds(nowMs, zone))
                    guideLayout?.takeIf { it.first.sameAs(inputs) }?.second
                        ?: LiveTvGuideGrid.rows(base.channels, s.refs, s.guides, inputs.bounds).also {
                            // The day chips' answer, worked out here rather than on the main thread (Spec 179 P217).
                            it.dayData(localDayStartMs(nowMs, zone, 1))
                            guideLayout = inputs to it
                        }
                }
                emit(s.state.copy(rows = LiveRows(base, nowMs), nowMs = nowMs, guide = guide))
            }
        }
    }.flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, LiveTvUiState())

    /** The info block's channel (D16): the focused row, whatever the filter; null before any focus. */
    val info: StateFlow<LiveRow?> = combine(
        lineup,
        refs,
        sourceKinds,
        _focusedKey,
        guidesAtMinute
    ) { lineup, refs, kinds, key, (guides, nowMs) ->
        val channel = key?.let { lineup?.channel(it) }
        if (lineup == null || channel == null) null
        else LiveTvModel.rows(
            listOf(channel), lineup.numbers, refs.orEmpty(), guides, nowMs,
            guideLoading = awaitingFirstMatch(refs, kinds.hasGuides)
        ).single()
    }.flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    // The open day schedule (Spec 67 G2): its channel and a per-open id; null = closed. The id makes a
    // close-then-reopen of one channel a new value, even when the null between them is conflated.
    private data class ScheduleOpen(val key: String, val id: Int)
    private val scheduleOpen = MutableStateFlow<ScheduleOpen?>(null)
    private var nextScheduleId = 0

    /**
     * The open day schedule (Spec 67 G2, D3): the channel's guide programmes as today and tomorrow in
     * the device zone, re-derived each minute. Null when closed, or once the channel or its guide is gone.
     */
    val schedule: StateFlow<LiveSchedule?> = combine(
        combine(lineup, refs, ::Pair),
        scheduleOpen,
        sourceNames,
        guidesAtMinute
    ) { (lineup, refs), open, names, (guides, nowMs) ->
        val key = open?.key
        val channel = key?.let { lineup?.channel(it) }
        val ref = key?.let { refs?.get(it) }
        val programmes = ref?.let { r ->
            guides[r.epgSourceId]?.let { guide ->
                guide.programmesOf(r.epgChannelId, channel?.let { GuideShift.forGuide(it, guide, r.epgChannelId) } ?: 0L)
            }
        }
        if (lineup == null || refs == null || channel == null || ref == null || programmes == null) {
            null
        } else {
            val zone = ZoneId.systemDefault()
            LiveSchedule(
                openId = open.id,
                row = LiveTvModel.rows(listOf(channel), lineup.numbers, refs, guides, nowMs).single(),
                guideId = ref.epgSourceId,
                guideName = names[ref.epgSourceId],
                today = LiveTvSchedule.day(programmes, nowMs, zone, 0),
                tomorrow = LiveTvSchedule.day(programmes, nowMs, zone, 1),
                nowMs = nowMs
            )
        }
    }.flowOn(derive)
        .stateIn(viewModelScope, whileSubscribedUntilUnload, null)

    // No replay, as [packAddedEvents]: only a screen showing now has a full screen to leave.
    private val channelTakenEvents = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** The playing channel's key when it left a limited profile's lineup and was stopped: full screen returns to the list. */
    val channelTaken: Flow<String> = channelTakenEvents

    init {
        // The one loader: reads the channel side, then the guides ([loaded], [guidesRead]), then refreshes
        // stale sources on each screen start (Spec 220 L13-01: this ViewModel outlives the screen). A pass
        // ends after the source it is on once the screen leaves, and none begins while it is away; a start during
        // a pass owes one more after it. Spec 146: each unload (a movie started; refused while a pass runs)
        // restarts the loader, cancelling a read in progress; every read after the first waits for the screen to
        // show (never during the movie), then resumes the preview once the guide matches are back.
        viewModelScope.launch {
            hiddenStore.load()
            var started = false
            sourceManager.unloads.collectLatest {
                loaded.value = false
                guidesRead.value = false
                val reread = started
                started = true
                if (reread) shown.first { it }
                sourceManager.loadChannels()
                loaded.value = true
                sourceManager.loadGuides()
                guidesRead.value = true
                if (reread) {
                    // The preview takes the channel's guide logo from the matches (tune).
                    refs.first { it != null }
                    if (shown.value) tuneFocused()
                }
                visits.collect { if (shown.value) sourceManager.refreshStale(mayContinue = { shown.value }) }
            }
        }
        viewModelScope.launch { aspectStore.load() }
        // Zapping reads the cooling records before any tune here has loaded them.
        viewModelScope.launch { health.load() }
        viewModelScope.launch {
            player.state
                .map { it is LiveTuneState.Tuning || it is LiveTuneState.Playing }
                .distinctUntilChanged()
                .collectLatest { on ->
                    screensaver.setPlaybackActive(on)
                    // The flag is one for all players: a film left for a channel (a reminder's Watch) clears it when
                    // its screen has faded out, after the channel started. Taken back while this one plays.
                    if (on) screensaver.playbackActive.collect { if (!it) screensaver.setPlaybackActive(true) }
                }
        }
        viewModelScope.launch {
            player.state
                .map { s -> s.channel?.key?.takeIf { s is LiveTuneState.Tuning || s is LiveTuneState.Playing } }
                .distinctUntilChanged()
                .collect { reminderLink.setPlaying(this@LiveTvViewModel, it) }
        }
        // Spec 225 stage D2: "If the guide moves the programme, the reminder moves with it".
        viewModelScope.launch {
            shown.collectLatest { on ->
                if (!on) return@collectLatest
                combine(lineup, refs, guideRepository.guides, reminders, ::movedReminders).flowOn(derive).collect { moved ->
                    val id = openedProfileId.value
                    if (moved.isNotEmpty() && id != null) userStore.moveReminders(id, moved)
                }
            }
        }
        // Spec 220 D10: a limited profile's player never keeps a channel its lineup does not hold (a lost one counts
        // as held), whatever its state, so a wait or a quiet re-tune ends too.
        viewModelScope.launch {
            shown.collectLatest { on ->
                if (!on) return@collectLatest
                combine(lineup, player.state.map { it.channel?.key }.distinctUntilChanged(), ::Pair).collect { (lineup, key) ->
                    if (lineup != null && lineup.limit.limited && key != null && lineup.channel(key) == null) {
                        previewJob?.cancel()
                        player.stop()
                        channelTakenEvents.tryEmit(key)
                    }
                }
            }
        }
        // Another profile became active: this one's channel stops, wherever the app shows.
        viewModelScope.launch {
            combine(openedProfileId, profileManager.storedActiveProfileId) { opened, active -> opened != null && active != opened }
                .distinctUntilChanged()
                .collect { other ->
                    if (other) {
                        previewJob?.cancel()
                        player.stop()
                    }
                }
        }
        // Q1 (L8-D3): open on the saved filter (else Favorites when one is listed, else All),
        // focus on the last-watched channel. The rows wait for this (filter null = loading).
        viewModelScope.launch {
            val (lineup, user) = combine(lineup.filterNotNull(), userState.filterNotNull(), ::Pair).first()
            val lists = userLists(lineup, user)
            shownRecents.value = user.recentKeys
            // The newest recent still held (a hidden or pruned head is passed over).
            if (_focusedKey.value == null) _focusedKey.value = lists.recents.firstOrNull()?.key
            view.value = LiveTvView.fromId(user.lastView)
            selectFilter(LiveTvFilter.opening(user.lastFilter, lists.favorites.isNotEmpty()))
        }
        // A pill selects on focus: save the one focus settles on, not every pill passed.
        viewModelScope.launch {
            filter.filterNotNull().drop(1).collectLatest { f ->
                delay(FILTER_SAVE_MS)
                userStore.setLastFilter(f.id)
            }
        }
        // Recents (L8-D2): a channel counts as watched after playing RECENT_AFTER_MS straight.
        viewModelScope.launch {
            player.state
                .map { (it as? LiveTuneState.Playing)?.channel?.key }
                .distinctUntilChanged()
                .collectLatest { key ->
                    if (key == null) return@collectLatest
                    delay(RECENT_AFTER_MS)
                    userStore.recordWatched(key, System.currentTimeMillis())
                }
        }
    }

    fun selectFilter(filter: LiveTvFilter) {
        if (filter == LiveTvFilter.Recents && this.filter.value != LiveTvFilter.Recents) {
            userState.value?.let { shownRecents.value = it.recentKeys }
        }
        if (filter is LiveTvFilter.Browse) browse.value = filter
        this.filter.value = filter
    }

    /** The View picker (Spec 67 D7 Q1): shows [view] and keeps it for the profile's next visit. */
    fun selectView(view: LiveTvView) {
        if (this.view.value == view) return
        this.view.value = view
        viewModelScope.launch { userStore.setLastView(view.id) }
    }

    /**
     * Preview on focus (Spec 111 D10), kept for the profile; off: a resting focus never tunes, except the
     * open's first ([openTuneOwed]; D13, Q1 2026-11-23). Return and resume play the focused row either way.
     */
    fun togglePreviewOnFocus() {
        viewModelScope.launch { userStore.togglePreviewOnFocus() }
    }

    /** Opens live search with an empty query (Spec 111): no results until something is typed. */
    fun openSearch() {
        if (searchQuery.value == null) searchQuery.value = ""
    }

    /** The query being searched, read at once (the derived [LiveTvUiState.search] trails it); null = closed. */
    val searchText: String? get() = searchQuery.value

    /** The field's text while search is open; ignored once it is closed. */
    fun setSearchQuery(query: String) {
        if (searchQuery.value != null) searchQuery.value = query
    }

    /** Closes live search: the rows are the filter's again. */
    fun closeSearch() {
        searchQuery.value = null
    }

    /**
     * A row took focus: the info block follows now, the preview once focus rests (Q2) unless Preview
     * on focus is off (Spec 111 D10). A lost channel's row never tunes: the preview keeps its channel
     * (L8-D4).
     */
    fun onRowFocused(channel: Channel) {
        _focusedKey.value = channel.key
        previewJob?.cancel()
        if (isTunedTo(channel) || channel.lost || _sleepStopped.value != null) return
        previewJob = viewModelScope.launch {
            delay(PREVIEW_REST_MS)
            // The loader's resume may have tuned it meanwhile (Spec 146). The setting is read when the rest
            // ends, so a switch either way made during the rest counts (its store write lands after a hop).
            if (!isTunedTo(channel) && (previewOnFocus.value || openTuneOwed)) tune(channel)
        }
    }

    /**
     * OK on a row, Next channel, a zap: tune at once (no rest). False for a lost channel (L8-D4) or a
     * removed source's (Spec 147 F27) or one the profile may not see ([permitted]), so no full screen, banner or
     * schedule opens on nothing.
     */
    fun tuneNow(channel: Channel): Boolean {
        // Before focus moves: Back to a lost last channel must leave focus on the tuned one.
        if (channel.lost || sourceGone(channel) || permitted(channel) == null) return false
        _focusedKey.value = channel.key
        previewJob?.cancel()
        if (!isTunedTo(channel)) tune(channel)
        return true
    }

    /**
     * Up/Down and CH ± in full screen, CH ± in the list, Next channel (Q3, L8-D6): tunes the shown
     * filter's row [step] from the tuned channel, passing over lost channels and channels whose
     * every stream is cooling (D16; a channel that just gave up has its streams recorded as
     * failed). Returns the zapped-to key; null when no other channel qualifies.
     * [atRest] (full-screen Up/Down and CH ±, Spec 161 D1): the first press tunes at once; a press within
     * [PREVIEW_REST_MS] of the last one steps from the banner's channel ([focusedKey]) and only moves it, and the
     * channel the presses stop on tunes [PREVIEW_REST_MS] after the last, so a quick run tunes its first and last.
     */
    fun zap(step: Int, atRest: Boolean = false): String? {
        val inRun = atRest && zapRunLive()
        val from = if (inRun) _focusedKey.value else player.state.value.channel?.key ?: _focusedKey.value
        val now = System.currentTimeMillis()
        val records = health.records.value
        val target = LiveTvModel.zapRow(uiState.value.rows, from, step) {
            it.lost || sourceGone(it) || permitted(it) == null || StreamHealth.allCooling(it.streams, records, now)
        }?.channel ?: return null
        if (!inRun && !tuneNow(target)) return null
        if (!atRest) return target.key
        _focusedKey.value = target.key
        previewJob?.cancel()
        val rest = viewModelScope.launch {
            delay(PREVIEW_REST_MS)
            // The lineup's copy (lost may have changed within the rest); already tuned (a run of one press) is a
            // no-op in tuneNow.
            if (_focusedKey.value == target.key) channel(target.key)?.let(::tuneNow)
        }
        previewJob = rest
        zapRest = rest
        return target.key
    }

    private fun zapRunLive(): Boolean = zapRest?.isActive == true && zapRest === previewJob

    /**
     * Full screen's OK (list) and Back (leave) during a zap run's rest (Spec 161 D1): the user stopped on the
     * banner's channel and acted, so it tunes now rather than the list's focus ending the run untuned.
     */
    fun settleZap() {
        if (zapRunLive()) _focusedKey.value?.let(::channel)?.let(::tuneNow)
    }

    /** Held Back in full screen: the channel tuned before (any filter). False when there is none (or it is lost). */
    fun lastChannel(): Boolean {
        val channel = _previousKey.value?.let(::channel) ?: return false
        return tuneNow(channel)
    }

    /**
     * A listable or lost channel by key (the banner's last channel); null before the first lineup, and while the
     * held one (its sharing stops with the screen) was made under another limit than today's.
     */
    fun channel(key: String): Channel? = lineup.value?.takeIf { it.limit == channelLimit.value }?.channel(key)

    /**
     * The second gate (Spec 220 D10), asked by everything that plays: [channel] as the lineup holds it, null when a
     * limited profile's does not or the limit is not known. A profile without a limit is never refused here.
     */
    private fun permitted(channel: Channel): Channel? {
        val limit = channelLimit.value ?: return null
        return if (limit.limited) channel(channel.key) else channel
    }

    private fun tunedPermitted(): Boolean = player.state.value.channel?.let { permitted(it) != null } ?: true

    /** Changing Live TV for the whole home (sources, hidden channels, guide choices, picture shapes): not for a limited profile, nor while the limit loads. */
    private val mayChangeHome: Boolean get() = channelLimit.value?.limited == false

    /**
     * Every tune goes through here: a different channel makes the current one the last channel. The
     * player gets the channel with its guide logo (Spec 94 T1), so the preview tile matches its row.
     */
    private fun tune(channel: Channel) {
        // Spec 147 F27: back from Sources, [lineup] and the rows may still hold a removed source's channels
        // (their sharing stopped while the screen was away); the source list is always current. No tune, so
        // no Unavailable pane for a channel the user just removed ([LiveSourceManager.streamsFor] refuses it too).
        if (sourceGone(channel)) return
        val listed = permitted(channel) ?: return
        openTuneOwed = false
        _sleepStopped.value = null
        player.state.value.channel?.key?.takeIf { it != channel.key }?.let { _previousKey.value = it }
        player.tune(LiveTvModel.withGuideLogo(listed, refs.value?.get(channel.key), guideRepository.guides.value))
    }

    private fun sourceGone(channel: Channel) = sourceManager.sources.value.none { it.id == channel.sourceId }

    /**
     * Right on a row with a schedule (Spec 67 D3 Q1): starts deriving [channel]'s day schedule and
     * tunes it at once (the head shows its picture; focus leaving the list would cancel a resting
     * preview). Returns the open's id (the screen shows the column for that id only); null for a
     * lost channel.
     */
    fun openSchedule(channel: Channel): Int? {
        if (!tuneNow(channel)) return null
        val id = ++nextScheduleId
        scheduleOpen.value = ScheduleOpen(channel.key, id)
        return id
    }

    /**
     * Stops deriving the schedule. The screen owns whether the column shows (Spec 67 D5): it calls
     * this when it closes the column, so a guide that returns later never reopens it.
     */
    fun closeSchedule() {
        scheduleOpen.value = null
    }

    /** Focus left the list: a preview still waiting for focus to rest never starts (Q2). */
    fun cancelPendingPreview() {
        previewJob?.cancel()
    }

    fun retry() {
        // Retry is the playing channel's: a zap run's banner channel goes back to it, untuned (Spec 161 D1).
        if (zapRunLive()) player.state.value.channel?.key?.let { _focusedKey.value = it }
        previewJob?.cancel()
        if (tunedPermitted()) player.retry()
    }

    /** Play on the sleep timer's box: its channel again, or no box when it is gone or not allowed any more. */
    fun playAfterSleep() {
        val stopped = _sleepStopped.value ?: return
        if (channel(stopped.channel.key)?.let(::tuneNow) != true) _sleepStopped.value = null
    }

    /** The sleep timer's card was answered: that key never reached the activity, whose dim overlay it wakes. */
    fun onSleepCardAnswered() = screensaver.notifyWake()

    /** The filter selected now; [LiveTvUiState.filter] follows once its rows are derived. */
    val selectedFilter: LiveTvFilter get() = filter.value ?: LiveTvFilter.initial

    /** A channel's Q6 number (the preview's "CH n"); null before the first lineup or for an unknown key. */
    fun number(key: String): String? = lineup.value?.numbers?.get(key)

    /** The screen left view (another tab, app in background): no sound from an unseen preview. */
    fun stopPreview() {
        shown.value = false
        sleepTimer.detach(sleepTarget)
        // Left before it could open: it must not open at a later visit.
        reminderLink.take()
        previewJob?.cancel()
        player.stop()
    }

    /**
     * The screen is back: the focused channel plays again ([stopPreview] left the player idle) and the init
     * loader refreshes what is stale. After an unload (Spec 146) it reads the stores again first, then resumes.
     */
    fun resumePreview() {
        shown.value = true
        sleepTimer.attach(sleepTarget)
        visits.update { it + 1 }
        tuneFocused()
    }

    private fun tuneFocused() {
        // A reminder's channel is about to tune: not two in a row.
        if (reminderLink.asked.value != null) return
        if (_sleepStopped.value != null) return
        val key = _focusedKey.value ?: return
        if (player.state.value !is LiveTuneState.Idle) return
        // Before the first tune the key may still be the seeded last-watched channel, which the opening filter
        // need not list (left while loading, D14): only a row the screen shows tunes then.
        if (openTuneOwed && uiState.value.rows.indexOfKey(key) < 0) return
        val channel = channel(key)?.takeUnless { it.lost } ?: return
        tune(channel)
    }

    /**
     * Whether [channel] is what the player holds: tuning, playing or given up on. An unavailable
     * channel is not retried by focus alone; Retry does that.
     */
    private fun isTunedTo(channel: Channel): Boolean = player.state.value.channel?.key == channel.key

    /** Health records by stream (the side panel's "worked at" / "failed at"). */
    val streamHealth: StateFlow<Map<String, StreamHealthRecord>> get() = health.records

    /** Suspends until the first guide match exists (D5): a panel opened while it loads reads [guidePanel] again then. */
    suspend fun awaitGuideMatch() {
        refs.first { it != null }
    }

    /**
     * The side panel's guide facts for channel [key]; null when the lineup no longer holds it (lost ones
     * included); [LiveGuidePanel.loading] before the first guide match (then [awaitGuideMatch]).
     */
    suspend fun guidePanel(key: String): LiveGuidePanel? = withContext(derive) {
        val channel = lineup.value?.channel(key) ?: return@withContext null
        val sources = sourceManager.sources.value
        // One read: the check and the current guide see the same matches.
        val matched = refs.value
        if (awaitingFirstMatch(matched, hasGuideSource(sources))) {
            return@withContext LiveGuidePanel(
                current = null, pickedNone = false, currentNow = null, guides = 0,
                candidates = emptyList(), sourceNames = emptyMap(), loading = true
            )
        }
        val guides = guideRepository.guides.value
        val epgSources = LiveTvModel.epgSources(LiveTvModel.guideCountries(sources), guides)
        // A ref to a guide no longer cached reads as no guide (LiveTvModel.rows).
        val current = matched?.get(key)?.takeIf { it.epgSourceId in guides }
        val nowMs = System.currentTimeMillis()
        LiveGuidePanel(
            current = current,
            pickedNone = channelRepository.overrides.value[key]?.let { it.ref == null } == true,
            currentNow = current?.let {
                guides[it.epgSourceId]?.let { guide ->
                    guide.nowNext(it.epgChannelId, nowMs, GuideShift.forGuide(channel, guide, it.epgChannelId)).first?.title
                }
            },
            guides = epgSources.size,
            candidates = GuideCandidates.rank(channel, epgSources, current, nowMs),
            sourceNames = sources.associate { it.id to it.name }
        )
    }

    /** Choose guide (D16): [ref] for channel [key], null = No guide; wins over matching and survives refreshes. */
    fun chooseGuide(key: String, ref: EpgRef?) {
        if (!mayChangeHome) return
        viewModelScope.launch {
            try {
                channelRepository.setOverride(key, EpgOverride(ref))
            } catch (e: IOException) {
                // Unwritten: the guide stays as it was; nothing to show beyond that.
                Log.w(TAG, "Guide choice not saved: ${e.javaClass.simpleName}")
            }
        }
    }

    /** The picture shape chosen for a channel, by key (Spec 225 D5); one without shows as [AspectMode.ORIGINAL]. */
    val aspects: StateFlow<Map<String, AspectMode>> get() = aspectStore.modes

    /** Aspect ratio (Spec 225 D5): channel [key] is shown as [mode] from now on; not saved = it stays as it was. */
    fun setAspect(key: String, mode: AspectMode) {
        if (!mayChangeHome) return
        viewModelScope.launch { aspectStore.set(key, mode) }
    }

    /** The side panel's "Stream n of m": the next stream of the tuned channel (D16). */
    fun nextStream() {
        if (tunedPermitted()) player.nextStream()
    }

    /** The side panel's first row (D16, L8-D5): adds channel [key] to Favorites or removes it. */
    fun toggleFavorite(key: String) {
        viewModelScope.launch { userStore.toggleFavorite(key, listed.value?.second?.favorites?.map { it.key }) }
    }

    /** Saves the Favorites list in the order [shown] (Spec 225 D2); false when it could not be written. */
    suspend fun saveFavoritesOrder(shown: List<String>): Boolean =
        // Its own scope: leaving the screen right after the drop must not lose it.
        viewModelScope.async { userStore.setFavoritesOrder(shown) }.await()

    private fun movedReminders(
        lineup: Lineup?,
        refs: Map<String, EpgRef>?,
        guides: Map<String, EpgSnapshot>,
        reminders: List<LiveReminder>
    ): Map<LiveReminderId, LiveReminder> {
        if (lineup == null || refs == null || reminders.isEmpty()) return emptyMap()
        val keys = reminders.mapTo(HashSet()) { it.key }
        val channels = lineup.channels.filter { it.key in keys }.associateBy { it.key }
        return LiveReminders.moved(reminders, System.currentTimeMillis(), ZoneId.systemDefault()) { key ->
            channels[key]?.let { LiveTvGuideGrid.programmes(it, refs, guides) }
        }
    }

    /**
     * OK on a later [programme] of channel [key] (Spec 225 D4): sets its reminder or removes it; true only when it
     * is now set. Nothing for one that has started since it was drawn.
     */
    suspend fun toggleReminder(key: String, programme: EpgProgramme): Boolean {
        val profileId = openedProfileId.value ?: return false
        val lineup = lineup.value ?: return false
        val channel = channel(key) ?: return false
        val nowMs = System.currentTimeMillis()
        if (programme.startMs <= nowMs) return false
        val reminder = LiveReminder(
            key = key,
            sourceId = channel.sourceId,
            startMs = programme.startMs,
            stopMs = programme.stopMs,
            title = programme.title,
            name = channel.shownName,
            number = lineup.numbers[key].orEmpty(),
            categories = lineup.tags[key]
                ?.let { LiveTvModel.tickCategories(channel, it, metaLoaded = metadataRepository.metadata.value != null) }
                .orEmpty()
        )
        // Its own scope: leaving the screen right after OK must not lose it.
        return viewModelScope.async { userStore.toggleReminder(profileId, reminder, nowMs) }.await()
    }

    /**
     * Tunes the channel a reminder card's Watch asked for ([reminderAsked]), through the same gate as any OK; true =
     * show it in full screen. False when there is none for this profile or it cannot be watched: the focused row
     * plays instead, which waited for this ([tuneFocused]).
     */
    fun openAsked(): Boolean {
        val asked = reminderLink.take() ?: return false
        val opened = asked.profileId == openedProfileId.value && channel(asked.key)?.let(::tuneNow) == true
        if (!opened && shown.value) tuneFocused()
        return opened
    }

    /** Hide channel (D16): gone from every filter; unhidden from Sources (L7e). */
    fun hideChannel(key: String) {
        if (!mayChangeHome) return
        viewModelScope.launch { hiddenStore.setHidden(key, true) }
    }

    private val _packOffer = MutableStateFlow(PackOffer())

    /** The empty state's channel pack offer (Spec 73 D2): figures, Add channel pack's progress and failure. */
    val packOffer: StateFlow<PackOffer> = _packOffer

    // No replay: this ViewModel outlives the screen (tab state is saved), so an add that ends while
    // Live TV is not shown must not open Sources when the viewer comes back.
    private val packAddedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires once the pack is added from the empty state, only to a screen collecting it: it opens Sources (Spec 73 D3). */
    val packAdded: Flow<Unit> = packAddedEvents

    private var summaryJob: Job? = null

    /**
     * The empty state is shown (Spec 73 D2): clears a failure from an earlier visit and reads the
     * pack's figures unless they are already read or being read (a failed read is retried here).
     */
    fun loadPackSummary() {
        _packOffer.update { it.copy(error = null) }
        if (summaryJob?.isActive == true || _packOffer.value.summary != null) return
        summaryJob = viewModelScope.launch {
            val summary = sourceManager.packSummary()
            _packOffer.update { it.copy(summary = summary) }
        }
    }

    /**
     * Empty state "Add channel pack" (Spec 73 D3): downloads and adds the pack, then [packAdded];
     * a failure keeps the empty state with its reason. A second press while it runs does nothing.
     */
    fun addPack() {
        if (!mayChangeHome || _packOffer.value.adding) return
        _packOffer.update { it.copy(adding = true, error = null) }
        viewModelScope.launch {
            try {
                when (val result = sourceManager.addPack()) {
                    is LiveSourceManager.AddResult.Added -> packAddedEvents.tryEmit(Unit)
                    is LiveSourceManager.AddResult.Refused -> _packOffer.update { it.copy(error = result.reason) }
                }
            } finally {
                _packOffer.update { it.copy(adding = false) }
            }
        }
    }

    /** The empty state's primary action (Q7): the broadcaster preset (its guides are a Sources suggestion, Spec 49 D27 F5). */
    fun addBroadcasters() {
        if (!mayChangeHome) return
        viewModelScope.launch {
            sourceManager.addBroadcasters()
            sourceManager.refreshStale()
        }
    }

    override fun onCleared() {
        sleepTimer.leave(sleepTarget)
        screensaver.setPlaybackActive(false)
        reminderLink.setPlaying(this, null)
        player.release()
    }

    private companion object {
        const val TAG = "LiveTvViewModel"
        const val MINUTE_MS = 60_000L
        const val PREVIEW_REST_MS = 600L
        const val STOP_TIMEOUT_MS = 5_000L
        const val FILTER_SAVE_MS = 500L
        const val RECENT_AFTER_MS = 10_000L
    }
}
