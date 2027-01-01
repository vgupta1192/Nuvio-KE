@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.nuvio.tv.livetv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.tv.material3.Text
import com.nuvio.tv.ui.util.findActivity
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalHideTopBar
import com.nuvio.tv.R
import com.nuvio.tv.livetv.parse.EpgProgramme
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.ui.components.SleepTimerCardHost
import com.nuvio.tv.ui.components.marquee.FACT_SEPARATOR
import com.nuvio.tv.ui.components.marquee.LocalMarqueeToast
import com.nuvio.tv.ui.components.marquee.MarqueeEyebrow
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueePickerOption
import com.nuvio.tv.ui.components.marquee.MarqueePrimaryButton
import com.nuvio.tv.ui.components.marquee.marqueeSkeletonBar
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.bidiIsolate
import com.nuvio.tv.ui.util.dpadEndKey
import com.nuvio.tv.ui.util.dpadRepeatThrottle
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Date
import kotlin.math.abs

/**
 * Live TV, layout A "List + preview" (approved sandbox `u34-live-tv-marquee` v3; Spec 34 D16,
 * L7b): filter pills at y 76 (select on focus), the channel list left, the preview and the info
 * block right; the static skeleton while the stores load and the "Add a channel source" empty
 * state. Always a top-bar tab: content starts at the bar's `contentTop`. OK on a row goes full
 * screen (L7c, [LiveTvFullScreen]; the bar hides; nothing on a lost row, L8-D4); hold OK, on a row or in
 * full screen, opens its side panel (L7d, [LiveTvOptionsPanel]); CH +/- zap and focus follows (L8-D6). The preview plays
 * only while the screen is started (another tab or the background stops it). [onOpenSources]
 * opens Live TV › Sources (L7e): false from the Sources pill, true from the empty state's "Add
 * source URL" (its dialog opens too).
 */
@Composable
fun LiveTvScreen(
    onOpenSources: (addSource: Boolean, scan: Boolean) -> Unit = { _, _ -> },
    openCountry: String? = null,
    onCountryOpened: () -> Unit = {},
    accessViewModel: LiveTvAccessViewModel = hiltViewModel()
) {
    val profileId by accessViewModel.profileId.collectAsState()
    val profileName by accessViewModel.profileName.collectAsState()
    // A ViewModel serves the profile it opened under only (Spec 220 D10). The open screens outlive a sign-out, which
    // makes the primary active, so each profile gets its own.
    val id = profileId ?: return
    key(id) {
        LiveTvProfileScreen(
            viewModel = hiltViewModel(key = "live_tv_$id"),
            profileName = profileName,
            onOpenSources = onOpenSources,
            openCountry = openCountry,
            onCountryOpened = onCountryOpened
        )
    }
}

@Composable
private fun LiveTvProfileScreen(
    viewModel: LiveTvViewModel,
    profileName: String,
    onOpenSources: (addSource: Boolean, scan: Boolean) -> Unit,
    openCountry: String?,
    onCountryOpened: () -> Unit
) {
    val ui by viewModel.uiState.collectAsState()
    val packOffer by viewModel.packOffer.collectAsState()
    // Spec 73 D3: the pack added from the empty state opens Sources on the scan's country list.
    LaunchedEffect(viewModel) { viewModel.packAdded.collect { onOpenSources(false, true) } }
    // Spec 73 S3b: back from a scan's "Open Live TV": the list filtered to its country (blank = All).
    LaunchedEffect(openCountry) {
        val country = openCountry ?: return@LaunchedEffect
        viewModel.selectFilter(LiveTvFilter.Browse(country = country.ifEmpty { null }))
        onCountryOpened()
    }
    val activity = LocalContext.current.findActivity()
    LifecycleStartEffect(viewModel, activity) {
        viewModel.resumePreview()
        onStopOrDispose {
            viewModel.stopPreview()
            // Spec 94 D3: leaving Live TV puts back the display it changed.
            activity?.let(LiveDisplayRate::restore)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioPrimitives.black)
    ) {
        when {
            ui.loading -> LiveTvSkeleton()
            // Before the no-sources state, which offers to add one.
            ui.nothingAllowed -> LiveTvNothingAllowed(profileName)
            !ui.hasChannelSources -> LiveTvEmpty(
                offer = packOffer,
                onShown = viewModel::loadPackSummary,
                onAddPack = viewModel::addPack,
                onAddBroadcasters = viewModel::addBroadcasters,
                onAddSourceUrl = { onOpenSources(true, false) }
            )
            else -> LiveTvContent(viewModel = viewModel, ui = ui, onOpenSources = { onOpenSources(false, false) })
        }
    }
}

@Composable
internal fun LiveTvContent(viewModel: LiveTvViewModel, ui: LiveTvUiState, onOpenSources: () -> Unit) {
    val marquee = NuvioTheme.marquee
    val live = marquee.liveTv
    val tune by viewModel.player.state.collectAsState()
    val player by viewModel.player.player.collectAsState()
    val info by viewModel.info.collectAsState()
    val focusedKey by viewModel.focusedKey.collectAsState()
    val sourceNames by viewModel.sourceNames.collectAsState()
    val schedule by viewModel.schedule.collectAsState()
    val previewOnFocus by viewModel.previewOnFocus.collectAsState()
    val reminders by viewModel.reminderIds.collectAsState()
    val context = LocalContext.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val timeFormat = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val contentRequester = LocalContentFocusRequester.current
    val rowRequesters = remember { mutableMapOf<String, FocusRequester>() }
    val requesterFor = { key: String -> rowRequesters.getOrPut(key) { FocusRequester() } }
    val pillRequesters = remember { mutableMapOf<LiveTvFilter, FocusRequester>() }
    // Country, Category, Language: a Browse filter's pill is the picker opened last (Back from a row
    // returns to the picker last used).
    val pickerRequesters = remember { List(BROWSE_PICKERS) { FocusRequester() } }
    var lastPicker by remember { mutableIntStateOf(0) }
    val selectedPill = if (ui.filter is LiveTvFilter.Browse) {
        pickerRequesters[lastPicker]
    } else {
        pillRequesters.getOrPut(ui.filter) { FocusRequester() }
    }
    val retryRequester = remember { FocusRequester() }
    // Live search (Spec 111 stages 1-7): open = its field in the pill row's place, the rows its results.
    val search = ui.search
    val searching = search != null
    val settledSearch = rememberSettledSearch(search)
    val fieldRequester = remember { FocusRequester() }
    val searchButtonRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // What focus does when the screen's search state lands: the field + keyboard after the button's OK,
    // the row search left (else the button) after Back closes it. The row is the one focused at open.
    var searchOpening by remember { mutableStateOf(false) }
    var searchClosing by remember { mutableStateOf(false) }
    var searchLeftKey by remember { mutableStateOf<String?>(null) }
    // Above the rows: the field while searching, else the selected pill.
    val topRequester = if (searching) fieldRequester else selectedPill
    // A favorite being carried (Spec 225 D2, stage B2): its order shows until OK's save reaches the rows.
    var favoriteMove by remember { mutableStateOf<FavoriteMove?>(null) }
    val favoritesListed = ui.filter == LiveTvFilter.Favorites && ui.guide == null && !searching
    val rows = remember(ui.rows, favoriteMove, favoritesListed) {
        favoriteMove?.takeIf { favoritesListed }?.arrange(ui.rows) ?: ui.rows
    }
    val carrying = favoriteMove?.takeUnless { it.dropped }
    val rowsEmpty = rows.isEmpty()
    // The Guide and Compact views (Spec 67 G3c): the band over the grid in place of list + preview.
    val guide = ui.guide
    // Both live only while the grid shows: reopened from the View picker it starts afresh on List's row.
    val gridShown = guide != null
    // Seeded on List's row, a few rows down like the list (a state made once per showing: a grid back
    // from full screen or an empty filter keeps its scroll).
    val gridListState = remember(gridShown) {
        LazyListState((rows.indexOfKey(viewModel.focusedKey.value) - live.focusRowsAbove).coerceAtLeast(0))
    }
    val guideCursor = remember(gridShown) { GuideCursor() }
    val gridRequester = remember { FocusRequester() }
    var fullScreen by remember { mutableStateOf(false) }
    // The row (in full screen the channel) whose hold-OK side panel is open (L7d) and its index then; null when closed.
    var panelRow by remember { mutableStateOf<LiveRow?>(null) }
    var panelIndex by remember { mutableIntStateOf(-1) }
    val hideTopBar = LocalHideTopBar.current
    DisposableEffect(fullScreen, hideTopBar) {
        hideTopBar(fullScreen)
        onDispose { hideTopBar(false) }
    }
    // Spec 94 T4: full screen matches the display to a 25/50 fps channel.
    LiveDisplayRate.Follow(viewModel.player, context.findActivity(), fullScreen)

    val playingKey = tune.channel?.key.takeIf { tune !is LiveTuneState.Unavailable }
    val unavailableKey = (tune as? LiveTuneState.Unavailable)?.channel?.key
    val sleepStopped by viewModel.sleepStopped.collectAsState()
    // The channel whose box with buttons stands in the picture's place: gave up, or stopped by the sleep timer.
    val boxKey = unavailableKey ?: sleepStopped?.channel?.key

    /**
     * Focus [key]'s row (scrolled to sit at most `focusRowsAbove` down; in a grid view its grid row at
     * the kept time), else the selected pill (the search field while searching).
     */
    val focusRowOrPill = { key: String? ->
        scope.launch {
            val index = rows.indexOfKey(key)
            if (key != null && index >= 0 && guide != null) {
                guideCursor.focus(key, rows, guide, ui.nowMs)
                gridRequester.requestFocusAfterFrames()
            } else if (key != null && index >= 0) {
                listState.scrollToItem((index - live.focusRowsAbove).coerceAtLeast(0))
                requesterFor(key).requestFocusAfterFrames()
            } else {
                topRequester.requestFocusAfterFrames()
            }
        }
    }

    // The day schedule (Spec 67 G2, D5/D6): the screen owns which open shows ([ScheduleOpenState],
    // like the options panel's panelRow), so closing removes the column in the same frame and the row
    // refocus that follows is never cancelled by the column's containment. The VM only derives the
    // data. Left or Back return to its channel's row (Q2); its channel or guide going away while
    // shown closes it back to the row too (unless full screen, whose exit focuses the row).
    val scheduleOpen = remember { ScheduleOpenState() }
    val shownSchedule = scheduleOpen.shown(schedule)
    val closeSchedule: (refocus: Boolean) -> Unit = { refocus ->
        val key = scheduleOpen.close() ?: viewModel.focusedKey.value
        viewModel.closeSchedule()
        if (refocus) focusRowOrPill(key)
    }
    LaunchedEffect(shownSchedule != null, scheduleOpen.openId) {
        if (scheduleOpen.lostData(shownSchedule != null)) closeSchedule(!fullScreen)
    }
    BackHandler(enabled = scheduleOpen.isOpen && !fullScreen) { closeSchedule(true) }

    // Back closes search (the open keyboard takes the first Back itself); the schedule, the grid away
    // from now and the options panel take it first.
    BackHandler(enabled = searching && !fullScreen && !scheduleOpen.isOpen && panelRow == null) {
        searchClosing = true
        keyboard?.hide()
        viewModel.closeSearch()
    }
    // D7 (variant A, stage 12): Back from any row (List, Guide or Compact) focuses the selected filter;
    // a second Back (on the filter) leaves as before. The grid away from now takes it first (to now).
    var listFocused by remember { mutableStateOf(false) }
    val rowFocused = if (guide != null) guideCursor.gridFocused else listFocused
    // Spec 220 D10: the channel playing left a limited profile's channels and was stopped: back to the list. Its row is
    // still shown then (the rows derive after), so focus waits until it is gone.
    var takenRow by remember { mutableStateOf<TakenRow?>(null) }
    // The picture view keeps its last frame, under the next channel's tuning veil too: covered until something plays.
    var covered by remember { mutableStateOf(sleepStopped != null) }
    val onChannelTaken by rememberUpdatedState { key: String ->
        covered = true
        // Only where its row held focus or would take it back (full screen, its day schedule): never from another row.
        if (fullScreen || scheduleOpen.isOpen || (rowFocused && focusedKey == key)) {
            takenRow = TakenRow(key, rows.indexOfKey(key))
        }
        if (fullScreen) panelRow = null
        fullScreen = false
    }
    LaunchedEffect(viewModel) { viewModel.channelTaken.collect { onChannelTaken(it) } }
    LaunchedEffect(tune) { if (tune is LiveTuneState.Playing) covered = false }
    LaunchedEffect(takenRow, rows) {
        val taken = takenRow ?: return@LaunchedEffect
        if (rows.indexOfKey(taken.key) >= 0) return@LaunchedEffect
        takenRow = null
        focusRowOrPill((rows.getOrNull(taken.index.coerceAtLeast(0)) ?: rows.lastOrNull())?.channel?.key)
    }
    // One rule for the handler and the info block's BACK Filters hint (it says what Back does).
    val backToFilters =
        liveTvBackToFilters(rowFocused, searching, fullScreen, scheduleOpen.isOpen || panelRow != null || carrying != null)
    BackHandler(enabled = backToFilters) {
        scope.launch { selectedPill.requestFocusAfterFrames() }
    }
    // OK on a later programme (Spec 225 D4, stage D2): the message only says a reminder was set.
    val toast = LocalMarqueeToast.current
    val toggleReminder = { row: LiveRow, programme: EpgProgramme ->
        val message = context.getString(R.string.live_tv_reminder_set, timeFormat.format(Date(programme.startMs)))
        scope.launch {
            when {
                viewModel.toggleReminder(row.channel.key, programme) -> toast?.show(message)
                // Removed again while it still says "set".
                toast?.message == message -> toast.hide(toast.shownCount)
            }
        }
        Unit
    }
    // Asked in the step that moves the carried row: the list would otherwise follow its first visible row, which may be that one.
    val scrollToCarried = { index: Int -> listState.requestScrollToItem((index - live.focusRowsAbove).coerceAtLeast(0)) }
    val cancelMove = {
        favoriteMove?.let { scrollToCarried(ui.rows.indexOfKey(it.key)) }
        favoriteMove = null
    }
    BackHandler(enabled = carrying != null, onBack = cancelMove)
    val onStopped by rememberUpdatedState { if (favoriteMove?.dropped == false) cancelMove() }
    LifecycleStartEffect(Unit) {
        onStopOrDispose { onStopped() }
    }
    LaunchedEffect(ui.rows, favoriteMove, favoritesListed) {
        val move = favoriteMove ?: return@LaunchedEffect
        when {
            !favoritesListed -> favoriteMove = null
            move.dropped -> if (move.arrange(ui.rows) === ui.rows) favoriteMove = null
            // The carried channel left the list (hidden, outside the limit, its source removed).
            ui.rows.indexOfKey(move.key) < 0 -> {
                favoriteMove = null
                focusRowOrPill((ui.rows.getOrNull(move.order.indexOf(move.key)) ?: ui.rows.lastOrNull())?.channel?.key)
            }
        }
    }
    // A reminder card's Watch (Spec 225 stage D3): its channel in full screen, over whatever was open here.
    val asked by viewModel.reminderAsked.collectAsState()
    LaunchedEffect(asked) {
        if (asked == null || !viewModel.openAsked()) return@LaunchedEffect
        if (scheduleOpen.isOpen) closeSchedule(false)
        if (carrying != null) cancelMove()
        panelRow = null
        fullScreen = true
    }
    // The sleep timer stopped the channel (Spec 222 X3-01, stage `sleep-live-stopped`): back to the list, whatever was
    // open, on Play; a grid has no box, there OK on the channel's row plays it. Coming back to Live TV later moves nothing.
    var sleepSeen by remember { mutableStateOf(sleepStopped) }
    LaunchedEffect(sleepStopped) {
        val stopped = sleepStopped
        if (stopped === sleepSeen) return@LaunchedEffect
        sleepSeen = stopped
        if (stopped == null) return@LaunchedEffect
        covered = true
        if (scheduleOpen.isOpen) closeSchedule(false)
        if (carrying != null) cancelMove()
        panelRow = null
        fullScreen = false
        if (guide == null) retryRequester.requestFocusAfterFrames() else focusRowOrPill(stopped.channel.key)
    }
    SleepTimerCardHost(
        timer = viewModel.sleepTimer,
        target = viewModel.sleepTarget,
        accent = { live.accent },
        onKeyAnswer = viewModel::onSleepCardAnswered
    )
    val sleepCard = viewModel.sleepTimer.card.collectAsState()
    val sleepCardShown by remember(viewModel) { derivedStateOf { sleepCard.value?.target === viewModel.sleepTarget } }
    val onSleepCard by rememberUpdatedState {
        val key = panelRow?.channel?.key
        panelRow = null
        // The panel's row takes the focus back, as when it is dismissed; full screen's picture does so by itself.
        if (key != null && !fullScreen) focusRowOrPill(key)
    }
    LaunchedEffect(sleepCardShown) { if (sleepCardShown) onSleepCard() }
    val dropMove: () -> Unit = {
        favoriteMove?.let { move ->
            val arranged = move.arrange(ui.rows)
            if (arranged === ui.rows) {
                favoriteMove = null
            } else {
                val dropped = move.copy(dropped = true)
                favoriteMove = dropped
                scope.launch { if (!viewModel.saveFavoritesOrder(arranged.keys()) && favoriteMove === dropped) cancelMove() }
            }
        }
    }
    val moveKeys = remember { FavoriteMoveKeys() }
    // Runs in the composition that first shows the new state, so its focus calls see that state's rows.
    LaunchedEffect(searching) {
        if (searching && searchOpening) {
            searchOpening = false
            fieldRequester.requestFocusAfterFrames()
            keyboard?.show()
        } else if (!searching && searchClosing) {
            searchClosing = false
            val key = searchLeftKey
            if (key != null && rows.indexOfKey(key) >= 0) focusRowOrPill(key)
            else searchButtonRequester.requestFocusAfterFrames()
        }
    }
    // Search or Down pressed before the typed text's results settled: entered once they do (stage 4;
    // none found: focus stays in the field, stage 6). Typing again or leaving the field drops it.
    val searchEntry = remember { LiveSearchEntry() }
    val enterSearchResults: (String) -> Unit = { text ->
        if (searchEntry.submit(text, search)) rows.firstOrNull()?.let { focusRowOrPill(it.channel.key) }
    }
    LaunchedEffect(search?.query, search?.pending, search == null) {
        if (searchEntry.settled(search)) rows.firstOrNull()?.let { focusRowOrPill(it.channel.key) }
    }
    // Every new query starts its results at the top (the grid on the first result's airing programme).
    val searchQuery = search?.query
    LaunchedEffect(searchQuery) {
        if (searchQuery == null) return@LaunchedEffect
        listState.requestScrollToItem(0)
        gridListState.requestScrollToItem(0)
        guide?.let { guideCursor.filterChanged(rows, it, ui.nowMs) }
    }

    // Initial focus (Q1), once: the last-focused channel's row, else the first row; the selected
    // pill when the filter lists nothing (Down enters the list once it has rows).
    LaunchedEffect(Unit) {
        if (rowsEmpty) topRequester.requestFocusAfterFrames()
        else focusRowOrPill(focusedKey?.takeIf { k -> rows.indexOfKey(k) >= 0 } ?: rows.first().channel.key)
    }
    // Down pressed on a pill before its filter's rows were derived: entered once they land.
    var pendingEnter by remember { mutableStateOf(false) }
    // A new filter starts at its top (Down from the pills enters its first row).
    var shownFilter by remember { mutableStateOf(ui.filter) }
    LaunchedEffect(ui.filter) {
        if (ui.filter == shownFilter) return@LaunchedEffect
        shownFilter = ui.filter
        // Requested, not awaited: a list never laid out (the view not shown) would hold the effect forever.
        listState.requestScrollToItem(0)
        gridListState.requestScrollToItem(0)
        // The grid's cursor learns of every filter change here, empty filters included (G3c-Q1).
        guide?.let { guideCursor.filterChanged(rows, it, ui.nowMs) }
        if (pendingEnter && viewModel.selectedFilter == ui.filter) {
            pendingEnter = false
            rows.firstOrNull()?.let { focusRowOrPill(it.channel.key) }
        }
    }

    // One picture for preview and full screen (O1 (a)): this call site never moves, only its size
    // changes, so the PlayerView and its surface survive the switch.
    // The schedule column shrinks it to its head (Spec 67 G2), the same view at another size.
    Box(
        modifier = when {
            fullScreen -> Modifier.fillMaxSize()
            guide != null -> Modifier
                .padding(start = NuvioTheme.layout.tvSafeHorizontal, top = live.guideBandTop)
                .size(live.guideBandPictureWidth, live.guideBandHeight)
                .background(live.previewFill)
            shownSchedule != null -> Modifier
                .padding(start = live.previewStart, top = live.previewTop)
                .size(live.scheduleHeadWidth, live.scheduleHeadHeight)
                .background(live.previewFill)
            else -> Modifier
                .padding(start = live.previewStart, top = live.previewTop)
                .size(live.previewWidth, live.previewHeight)
                .background(live.previewFill)
        }
    ) {
        player?.let {
            val subtitleStyle by viewModel.player.subtitleStyle.collectAsState()
            val aspects by viewModel.aspects.collectAsState()
            LiveTvPlayerView(
                player = it,
                keepScreenOn = tune is LiveTuneState.Tuning || tune is LiveTuneState.Playing,
                subtitleStyle = subtitleStyle,
                subtitleBox = viewModel.player.subtitleBox,
                // Clear of its widest page, so the text stays put from page to page.
                subtitlesAside = if (fullScreen && panelRow != null) {
                    maxOf(live.optionsPanelWidth, live.guidePanelWidth) + marquee.collections.sidePanelInset
                } else {
                    0.dp
                },
                channelKey = tune.channel?.key,
                // Full screen only (Spec 225 D5): the small pictures show the whole one.
                aspects = if (fullScreen) aspects else emptyMap(),
                modifier = Modifier.fillMaxSize()
            )
            if (covered) Box(modifier = Modifier.fillMaxSize().background(NuvioPrimitives.black))
        }
    }

    // Hidden from its options: focus the row after it, else the one before (from full screen too).
    val leaveHidden = { key: String ->
        val index = rows.indexOfKey(key)
        val neighbour = rows.getOrNull(index + 1) ?: rows.getOrNull(index - 1)
        panelRow = null
        fullScreen = false
        focusRowOrPill(neighbour?.channel?.key.takeIf { index >= 0 })
    }

    if (fullScreen) {
        LiveTvFullScreen(
            viewModel = viewModel,
            ui = ui,
            tune = tune,
            info = info,
            timeFormat = timeFormat,
            optionsOpen = panelRow != null,
            onOptions = { panelRow = it },
            onExit = {
                fullScreen = false
                focusRowOrPill(viewModel.focusedKey.value)
            }
        )
        panelRow?.let { row ->
            LiveTvOptionsPanel(
                viewModel = viewModel,
                row = row,
                tune = tune,
                timeFormat = timeFormat,
                limited = ui.limited,
                onDismiss = { panelRow = null },
                onHidden = { leaveHidden(row.channel.key) },
                fullScreen = true
            )
        }
        return
    }

    if (search != null) LiveTvSearchField(
        initialText = viewModel.searchText ?: search.query,
        status = liveSearchStatus(search, settledSearch),
        fieldRequester = fieldRequester,
        // Down from the bar lands on the field only while no result shows.
        contentRequester = contentRequester.takeIf { rowsEmpty },
        onQueryChange = { text ->
            searchEntry.drop()
            viewModel.setSearchQuery(text)
        },
        // The Search key or Down: the first result of the text typed.
        onSubmit = enterSearchResults,
        onDown = enterSearchResults,
        onHideKeyboard = { keyboard?.hide() },
        onFocusLeft = searchEntry::drop,
        // Centred on the pill row.
        modifier = Modifier.padding(
            start = NuvioTheme.layout.tvSafeHorizontal,
            end = NuvioTheme.layout.tvSafeHorizontal,
            top = marquee.topBar.contentTop + live.pillsTop - (live.searchFieldHeight - live.pillHeight) / 2
        )
    ) else LiveTvPillRow(
        selected = ui.filter,
        browse = ui.browse,
        pickers = ui.pickers,
        categoryLabels = ui.categoryLabels,
        counts = ui.counts,
        view = ui.view,
        pillRequesters = pillRequesters,
        pickerRequesters = pickerRequesters,
        onPickerOpened = { lastPicker = it },
        selectedPill = selectedPill,
        // Down from the bar lands on the pills only while the list is empty (TopBarScaffold).
        contentRequester = contentRequester.takeIf { rowsEmpty },
        onSelect = viewModel::selectFilter,
        onSelectView = viewModel::selectView,
        previewOnFocus = previewOnFocus,
        onTogglePreview = viewModel::togglePreviewOnFocus,
        // Sources change Live TV for the whole home (Spec 220 D10).
        onOpenSources = onOpenSources.takeUnless { ui.limited },
        searchButtonRequester = searchButtonRequester,
        onOpenSearch = {
            searchLeftKey = viewModel.focusedKey.value
            searchOpening = true
            viewModel.openSearch()
        },
        onDown = {
            when {
                // The rows shown are another filter's: enter once the selected one's land.
                viewModel.selectedFilter != ui.filter -> {
                    pendingEnter = true
                    true
                }
                !rowsEmpty -> {
                    if (guide != null) {
                        // The grid enters on its cursor's row (G3c-Q1); synced here so the first frame has one.
                        guideCursor.sync(rows, guide, ui.nowMs, viewModel.focusedKey.value)
                        focusRowOrPill(guideCursor.key ?: rows.first().channel.key)
                    } else {
                        focusRowOrPill(rows.first().channel.key)
                    }
                    true
                }
                else -> false
            }
        },
        modifier = Modifier.padding(
            start = NuvioTheme.layout.tvSafeHorizontal,
            end = NuvioTheme.layout.tvSafeHorizontal,
            top = marquee.topBar.contentTop + live.pillsTop
        )
    )

    if (guide != null && !rowsEmpty) {
        val tuned = tune.channel
        LiveTvGuideBand(
            rows = rows,
            guide = guide,
            cursor = guideCursor,
            tune = tune,
            tunedName = tuned?.shownName,
            tunedNumber = tuned?.key?.let(viewModel::number),
            nowMs = ui.nowMs,
            timeFormat = timeFormat,
            reminders = reminders,
            modifier = Modifier.padding(
                start = NuvioTheme.layout.tvSafeHorizontal,
                end = NuvioTheme.layout.tvSafeHorizontal,
                top = live.guideBandTop
            ),
            searching = searching
        )
        LiveTvGuide(
            rows = rows,
            guide = guide,
            compact = ui.view == LiveTvView.COMPACT,
            nowMs = ui.nowMs,
            cursor = guideCursor,
            openKey = focusedKey,
            listState = gridListState,
            playingKey = playingKey,
            sourceNames = sourceNames,
            timeFormat = timeFormat,
            reminders = reminders,
            gridRequester = gridRequester,
            contentRequester = contentRequester,
            onRowFocused = { viewModel.onRowFocused(it.channel) },
            onFocusLeft = viewModel::cancelPendingPreview,
            onUpFromTop = { scope.launch { topRequester.requestFocusAfterFrames() } },
            onWatch = { if (viewModel.tuneNow(it.channel)) fullScreen = true },
            onRemind = toggleReminder,
            onOptions = { row ->
                panelRow = row
                panelIndex = rows.indexOfKey(row.channel.key)
            },
            modifier = Modifier
                .padding(start = NuvioTheme.layout.tvSafeHorizontal, end = NuvioTheme.layout.tvSafeHorizontal, top = live.guideTop)
                .fillMaxSize(),
            search = search
        )
    }

    if (guide == null) CompositionLocalProvider(LocalBringIntoViewSpec provides rememberLiveRowBringIntoViewSpec(listState)) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .padding(start = live.listStart, top = live.listTop)
                .width(live.listWidth)
                .fillMaxHeight()
                // Down from the bar returns to the list's last-focused row (stage 2).
                .then(if (!rowsEmpty) Modifier.focusRequester(contentRequester) else Modifier)
                // A preview still waiting for focus to rest never starts once focus leaves (Q2).
                .onFocusChanged {
                    listFocused = it.hasFocus
                    if (!it.hasFocus) viewModel.cancelPendingPreview()
                }
                // CH +/- zap from the tuned channel and focus follows (L8-D6); one zap per press.
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    // Read when the key comes: several can queue within one frame.
                    favoriteMove?.takeUnless { it.dropped }?.let { move ->
                        return@onPreviewKeyEvent moveKeys.handle(
                            key,
                            onStep = { by ->
                                move.step(move.arrange(ui.rows), by)?.let {
                                    favoriteMove = it
                                    scrollToCarried(it.order.indexOf(it.key))
                                }
                            },
                            onDrop = dropMove
                        )
                    }
                    val step = when (key.keyCode) {
                        KeyEvent.KEYCODE_CHANNEL_UP -> 1
                        KeyEvent.KEYCODE_CHANNEL_DOWN -> -1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                        viewModel.zap(step)?.let { focusRowOrPill(it) }
                    }
                    true
                }
                .focusRestorer()
                .dpadRepeatThrottle(),
            contentPadding = PaddingValues(bottom = live.fadeHeight),
            verticalArrangement = Arrangement.spacedBy(live.rowGap)
        ) {
            items(rows.size, key = rows::keyAt, contentType = { "live_row" }) { index ->
                val row = rows[index]
                val rowKey = row.channel.key
                LiveTvRow(
                    row = row,
                    selected = rowKey == focusedKey,
                    playing = rowKey == playingKey,
                    muted = rowKey == unavailableKey,
                    timeFormat = timeFormat,
                    sourceName = sourceNames[row.channel.sourceId]?.let { sourceNameText(row.channel.sourceId, it) },
                    // OK: full screen on this channel, tuned at once (a lost channel: nothing, L8-D4).
                    onClick = { if (viewModel.tuneNow(row.channel)) fullScreen = true },
                    onLongPress = {
                        panelRow = row
                        panelIndex = rows.indexOfKey(row.channel.key)
                    },
                    mark = search.mark(rowKey),
                    lifted = rowKey == carrying?.key,
                    modifier = Modifier
                        .focusRequester(requesterFor(rowKey))
                        // Right (Left in RTL: toward the pane, Spec 192 D13) on a row with a guide opens its day
                        // schedule (Spec 67 D3 Q1); not on the channel that gave up, whose same key reaches Retry (stage 6).
                        .onPreviewKeyEvent { event ->
                            val key = event.nativeKeyEvent
                            if (key.keyCode != dpadEndKey(rtl) || !row.hasSchedule || rowKey == boxKey) {
                                return@onPreviewKeyEvent false
                            }
                            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                                viewModel.openSchedule(row.channel)?.let { id -> scheduleOpen.opened(id, rowKey) }
                            }
                            true
                        }
                        .focusProperties {
                            if (rowKey == boxKey) end = retryRequester
                            // Up from the first result returns to the field (stage 4).
                            if (searching && rowKey == rows.first().channel.key) up = fieldRequester
                        }
                        .onFocusChanged {
                            if (it.isFocused) viewModel.onRowFocused(row.channel)
                            // Moved off before its schedule arrived: the pending open is dropped (D6).
                            else if (scheduleOpen.pendingOn(rowKey, shownSchedule != null)) closeSchedule(false)
                        }
                )
            }
        }
    }

    // Q-L7b (sandbox v4 stage 17): the selected filter lists nothing; focus stays on its pill.
    // rows and ui.filter come from one state, so the name always matches the rows shown. Search
    // without a result says what to type, or that nothing matched (stages 2, 6).
    if (rowsEmpty && search != null) {
        LiveTvSearchMessage(
            note = liveSearchStatus(search, settledSearch).note,
            query = search.query,
            modifier = Modifier
                .padding(start = live.listStart, top = if (guide != null) live.guideTop else live.listTop)
                .width(live.listWidth)
        )
    } else if (rowsEmpty) {
        LiveTvEmptyFilter(
            filter = ui.filter,
            categoryLabels = ui.categoryLabels,
            // In a grid view under the band's picture, where the grid would start.
            modifier = Modifier
                .padding(start = live.listStart, top = if (guide != null) live.guideTop else live.listTop)
                .width(live.listWidth)
        )
    }

    shownSchedule?.let { open ->
        LiveTvScheduleColumn(
            schedule = open,
            tune = tune,
            number = viewModel.number(open.row.channel.key),
            timeFormat = timeFormat,
            reminders = reminders,
            onClose = { closeSchedule(true) },
            // OK on the airing programme (Q3): its channel is already tuned (openSchedule).
            onFullScreen = {
                closeSchedule(false)
                fullScreen = true
            },
            onRemind = { toggleReminder(open.row, it) },
            modifier = Modifier.padding(start = live.previewStart, top = live.previewTop)
        )
    }
    if (shownSchedule == null && guide == null) LiveTvPreview(
        tune = tune,
        number = viewModel::number,
        timeFormat = timeFormat,
        retryRequester = retryRequester,
        onRetry = {
            // The buttons leave with the Unavailable state: focus goes back to the channel's row.
            focusRowOrPill(unavailableKey)
            viewModel.retry()
        },
        onNextChannel = { focusRowOrPill(viewModel.zap(+1)) },
        onButtonsGone = { focusRowOrPill(tune.channel?.key) },
        sleepStopped = sleepStopped,
        onPlay = {
            focusRowOrPill(boxKey)
            viewModel.playAfterSleep()
        },
        modifier = Modifier.padding(start = live.previewStart, top = live.previewTop)
    )
    info?.takeIf { shownSchedule == null && guide == null }?.let { row ->
        LiveTvInfo(
            row = row,
            nowMs = ui.nowMs,
            unavailable = row.channel.key == unavailableKey,
            timeFormat = timeFormat,
            modifier = Modifier.padding(start = live.previewStart, top = live.infoTop),
            sourceName = sourceNames[row.channel.sourceId]?.let { sourceNameText(row.channel.sourceId, it) },
            searching = searching,
            backToFilters = backToFilters,
            limited = ui.limited,
            moving = carrying != null
        )
    }
    LiveTvBottomFade()

    panelRow?.let { row ->
        val key = row.channel.key
        val startMove: () -> Unit = {
            panelRow = null
            favoriteMove = FavoriteMove.of(key, rows)
            focusRowOrPill(key)
        }
        LiveTvOptionsPanel(
            viewModel = viewModel,
            row = row,
            tune = tune,
            timeFormat = timeFormat,
            limited = ui.limited,
            onDismiss = {
                panelRow = null
                // Unfavorited in Favorites, the row left the list: the one now at its place, else the last.
                val stillListed = rows.indexOfKey(key) >= 0
                val neighbour = rows.getOrNull(panelIndex) ?: rows.lastOrNull()
                focusRowOrPill(if (stillListed) key else neighbour?.channel?.key)
            },
            onHidden = { leaveHidden(key) },
            onMove = startMove.takeIf { favoritesListed && favoriteMove == null && rows.size > 1 && rows.indexOfKey(key) >= 0 }
        )
    }
}

/**
 * The pill row (`.lvpills`, Spec 38 stage 1): Favorites and Recents with their counts (select on
 * focus, D16, as Library's tabs), the Country, Category and Language pickers (OK opens one and
 * makes them the shown filter; while Favorites or Recents show they keep their values, dimmed),
 * then at the row's end the View picker ([view], value only, Spec 67 D7 Q1; its panel ends in the
 * [previewOnFocus] row, Spec 111 stage 16)
 * and Sources (null [onOpenSources]: no Sources pill); first of all the search button (Spec 111 stage 1: never a filter, OK = [onOpenSearch]).
 * Directional entry (Up from the rows) and Down from the bar ([contentRequester], an empty list) land
 * on [selectedPill] (for a Browse the picker opened last, [onPickerOpened]); a programmatic request
 * keeps its own target (Spec 144 F22, F23: a restorer here turned search closing onto its button, and
 * Back to the filters after a View pick, into its own saved pill). [onDown] handles Down from any pill
 * and says whether it consumed the key.
 */
@Composable
private fun LiveTvPillRow(
    selected: LiveTvFilter,
    browse: LiveTvFilter.Browse,
    pickers: Pickers?,
    categoryLabels: Map<String, String>,
    counts: Map<LiveTvFilter, Int>,
    view: LiveTvView,
    pillRequesters: MutableMap<LiveTvFilter, FocusRequester>,
    pickerRequesters: List<FocusRequester>,
    onPickerOpened: (Int) -> Unit,
    selectedPill: FocusRequester,
    contentRequester: FocusRequester?,
    onSelect: (LiveTvFilter) -> Unit,
    onSelectView: (LiveTvView) -> Unit,
    previewOnFocus: Boolean,
    onTogglePreview: () -> Unit,
    onOpenSources: (() -> Unit)?,
    searchButtonRequester: FocusRequester,
    onOpenSearch: () -> Unit,
    onDown: () -> Boolean,
    modifier: Modifier = Modifier
) {
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val live = NuvioTheme.marquee.liveTv
    val styles = NuvioTheme.textStyles
    val active = selected is LiveTvFilter.Browse
    val all = stringResource(R.string.live_tv_picker_all)
    val (country, category, language) = liveTvBrowseLabels(browse, categoryLabels)
    val countryTitle = stringResource(R.string.live_tv_picker_country)
    val categoryTitle = stringResource(R.string.live_tv_picker_category)
    val languageTitle = stringResource(R.string.live_tv_picker_language)
    val viewTitle = stringResource(R.string.live_tv_view)
    val viewValue = liveTvViewLabel(view)
    val sourcesLabel = stringResource(R.string.live_tv_sources)
    val favoritesLabel = liveTvFilterLabel(LiveTvFilter.Favorites)
    val recentsLabel = liveTvFilterLabel(LiveTvFilter.Recents)
    val textWidth = rememberTextWidth()
    val pickerTexts = listOf(countryTitle to (country ?: all), categoryTitle to (category ?: all), languageTitle to (language ?: all))
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // D12 (stage 17): the fixed pills never shrink; when the row would overflow, the three pickers drop
        // their captions together and share what is left (each value cut at pickerValueMaxWidth).
        fun countWidth(filter: LiveTvFilter) = counts[filter]?.let { textWidth(it.toString(), styles.caption) }
        // The last pill holds End in: Sources, else View.
        val rowEnd = Modifier.focusProperties { end = FocusRequester.Cancel }
        val fixed = listOf(
            live.pillHeight,
            liveTvPillWidth(textWidth(favoritesLabel, styles.cardLabel), countWidth(LiveTvFilter.Favorites), icon = false, live),
            liveTvPillWidth(textWidth(recentsLabel, styles.cardLabel), countWidth(LiveTvFilter.Recents), icon = false, live),
            liveTvPickerWidth(null, textWidth(viewValue, styles.cardLabel), live)
        ) + listOfNotNull(
            onOpenSources?.let { liveTvPillWidth(textWidth(sourcesLabel, styles.cardLabel), null, icon = true, live) }
        )
        val values = pickerTexts.map { (_, value) -> textWidth(value, styles.cardLabel) }
        val space = liveTvPickerSpace(maxWidth, fixed, pickerTexts.size, live.pillGap)
        val captions = pickerTexts.foldIndexed(0.dp) { i, sum, (title, _) ->
            sum + liveTvPickerWidth(textWidth(title, styles.caption), values[i], live)
        } <= space
        // Captions dropped: what each caption-less picker gets of the rest (water-fill; short ones stay whole).
        val shares = if (captions) null else liveTvPickerShares(
            remaining = space,
            naturals = values.map { liveTvPickerWidth(null, it, live) },
            floor = liveTvPickerWidth(null, 0.dp, live)
        )
        // A pill's requester; the selected one also takes Down from the bar.
        fun Modifier.pill(requester: FocusRequester): Modifier = focusRequester(requester)
            .then(if (contentRequester != null && requester == selectedPill) Modifier.focusRequester(contentRequester) else Modifier)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties {
                    onEnter = { if (requestedFocusDirection != FocusDirection.Enter) selectedPill.requestFocus() }
                }
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    // Focus moves on key-down only; the key-up needs no answer.
                    key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && key.action == KeyEvent.ACTION_DOWN && onDown()
                },
            horizontalArrangement = Arrangement.spacedBy(live.pillGap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(live.pillGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // A row that fits is unchanged (natural widths); else each picker stops at its share.
                val shrink = List(pickerTexts.size) { i -> shares?.let { Modifier.widthIn(max = it[i]) } ?: Modifier }
                LiveTvSearchButton(onClick = onOpenSearch, modifier = Modifier.focusRequester(searchButtonRequester))
                listOf(LiveTvFilter.Favorites, LiveTvFilter.Recents).forEach { filter ->
                    key(filter) {
                        LiveTvPill(
                            label = liveTvFilterLabel(filter),
                            selected = filter == selected,
                            onClick = { onSelect(filter) },
                            count = counts[filter],
                            modifier = Modifier
                                .pill(pillRequesters.getOrPut(filter) { FocusRequester() })
                                .onFocusChanged { if (it.isFocused) onSelect(filter) }
                        )
                    }
                }
                // The panel's eyebrow names what its counts are inside: "Category · Canada".
                fun eyebrow(title: String, vararg inside: String?) = (listOf(title) + inside.filterNotNull()).joinToString(FACT_SEPARATOR, transform = ::bidiIsolate)

                LiveTvPicker(
                    label = countryTitle,
                    value = country ?: all,
                    eyebrow = eyebrow(countryTitle, category, language),
                    active = active,
                    all = browse.country == null,
                    options = {
                        liveTvPickerOptions(pickers?.country, stringResource(R.string.live_tv_filter_all_countries), numbers) {
                            liveTvCountryLabel(it)
                        }
                    },
                    selectedValue = browse.country ?: PICKER_ALL,
                    onOpen = {
                        onPickerOpened(0)
                        onSelect(browse)
                    },
                    onSelect = { v -> onSelect(browse.copy(country = v.ifEmpty { null })) },
                    modifier = shrink[0].pill(pickerRequesters[0]),
                    showLabel = captions
                )
                LiveTvPicker(
                    label = categoryTitle,
                    value = category ?: all,
                    eyebrow = eyebrow(categoryTitle, country, language),
                    active = active,
                    all = browse.category == null,
                    options = {
                        liveTvPickerOptions(pickers?.category, stringResource(R.string.live_tv_all_categories), numbers) {
                            liveTvCategoryLabel(it, categoryLabels)
                        }
                    },
                    selectedValue = browse.category ?: PICKER_ALL,
                    onOpen = {
                        onPickerOpened(1)
                        onSelect(browse)
                    },
                    onSelect = { v -> onSelect(browse.copy(category = v.ifEmpty { null })) },
                    modifier = shrink[1].pill(pickerRequesters[1]),
                    showLabel = captions
                )
                LiveTvPicker(
                    label = languageTitle,
                    value = language ?: all,
                    eyebrow = eyebrow(languageTitle, country, category),
                    active = active,
                    all = browse.language == null,
                    options = {
                        liveTvPickerOptions(pickers?.language, stringResource(R.string.live_tv_all_languages), numbers) {
                            LiveTvModel.languageName(it)
                        }
                    },
                    selectedValue = browse.language ?: PICKER_ALL,
                    onOpen = {
                        onPickerOpened(2)
                        onSelect(browse)
                    },
                    onSelect = { v -> onSelect(browse.copy(language = v.ifEmpty { null })) },
                    modifier = shrink[2].pill(pickerRequesters[2]),
                    showLabel = captions
                )
            }
            LiveTvPicker(
                label = viewTitle,
                value = viewValue,
                eyebrow = viewTitle,
                // Always a value, never a filter: glass like a picker holding one (sandbox `on view`).
                active = true,
                all = false,
                options = {
                    LiveTvView.entries.map { v ->
                        MarqueePickerOption(liveTvViewLabel(v), v.id, detail = liveTvViewDetail(v))
                    }
                },
                selectedValue = view.id,
                onOpen = {},
                onSelect = { id -> onSelectView(LiveTvView.fromId(id)) },
                modifier = if (onOpenSources == null) rowEnd else Modifier,
                showLabel = false,
                alignEnd = true,
                footer = { LiveTvPreviewOnFocusRow(on = previewOnFocus, onToggle = onTogglePreview) }
            )
            if (onOpenSources != null) LiveTvPill(
                label = sourcesLabel,
                selected = false,
                onClick = onOpenSources,
                // Sandbox icon `lv_ant`.
                icon = Icons.Filled.LiveTv,
                modifier = rowEnd
            )
        }
    }
}

// The View picker's label and detail string ids, one when per view.
private fun liveTvViewStrings(view: LiveTvView): Pair<Int, Int> = when (view) {
    LiveTvView.LIST -> R.string.live_tv_view_list to R.string.live_tv_view_list_detail
    LiveTvView.GUIDE -> R.string.live_tv_view_guide to R.string.live_tv_view_guide_detail
    LiveTvView.COMPACT -> R.string.live_tv_view_compact to R.string.live_tv_view_compact_detail
}

@Composable
private fun liveTvViewLabel(view: LiveTvView): String = stringResource(liveTvViewStrings(view).first)

@Composable
private fun liveTvViewDetail(view: LiveTvView): String = stringResource(liveTvViewStrings(view).second)

/**
 * The list keeps the focused row at most `focusRowsAbove` rows down (D16; the sandbox's window):
 * every focus move scrolls the row to that slot, clamped by the list's bounds.
 */
@Composable
internal fun rememberLiveRowBringIntoViewSpec(listState: LazyListState): BringIntoViewSpec {
    val live = NuvioTheme.marquee.liveTv
    val density = LocalDensity.current
    val defaultSpec = LocalBringIntoViewSpec.current
    return remember(density, defaultSpec, listState, live) {
        val slotPx = with(density) { ((live.rowHeight + live.rowGap) * live.focusRowsAbove).toPx() }
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        object : BringIntoViewSpec {
            override val scrollAnimationSpec: AnimationSpec<Float> = defaultSpec.scrollAnimationSpec
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                val distance = offset - slotPx
                if (abs(distance) < 1f) return 0f
                // Never fight the scroll bounds (the first rows sit above the slot).
                if (distance < 0f && !listState.canScrollBackward) return 0f
                return distance
            }
        }
    }
}

/** `.lvfade`: the bottom 56 dp fade to black over everything. */
@Composable
private fun LiveTvBottomFade() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(NuvioTheme.marquee.liveTv.fadeHeight)
                .background(Brush.verticalGradient(listOf(Color.Transparent, NuvioPrimitives.black)))
        )
    }
}

/**
 * No channel source yet (Spec 73 D2, sandbox `spec-73-live-pack` stage 1; was Q7 stage 13): "Add
 * channel pack" is the focused primary, then "Add broadcasters · 7 channels" (bundled: plays when
 * GitHub cannot be reached) and "Add source URL". The pack's figures ([PackOffer.summary], read
 * as the screen opens, [onShown]) fill the body and the facts line; without them the body names
 * none and the facts line is not shown.
 */
@Composable
private fun LiveTvEmpty(
    offer: PackOffer,
    onShown: () -> Unit,
    onAddPack: () -> Unit,
    onAddBroadcasters: () -> Unit,
    onAddSourceUrl: () -> Unit
) {
    val marquee = NuvioTheme.marquee
    val live = marquee.liveTv
    val requester = LocalContentFocusRequester.current
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val summary = offer.summary
    LaunchedEffect(requester) { requester.requestFocusAfterFrames() }
    LaunchedEffect(Unit) { onShown() }
    Column(
        modifier = Modifier
            .padding(start = NuvioTheme.layout.tvSafeHorizontal, top = live.emptyTop)
            .width(live.emptyWidth),
        verticalArrangement = Arrangement.spacedBy(live.emptyGap)
    ) {
        MarqueeEyebrow(text = stringResource(R.string.nav_live_tv), accent = { live.accent })
        Text(
            text = stringResource(R.string.live_tv_empty_title),
            style = NuvioTheme.textStyles.signInTitle,
            color = NuvioPrimitives.white
        )
        Text(
            text = if (summary != null) {
                stringResource(R.string.live_tv_empty_body_pack, numbers.format(summary.channels), numbers.format(summary.countries))
            } else {
                stringResource(R.string.live_tv_empty_body_pack_unknown) // Spec 73 D11 (Q1): no figures
            },
            style = NuvioTheme.textStyles.signInIntro,
            color = marquee.onImage2
        )
        Row(
            modifier = Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Spec 73 D11 (Q3): Adding… while it downloads.
            MarqueePrimaryButton(
                label = stringResource(if (offer.adding) R.string.live_tv_adding else R.string.live_tv_add_pack),
                icon = null,
                onClick = onAddPack,
                focusRequester = requester
            )
            MarqueeGlassTextButton(label = stringResource(R.string.live_tv_add_broadcasters), onClick = onAddBroadcasters)
            MarqueeGlassTextButton(label = stringResource(R.string.live_tv_add_source_url), onClick = onAddSourceUrl)
        }
        if (summary != null) {
            Text(
                text = stringResource(
                    R.string.live_tv_pack_facts,
                    numbers.format(summary.channels),
                    packSize(summary.bytes)
                ),
                style = NuvioTheme.textStyles.caption,
                color = marquee.onImage2
            )
        }
        // Spec 73 D11 (Q3): a failed add shows its reason under the buttons.
        offer.error?.let { reason ->
            Text(text = sourceReasonText(reason), style = NuvioTheme.textStyles.caption, color = NuvioPrimitives.errorOnImage)
        }
        Text(
            text = stringResource(R.string.live_tv_empty_note),
            style = NuvioTheme.textStyles.caption,
            color = marquee.onImage3,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}

/** Stage 16: the static skeleton in the final geometry (white .06, no shimmer), sandbox `s_loading`. */
@Composable
private fun LiveTvSkeleton() {
    val marquee = NuvioTheme.marquee
    val live = marquee.liveTv
    val fill = marquee.skeletonFill
    val pillsTop = marquee.topBar.contentTop + live.pillsTop
    val left = NuvioTheme.layout.tvSafeHorizontal
    Canvas(modifier = Modifier.fillMaxSize()) {
        repeat(SKELETON_PILLS) { k ->
            marqueeSkeletonBar(fill, left + 92.dp * k, pillsTop, 80.dp, live.pillHeight, live.pillHeight / 2)
        }
        val pitch = live.rowHeight + live.rowGap
        val textX = 126.dp
        repeat(SKELETON_ROWS) { k ->
            val y = live.listTop + pitch * k
            marqueeSkeletonBar(fill, 72.dp, y + 11.dp, live.logoSize, live.logoSize, live.logoRadius)
            marqueeSkeletonBar(fill, textX, y + 14.dp, 180.dp - 24.dp * (k % 3), 14.dp, 7.dp)
            marqueeSkeletonBar(fill, textX, y + 36.dp, 240.dp - 50.dp * (k % 2), 11.dp, 6.dp)
        }
        val x = live.previewStart
        marqueeSkeletonBar(fill, x, live.previewTop, live.previewWidth, live.previewHeight, live.previewRadius)
        marqueeSkeletonBar(fill, x, 384.dp, 120.dp, 11.dp, 6.dp)
        marqueeSkeletonBar(fill, x, 406.dp, 260.dp, 24.dp, 8.dp)
        marqueeSkeletonBar(fill, x, 442.dp, 300.dp, 11.dp, 6.dp)
    }
}

// Sandbox spec-220-live-tv-features stage A5 (`.emp`).
private val NOTHING_TOP = 176.dp
private val NOTHING_WIDTH = 520.dp
private val NOTHING_BODY_WIDTH = 440.dp
private val NOTHING_EYEBROW_GAP = 10.dp
private val NOTHING_TITLE_GAP = 12.dp

/** A limited profile with no channel to show (Spec 220 stage A5): who can choose some. The text holds the focus. */
@Composable
internal fun LiveTvNothingAllowed(profileName: String) {
    val requester = LocalContentFocusRequester.current
    LaunchedEffect(requester) { requester.requestFocusAfterFrames() }
    Column(
        modifier = Modifier
            .padding(start = NuvioTheme.layout.tvSafeHorizontal, top = NOTHING_TOP)
            .width(NOTHING_WIDTH)
            .focusRequester(requester)
            .focusable()
    ) {
        MarqueeEyebrow(text = stringResource(R.string.nav_live_tv), accent = { NuvioTheme.marquee.liveTv.accent })
        Text(
            text = stringResource(R.string.live_tv_nothing_allowed_title),
            style = NuvioTheme.textStyles.signInTitle.copy(fontSize = 36.sp, lineHeight = 44.sp),
            color = NuvioPrimitives.white,
            modifier = Modifier.padding(top = NOTHING_EYEBROW_GAP, bottom = NOTHING_TITLE_GAP)
        )
        Text(
            text = stringResource(
                R.string.live_tv_nothing_allowed_body,
                profileName.trim().ifEmpty { stringResource(R.string.profile_live_tv_unnamed) }
            ),
            style = NuvioTheme.textStyles.signInIntro.copy(fontSize = 14.sp, lineHeight = 21.sp),
            color = NuvioTheme.marquee.onImage2,
            modifier = Modifier.width(NOTHING_BODY_WIDTH)
        )
    }
}

/** The channel taken from a limited profile while it played, and its row's index then (-1 = not in the list shown). */
private data class TakenRow(val key: String, val index: Int)

/** The Browse pickers: Country, Category, Language. */
private const val BROWSE_PICKERS = 3

private const val SKELETON_PILLS = 7
private const val SKELETON_ROWS = 6

/** An empty filter's line at the list top (Q-L7b), with how to fill Favorites or Recents. */
@Composable
private fun LiveTvEmptyFilter(filter: LiveTvFilter, categoryLabels: Map<String, String>, modifier: Modifier = Modifier) {
    val hint = when (filter) {
        LiveTvFilter.Favorites -> stringResource(R.string.live_tv_empty_favorites_hint)
        LiveTvFilter.Recents -> stringResource(R.string.live_tv_empty_recents_hint)
        else -> null
    }
    LiveTvListMessage(
        title = stringResource(R.string.live_tv_empty_filter, liveTvFilterLabel(filter, categoryLabels)),
        hint = hint,
        modifier = modifier
    )
}
