package com.nuvio.tv.livetv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.MimeTypes
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.util.languageCodeToName
import com.nuvio.tv.livetv.model.EpgRef
import com.nuvio.tv.livetv.player.LiveDrm
import com.nuvio.tv.livetv.player.LiveStreamPick
import com.nuvio.tv.livetv.player.LiveTrackId
import com.nuvio.tv.livetv.player.LiveTracks
import com.nuvio.tv.livetv.player.LiveTuneState
import com.nuvio.tv.livetv.player.StreamHealth
import com.nuvio.tv.livetv.player.StreamHealthRecord
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.SleepTimerIcon
import com.nuvio.tv.ui.components.minutesIndex
import com.nuvio.tv.ui.components.rememberWallNowMs
import com.nuvio.tv.ui.components.marquee.FACT_SEPARATOR
import com.nuvio.tv.ui.components.marquee.MarqueeSidePanelDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.bidiIsolate
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.net.URI
import java.text.DateFormat
import java.util.Date

private enum class PanelPage { OPTIONS, SUBTITLES, AUDIO, ASPECT, GUIDE, SLEEP }

/**
 * The hold-OK side panel of a channel row, and of the picture in [fullScreen] (sandbox v3 stages `lv-options` and
 * `lv-guide-pick`; Spec 34 D16, L7d, L8): the favorite toggle (OK adds or removes; the panel stays), Move ([onMove], offered in the
 * Favorites list only: the screen lets the row be carried, Spec 225 D2), Subtitles and Audio
 * ([fullScreen] only, and only while the channel carries a choice: from one subtitle track, from two sound tracks;
 * each opens its own page, where OK switches at once and the page stays; Spec 225 D3, stages C2, C3), Aspect ratio
 * ([fullScreen] only, a page of the same kind; Spec 225 D5, stages E1, E2), Choose
 * guide (opens its own page; Back returns to it), Stream n of m (OK plays the next stream; never
 * on a lost channel, L8-D4), Sleep timer (its times on their own page; OK sets one and returns to the row; Spec 222
 * X3-01), Hide channel. Aspect ratio, Choose guide and Hide channel change Live TV for the whole
 * home: not shown to a [limited] profile (Spec 220 D10). Always opened by a hold, so the hold's release never fires the first row. [onDismiss]: Back on
 * the options or a guide picked (the screen refocuses the row); [onHidden]: the channel was hidden
 * (the screen focuses a neighbour).
 */
@Composable
internal fun LiveTvOptionsPanel(
    viewModel: LiveTvViewModel,
    row: LiveRow,
    tune: LiveTuneState,
    timeFormat: DateFormat,
    limited: Boolean,
    onDismiss: () -> Unit,
    onHidden: () -> Unit,
    onMove: (() -> Unit)? = null,
    fullScreen: Boolean = false
) {
    val live = NuvioTheme.marquee.liveTv
    val key = row.channel.key
    var openPage by remember(key) { mutableStateOf(PanelPage.OPTIONS) }
    val playing by viewModel.player.tracks.collectAsState()
    val aspects by viewModel.aspects.collectAsState()
    val aspect = aspects[key] ?: AspectMode.ORIGINAL
    val tracks = if (fullScreen && tune.channel?.key == key) playing else LiveTracks.NONE
    // A stream without the page's choice took over: back to the options.
    val page = openPage.takeIf(tracks::offers) ?: PanelPage.OPTIONS
    LaunchedEffect(page) { openPage = page }
    // A panel opened while the guides load reads again once they are matched (Spec 115 D5) and fills in.
    val guide by produceState<LiveGuidePanel?>(null, key, limited) {
        if (limited) return@produceState
        value = viewModel.guidePanel(key)
        if (value?.loading == true) {
            viewModel.awaitGuideMatch()
            value = viewModel.guidePanel(key)
        }
    }
    // Each page's first row takes focus when the page opens (the favorite toggle is the options' first);
    // Back from another page returns to the row that opened it instead. The guide page's list arriving after a
    // loading line is a new first row, which takes focus (keyed on the guide page only: the options
    // page keeps the focus the user moved).
    val guidePageLoading = page == PanelPage.GUIDE && guide?.loading == true
    val firstRow = remember(key, page, guidePageLoading) { FocusRequester() }
    val pageRows = remember(key, page) { PanelPage.entries.associateWith { FocusRequester() } }
    var backFrom by remember(key) { mutableStateOf<PanelPage?>(null) }
    val initialFocus = remember(firstRow, pageRows) {
        backFrom?.takeIf { page == PanelPage.OPTIONS && tracks.offers(it) }?.let(pageRows::getValue) ?: firstRow
    }
    // In its own window, as the other top-bar tabs' panels: the veil dims the bar too.
    MarqueeSidePanelDialog(
        onDismissRequest = {
            if (page != PanelPage.OPTIONS) {
                backFrom = page
                openPage = PanelPage.OPTIONS
            } else {
                onDismiss()
            }
        },
        width = if (page == PanelPage.GUIDE) live.guidePanelWidth else live.optionsPanelWidth,
        insetVertical = live.panelInsetVertical,
        initialFocus = initialFocus,
        fillHeight = false,
        openedByHold = true
    ) {
        when (page) {
            PanelPage.OPTIONS -> OptionsPage(
                viewModel = viewModel,
                row = row,
                tune = tune,
                guide = guide,
                timeFormat = timeFormat,
                limited = limited,
                firstRow = firstRow,
                pageRows = pageRows,
                tracks = tracks,
                aspect = aspect.takeIf { fullScreen && !limited },
                onOpen = { openPage = it },
                onHidden = onHidden,
                onMove = onMove
            )
            PanelPage.SUBTITLES -> ChoicePage(
                title = stringResource(R.string.subtitle_dialog_title),
                row = row,
                names = listOf(stringResource(R.string.live_tv_off)) + subtitleNames(tracks),
                // Off is the first.
                selected = tracks.subtitles.indexOf(tracks.subtitle) + 1,
                focus = firstRow,
                note = stringResource(R.string.live_tv_tracks_note),
                onPick = { viewModel.player.pickSubtitle(tracks.subtitles.getOrNull(it - 1)) }
            )
            PanelPage.AUDIO -> ChoicePage(
                title = stringResource(R.string.audio_dialog_title),
                row = row,
                names = audioNames(tracks),
                selected = tracks.audios.indexOf(tracks.audio),
                focus = firstRow,
                note = stringResource(R.string.live_tv_tracks_note),
                onPick = { viewModel.player.pickAudio(tracks.audios[it]) }
            )
            PanelPage.ASPECT -> ChoicePage(
                title = stringResource(R.string.live_tv_aspect),
                row = row,
                names = AspectMode.entries.map { stringResource(it.labelResId) },
                selected = aspect.ordinal,
                focus = firstRow,
                note = stringResource(R.string.live_tv_aspect_note, bidiIsolate(row.shownName)),
                onPick = { viewModel.setAspect(key, AspectMode.entries[it]) },
                namesAreContent = false
            )
            PanelPage.SLEEP -> SleepPage(
                timer = viewModel.sleepTimer,
                timeFormat = timeFormat,
                focus = firstRow,
                onPicked = {
                    backFrom = PanelPage.SLEEP
                    openPage = PanelPage.OPTIONS
                }
            )
            PanelPage.GUIDE -> GuidePage(
                row = row,
                guide = guide,
                firstRow = firstRow,
                onPick = { ref ->
                    viewModel.chooseGuide(key, ref)
                    onDismiss()
                }
            )
        }
    }
}

@Composable
private fun OptionsPage(
    viewModel: LiveTvViewModel,
    row: LiveRow,
    tune: LiveTuneState,
    guide: LiveGuidePanel?,
    timeFormat: DateFormat,
    limited: Boolean,
    firstRow: FocusRequester,
    pageRows: Map<PanelPage, FocusRequester>,
    tracks: LiveTracks,
    aspect: AspectMode?,
    onOpen: (PanelPage) -> Unit,
    onHidden: () -> Unit,
    onMove: (() -> Unit)?
) {
    val key = row.channel.key
    val pick by viewModel.player.stream.collectAsState()
    val health by viewModel.streamHealth.collectAsState()
    val favorites by viewModel.favoriteKeys.collectAsState()
    PanelEyebrow(text = bidiIsolate(row.shownName) + FACT_SEPARATOR + stringResource(R.string.live_tv_channel_number, row.number))
    val favorite = key in favorites
    PlayerPanelRow(
        title = stringResource(if (favorite) R.string.live_tv_favorite_remove else R.string.live_tv_favorite_add),
        selected = false,
        trailingIcon = if (favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
        focusRequester = firstRow,
        onClick = { viewModel.toggleFavorite(key) }
    )
    if (onMove != null && favorite) PlayerPanelRow(
        title = stringResource(R.string.live_tv_move),
        subtitle = stringResource(R.string.live_tv_move_sub),
        selected = false,
        trailingIcon = Icons.Filled.SwapHoriz,
        onClick = onMove
    )
    // The focused one of these rows can leave with its stream: the first row takes the focus then.
    var focusedTracks by remember { mutableStateOf<PanelPage?>(null) }
    val subtitles = tracks.offers(PanelPage.SUBTITLES)
    val audio = tracks.offers(PanelPage.AUDIO)
    val focusGone = remember(subtitles, audio) { focusedTracks?.let(tracks::offers) == false }
    LaunchedEffect(subtitles, audio) { if (focusGone) firstRow.requestFocusAfterFrames() }
    @Composable
    fun TracksRow(page: PanelPage, title: String, value: String?) = PlayerPanelRow(
        title = title,
        titleEnd = value,
        selected = false,
        trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        focusRequester = pageRows.getValue(page),
        onClick = { onOpen(page) },
        modifier = Modifier.onFocusChanged {
            if (it.isFocused) focusedTracks = page else if (focusedTracks == page) focusedTracks = null
        }
    )
    if (subtitles) TracksRow(
        PanelPage.SUBTITLES,
        stringResource(R.string.subtitle_dialog_title),
        subtitleNames(tracks).getOrNull(tracks.subtitles.indexOf(tracks.subtitle)) ?: stringResource(R.string.live_tv_off)
    )
    if (audio) TracksRow(
        PanelPage.AUDIO,
        stringResource(R.string.audio_dialog_title),
        audioNames(tracks).getOrNull(tracks.audios.indexOf(tracks.audio))
    )
    if (aspect != null) PlayerPanelRow(
        title = stringResource(R.string.live_tv_aspect),
        titleEnd = stringResource(aspect.labelResId),
        selected = false,
        trailingIcon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        focusRequester = pageRows.getValue(PanelPage.ASPECT),
        onClick = { onOpen(PanelPage.ASPECT) }
    )
    if (!limited) PlayerPanelRow(
        title = stringResource(R.string.live_tv_choose_guide),
        subtitle = guide?.let { guideSummary(it) },
        selected = false,
        enabled = guide != null,
        focusRequester = pageRows.getValue(PanelPage.GUIDE),
        onClick = { onOpen(PanelPage.GUIDE) }
    )
    // A lost channel is never tuned (L8-D4): its stream row has nothing to pick.
    val mine = pick?.takeIf { it.channelKey == key && !row.lost }
    val tunedHere = tune.channel?.key == key
    PlayerPanelRow(
        title = if (mine != null) stringResource(R.string.live_tv_stream_n_of_m, mine.position, mine.count)
        else stringResource(R.string.live_tv_stream),
        subtitle = when {
            mine != null -> streamSummary(mine, health, timeFormat)
            row.lost -> stringResource(R.string.live_tv_stream_none)
            tunedHere && tune is LiveTuneState.Tuning -> stringResource(R.string.live_tv_stream_finding)
            tunedHere -> stringResource(R.string.live_tv_stream_none)
            else -> stringResource(R.string.live_tv_stream_tune_first)
        },
        selected = false,
        trailingIcon = Icons.Filled.SwapHoriz,
        // Not tuned here: OK tunes it, and the row turns into "Stream n of m".
        enabled = if (mine != null) mine.count > 1 else !tunedHere && !row.lost,
        onClick = { if (mine != null) viewModel.nextStream() else viewModel.tuneNow(row.channel) }
    )
    val sleep by viewModel.sleepTimer.state.collectAsState()
    PlayerPanelRow(
        title = stringResource(R.string.sleep_timer),
        subtitle = remember(sleep) { viewModel.sleepTimer.stopsAtMs(System.currentTimeMillis()) }
            ?.let { stringResource(R.string.sleep_timer_stops_at, bidiIsolate(timeFormat.format(Date(it)))) }
            ?: stringResource(R.string.sleep_timer_off),
        selected = false,
        trailingIcon = SleepTimerIcon,
        focusRequester = pageRows.getValue(PanelPage.SLEEP),
        onClick = { onOpen(PanelPage.SLEEP) }
    )
    if (!limited) PlayerPanelRow(
        title = stringResource(R.string.live_tv_hide_channel),
        subtitle = stringResource(R.string.live_tv_hide_channel_sub),
        selected = false,
        trailingIcon = Icons.Filled.VisibilityOff,
        onClick = {
            viewModel.hideChannel(key)
            onHidden()
        }
    )
    PanelNote(stringResource(R.string.live_tv_panel_note))
}

/** Stage `sleep-live-choose`: when each choice stops, counted from now but for the one running; opens on the current one. */
@Composable
private fun SleepPage(timer: SleepTimer, timeFormat: DateFormat, focus: FocusRequester, onPicked: () -> Unit) {
    val state by timer.state.collectAsState()
    val nowMs = rememberWallNowMs()
    val selected = state.minutesIndex()
    val opensOn = remember { selected }
    PanelEyebrow(text = stringResource(R.string.sleep_timer))
    @Composable
    fun Choice(index: Int, title: String, stopsAtMs: Long?, onPick: () -> Unit) = PlayerPanelRow(
        title = title,
        titleEnd = stopsAtMs?.let { timeFormat.format(Date(it)) },
        selected = index == selected,
        selectedFill = false,
        trailingIconTint = NuvioTheme.marquee.liveTv.accent,
        focusRequester = focus.takeIf { index == opensOn },
        onClick = {
            onPick()
            onPicked()
        }
    )
    Choice(-1, stringResource(R.string.sleep_timer_off), null, timer::turnOff)
    SleepTimer.MINUTES.forEachIndexed { i, minutes ->
        // OK keeps the time the running choice shows.
        Choice(
            i,
            pluralStringResource(R.plurals.sleep_timer_minutes, minutes, minutes),
            if (i == selected) timer.stopsAtMs(nowMs) else nowMs + minutes * 60_000L
        ) { if (i != selected) timer.setMinutes(minutes) }
    }
}

/** Whether [page] has something to choose from: always, but for the two track pages. */
private fun LiveTracks.offers(page: PanelPage): Boolean = when (page) {
    PanelPage.SUBTITLES -> subtitles.isNotEmpty()
    PanelPage.AUDIO -> audios.size > 1
    PanelPage.ASPECT, PanelPage.GUIDE, PanelPage.SLEEP, PanelPage.OPTIONS -> true
}

@Composable
private fun subtitleNames(tracks: LiveTracks): List<String> =
    tracks.subtitles.mapIndexed { i, id -> trackName(id) ?: stringResource(R.string.player_track_subtitle_fallback, i + 1) }

/** Sound tracks named alike also say their format, where the stream tells it (Spec 225 D11). */
@Composable
private fun audioNames(tracks: LiveTracks): List<String> {
    val names = tracks.audios.mapIndexed { i, id -> trackName(id) ?: stringResource(R.string.player_track_audio_fallback, i + 1) }
    return tracks.audios.mapIndexed { i, id ->
        val format = tracks.audioFormats[id].takeIf { names.count { it == names[i] } > 1 }
        if (format == null) names[i] else bidiIsolate(names[i]) + FACT_SEPARATOR + format
    }
}

/** As the film player names a track: its own label, else its language. */
@Composable
private fun trackName(id: LiveTrackId): String? =
    id.label ?: id.language?.let { languageCodeToName(it, stringResource(R.string.subtitle_language_unknown)) }

/** Stages C3, E1: OK switches to a choice at once and the page stays; opens on the one in use. [namesAreContent]: track names, not ours. */
@Composable
private fun ColumnScope.ChoicePage(
    title: String,
    row: LiveRow,
    names: List<String>,
    selected: Int,
    focus: FocusRequester,
    note: String,
    onPick: (Int) -> Unit,
    namesAreContent: Boolean = true
) {
    PanelEyebrow(text = title + FACT_SEPARATOR + bidiIsolate(row.shownName))
    val opensOn = remember { selected.coerceAtLeast(0) }
    // The channel's next stream can have fewer tracks: a focused row that leaves hands the focus to the last one left.
    var focused by remember { mutableIntStateOf(opensOn) }
    val focusGone = remember(names.size) { focused > names.lastIndex }
    LaunchedEffect(names.size) { if (focusGone) focus.requestFocusAfterFrames() }
    val target = (if (focusGone) names.lastIndex else opensOn).coerceAtMost(names.lastIndex)
    Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        names.forEachIndexed { i, name ->
            PlayerPanelRow(
                title = name,
                selected = i == selected,
                titleIsContent = namesAreContent,
                focusRequester = focus.takeIf { i == target },
                onFocused = { focused = i },
                onClick = { onPick(i) }
            )
        }
    }
    PanelNote(note)
}

/**
 * The Choose guide row's line: "Loading the guide" before the first match (Spec 115 D5), the guide in use
 * ("source · now title"), else how many guides there are to search.
 */
@Composable
private fun guideSummary(guide: LiveGuidePanel): String {
    val current = guide.current
    return when {
        guide.loading -> stringResource(R.string.live_tv_guide_loading)
        current != null -> listOfNotNull(
            guide.sourceNames[current.epgSourceId]?.let { sourceNameText(current.epgSourceId, it) },
            guide.currentNow?.let { stringResource(R.string.live_tv_guide_now, bidiIsolate(it)) }
        ).joinToString(FACT_SEPARATOR, transform = ::bidiIsolate)
        guide.pickedNone -> pluralStringResource(R.plurals.live_tv_guide_none_picked, guide.guides, guide.guides)
        else -> pluralStringResource(R.plurals.live_tv_guide_none_yet, guide.guides, guide.guides)
    }
}

/**
 * "host · HLS · worked at 20:02" (D16): where the stream comes from, its type, and its last outcome;
 * a licensed stream names its key system in place of the type (Spec 74 D6, "host · Widevine · ...").
 */
@Composable
private fun streamSummary(pick: LiveStreamPick, health: Map<String, StreamHealthRecord>, timeFormat: DateFormat): String {
    val host = runCatching { URI(pick.stream.url.trim()).host }.getOrNull()?.removePrefix("www.")
    val type = LiveDrm.from(pick.stream.kodiProps)?.let { keySystemLabel(it.keySystem) } ?: when (pick.mimeType) {
        MimeTypes.APPLICATION_M3U8 -> "HLS"
        MimeTypes.APPLICATION_MPD -> "DASH"
        else -> null
    }
    val record = health[StreamHealth.key(pick.stream)]
    val played = record?.lastPlayedMs
    val failed = record?.lastFailedMs
    val outcome = when {
        played != null && played >= (failed ?: 0L) ->
            stringResource(R.string.live_tv_stream_worked_at, timeFormat.format(Date(played)))
        failed != null -> stringResource(R.string.live_tv_stream_failed_at, timeFormat.format(Date(failed)))
        else -> null
    }
    return listOfNotNull(host, type, outcome).joinToString(FACT_SEPARATOR, transform = ::bidiIsolate)
}

@Composable
private fun ColumnScope.GuidePage(
    row: LiveRow,
    guide: LiveGuidePanel?,
    firstRow: FocusRequester,
    onPick: (EpgRef?) -> Unit
) {
    PanelEyebrow(text = stringResource(R.string.live_tv_choose_guide_title, row.shownName))
    if (guide?.loading == true) {
        // Nothing to pick until the guides are matched (D5); not focusable, Back leaves as usual.
        LiveTvGuideLoadingLine(modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp))
        PanelNote(stringResource(R.string.live_tv_choose_guide_note))
        return
    }
    val candidates = guide?.candidates.orEmpty()
    val current = guide?.current
    Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        candidates.forEachIndexed { index, candidate ->
            PlayerPanelRow(
                title = candidate.name,
                subtitle = listOfNotNull(
                    guide?.sourceNames?.get(candidate.ref.epgSourceId)?.let { sourceNameText(candidate.ref.epgSourceId, it) },
                    candidate.now?.let { stringResource(R.string.live_tv_guide_now, bidiIsolate(it.title)) }
                ).joinToString(FACT_SEPARATOR, transform = ::bidiIsolate),
                selected = candidate.ref == current,
                focusRequester = if (index == 0) firstRow else null,
                onClick = { onPick(candidate.ref) }
            )
        }
        PlayerPanelRow(
            title = stringResource(R.string.live_tv_guide_off),
            subtitle = if (guide != null && current == null) stringResource(R.string.live_tv_guide_current) else null,
            selected = guide != null && current == null,
            focusRequester = if (candidates.isEmpty()) firstRow else null,
            onClick = { onPick(null) }
        )
    }
    PanelNote(stringResource(R.string.live_tv_choose_guide_note))
}

/** `.l8p .note`: a quiet caption under a panel's rows. */
@Composable
internal fun PanelNote(text: String) {
    Text(
        text = text,
        style = NuvioTheme.textStyles.caption,
        color = NuvioTheme.marquee.onImage2,
        modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp)
    )
}
