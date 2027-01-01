@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.calendar

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Scale
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.R
import com.nuvio.tv.core.calendar.CalendarAgenda
import com.nuvio.tv.core.calendar.CalendarAgendaDay
import com.nuvio.tv.core.calendar.CalendarAgendaEpisode
import com.nuvio.tv.core.calendar.CalendarEpisodeChip
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import com.nuvio.tv.ui.components.marquee.MarqueeCard
import com.nuvio.tv.ui.components.marquee.MarqueeCardTick
import com.nuvio.tv.ui.components.marquee.MarqueeChip
import com.nuvio.tv.ui.components.marquee.MarqueeMessage
import com.nuvio.tv.ui.components.rememberAmbientAccentProvider
import com.nuvio.tv.ui.screens.home.MarqueeImageSpec
import com.nuvio.tv.ui.screens.home.landscapePickSpec
import com.nuvio.tv.ui.screens.home.rememberTitledPickShown
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

// Spec 175 D2-D7 geometry (approved sandbox `spec-175-episode-calendar` v4).
private val DATE_COLUMN_WIDTH = 130.dp
private val DATE_COLUMN_TOP_NUDGE = 2.dp
private val DATE_TO_BAND_GAP = 22.dp
private val DAY_PITCH = 160.dp
// Breathing room around each LazyRow so focused 1.06 scale + 2 dp ring never clips.
private val FOCUS_HEADROOM = 8.dp
private val CARD_CHIP_INSET = 10.dp
private val CARD_CHIP_GAP = 6.dp
private val CARD_TEXT_HORIZONTAL_INSET = 12.dp
private val CARD_TEXT_BOTTOM_INSET = 14.dp
private const val AIRED_ART_ALPHA = 0.45f
private const val WEEKDAY_ALPHA = 0.92f
private const val PREMIERE_EDGE_ALPHA = 0.50f
private const val NEW_SEASON_EDGE_ALPHA = 0.55f

private val CARD_BACKING = NuvioPrimitives.neutral900
private val CARD_BACKING_PAINTER = ColorPainter(CARD_BACKING)
private val CARD_SCRIM = Brush.verticalGradient(
    0.45f to Color.Transparent,
    1f to NuvioPrimitives.black.copy(alpha = 0.85f)
)
private val PREMIERE_BORDER = BorderStroke(1.dp, NuvioPrimitives.violet300.copy(alpha = PREMIERE_EDGE_ALPHA))
private val NEW_SEASON_BORDER = BorderStroke(1.dp, NuvioPrimitives.warning.copy(alpha = NEW_SEASON_EDGE_ALPHA))

private val AIR_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

@Composable
fun CalendarScreen(
    onNavigateToDetail: (contentId: String, season: Int?, episode: Int?, backdropUrl: String?) -> Unit,
    onOpenLibrary: () -> Unit,
    viewModel: CalendarViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val contentFocusRequester = LocalContentFocusRequester.current

    LifecycleResumeEffect(viewModel) {
        viewModel.onResume()
        onPauseOrDispose { }
    }

    when (val state = uiState) {
        CalendarUiState.Loading -> CalendarLoadingSkeleton()

        CalendarUiState.EmptyNoSeries -> MarqueeMessage(
            eyebrow = stringResource(R.string.nav_calendar),
            title = stringResource(R.string.calendar_empty_no_series_title),
            body = AnnotatedString(stringResource(R.string.calendar_empty_no_series_body)),
            actionLabel = stringResource(R.string.calendar_action_open_library),
            actionIcon = Icons.AutoMirrored.Filled.List,
            onAction = onOpenLibrary,
            focusRequester = contentFocusRequester
        )

        CalendarUiState.EmptyNothingAhead -> MarqueeMessage(
            eyebrow = stringResource(R.string.nav_calendar),
            title = stringResource(R.string.calendar_empty_nothing_ahead_title),
            body = AnnotatedString(stringResource(R.string.calendar_empty_nothing_ahead_body))
        )

        is CalendarUiState.Error -> MarqueeMessage(
            eyebrow = stringResource(R.string.nav_calendar),
            title = stringResource(R.string.calendar_error_title),
            body = AnnotatedString(stringResource(R.string.calendar_error_body)),
            actionLabel = stringResource(R.string.calendar_action_retry),
            actionIcon = Icons.Filled.Refresh,
            onAction = viewModel::retry
        )

        is CalendarUiState.Content -> CalendarAgendaContent(
            agenda = state.agenda,
            contentFocusRequester = contentFocusRequester,
            onEpisodeClick = { episode ->
                onNavigateToDetail(
                    episode.contentId,
                    episode.season,
                    // An anime number is not one of the series page's episodes: open the page only.
                    episode.episode.takeIf { episode.season != null },
                    episode.backdropUrl ?: episode.posterUrl
                )
            }
        )
    }
}

@Composable
private fun CalendarAgendaContent(
    agenda: CalendarAgenda,
    contentFocusRequester: FocusRequester,
    onEpisodeClick: (CalendarAgendaEpisode) -> Unit
) {
    val marquee = NuvioTheme.marquee
    val home = marquee.home
    val safeHorizontal = NuvioTheme.layout.tvSafeHorizontal
    val contentTop = marquee.topBar.contentTop

    val entryArt = agenda.days.getOrNull(agenda.entryFocusDayIndex)
        ?.episodes
        ?.getOrNull(agenda.entryFocusEpisodeIndex)
        ?.art
    val focusedArt = rememberSettledValue(entryArt, CALENDAR_ART_SETTLE_MS)
    val settledArt = focusedArt.settled.value
    val accent = rememberAmbientAccentProvider(settledArt?.url, settledArt?.let { rememberCalendarPick(it) }?.url)

    val today = agenda.days.firstOrNull { it.isToday }?.date ?: LocalDate.now()
    val verticalListState = rememberLazyListState(
        initialFirstVisibleItemIndex = agenda.initialScrollDayIndex
    )
    // Spec 175 D16: TopBar Down targets today's row while visible, otherwise the first visible day row.
    val todayDayIndex = agenda.days.indexOfFirst { it.isToday }
    val dayCount = agenda.days.size
    val downTargetDayIndex by remember(verticalListState, todayDayIndex, dayCount) {
        derivedStateOf {
            val visibleDayIndices = verticalListState.layoutInfo.visibleItemsInfo
                .map { it.index }
                .filter { it in 0 until dayCount }
            when {
                todayDayIndex >= 0 && todayDayIndex in visibleDayIndices -> todayDayIndex
                visibleDayIndices.isNotEmpty() -> visibleDayIndices.first()
                todayDayIndex >= 0 -> todayDayIndex
                else -> 0
            }
        }
    }

    val dayRowGap = (DAY_PITCH - home.landscapeCardHeight - FOCUS_HEADROOM * 2).coerceAtLeast(0.dp)
    val horizonFormatter = remember { DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()) }
    val horizonText = remember(agenda.horizonEndDate, horizonFormatter) {
        agenda.horizonEndDate.format(horizonFormatter)
    }

    LazyColumn(
        state = verticalListState,
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioPrimitives.black),
        contentPadding = PaddingValues(
            top = (contentTop - FOCUS_HEADROOM).coerceAtLeast(0.dp),
            bottom = 32.dp
        ),
        verticalArrangement = Arrangement.spacedBy(dayRowGap)
    ) {
        itemsIndexed(
            items = agenda.days,
            key = { _, day -> day.date.toEpochDay() }
        ) { dayIndex, day ->
            CalendarDayRow(
                day = day,
                today = today,
                isDownTargetRow = dayIndex == downTargetDayIndex,
                contentFocusRequester = contentFocusRequester,
                accent = accent,
                safeHorizontal = safeHorizontal,
                onEpisodeFocused = { episode ->
                    focusedArt.offer(episode.art)
                },
                onEpisodeClick = onEpisodeClick
            )
        }

        item(key = "calendar_foot_line") {
            Text(
                text = stringResource(R.string.calendar_foot_line, horizonText),
                style = NuvioTheme.textStyles.caption,
                color = marquee.onImage3,
                maxLines = 1,
                modifier = Modifier
                    .padding(start = safeHorizontal, end = safeHorizontal, top = 8.dp)
                    .focusProperties { canFocus = false }
            )
        }
    }
}

@Composable
private fun CalendarDayRow(
    day: CalendarAgendaDay,
    today: LocalDate,
    isDownTargetRow: Boolean,
    contentFocusRequester: FocusRequester,
    accent: () -> Color,
    safeHorizontal: Dp,
    onEpisodeFocused: (CalendarAgendaEpisode) -> Unit,
    onEpisodeClick: (CalendarAgendaEpisode) -> Unit
) {
    val home = NuvioTheme.marquee.home
    // D12: owned by the date-keyed LazyColumn item so Compose's saveable state keeps each day's
    // scroll offset across agenda updates and Detail round-trips.
    val bandState = rememberLazyListState()
    val downTargetEpisodeIndex by remember(bandState) {
        derivedStateOf {
            bandState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: 0
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = safeHorizontal,
                end = (safeHorizontal - FOCUS_HEADROOM).coerceAtLeast(0.dp)
            )
    ) {
        CalendarDateColumn(
            day = day,
            today = today,
            accent = accent,
            modifier = Modifier
                .width(DATE_COLUMN_WIDTH)
                .padding(top = FOCUS_HEADROOM + DATE_COLUMN_TOP_NUDGE)
                .focusProperties { canFocus = false }
        )
        Spacer(modifier = Modifier.width((DATE_TO_BAND_GAP - FOCUS_HEADROOM).coerceAtLeast(0.dp)))
        LazyRow(
            state = bandState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = FOCUS_HEADROOM, vertical = FOCUS_HEADROOM),
            horizontalArrangement = Arrangement.spacedBy(home.cardGap)
        ) {
            itemsIndexed(
                items = day.episodes,
                key = { _, ep -> ep.key }
            ) { episodeIndex, episode ->
                val isDownTargetCard = isDownTargetRow && episodeIndex == downTargetEpisodeIndex
                CalendarEpisodeCard(
                    episode = episode,
                    accent = accent,
                    onFocused = { onEpisodeFocused(episode) },
                    onClick = { onEpisodeClick(episode) },
                    modifier = if (isDownTargetCard) {
                        Modifier.focusRequester(contentFocusRequester)
                    } else {
                        Modifier
                    }
                )
            }
        }
    }
}

@Composable
private fun CalendarDateColumn(
    day: CalendarAgendaDay,
    today: LocalDate,
    accent: () -> Color,
    modifier: Modifier = Modifier
) {
    val marquee = NuvioTheme.marquee
    val locale = Locale.getDefault()
    val weekdayLabel = when {
        day.isToday -> stringResource(R.string.calendar_today)
        day.date == today.minusDays(1) -> stringResource(R.string.calendar_yesterday)
        day.date == today.plusDays(1) -> stringResource(R.string.calendar_tomorrow)
        else -> day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
    }.uppercase(locale)
    val monthLabel = remember(day.date, locale) {
        day.date.month.getDisplayName(TextStyle.SHORT, locale)
    }
    val weekdayStyle = NuvioTheme.textStyles.cardLabel.copy(letterSpacing = 0.8.sp)
    val numeralStyle = MaterialTheme.typography.headlineLarge.copy(letterSpacing = (-0.4).sp)

    Column(modifier = modifier) {
        if (day.isToday) {
            BasicText(
                text = weekdayLabel,
                style = weekdayStyle,
                color = { accent() },
                maxLines = 1
            )
        } else {
            Text(
                text = weekdayLabel,
                style = weekdayStyle,
                color = NuvioPrimitives.white.copy(alpha = WEEKDAY_ALPHA),
                maxLines = 1
            )
        }
        Row(
            modifier = Modifier.padding(top = 4.dp)
        ) {
            Text(
                text = day.date.dayOfMonth.toString(),
                style = numeralStyle,
                color = NuvioTheme.colors.TextPrimary,
                maxLines = 1,
                modifier = Modifier.alignByBaseline()
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = monthLabel,
                style = NuvioTheme.textStyles.meta,
                color = marquee.onImage2,
                maxLines = 1,
                modifier = Modifier.alignByBaseline()
            )
        }
        day.overflowCount?.let { count ->
            Text(
                text = pluralStringResource(R.plurals.calendar_episode_count, count, count),
                style = NuvioTheme.textStyles.caption,
                color = marquee.onImage2,
                maxLines = 1,
                modifier = Modifier.padding(top = 7.dp)
            )
        }
    }
}

/** The card's own picture, and what the series' picks are found and drawn by; they are looked up when drawing. */
@Immutable
private data class CalendarArt(val url: String?, val titleKeys: Set<String>, val seriesName: String)

private val CalendarAgendaEpisode.art: CalendarArt get() = CalendarArt(backdropUrl ?: posterUrl, titleKeys, seriesName)

/** The viewer's made poster, landscape or backdrop pick for a card of [art] (Spec 211 D10, 212 T2); null = none. */
@Composable
private fun rememberCalendarPick(art: CalendarArt): MarqueeImageSpec? {
    val home = NuvioTheme.marquee.home
    val picks = LocalArtworkPicks.current
    return remember(art, picks.drawn, home) {
        landscapePickSpec(art.url, art.titleKeys, art.seriesName, home.landscapeCardWidth, home.landscapeCardHeight, picks)
    }
}

@Composable
private fun CalendarEpisodeCard(
    episode: CalendarAgendaEpisode,
    accent: () -> Color,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val marquee = NuvioTheme.marquee
    val home = marquee.home
    val context = LocalContext.current
    val density = LocalDensity.current
    var isFocused by remember { mutableStateOf(false) }

    val art = episode.art
    val pick = rememberCalendarPick(art)
    val imageModel = remember(context, art.url, pick, density, home.landscapeCardWidth, home.landscapeCardHeight) {
        val widthPx = with(density) { home.landscapeCardWidth.roundToPx() }.coerceAtLeast(1)
        val heightPx = with(density) { home.landscapeCardHeight.roundToPx() }.coerceAtLeast(1)
        val builder = pick?.request(context, widthPx, heightPx) ?: art.url?.let { url ->
            ImageRequest.Builder(context)
                .data(url)
                .size(width = widthPx, height = heightPx)
                .scale(Scale.FILL)
        }
        builder?.crossfade(false)?.build()
    }
    var titledPickShown by rememberTitledPickShown(pick, imageModel)

    val airedOnlyLabel = stringResource(R.string.calendar_aired_only)
    val subtitle = formatCalendarEpisodeSubtitle(
        isAired = episode.isAired,
        hasAirTime = episode.hasAirTime,
        airLocalTime = episode.airLocalTime,
        episodeTitle = episode.episodeTitle,
        airedTimeFormat = { time -> context.getString(R.string.calendar_aired_time, time) },
        airedOnlyLabel = airedOnlyLabel
    )

    MarqueeCard(
        onClick = onClick,
        width = home.landscapeCardWidth,
        height = home.landscapeCardHeight,
        glowColor = if (isFocused) accent().copy(alpha = marquee.glowCardAlpha) else Color.Transparent,
        containerColor = CARD_BACKING,
        modifier = modifier.onFocusChanged { state ->
            isFocused = state.isFocused
            if (state.isFocused) onFocused()
        }
    ) {
        if (imageModel != null) {
            AsyncImage(
                model = imageModel,
                contentDescription = episode.seriesName,
                placeholder = CARD_BACKING_PAINTER,
                error = CARD_BACKING_PAINTER,
                contentScale = ContentScale.Crop,
                onSuccess = if (pick?.anyTitled != true) null else { loaded ->
                    titledPickShown = pick.isTitled(loaded.result.request.data)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (episode.isAired) Modifier.graphicsLayer { alpha = AIRED_ART_ALPHA }
                        else Modifier
                    )
            )
        }

        Box(modifier = Modifier.matchParentSize().background(CARD_SCRIM))

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(CARD_CHIP_INSET),
            horizontalArrangement = Arrangement.spacedBy(CARD_CHIP_GAP),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MarqueeChip(text = formatCalendarEpisodeCode(episode.season, episode.episode))
            when (episode.chip) {
                CalendarEpisodeChip.PREMIERE -> MarqueeChip(
                    text = stringResource(R.string.calendar_chip_premiere),
                    color = NuvioPrimitives.violetOnTint,
                    border = PREMIERE_BORDER
                )
                CalendarEpisodeChip.NEW_SEASON -> MarqueeChip(
                    text = stringResource(R.string.calendar_chip_new_season),
                    color = NuvioPrimitives.warningOnTint,
                    border = NEW_SEASON_BORDER
                )
                CalendarEpisodeChip.NONE -> Unit
            }
        }

        if (episode.isWatched) {
            MarqueeCardTick(contentDescription = stringResource(R.string.calendar_watched))
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(
                    start = CARD_TEXT_HORIZONTAL_INSET,
                    end = CARD_TEXT_HORIZONTAL_INSET,
                    bottom = CARD_TEXT_BOTTOM_INSET
                )
        ) {
            // An anime name says which season its number counts in, which no picture of the series does.
            if (!titledPickShown || episode.season == null) {
                Text(
                    text = episode.seriesName,
                    style = NuvioTheme.textStyles.cardLabel.forContent(),
                    color = NuvioTheme.colors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = NuvioTheme.textStyles.meta,
                    color = if (episode.isAired) marquee.onImage3 else marquee.onImage2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** D10: static skeleton in the final geometry (no shimmer). */
@Composable
private fun CalendarLoadingSkeleton() {
    val marquee = NuvioTheme.marquee
    val home = marquee.home
    val safeHorizontal = NuvioTheme.layout.tvSafeHorizontal
    val barShape = RoundedCornerShape(NuvioTheme.radii.xs)
    val cardShape = RoundedCornerShape(marquee.cardRadius)
    val fill = marquee.skeletonFill
    val rowGap = (DAY_PITCH - home.landscapeCardHeight).coerceAtLeast(0.dp)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioPrimitives.black)
            .padding(
                start = safeHorizontal,
                end = safeHorizontal,
                top = marquee.topBar.contentTop
            ),
        verticalArrangement = Arrangement.spacedBy(rowGap)
    ) {
        SkeletonDayRow(weekdayWidth = 58.dp, cardCount = 3, barShape = barShape, cardShape = cardShape, fill = fill)
        SkeletonDayRow(weekdayWidth = 78.dp, cardCount = 2, barShape = barShape, cardShape = cardShape, fill = fill)
        SkeletonDayRow(weekdayWidth = 34.dp, cardCount = 1, barShape = barShape, cardShape = cardShape, fill = fill)
    }
}

@Composable
private fun SkeletonDayRow(
    weekdayWidth: Dp,
    cardCount: Int,
    barShape: RoundedCornerShape,
    cardShape: RoundedCornerShape,
    fill: Color
) {
    val home = NuvioTheme.marquee.home
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(DATE_TO_BAND_GAP)
    ) {
        Column(
            modifier = Modifier
                .width(DATE_COLUMN_WIDTH)
                .padding(top = DATE_COLUMN_TOP_NUDGE)
        ) {
            Box(
                modifier = Modifier
                    .width(weekdayWidth)
                    .height(18.dp)
                    .clip(barShape)
                    .background(fill)
            )
            Box(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .width(76.dp)
                    .height(32.dp)
                    .clip(barShape)
                    .background(fill)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(home.cardGap)) {
            repeat(cardCount) {
                Box(
                    modifier = Modifier
                        .width(home.landscapeCardWidth)
                        .height(home.landscapeCardHeight)
                        .clip(cardShape)
                        .background(fill)
                )
            }
        }
    }
}

/** "S2 E5", or "E1224" for an anime episode (Spec 203 D5). */
internal fun formatCalendarEpisodeCode(season: Int?, episode: Int): String =
    if (season == null) "E$episode" else "S$season E$episode"

internal fun formatCalendarEpisodeSubtitle(
    isAired: Boolean,
    hasAirTime: Boolean,
    airLocalTime: LocalTime?,
    episodeTitle: String?,
    airedTimeFormat: (String) -> String,
    airedOnlyLabel: String
): String {
    val title = episodeTitle?.trim()?.takeIf { it.isNotEmpty() }
    val timeLabel = if (hasAirTime && airLocalTime != null) {
        val formatted = airLocalTime.format(AIR_TIME_FORMATTER)
        if (isAired) airedTimeFormat(formatted) else formatted
    } else if (isAired && title == null) {
        airedOnlyLabel
    } else {
        null
    }
    return when {
        timeLabel != null && title != null -> "$timeLabel \u00B7 $title"
        timeLabel != null -> timeLabel
        title != null -> title
        else -> ""
    }
}

/**
 * How long focus rests on a Calendar card before the background tint follows it (Spec 181 P109):
 * each D-pad press used to recompose the agenda and start a new art decode + palette extraction.
 * Within Home and Search's settle range (150-200 ms).
 */
internal const val CALENDAR_ART_SETTLE_MS = 175L

/** A value [offer]ed on every focus move but [settled] only after [settleMs] without a new one. */
@Stable
internal class SettledValue<T>(initial: T) {
    internal val pending = mutableStateOf(initial)
    private val settledState = mutableStateOf(initial)
    val settled: State<T> get() = settledState

    /** Not read in composition, so an offer recomposes nothing until it settles. */
    fun offer(value: T) {
        pending.value = value
    }

    internal fun settle(value: T) {
        settledState.value = value
    }
}

@Composable
internal fun <T> rememberSettledValue(initial: T, settleMs: Long): SettledValue<T> {
    val value = remember { SettledValue(initial) }
    LaunchedEffect(value, settleMs) {
        snapshotFlow { value.pending.value }.collectLatest { latest ->
            delay(settleMs)
            value.settle(latest)
        }
    }
    return value
}
