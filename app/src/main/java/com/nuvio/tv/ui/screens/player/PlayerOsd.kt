@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.player

import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.components.marquee.MarqueeLogoImage
import com.nuvio.tv.ui.components.marquee.MarqueeTechBadge
import com.nuvio.tv.ui.components.marquee.MarqueeToastHost
import com.nuvio.tv.ui.components.marquee.rememberMarqueeLongPress
import com.nuvio.tv.ui.components.marquee.rememberMarqueeToastState
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.allowedSwitchTarget
import com.nuvio.tv.core.player.manualEngineSwitchTarget
import com.nuvio.tv.core.player.PlaybackChapter
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.OsdControlsLayout
import com.nuvio.tv.ui.components.marquee.SUFFIX_ALPHA
import com.nuvio.tv.ui.components.marquee.drawFillGlow
import com.nuvio.tv.ui.components.rememberRawSvgPainter
import com.nuvio.tv.ui.theme.NuvioMarqueeOsdTokens
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import com.nuvio.tv.ui.util.formatPlaybackClock
import com.nuvio.tv.ui.util.localizeEpisodeTitle
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.util.Date
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.core.player.PlayerScrubRates
import com.nuvio.tv.core.player.PlayerUiState
import com.nuvio.tv.core.player.SleepTimerState
import com.nuvio.tv.ui.components.SleepTimerIcon
import com.nuvio.tv.core.player.PostPlayMode

// OSD show/hide: fade 200 + transport row rise 16 dp (Marquee spec §Motion).
internal const val OSD_FADE_MS = 200
private val ROW_RISE = 16.dp
private const val TOP_BAND_FADE_MS = 150

// Playhead glow (spec: ambient accent, blur 14 + spread 2, 75%), the same stand-in, wider; also
// the subtitle delay strip's knob.
internal val THUMB_GLOW_LAYERS = listOf(2.dp to 0.30f, 4.dp to 0.20f, 7.dp to 0.10f)
private const val TIMES_ALPHA = 0.90f

/**
 * Player OSD in Marquee (wave U3b; sandbox `u3-player-osd-marquee` v5, Marquee spec §Player OSD).
 * Minimal (Spec 173 D1/D3, `osdControlsLayout`): see OsdBottomBlock; [rowEntryFocusRequester] is
 * its row's entry (Up from the bar; Down from the skip pill or post-play card). Centred below.
 * Top band: title (logo or text, Spec 173) + episode line (start), tech badges centred, clock +
 * "Ends at" (end). Bottom block: More tray (when open), seek bar, elapsed/remaining, the transport
 * row with Play pinned on the screen centre and its groups either side (Spec 173 D1), Previous /
 * Next pinned to the edges (Spec 45). [seekBarUpFocusRequester]: the skip pill or post-play card,
 * reached by Up from the bar (Centred) or from the icon row (Minimal). Focus: play/pause by default (PlayerScreen requests
 * it); Left from the first centre button reaches Previous, Right from More reaches Next; Up from
 * the row goes to the seek bar; Down from it hides the controls; the bar's Up goes to the tray while it is open, else to
 * [seekBarUpFocusRequester] (skip pill, else post-play card), else stays; the tray takes focus on
 * open (on the [trayOpenOn] pill after Back from the Speed or Chapters panel, Spec 25 Q4), and Down
 * there calls [onCloseTray] (Back closes it in PlayerScreen's handler). [accent]:
 * the backdrop's ambient accent (seek glow, play/pause glow, subtitle dot).
 */
@Composable
internal fun PlayerOsd(
    visible: Boolean,
    uiState: PlayerUiState,
    viewModel: PlayerViewModel,
    accent: () -> Color,
    playPauseFocusRequester: FocusRequester,
    seekBarFocusRequester: FocusRequester,
    moreFocusRequester: FocusRequester,
    episodesButtonFocusRequester: FocusRequester,
    sourcesButtonFocusRequester: FocusRequester,
    previousFocusRequester: FocusRequester,
    nextFocusRequester: FocusRequester,
    rowEntryFocusRequester: FocusRequester,
    seekBarUpFocusRequester: FocusRequester?,
    trayOpenOn: TrayPill?,
    onPlayPause: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
    onShowSubtitles: () -> Unit,
    onHoldSubtitles: () -> Unit,
    onSubtitleHoldNoticeShown: () -> Unit,
    hideSourceNames: Boolean,
    onShowAudio: () -> Unit,
    onShowEpisodes: () -> Unit,
    onShowSources: () -> Unit,
    onToggleTray: () -> Unit,
    onCloseTray: () -> Unit,
    onStartOver: () -> Unit,
    onShowSpeed: () -> Unit,
    onShowSleepTimer: () -> Unit,
    onShowChapters: () -> Unit,
    onToggleAspect: () -> Unit,
    onToggleStats: () -> Unit,
    onOpenExternalPlayer: () -> Unit,
    onSwitchEngine: () -> Unit,
    onPlayNextEpisode: () -> Unit,
    onPlayPreviousEpisode: () -> Unit,
    onInteraction: () -> Unit,
    onHideControls: () -> Unit,
    /** The bottom of the title, badges and clock, in px from the top of the screen. */
    onTopBandHeight: (Int) -> Unit,
    /** The viewer's picked logo (Spec 224), drawn instead of the state's own, which follows if it fails. */
    pickedLogo: String? = null
) {
    // Spec 173: held out here, since the AnimatedVisibility below disposes the title on every hide;
    // a logo that failed stays text for that URL instead of refetching on each show.
    var logoFailed by remember(uiState.logo, pickedLogo) { mutableStateOf(false) }
    val onLogoError = { logoFailed = true }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(OSD_FADE_MS)),
        exit = fadeOut(tween(OSD_FADE_MS))
    ) {
        val risePx = with(LocalDensity.current) { ROW_RISE.roundToPx() }
        val rowRise = Modifier.animateEnterExit(
            enter = slideInVertically(tween(OSD_FADE_MS)) { risePx },
            exit = slideOutVertically(tween(OSD_FADE_MS)) { risePx }
        )
        // Spec 62 H2d: the whole OSD (scrims, top band, seek bar, transport, More tray) dims as one.
        val osdDim = rememberPlayerControlsDim(uiState.playerControlsBrightness)
        Box(modifier = Modifier.fillMaxSize().then(osdDim)) {
            OsdScrims()
            OsdTopBand(
                uiState = uiState,
                viewModel = viewModel,
                pickedLogo = pickedLogo,
                logoFailed = logoFailed,
                onLogoError = onLogoError,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .onSizeChanged { onTopBandHeight(it.height) }
            )
            // Seek bar, times and transport stay LTR in every locale (as built); the More tray and
            // Minimal's title + icon row take the app direction back (Spec 192 D19 MT2/MO2).
            val appDirection = LocalLayoutDirection.current
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OsdBottomBlock(
                    appDirection = appDirection,
                    uiState = uiState,
                    viewModel = viewModel,
                    accent = accent,
                    rowModifier = rowRise,
                    playPauseFocusRequester = playPauseFocusRequester,
                    seekBarFocusRequester = seekBarFocusRequester,
                    moreFocusRequester = moreFocusRequester,
                    episodesButtonFocusRequester = episodesButtonFocusRequester,
                    sourcesButtonFocusRequester = sourcesButtonFocusRequester,
                    previousFocusRequester = previousFocusRequester,
                    nextFocusRequester = nextFocusRequester,
                    seekBarUpFocusRequester = seekBarUpFocusRequester,
                    trayOpenOn = trayOpenOn,
                    onPlayPause = onPlayPause,
                    onSeekBack = onSeekBack,
                    onSeekForward = onSeekForward,
                    onShowSubtitles = onShowSubtitles,
                    onHoldSubtitles = onHoldSubtitles,
                    onSubtitleHoldNoticeShown = onSubtitleHoldNoticeShown,
                    hideSourceNames = hideSourceNames,
                    onShowAudio = onShowAudio,
                    onShowEpisodes = onShowEpisodes,
                    onShowSources = onShowSources,
                    onToggleTray = onToggleTray,
                    onCloseTray = onCloseTray,
                    onStartOver = onStartOver,
                    onShowSpeed = onShowSpeed,
                    onShowSleepTimer = onShowSleepTimer,
                    onShowChapters = onShowChapters,
                    onToggleAspect = onToggleAspect,
                    onToggleStats = onToggleStats,
                    onOpenExternalPlayer = onOpenExternalPlayer,
                    onSwitchEngine = onSwitchEngine,
                    onPlayNextEpisode = onPlayNextEpisode,
                    onPlayPreviousEpisode = onPlayPreviousEpisode,
                    onInteraction = onInteraction,
                    onHideControls = onHideControls,
                    rowEntryFocusRequester = rowEntryFocusRequester,
                    pickedLogo = pickedLogo,
                    logoFailed = logoFailed,
                    onLogoError = onLogoError,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Composable
private fun OsdScrims() {
    val osd = NuvioTheme.marquee.osd
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(osd.scrimTopHeight)
                .background(Brush.verticalGradient(listOf(osd.scrimTopStart, Color.Transparent)))
        )
        // The bottom stops start part-way down: draw only from there (no full-screen transparent
        // overdraw), re-basing the stops onto that box.
        val start = osd.scrimBottomStops.first().first
        val stops = remember(osd.scrimBottomStops) {
            osd.scrimBottomStops.map { (fraction, alpha) ->
                ((fraction - start) / (1f - start)) to NuvioPrimitives.black.copy(alpha = alpha)
            }.toTypedArray()
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(1f - start)
                .background(Brush.verticalGradient(colorStops = stops))
        )
    }
}

/**
 * Title block at the start, badges centred, clock at the end. The title ends `titleEndGap` before
 * the badges or the clock (how it fits: [OsdTitleBlock]). With the
 * stats panel open (top start) the title and badges hide (they would sit under it; it shows the
 * same facts); the clock stays. Minimal (Spec 173 D3) draws the title in the bottom block instead.
 */
@Composable
private fun OsdTopBand(
    uiState: PlayerUiState,
    viewModel: PlayerViewModel,
    pickedLogo: String?,
    logoFailed: Boolean,
    onLogoError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val osd = NuvioTheme.marquee.osd
    val statsOpen = uiState.showPlaybackStatsOverlay
    val showTitle = !statsOpen && uiState.osdControlsLayout == OsdControlsLayout.CENTRED
    val showBadges = uiState.osdTechBadges.isNotEmpty() && !statsOpen
    val showClock = uiState.osdClockEnabled && !uiState.showDisplayModeInfo
    val safe = NuvioTheme.layout.tvSafeHorizontal
    Layout(
        contents = listOf(
            {
                AnimatedVisibility(
                    visible = showTitle,
                    enter = fadeIn(tween(TOP_BAND_FADE_MS)),
                    exit = fadeOut(tween(TOP_BAND_FADE_MS))
                ) {
                    OsdTitleBlock(uiState, pickedLogo, logoFailed, onLogoError)
                }
            },
            {
                AnimatedVisibility(
                    visible = showBadges,
                    enter = fadeIn(tween(TOP_BAND_FADE_MS)),
                    exit = fadeOut(tween(TOP_BAND_FADE_MS))
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(osd.badgeGap)) {
                        uiState.osdTechBadges.forEach { MarqueeTechBadge(text = it.text, tick = it.matched, warn = it.degraded) }
                    }
                }
            },
            {
                AnimatedVisibility(
                    visible = showClock,
                    enter = fadeIn(tween(TOP_BAND_FADE_MS)),
                    exit = fadeOut(tween(TOP_BAND_FADE_MS))
                ) {
                    OsdClockHost(viewModel = viewModel, playbackSpeed = uiState.playbackSpeed)
                }
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(top = osd.topInset)
    ) { (titleSlot, badgeSlot, clockSlot), constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val safePx = safe.roundToPx()
        val gapPx = osd.titleEndGap.roundToPx()
        // A hidden AnimatedVisibility may emit nothing or a 0x0 node: treat both as absent.
        val badges = badgeSlot.firstOrNull()?.measure(loose)?.takeIf { it.width > 0 }
        val clock = clockSlot.firstOrNull()?.measure(loose)?.takeIf { it.width > 0 }
        var titleEnd = width - safePx
        if (badges != null) titleEnd = min(titleEnd, (width - badges.width) / 2 - gapPx)
        if (clock != null) titleEnd = min(titleEnd, width - safePx - clock.width - gapPx)
        val title = titleSlot.firstOrNull()?.measure(loose.copy(maxWidth = max(titleEnd - safePx, 0)))
        val badgesY = (osd.badgesTop - osd.topInset).roundToPx()
        val height = maxOf(title?.height ?: 0, clock?.height ?: 0, badges?.let { badgesY + it.height } ?: 0)
        layout(width, height) {
            title?.placeRelative(safePx, 0)
            badges?.placeRelative((width - badges.width) / 2, badgesY)
            clock?.placeRelative(width - safePx - clock.width, 0)
        }
    }
}

/**
 * Title (Q3): series name + "S1 E3 · Episode", or the movie title + its year. Spec 173: with Title
 * on controls = Logo and a logo that loads, the logo (sized to the image, inside the
 * `titleLogoMax*` box) replaces the name; else the name as text, also once the logo failed
 * ([logoFailed], held by PlayerOsd). The logo has no size until it decodes: on a title's first
 * load the episode line settles once (accepted, Spec 173 S1 review). [minimal] (D3): the line
 * first, then the logo (in the `minimalLogoMax*` box) or the name under it.
 */
@Composable
private fun OsdTitleBlock(
    uiState: PlayerUiState,
    pickedLogo: String?,
    logoFailed: Boolean,
    onLogoError: () -> Unit,
    minimal: Boolean = false
) {
    val marquee = NuvioTheme.marquee
    val season = uiState.currentSeason
    val episode = uiState.currentEpisode
    val title: String
    val line: String?
    if (season != null && episode != null) {
        title = uiState.contentName ?: uiState.title
        val code = stringResource(R.string.season_episode_format, season, episode)
        val context = LocalContext.current
        val episodeTitle = uiState.currentEpisodeTitle?.takeIf { it.isNotBlank() }?.localizeEpisodeTitle(context)
        line = if (episodeTitle != null) "$code \u00b7 $episodeTitle" else code
    } else {
        title = uiState.title
        line = uiState.releaseYear?.takeIf { it.isNotBlank() }
    }
    // Spec 140 D3: up to two lines, shrinking 1 sp at a time down to titleMinFontSize to fit them,
    // then ellipsis on line 2. autoSize swaps only the font size, so the line height goes in em.
    val titleStyle = NuvioTheme.textStyles.osdTitle
    val minFontSize = marquee.osd.titleMinFontSize
    val autoSize = remember(minFontSize, titleStyle.fontSize) {
        TextAutoSize.StepBased(minFontSize = minFontSize, maxFontSize = titleStyle.fontSize, stepSize = 1.sp)
    }
    val fitStyle = remember(titleStyle) { titleStyle.withProportionalLineHeight() }
    val ownLogo = uiState.logo?.takeIf { it.isNotBlank() }
    val logoUrl = (pickedLogo ?: ownLogo)?.takeIf { uiState.osdTitleLogo && !logoFailed }
    val osd = marquee.osd
    val name = @Composable {
        if (logoUrl != null) {
            MarqueeLogoImage(
                logoUrl = logoUrl,
                contentDescription = title,
                logoHeight = if (minimal) osd.minimalLogoMaxHeight else osd.titleLogoMaxHeight,
                logoMaxWidth = if (minimal) osd.minimalLogoMaxWidth else osd.titleLogoMaxWidth,
                onError = onLogoError,
                hug = true,
                trimAlpha = true,
                picked = pickedLogo != null,
                fallbackUrl = ownLogo
            )
        } else {
            BasicText(
                text = title,
                style = fitStyle.forContent(),
                color = { NuvioPrimitives.white },
                autoSize = autoSize,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
    val lineText = @Composable { text: String ->
        Text(
            text = text,
            style = NuvioTheme.textStyles.meta,
            color = marquee.onImage2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    Column {
        if (minimal) {
            if (line != null) {
                lineText(line)
                Spacer(modifier = Modifier.height(osd.titleLogoGap))
            }
            name()
        } else {
            // As built: the gap only under a logo; the text title sits right on its line.
            name()
            if (line != null) {
                if (logoUrl != null) Spacer(modifier = Modifier.height(osd.titleLogoGap))
                lineText(line)
            }
        }
    }
}

/**
 * [this] with its sp line height as a multiple of its sp font size (18/24 -> 1.333 em), so the line
 * spacing follows a size chosen by autoSize. Anything else is returned as is.
 */
internal fun TextStyle.withProportionalLineHeight(): TextStyle =
    if (fontSize.isSp && lineHeight.isSp && fontSize.value > 0f) {
        copy(lineHeight = (lineHeight.value / fontSize.value).em)
    } else {
        this
    }

/**
 * The clock + "Ends at" (OSD top-end; the pause overlay's too). It reads the playback timeline,
 * so it lives in its own scope (1 Hz recomposition).
 */
@Composable
internal fun OsdClockHost(viewModel: PlayerViewModel, playbackSpeed: Float) {
    val playbackTimeline by viewModel.playbackTimeline.collectAsState()
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val context = LocalContext.current
    val timeFormatter = remember(context) { DateFormat.getTimeFormat(context) }

    LaunchedEffect(Unit) {
        while (true) {
            val current = System.currentTimeMillis()
            nowMs = current
            delay((1_000L - (current % 1_000L)).coerceAtLeast(250L))
        }
    }

    val endTimeText = endsAtMs(playbackTimeline, playbackSpeed, nowMs)?.let { timeFormatter.format(Date(it)) } ?: "--:--"

    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = timeFormatter.format(Date(nowMs)),
            style = NuvioTheme.textStyles.osdTitle,
            color = NuvioPrimitives.white,
            maxLines = 1
        )
        Text(
            text = stringResource(R.string.player_ends_at, endTimeText),
            style = NuvioTheme.textStyles.caption,
            color = NuvioTheme.marquee.onImage2,
            maxLines = 1
        )
    }
}

@Composable
private fun OsdBottomBlock(
    appDirection: LayoutDirection,
    uiState: PlayerUiState,
    viewModel: PlayerViewModel,
    accent: () -> Color,
    rowModifier: Modifier,
    playPauseFocusRequester: FocusRequester,
    seekBarFocusRequester: FocusRequester,
    moreFocusRequester: FocusRequester,
    episodesButtonFocusRequester: FocusRequester,
    sourcesButtonFocusRequester: FocusRequester,
    previousFocusRequester: FocusRequester,
    nextFocusRequester: FocusRequester,
    seekBarUpFocusRequester: FocusRequester?,
    trayOpenOn: TrayPill?,
    onPlayPause: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
    onShowSubtitles: () -> Unit,
    onHoldSubtitles: () -> Unit,
    onSubtitleHoldNoticeShown: () -> Unit,
    hideSourceNames: Boolean,
    onShowAudio: () -> Unit,
    onShowEpisodes: () -> Unit,
    onShowSources: () -> Unit,
    onToggleTray: () -> Unit,
    onCloseTray: () -> Unit,
    onStartOver: () -> Unit,
    onShowSpeed: () -> Unit,
    onShowSleepTimer: () -> Unit,
    onShowChapters: () -> Unit,
    onToggleAspect: () -> Unit,
    onToggleStats: () -> Unit,
    onOpenExternalPlayer: () -> Unit,
    onSwitchEngine: () -> Unit,
    onPlayNextEpisode: () -> Unit,
    onPlayPreviousEpisode: () -> Unit,
    onInteraction: () -> Unit,
    onHideControls: () -> Unit,
    rowEntryFocusRequester: FocusRequester,
    pickedLogo: String?,
    logoFailed: Boolean,
    onLogoError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val osd = NuvioTheme.marquee.osd
    val safe = NuvioTheme.layout.tvSafeHorizontal
    val minimal = uiState.osdControlsLayout == OsdControlsLayout.MINIMAL
    val trayOpen = uiState.showMoreDialog
    val trayFirstFocusRequester = remember { FocusRequester() }
    // What sits above the OSD's focus path: the tray while it is open, else the skip pill or the
    // post-play card (Up from Centred's bar, from Minimal's row).
    val aboveFocusRequester = if (trayOpen) trayFirstFocusRequester else seekBarUpFocusRequester
    val traySpeedFocusRequester = remember { FocusRequester() }
    val traySleepFocusRequester = remember { FocusRequester() }
    val hasChaptersPill = uiState.chapters.isNotEmpty()
    val trayChaptersFocusRequester = remember { FocusRequester() }
    val subtitleOn = uiState.selectedSubtitleTrackIndex >= 0 || uiState.selectedAddonSubtitle != null
    val hasAudioControl = uiState.audioTracks.isNotEmpty()
    val hasEpisodeContext = uiState.currentSeason != null && uiState.currentEpisode != null
    // As built: hidden while the post-play card counts down or searches.
    val autoPlay = uiState.postPlayMode as? PostPlayMode.AutoPlay
    val showNextEpisode = uiState.nextEpisode?.hasAired == true &&
        (autoPlay == null || (!autoPlay.searching && autoPlay.countdownSec == null))
    // Spec 45: hidden once playback has ended (the end prompt / natural completion own that state;
    // a Previous search would hold it under the sources panel) and while a Next search, countdown
    // or still-watching prompt blocks (the controller refuses the press then). Stays shown during
    // its own search, so focus is not lost; a second press is ignored.
    val showPreviousEpisode = uiState.previousEpisode?.hasAired == true &&
        !uiState.playbackEnded &&
        uiState.postPlayMode?.blocksNaturalCompletion() != true
    // An edge button that leaves while focused (S1 E1 reached, a Next search starting, natural end)
    // hands focus to play/pause (Minimal: the seek bar). Decided here, before the node detaches,
    // since detaching may report the focus loss first.
    var previousFocused by remember { mutableStateOf(false) }
    var nextFocused by remember { mutableStateOf(false) }
    if ((previousFocused && !showPreviousEpisode) || (nextFocused && !showNextEpisode)) {
        SideEffect {
            previousFocused = false
            nextFocused = false
            runCatching { (if (minimal) seekBarFocusRequester else playPauseFocusRequester).requestFocus() }
        }
    }
    // Keyed on the open state, not on the tray entering composition: reopening during the exit
    // fade reverses the AnimatedVisibility without recomposing the tray.
    LaunchedEffect(trayOpen) {
        if (trayOpen) {
            when (trayOpenOn) {
                TrayPill.SPEED -> traySpeedFocusRequester
                TrayPill.SLEEP -> traySleepFocusRequester
                TrayPill.CHAPTERS -> if (hasChaptersPill) trayChaptersFocusRequester else trayFirstFocusRequester
                null -> trayFirstFocusRequester
            }.requestFocusAfterFrames()
        }
    }

    // Centred: row and edge buttons go Up to the seek bar; Down hides the controls.
    val rowFocus = Modifier
        .focusProperties { up = seekBarFocusRequester }
        .onPreviewKeyEvent { event ->
            if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                // Once per press: a Down still held from the seek bar or the hidden controls stays here.
                if (event.nativeKeyEvent.repeatCount == 0) onHideControls()
                true
            } else {
                false
            }
        }
        .onFocusChanged { if (it.isFocused) onInteraction() }

    // The buttons both layouts share; each takes its layout's focus modifier.
    val subtitlesButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.Filled.ClosedCaption),
            contentDescription = stringResource(R.string.cd_subtitles),
            onClick = onShowSubtitles,
            onHold = onHoldSubtitles,
            modifier = focus,
            dot = if (subtitleOn) accent else null
        )
    }
    val audioButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.AutoMirrored.Filled.VolumeUp),
            contentDescription = stringResource(R.string.cd_audio_tracks),
            onClick = onShowAudio,
            modifier = focus
        )
    }
    val episodesButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberRawSvgPainter(R.raw.ic_player_episodes, osd.iconSize),
            contentDescription = stringResource(R.string.player_pill_episodes),
            onClick = onShowEpisodes,
            modifier = Modifier.focusRequester(episodesButtonFocusRequester).then(focus)
        )
    }
    val sourcesButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.Filled.Cloud),
            contentDescription = stringResource(R.string.cd_sources),
            onClick = onShowSources,
            modifier = Modifier.focusRequester(sourcesButtonFocusRequester).then(focus)
        )
    }
    val moreButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.Filled.MoreHoriz),
            contentDescription = stringResource(R.string.cd_more_actions),
            onClick = onToggleTray,
            modifier = Modifier.focusRequester(moreFocusRequester).then(focus),
            containerColor = if (trayOpen) osd.moreOpenFill else Color.Transparent
        )
    }
    val previousButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.Filled.SkipPrevious),
            contentDescription = stringResource(R.string.player_previous_episode),
            onClick = onPlayPreviousEpisode,
            modifier = focus
                .focusRequester(previousFocusRequester)
                .onFocusChanged { previousFocused = it.isFocused }
        )
    }
    val nextButton = @Composable { focus: Modifier ->
        OsdIconButton(
            painter = rememberVectorPainter(Icons.Filled.SkipNext),
            contentDescription = stringResource(R.string.player_next_episode),
            onClick = onPlayNextEpisode,
            modifier = focus
                .focusRequester(nextFocusRequester)
                .onFocusChanged { nextFocused = it.isFocused }
        )
    }
    val tray = @Composable {
        AnimatedVisibility(
            visible = trayOpen,
            enter = fadeIn(tween(NuvioTheme.motion.durations.fast)),
            exit = fadeOut(tween(NuvioTheme.motion.durations.fast))
        ) {
            Column {
                CompositionLocalProvider(LocalLayoutDirection provides appDirection) {
                    OsdTray(
                        uiState = uiState,
                        viewModel = viewModel,
                        hasChaptersPill = hasChaptersPill,
                        accent = accent,
                        firstFocusRequester = trayFirstFocusRequester,
                        speedFocusRequester = traySpeedFocusRequester,
                        sleepFocusRequester = traySleepFocusRequester,
                        chaptersFocusRequester = trayChaptersFocusRequester,
                        onStartOver = onStartOver,
                        onShowSpeed = onShowSpeed,
                        onShowSleepTimer = onShowSleepTimer,
                        onShowChapters = onShowChapters,
                        onToggleAspect = onToggleAspect,
                        onToggleStats = onToggleStats,
                        onOpenExternalPlayer = onOpenExternalPlayer,
                        onSwitchEngine = onSwitchEngine,
                        onCloseTray = onCloseTray
                    )
                }
                Spacer(modifier = Modifier.height(osd.trayToBar))
            }
        }
    }

    // Spec 222 X3-08: the message after a hold of the Subtitles button, where the tray opens (never both: the tray
    // holds focus while it is open).
    val holdToast = rememberMarqueeToastState()
    uiState.subtitleHoldNotice?.let { notice ->
        val title = subtitleHoldTitle(notice)
        val detail = subtitleHoldDetail(notice, hideSourceNames)
        LaunchedEffect(notice) {
            holdToast.show(title, detail = detail)
            onSubtitleHoldNoticeShown()
        }
    }
    val holdMessage = @Composable { place: Modifier ->
        CompositionLocalProvider(LocalLayoutDirection provides appDirection) {
            MarqueeToastHost(state = holdToast, modifier = place, bottom = osd.trayToBar)
        }
    }

    if (minimal) {
        // Spec 173 D1/D3 (Minimal): no Play or ±10 s. Episode line + logo or title bottom start, the
        // icons on its line at the end; focus opens on the bar (OK = play/pause, Down hides), Up
        // from the bar lands on the row's first icon after the divider ([rowEntryFocusRequester]),
        // Down from the row returns to the bar, Up from the row goes to the tray while it is open,
        // else to [seekBarUpFocusRequester] (skip pill, else post-play card; D9/D10), else stays.
        val minimalRowFocus = Modifier
            .focusProperties { down = seekBarFocusRequester }
            .onPreviewKeyEvent { event ->
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP
                ) {
                    aboveFocusRequester?.let { runCatching { it.requestFocus() } }
                    true
                } else {
                    false
                }
            }
            .onFocusChanged { if (it.isFocused) onInteraction() }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(bottom = osd.minimalBottomInset)
        ) {
            tray()
            holdMessage(Modifier.align(Alignment.CenterHorizontally))
            CompositionLocalProvider(LocalLayoutDirection provides appDirection) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = safe)
                        .then(rowModifier),
                    verticalAlignment = Alignment.Bottom
                ) {
                    // The title ends titleEndGap before the first icon (as the top band's). The stats
                    // panel (top start, 560 dp, ends statsBottomInset up) would cover it: hidden then,
                    // as the top band's title.
                    Box(modifier = Modifier.weight(1f)) {
                        // The top-level one: the Row's scope would pick RowScope.AnimatedVisibility.
                        androidx.compose.animation.AnimatedVisibility(
                            visible = !uiState.showPlaybackStatsOverlay,
                            enter = fadeIn(tween(TOP_BAND_FADE_MS)),
                            exit = fadeOut(tween(TOP_BAND_FADE_MS))
                        ) {
                            OsdTitleBlock(uiState, pickedLogo, logoFailed, onLogoError, minimal = true)
                        }
                    }
                    Spacer(modifier = Modifier.width(osd.titleEndGap))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(osd.rowGap),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showPreviousEpisode) previousButton(minimalRowFocus)
                        if (showNextEpisode) nextButton(minimalRowFocus)
                        if (showPreviousEpisode || showNextEpisode) {
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .height(osd.minimalDividerHeight)
                                    .background(osd.minimalDivider)
                            )
                        }
                        subtitlesButton(Modifier.focusRequester(rowEntryFocusRequester).then(minimalRowFocus))
                        if (hasAudioControl) audioButton(minimalRowFocus)
                        if (hasEpisodeContext) episodesButton(minimalRowFocus)
                        sourcesButton(minimalRowFocus)
                        moreButton(minimalRowFocus)
                    }
                }
            }
            Spacer(modifier = Modifier.height(osd.minimalRowToBar))
            OsdSeekBarHost(
                viewModel = viewModel,
                chapters = uiState.chapters,
                previewOrigin = uiState.pendingPreviewSeekPosition?.let { uiState.previewSeekOriginMs },
                focusRequester = seekBarFocusRequester,
                upFocusRequester = rowEntryFocusRequester,
                downFocusRequester = null,
                onFocused = onInteraction,
                glow = accent,
                modifier = Modifier.padding(horizontal = safe),
                onSelect = onPlayPause,
                onDownKey = onHideControls
            )
            Spacer(modifier = Modifier.height(osd.barToTimes))
            OsdTimesHost(viewModel = viewModel, modifier = Modifier.padding(horizontal = safe))
        }
    } else Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = osd.bottomInset)
    ) {
        tray()
        holdMessage(Modifier.align(Alignment.CenterHorizontally))
        OsdSeekBarHost(
            viewModel = viewModel,
            chapters = uiState.chapters,
            previewOrigin = uiState.pendingPreviewSeekPosition?.let { uiState.previewSeekOriginMs },
            focusRequester = seekBarFocusRequester,
            upFocusRequester = aboveFocusRequester,
            downFocusRequester = playPauseFocusRequester,
            onFocused = onInteraction,
            glow = accent,
            modifier = Modifier.padding(horizontal = safe)
        )
        Spacer(modifier = Modifier.height(osd.barToTimes))
        OsdTimesHost(viewModel = viewModel, modifier = Modifier.padding(horizontal = safe))
        Spacer(modifier = Modifier.height(osd.timesToRow))
        // Left from the first centre button (Subtitles) reaches Previous;
        // Right from More reaches Next.
        val toPrevious = if (showPreviousEpisode) {
            Modifier.focusProperties { left = previousFocusRequester }
        } else {
            Modifier
        }
        val toNext = if (showNextEpisode) Modifier.focusProperties { right = nextFocusRequester } else Modifier
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(osd.playPauseSize)
                .then(rowModifier)
        ) {
            if (showPreviousEpisode) {
                previousButton(
                    Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = safe)
                        .then(rowFocus)
                )
            }
            // Spec 173 D1 (Centred): Play on the screen centre, the groups rowGap either side.
            CentredTransportRow(
                gap = osd.rowGap,
                modifier = Modifier.matchParentSize(),
                left = {
                    subtitlesButton(rowFocus.then(toPrevious))
                    if (hasAudioControl) audioButton(rowFocus)
                    OsdIconButton(
                        painter = rememberVectorPainter(Icons.Filled.Replay10),
                        contentDescription = stringResource(R.string.cd_seek_back_10),
                        onClick = onSeekBack,
                        modifier = rowFocus
                    )
                },
                play = {
                    OsdPlayPauseButton(
                        isPlaying = uiState.isPlaying,
                        onClick = onPlayPause,
                        glow = accent,
                        modifier = Modifier
                            .focusRequester(playPauseFocusRequester)
                            .then(rowFocus)
                    )
                },
                right = {
                    OsdIconButton(
                        painter = rememberVectorPainter(Icons.Filled.Forward10),
                        contentDescription = stringResource(R.string.cd_seek_forward_10),
                        onClick = onSeekForward,
                        modifier = rowFocus
                    )
                    if (hasEpisodeContext) episodesButton(rowFocus)
                    sourcesButton(rowFocus)
                    moreButton(rowFocus.then(toNext))
                }
            )
            if (showNextEpisode) {
                nextButton(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = safe)
                        .then(rowFocus)
                )
            }
        }
    }
}

/**
 * More tray (F3 stages 3-4): icon-only pills centred above the seek bar (Chapters second, only when
 * the source has chapters); the focused one shows its label (and Chapters' / Speed's / Aspect's
 * value), and a collapsed Speed / Aspect off its default or a set sleep timer carries the accent dot. OsdBottomBlock
 * requests the first, Speed, Sleep timer or Chapters pill when it opens. Down closes it back to More; Up stays.
 * Spec 97 D31 (stage 16): when Switch engine would go to mpv on a stream mpv may not play, the pill
 * focuses dimmed, OK does nothing, and its reason line shows above the tray while it is focused.
 */
@Composable
private fun OsdTray(
    uiState: PlayerUiState,
    viewModel: PlayerViewModel,
    hasChaptersPill: Boolean,
    accent: () -> Color,
    firstFocusRequester: FocusRequester,
    speedFocusRequester: FocusRequester,
    sleepFocusRequester: FocusRequester,
    chaptersFocusRequester: FocusRequester,
    onStartOver: () -> Unit,
    onShowSpeed: () -> Unit,
    onShowSleepTimer: () -> Unit,
    onShowChapters: () -> Unit,
    onToggleAspect: () -> Unit,
    onToggleStats: () -> Unit,
    onOpenExternalPlayer: () -> Unit,
    onSwitchEngine: () -> Unit,
    onCloseTray: () -> Unit
) {
    val osd = NuvioTheme.marquee.osd
    val switchBarred = switchEngineDimmed(uiState.mpvBarredForStream, uiState.internalPlayerEngine)
    var switchFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val reasonStyle = NuvioTheme.textStyles.caption.let { caption ->
        remember(caption, density) {
            caption.copy(
                shadow = with(density) {
                    Shadow(NuvioPrimitives.black.copy(alpha = 0.6f), Offset(0f, 1.dp.toPx()), 3.dp.toPx())
                }
            )
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (switchBarred && switchFocused) {
            Text(
                text = stringResource(R.string.player_tray_switch_engine_saved_site),
                style = reasonStyle,
                color = osd.trayReasonText,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(osd.trayReasonGap))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.nativeKeyEvent.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            onCloseTray()
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> true
                        else -> false
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.osd.trayIconGap, Alignment.CenterHorizontally)
        ) {
            OsdTrayPill(
                label = stringResource(R.string.player_pill_restart),
                painter = rememberVectorPainter(Icons.Filled.Replay),
                onClick = onStartOver,
                modifier = Modifier.focusRequester(firstFocusRequester)
            )
            if (hasChaptersPill) {
                OsdChaptersTrayPill(
                    chapters = uiState.chapters,
                    viewModel = viewModel,
                    onClick = onShowChapters,
                    modifier = Modifier.focusRequester(chaptersFocusRequester)
                )
            }
            OsdTrayPill(
                label = stringResource(R.string.player_tray_speed),
                painter = rememberVectorPainter(Icons.Filled.Speed),
                onClick = onShowSpeed,
                value = stringResource(R.string.player_speed_value, uiState.playbackSpeed.toString()),
                dot = accent.takeIf { speedValueMarked(uiState.playbackSpeed) },
                modifier = Modifier.focusRequester(speedFocusRequester)
            )
            OsdTrayPill(
                label = stringResource(R.string.player_tray_aspect),
                painter = rememberVectorPainter(Icons.Filled.AspectRatio),
                onClick = onToggleAspect,
                value = stringResource(uiState.aspectMode.labelResId),
                dot = accent.takeIf { aspectValueMarked(uiState.aspectMode) }
            )
            OsdSleepTrayPill(
                viewModel = viewModel,
                playbackSpeed = uiState.playbackSpeed,
                accent = accent,
                onClick = onShowSleepTimer,
                modifier = Modifier.focusRequester(sleepFocusRequester)
            )
            OsdTrayPill(
                label = stringResource(R.string.player_tray_stats),
                painter = rememberVectorPainter(Icons.Filled.Info),
                onClick = onToggleStats
            )
            OsdTrayPill(
                label = stringResource(R.string.player_tray_external_player),
                painter = rememberVectorPainter(Icons.AutoMirrored.Filled.OpenInNew),
                onClick = onOpenExternalPlayer
            )
            OsdTrayPill(
                label = stringResource(R.string.player_tray_switch_engine),
                painter = rememberVectorPainter(Icons.Filled.SwapHoriz),
                // Dimmed, OK reaches the controller's switch, which does nothing (D30).
            onClick = onSwitchEngine,
                // The engine in use (P11); AUTO is resolved at playback start.
                value = when (uiState.internalPlayerEngine) {
                    InternalPlayerEngine.MVP_PLAYER -> stringResource(R.string.playback_engine_mvplayer)
                    else -> stringResource(R.string.playback_engine_exoplayer)
                },
                dimmed = switchBarred,
                onFocusedChange = { switchFocused = it }
            )
        }
    }
}

/** The More tray pill a panel's Back returns to (Spec 25 Q4). */
internal enum class TrayPill { SPEED, SLEEP, CHAPTERS }

/**
 * The Centred transport row (Spec 173 D1): [play] on the centre of the incoming width, the [left]
 * and [right] groups (Rows, [gap] apart inside) [gap] either side, all centred vertically. Placed
 * with [place], not placeRelative: the OSD row runs LTR in every locale.
 */
@Composable
private fun CentredTransportRow(
    gap: Dp,
    left: @Composable RowScope.() -> Unit,
    play: @Composable () -> Unit,
    right: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier
) {
    Layout(
        contents = listOf(
            { Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically, content = left) },
            play,
            { Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically, content = right) }
        ),
        modifier = modifier
    ) { (leftSlot, playSlot, rightSlot), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leftPlaceable = leftSlot.first().measure(loose)
        val playPlaceable = playSlot.first().measure(loose)
        val rightPlaceable = rightSlot.first().measure(loose)
        val x = centredTransportX(constraints.maxWidth, leftPlaceable.width, playPlaceable.width, gap.roundToPx())
        val height = constraints.maxHeight
        layout(constraints.maxWidth, height) {
            leftPlaceable.place(x.left, (height - leftPlaceable.height) / 2)
            playPlaceable.place(x.play, (height - playPlaceable.height) / 2)
            rightPlaceable.place(x.right, (height - rightPlaceable.height) / 2)
        }
    }
}

/** Start x (px) of the Centred row's left group, Play and right group (Spec 173 D1). */
internal data class CentredTransportX(val left: Int, val play: Int, val right: Int)

/**
 * Play centred in [width]; the left group ends [gap] before it and the right group starts [gap]
 * after it, so Play stays put whatever buttons the title has.
 */
internal fun centredTransportX(width: Int, leftWidth: Int, playWidth: Int, gap: Int): CentredTransportX {
    val play = (width - playWidth) / 2
    return CentredTransportX(left = play - gap - leftWidth, play = play, right = play + playWidth + gap)
}

/**
 * The Chapters pill, its value "7 / 11" = the chapter playing now. Reads the playback timeline
 * here (only while the tray is open); the value recomposes only when the chapter changes.
 */
@Composable
private fun OsdChaptersTrayPill(
    chapters: List<PlaybackChapter>,
    viewModel: PlayerViewModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val timeline = viewModel.playbackTimeline.collectAsState()
    val current by remember(chapters) {
        derivedStateOf { currentChapterIndex(chapters, timeline.value.currentPosition) }
    }
    OsdTrayPill(
        label = stringResource(R.string.player_tray_chapters),
        painter = rememberVectorPainter(Icons.AutoMirrored.Filled.List),
        onClick = onClick,
        value = if (current >= 0) {
            stringResource(R.string.player_chapter_position, current + 1, chapters.size)
        } else {
            null
        },
        modifier = modifier
    )
}

/** The sleep timer's moon (Spec 222 X3-01): its value is when it stops, else Off; a set timer carries the dot. */
@Composable
private fun OsdSleepTrayPill(
    viewModel: PlayerViewModel,
    playbackSpeed: Float,
    accent: () -> Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val timer = viewModel.sleepTimer
    val state by timer.state.collectAsState()
    val timeline by viewModel.playbackTimeline.collectAsState()
    val context = LocalContext.current
    val times = remember(context) { DateFormat.getTimeFormat(context) }
    val stopsAt = when (state) {
        SleepTimerState.Off -> null
        is SleepTimerState.At -> timer.stopsAtMs(System.currentTimeMillis())
        is SleepTimerState.EndOfTitle -> endsAtMs(timeline, playbackSpeed, System.currentTimeMillis())
    }
    OsdTrayPill(
        label = stringResource(R.string.sleep_timer),
        painter = rememberVectorPainter(SleepTimerIcon),
        onClick = onClick,
        value = if (state == SleepTimerState.Off) stringResource(R.string.sleep_timer_off) else stopsAt?.let { times.format(Date(it)) },
        dot = accent.takeIf { state != SleepTimerState.Off },
        modifier = modifier
    )
}

/**
 * Spec 97 D31 (stage 16): Switch engine is dimmed when the controller's switch has no target: mpv
 * barred for the stream (D30) and the switch would go to mpv. The UI has no mpv-view state, so AUTO
 * (only shown in a start's prelude) counts as going to mpv.
 */
internal fun switchEngineDimmed(mpvBarredForStream: Boolean, engine: InternalPlayerEngine): Boolean =
    allowedSwitchTarget(manualEngineSwitchTarget(engine, mpvViewAttached = false), onSavedSite = mpvBarredForStream) == null

/** Speed off Normal: the collapsed Speed pill carries the accent dot (F3 Q6). */
internal fun speedValueMarked(speed: Float): Boolean = speed != 1f

/** Aspect off Fit: the collapsed Aspect pill carries the accent dot (F3 Q6). */
internal fun aspectValueMarked(mode: AspectMode): Boolean = mode != AspectMode.ORIGINAL

/**
 * Tray pill (F3 stages 3-4): a `pillHeight` glass circle with the icon (and [dot], the accent dot,
 * when given); focused, it widens to icon + label + [value] on white (dot hidden). The row
 * re-centres as the width changes.
 */
@Composable
private fun OsdTrayPill(
    label: String,
    painter: Painter,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    dot: (() -> Color)? = null,
    dimmed: Boolean = false,
    onFocusedChange: (Boolean) -> Unit = {}
) {
    val osd = NuvioTheme.marquee.osd
    val black = NuvioPrimitives.black
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        modifier = modifier
            .height(osd.pillHeight)
            .then(if (focused) Modifier else Modifier.width(osd.pillHeight))
            .onFocusChanged {
                focused = it.isFocused
                onFocusedChange(it.isFocused)
            },
        scale = ButtonDefaults.scale(focusedScale = 1f),
        shape = ButtonDefaults.shape(shape = CircleShape),
        colors = if (dimmed) osdGlassPillColors(focusedFill = osd.trayDimmedFill) else osdGlassPillColors(),
        contentPadding = if (focused) {
            PaddingValues(start = osd.trayPillPaddingStart, end = osd.pillPadding)
        } else {
            PaddingValues()
        }
    ) {
        if (focused) {
            Icon(painter = painter, contentDescription = null, modifier = Modifier.size(osd.trayIconSize))
            Spacer(modifier = Modifier.width(osd.pillIconGap))
            Text(
                text = label,
                style = NuvioTheme.textStyles.cardLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (value != null) {
                Spacer(modifier = Modifier.width(osd.pillIconGap))
                Text(
                    text = value,
                    style = NuvioTheme.textStyles.caption,
                    color = black.copy(alpha = SUFFIX_ALPHA),
                    maxLines = 1
                )
            }
        } else {
            Box(modifier = Modifier.size(osd.pillHeight), contentAlignment = Alignment.Center) {
                Icon(painter = painter, contentDescription = label, modifier = Modifier.size(osd.trayIconSize))
                if (dot != null) OsdAccentDot(dot)
            }
        }
    }
}

@Composable
private fun OsdSeekBarHost(
    viewModel: PlayerViewModel,
    chapters: List<PlaybackChapter>,
    previewOrigin: Long?,
    focusRequester: FocusRequester,
    upFocusRequester: FocusRequester?,
    downFocusRequester: FocusRequester?,
    onFocused: () -> Unit,
    glow: () -> Color,
    modifier: Modifier = Modifier,
    onSelect: (() -> Unit)? = null,
    onDownKey: (() -> Unit)? = null
) {
    val playbackTimeline by viewModel.playbackTimeline.collectAsState()
    ProgressBar(
        currentPosition = playbackTimeline.currentPosition,
        duration = playbackTimeline.duration,
        chapters = chapters,
        previewOrigin = previewOrigin,
        onSeekPreview = { delta -> viewModel.onEvent(PlayerEvent.OnPreviewSeekBy(delta)) },
        onSeekCommit = { viewModel.onEvent(PlayerEvent.OnCommitPreviewSeek) },
        modifier = modifier,
        focusRequester = focusRequester,
        upFocusRequester = upFocusRequester,
        downFocusRequester = downFocusRequester,
        onFocused = onFocused,
        bufferedPosition = playbackTimeline.bufferedPosition,
        glow = glow,
        onSelect = onSelect,
        onDownKey = onDownKey
    )
}

@Composable
private fun OsdTimesHost(viewModel: PlayerViewModel, modifier: Modifier = Modifier) {
    val playbackTimeline by viewModel.playbackTimeline.collectAsState()
    val remainingMs = (playbackTimeline.duration - playbackTimeline.currentPosition).coerceAtLeast(0L)
    val style = NuvioTheme.textStyles.osdTime
    val color = NuvioPrimitives.white.copy(alpha = TIMES_ALPHA)
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = formatPlaybackClock(playbackTimeline.currentPosition), style = style, color = color)
        Text(text = "-" + formatPlaybackClock(remainingMs), style = style, color = color)
    }
}

/**
 * Hidden-controls mini seek (Marquee stage 5): over a `miniScrimHeight` bottom scrim, the
 * `seekHeight` bar (played fill glowing in [glow], no playhead) and "current / duration" above its
 * end, cut at [chapters] as the OSD bar. PlayerScreen shows it during a hidden-controls seek (as built).
 */
@Composable
internal fun OsdMiniSeek(
    viewModel: PlayerViewModel,
    chapters: List<PlaybackChapter>,
    glow: () -> Color,
    modifier: Modifier = Modifier
) {
    val osd = NuvioTheme.marquee.osd
    val safe = NuvioTheme.layout.tvSafeHorizontal
    val playbackTimeline by viewModel.playbackTimeline.collectAsState()
    val density = LocalDensity.current
    val textStyles = NuvioTheme.textStyles
    // cardLabel size (13/18) with the OSD's tabular figures and the spec's text shadow.
    val labelStyle = remember(textStyles, density) {
        textStyles.cardLabel.copy(
            fontFeatureSettings = textStyles.osdTime.fontFeatureSettings,
            shadow = with(density) {
                Shadow(NuvioPrimitives.black.copy(alpha = 0.8f), Offset(0f, 1.dp.toPx()), 6.dp.toPx())
            }
        )
    }
    val scrim = remember(osd.miniScrimStops) {
        Brush.verticalGradient(
            colorStops = osd.miniScrimStops
                .map { (fraction, alpha) -> fraction to NuvioPrimitives.black.copy(alpha = alpha) }
                .toTypedArray()
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(osd.miniScrimHeight)
            .background(scrim)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = "${formatPlaybackClock(playbackTimeline.currentPosition)} / " +
                    formatPlaybackClock(playbackTimeline.duration),
                style = labelStyle,
                color = NuvioPrimitives.white.copy(alpha = TIMES_ALPHA),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = safe, bottom = osd.miniBarBottom + osd.seekHeight + osd.miniLabelGap)
            )
            ProgressBar(
                currentPosition = playbackTimeline.currentPosition,
                duration = playbackTimeline.duration,
                chapters = chapters,
                onSeekPreview = {},
                onSeekCommit = {},
                // The touch box centres the track: its bottom sits half the difference lower.
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = safe,
                        end = safe,
                        bottom = osd.miniBarBottom - (osd.seekTouchHeight - osd.seekHeight) / 2
                    ),
                bufferedPosition = playbackTimeline.bufferedPosition,
                glow = glow
            )
        }
    }
}

/**
 * Seek bar: a `seekTouchHeight` focus box drawing a `seekHeight` track (`seekFocusedHeight` when
 * focused), buffered and played fills, the played fill's [glow] when given, and the focused
 * playhead (ringed, glowing in [glow]) at [currentPosition], which is the preview while one is
 * pending. [previewOrigin] (the playing position when that preview began) stops the played fill
 * and starts the `seekGhost` span to the playhead. Left/Right accumulate a preview
 * (`PlayerScrubRates` ramp) committed on release; Up goes to [upFocusRequester] or stays; Down
 * goes to [downFocusRequester], else calls [onDownKey]; OK calls [onSelect] (Minimal's play/pause,
 * Spec 173 D1) once per press. Everything is drawn: a position tick recomposes only this small
 * scope (no relayout), the focus height animates in draw only. Also the mini seek's bar.
 * [chapters] (F3): a `chapterGap` gap at each start inside the timeline, cut through track,
 * buffered, ghost and played fills; the glow and playhead stay whole. No marks draws no clip.
 */
@Composable
private fun ProgressBar(
    currentPosition: Long,
    duration: Long,
    chapters: List<PlaybackChapter>,
    onSeekPreview: (Long) -> Unit,
    onSeekCommit: () -> Unit,
    modifier: Modifier = Modifier,
    previewOrigin: Long? = null,
    focusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    downFocusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null,
    /** Position (ms) up to which content is buffered. Pass 0 to skip the overlay. */
    bufferedPosition: Long = 0L,
    glow: (() -> Color)? = null,
    onSelect: (() -> Unit)? = null,
    onDownKey: (() -> Unit)? = null
) {
    val osd = NuvioTheme.marquee.osd
    val progress = if (duration > 0) (currentPosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    val bufferedProgress = if (duration > 0 && bufferedPosition > currentPosition) {
        (bufferedPosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val originProgress = if (previewOrigin != null && duration > 0) {
        (previewOrigin.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    val animatedProgress = animateFloatAsState(progress, tween(100), label = "progress")
    val animatedBuffered = animateFloatAsState(bufferedProgress, tween(200), label = "bufferedProgress")
    val chapterGaps = remember(chapters, duration) {
        chapterMarkFractions(chapters, duration).takeIf { it.isNotEmpty() }?.let(::ChapterGaps)
    }
    var isFocused by remember { mutableStateOf(false) }
    val trackHeight = animateDpAsState(
        targetValue = if (isFocused) osd.seekFocusedHeight else osd.seekHeight,
        animationSpec = tween(160),
        label = "trackHeight"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(osd.seekTouchHeight)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged {
                isFocused = it.isFocused
                if (it.isFocused) onFocused?.invoke()
            }
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                val native = keyEvent.nativeKeyEvent
                if (native.action == KeyEvent.ACTION_UP) {
                    return@onPreviewKeyEvent when (native.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            onSeekCommit()
                            true
                        }
                        else -> false
                    }
                }
                if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                when (native.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (downFocusRequester != null) {
                            runCatching { downFocusRequester.requestFocus() }
                            true
                        } else if (onDownKey != null) {
                            if (native.repeatCount == 0) onDownKey()
                            true
                        } else {
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (onSelect == null) {
                            false
                        } else {
                            // A held OK repeats ACTION_DOWN: toggle once per press.
                            if (native.repeatCount == 0) onSelect()
                            true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        // The top band is display-only: no target means stay.
                        upFocusRequester?.let { runCatching { it.requestFocus() } }
                        true
                    }
                    // Seek F5a: the shared hold ramp, as the hidden-controls D-pad path.
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        onSeekPreview(
                            PlayerScrubRates.deltaMsForHold(
                                holdDurationMs = native.eventTime - native.downTime,
                                forward = native.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                            )
                        )
                        true
                    }
                    else -> false
                }
            }
            .drawBehind {
                val height = trackHeight.value.toPx()
                val top = (size.height - height) / 2f
                val head = size.width * animatedProgress.value
                val origin = originProgress?.let { size.width * it }
                // A backward preview: the fill ends at the playhead, the ghost shows what it rewinds.
                val played = if (origin != null) min(origin, head) else head
                val glowColor = glow?.invoke()
                if (glowColor != null && played > 0f) {
                    drawFillGlow(width = played, top = top, height = height, color = glowColor, alpha = osd.seekGlowAlpha)
                }
                val buffered = size.width * animatedBuffered.value
                // From 0 under the white fill (as the buffered fill): no notch where two caps meet.
                val ghostEnd = origin?.let { max(it, head) }
                if (chapterGaps != null) {
                    clipPath(chapterGaps.pathFor(size, osd.chapterGap.toPx()), ClipOp.Difference) {
                        drawSeekFills(osd, top, height, buffered, ghostEnd, played)
                    }
                } else {
                    drawSeekFills(osd, top, height, buffered, ghostEnd, played)
                }
                if (isFocused) {
                    val center = Offset(head, size.height / 2f)
                    val headRadius = osd.seekThumbSize.toPx() / 2f
                    val ringed = headRadius + osd.seekThumbRing.toPx()
                    if (glowColor != null) {
                        for ((spread, share) in THUMB_GLOW_LAYERS) {
                            drawCircle(glowColor.copy(alpha = osd.seekThumbGlowAlpha * share), ringed + spread.toPx(), center)
                        }
                    }
                    drawCircle(NuvioPrimitives.black, ringed, center)
                    drawCircle(NuvioPrimitives.white, headRadius, center)
                }
            }
    )
}

/** The seek bar's track, buffered, ghost (to [ghostEnd] while a preview is pending) and played fills. */
private fun DrawScope.drawSeekFills(
    osd: NuvioMarqueeOsdTokens,
    top: Float,
    height: Float,
    buffered: Float,
    ghostEnd: Float?,
    played: Float
) {
    val radius = CornerRadius(height / 2f)
    drawRoundRect(osd.seekTrack, Offset(0f, top), Size(size.width, height), radius)
    if (buffered > 0f) drawRoundRect(osd.seekBuffered, Offset(0f, top), Size(buffered, height), radius)
    if (ghostEnd != null) drawRoundRect(osd.seekGhost, Offset(0f, top), Size(ghostEnd, height), radius)
    drawRoundRect(NuvioPrimitives.white, Offset(0f, top), Size(played, height), radius)
}

/**
 * The seek bar's chapter gaps as one clip path, rebuilt only when the bar's size (or the gap
 * width) changes: position ticks redraw against the same path (Spec 25 U6g, per-tick cost).
 */
private class ChapterGaps(private val fractions: List<Float>) {
    private val path = Path()
    private var builtSize = Size.Zero
    private var builtGap = 0f

    fun pathFor(size: Size, gapPx: Float): Path {
        if (size != builtSize || gapPx != builtGap) {
            path.reset()
            for (fraction in fractions) {
                val start = size.width * fraction
                path.addRect(Rect(start, 0f, start + gapPx, size.height))
            }
            builtSize = size
            builtGap = gapPx
        }
        return path
    }
}

/** OSD icon button (spec §Components): a transparent circle with a white icon; focused = white circle,
 *  black icon. [dot]: the accent dot under the icon (Subtitles while one is on). [onHold]: a held OK, whose
 *  release does not click. */
@Composable
private fun OsdIconButton(
    painter: Painter,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    dot: (() -> Color)? = null,
    onHold: (() -> Unit)? = null
) {
    val osd = NuvioTheme.marquee.osd
    val white = NuvioPrimitives.white
    val black = NuvioPrimitives.black
    val longPress = rememberMarqueeLongPress()
    IconButton(
        onClick = { longPress.click(onClick) },
        modifier = modifier.then(longPress.modifier(onHold)).size(osd.iconButtonSize),
        scale = IconButtonDefaults.scale(focusedScale = 1f),
        shape = IconButtonDefaults.shape(shape = CircleShape),
        colors = IconButtonDefaults.colors(
            containerColor = containerColor,
            contentColor = white,
            focusedContainerColor = white,
            focusedContentColor = black,
            pressedContainerColor = white,
            pressedContentColor = black
        )
    ) {
        Icon(painter = painter, contentDescription = contentDescription, modifier = Modifier.size(osd.iconSize))
        if (dot != null) OsdAccentDot(dot)
    }
}

/** Play/pause (spec §Components, Spec 45 Q5): unfocused a bare white icon in the 64 dp slot (no
 *  bubble); focused the white circle with a smaller black icon and the primary button's ring + glow. */
@Composable
private fun OsdPlayPauseButton(
    isPlaying: Boolean,
    onClick: () -> Unit,
    glow: () -> Color,
    modifier: Modifier = Modifier
) {
    val marquee = NuvioTheme.marquee
    val osd = marquee.osd
    val primary = marquee.primaryButton
    val white = NuvioPrimitives.white
    val black = NuvioPrimitives.black
    // Rasterised once at the larger (unfocused) size; focused draws it down to the smaller one.
    val playPainter = rememberRawSvgPainter(R.raw.ic_player_play, osd.playPauseIconSize)
    val pausePainter = rememberRawSvgPainter(R.raw.ic_player_pause, osd.playPauseIconSize)
    var focused by remember { mutableStateOf(false) }
    IconButton(
        onClick = onClick,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .size(osd.playPauseSize),
        scale = IconButtonDefaults.scale(focusedScale = 1f),
        shape = IconButtonDefaults.shape(shape = CircleShape),
        colors = IconButtonDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = white,
            focusedContainerColor = white,
            focusedContentColor = black,
            pressedContainerColor = white,
            pressedContentColor = black
        ),
        border = IconButtonDefaults.border(
            focusedBorder = Border(
                border = BorderStroke(marquee.ringWidth, marquee.ring),
                inset = primary.ringGap,
                shape = CircleShape
            )
        ),
        glow = IconButtonDefaults.glow(
            focusedGlow = Glow(
                elevationColor = glow().copy(alpha = primary.glowAlpha),
                elevation = primary.glowElevation
            )
        )
    ) {
        Icon(
            painter = if (isPlaying) pausePainter else playPainter,
            contentDescription = stringResource(if (isPlaying) R.string.player_pill_pause else R.string.player_pill_play),
            modifier = Modifier.size(if (focused) osd.playPauseFocusedIconSize else osd.playPauseIconSize)
        )
    }
}

/**
 * Small glass pill (spec §Components): `glassFill`, white content; focused = white fill, black
 * content. Icon leads (still-watching) or trails ([trailingIcon]: skip); [height]
 * overrides `pillHeight`. (The More tray's pills are [OsdTrayPill].)
 */
@Composable
internal fun OsdPill(
    label: String,
    painter: Painter,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingIcon: Boolean = false,
    height: Dp = NuvioTheme.marquee.osd.pillHeight
) {
    val osd = NuvioTheme.marquee.osd
    Button(
        onClick = onClick,
        modifier = modifier.height(height),
        scale = ButtonDefaults.scale(focusedScale = 1f),
        shape = ButtonDefaults.shape(shape = CircleShape),
        colors = osdGlassPillColors(),
        contentPadding = PaddingValues(horizontal = osd.pillPadding)
    ) {
        val icon = @Composable {
            Icon(painter = painter, contentDescription = null, modifier = Modifier.size(osd.pillIconSize))
        }
        if (!trailingIcon) {
            icon()
            Spacer(modifier = Modifier.width(osd.pillIconGap))
        }
        // Ellipsizes when the OSD row runs out of room (Spec 192 D16); the weight keeps a trailing icon.
        // Needs a bounded width (as is the tray pill's label): under a LazyRow or horizontalScroll
        // parent a weighted label measures 0 wide.
        Text(
            text = label,
            style = NuvioTheme.textStyles.cardLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (trailingIcon) {
            Spacer(modifier = Modifier.width(osd.pillIconGap))
            icon()
        }
    }
}

/**
 * Glass pill colours (OsdPill, OsdTrayPill, pause cast chips): `glassFill` + white content; focused /
 * pressed = [focusedFill] (white; `trayDimmedFill` for a pill that can't act), black content.
 */
@Composable
internal fun osdGlassPillColors(focusedFill: Color = NuvioPrimitives.white) = ButtonDefaults.colors(
    containerColor = NuvioTheme.marquee.glassFill,
    contentColor = NuvioPrimitives.white,
    focusedContainerColor = focusedFill,
    focusedContentColor = NuvioPrimitives.black,
    pressedContainerColor = focusedFill,
    pressedContentColor = NuvioPrimitives.black
)

/** The 4 dp accent dot centred under an icon, `dotBottom` above the button's edge (Subtitles on; F3 Q6). */
@Composable
private fun BoxScope.OsdAccentDot(color: () -> Color) {
    val osd = NuvioTheme.marquee.osd
    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = osd.dotBottom)
            .size(osd.dotSize)
            .drawBehind { drawCircle(color()) }
    )
}
