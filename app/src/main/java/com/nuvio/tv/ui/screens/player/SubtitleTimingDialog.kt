package com.nuvio.tv.ui.screens.player

import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.MANUAL_SYNC_REACTION_COMPENSATION_MS
import com.nuvio.tv.core.player.SubtitleSyncCue
import com.nuvio.tv.core.player.formatManualSyncTimestamp
import com.nuvio.tv.core.player.manualSyncDelayMs
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.components.CompactPanel
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.PanelEyebrowText
import com.nuvio.tv.ui.components.PanelRule
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

/** Spec 133 D2: the timeline shows now ±10 s. */
private const val MANUAL_SYNC_WINDOW_MS = 20_000L
/** A focused line whose start nears the window edge moves the window, keeping this much room. */
private const val MANUAL_SYNC_EDGE_MARGIN_MS = 1_000L
/** Under this, the focused line already sits where OK would put it ("Lined up"). */
private const val MANUAL_SYNC_LINED_UP_MS = 50
private val ASS_OVERRIDE_TAG_REGEX = Regex("""\{\\[^{}]*\}""")
private val WHITESPACE_REGEX = Regex("""\s+""")
// As-built status / error colours (stage 9: "status, loading and error copy as built").
private val SyncStatusColor = Color(0xFF9BE2AF)
private val SyncErrorColor = Color(0xFFFFB37A)

// Timeline geometry (sandbox spec-133-manual-sync-timeline v1, `.tlane`), in dp from the lane's top.
private val LaneHeight = 78.dp
private val PlayheadPillHeight = 14.dp
private val BarTop = 20.dp
private val BarHeight = 28.dp
private val BarRadius = 6.dp
private val BarTextInset = 7.dp
private val ArrowY = 54.dp
private val TickBottom = 64.dp
private val TickMinor = 5.dp
private val TickMajor = 9.dp
private val TrackFill = Color.White.copy(alpha = 0.06f)
private val BarFill = Color.White.copy(alpha = 0.20f)
private val BarOnScreenFill = Color.White.copy(alpha = 0.32f)
private val BarEdge = Color.White.copy(alpha = 0.55f)
private val TickMinorColor = Color.White.copy(alpha = 0.22f)
private val TickMajorColor = Color.White.copy(alpha = 0.40f)

/**
 * The cue time Manual sync centres on: the line on screen at video time [videoMs]. A delay D shows a cue starting
 * at S at video S + D (applySubtitleManualSyncCue sets D = capture - start), so that line starts at video - D
 * (Register A2 P8, NM `6d142b944`).
 */
internal fun syncLineAnchorMs(videoMs: Long, subtitleDelayMs: Int): Long =
    (videoMs - subtitleDelayMs).coerceAtLeast(0L)

/** Index of the cue in [sortedCues] (by start) whose start is nearest [anchorMs], the earlier on a tie; -1 if none. */
internal fun manualSyncNearestCueIndex(sortedCues: List<SubtitleSyncCue>, anchorMs: Long): Int {
    if (sortedCues.isEmpty()) return -1
    val found = sortedCues.binarySearchBy(anchorMs) { it.startTimeMs }
    if (found >= 0) return found
    val after = -(found + 1)
    val before = after - 1
    return when {
        before < 0 -> after
        after > sortedCues.lastIndex -> before
        anchorMs - sortedCues[before].startTimeMs <= sortedCues[after].startTimeMs - anchorMs -> before
        else -> after
    }
}

/**
 * Start of the timeline window (on-screen time): now - 10 s, moved just enough to keep the focused line's start
 * [focusStartMs] in view with a 1 s margin (stage 4: walking to a line outside the window scrolls it).
 */
internal fun manualSyncWindowStartMs(nowMs: Long, focusStartMs: Long?): Long {
    val centred = nowMs - MANUAL_SYNC_WINDOW_MS / 2
    if (focusStartMs == null) return centred
    return when {
        focusStartMs < centred + MANUAL_SYNC_EDGE_MARGIN_MS -> focusStartMs - MANUAL_SYNC_EDGE_MARGIN_MS
        focusStartMs > centred + MANUAL_SYNC_WINDOW_MS - MANUAL_SYNC_EDGE_MARGIN_MS ->
            focusStartMs - MANUAL_SYNC_WINDOW_MS + MANUAL_SYNC_EDGE_MARGIN_MS
        else -> centred
    }
}

/**
 * How far OK on the cue starting at [cueStartTimeMs] moves the subtitles: negative = earlier, positive = later.
 * Clamped with the delay to ±60 s, so 0 at the clamp can still leave the line off (see [manualSyncLinedUp]).
 */
internal fun manualSyncShiftMs(nowMs: Long, cueStartTimeMs: Long, subtitleDelayMs: Int): Int =
    manualSyncDelayMs(captureMs = nowMs, cueStartTimeMs = cueStartTimeMs) - subtitleDelayMs

/**
 * Where the line shows now relative to where OK would put it (0.3 s before now), unclamped: positive = it shows
 * late (OK moves subtitles earlier), negative = early (later).
 */
internal fun manualSyncOffsetMs(nowMs: Long, cueStartTimeMs: Long, subtitleDelayMs: Int): Long =
    cueStartTimeMs + subtitleDelayMs - (nowMs - MANUAL_SYNC_REACTION_COMPENSATION_MS)

/** True when the line already shows where OK would put it, from the unclamped [manualSyncOffsetMs]. */
internal fun manualSyncLinedUp(nowMs: Long, cueStartTimeMs: Long, subtitleDelayMs: Int): Boolean =
    abs(manualSyncOffsetMs(nowMs, cueStartTimeMs, subtitleDelayMs)) < MANUAL_SYNC_LINED_UP_MS

/**
 * The part of a bar from [left] to [right] (px) inside a lane [laneWidth] wide, or null when none is. Bars are drawn
 * and their text measured from this span only: a line running past the window (an hour-long ASS sign) must not make
 * an unbounded text constraint.
 */
internal fun manualSyncVisibleSpan(left: Float, right: Float, laneWidth: Float): ClosedFloatingPointRange<Float>? {
    val from = left.coerceAtLeast(0f)
    val to = right.coerceAtMost(laneWidth)
    return if (to > from) from..to else null
}

/**
 * Manual sync (Spec 133, sandbox `spec-133-manual-sync-timeline` v1): the top panel over the paused video, with a
 * 20 s timeline of the subtitle lines around now. Left/Right walk the lines, OK lines the focused one up with now
 * and the panel stays open (D3), Play/Pause listens (focus follows the line nearest now), Down reaches Replay 5 s
 * and Reset. Back is the player's (it closes the panel). The timeline runs left to right in every locale: it is
 * time, like the seek bar's minutes.
 */
@Composable
internal fun SubtitleTimingDialog(
    modifier: Modifier = Modifier,
    currentPositionMs: Long,
    subtitleDelayMs: Int,
    selectedAddonSubtitle: Subtitle?,
    cues: List<SubtitleSyncCue>,
    statusMessage: String?,
    errorMessage: String?,
    isLoadingCues: Boolean,
    onCueSelected: (SubtitleSyncCue) -> Unit,
    isPlaying: Boolean,
    glow: () -> Color,
    onTogglePlayback: () -> Unit,
    onReplay: () -> Unit,
    onReset: () -> Unit
) {
    val tokens = NuvioTheme.marquee.playerPanel
    val sortedCues = remember(cues) { cues.sortedBy { it.startTimeMs } }
    CompactPanel(
        modifier = modifier
            .width(tokens.syncWidth)
            .onKeyEvent { event ->
                // Media keys from anywhere in the panel (lane or pills); the player's own handlers never see them
                // while it is open, so Play/Pause would otherwise fall through to the media session.
                val native = event.nativeKeyEvent
                val wanted = when (native.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> true
                    KeyEvent.KEYCODE_MEDIA_PLAY -> !isPlaying
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> isPlaying
                    else -> return@onKeyEvent false
                }
                if (wanted && native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) onTogglePlayback()
                true
            },
        contentPadding = PaddingValues(
            horizontal = tokens.centredPaddingHorizontal,
            vertical = tokens.centredPaddingVertical
        )
    ) {
        SyncHeader(subtitleDelayMs = subtitleDelayMs, selectedAddonSubtitle = selectedAddonSubtitle)
        PanelRule()
        when {
            !errorMessage.isNullOrBlank() -> SyncMessage(text = errorMessage, color = SyncErrorColor)
            selectedAddonSubtitle == null ->
                SyncMessage(text = stringResource(R.string.subtitle_timing_select_addon_first), color = SyncErrorColor)
            isLoadingCues -> SyncMessage(text = stringResource(R.string.subtitle_timing_loading), loading = true)
            sortedCues.isEmpty() -> SyncMessage(text = stringResource(R.string.subtitle_timing_file_no_lines))
            else -> SyncTimeline(
                sortedCues = sortedCues,
                nowMs = currentPositionMs,
                subtitleDelayMs = subtitleDelayMs,
                isPlaying = isPlaying,
                statusMessage = statusMessage,
                glow = glow,
                onApply = onCueSelected,
                onTogglePlayback = onTogglePlayback,
                onReplay = onReplay,
                onReset = onReset
            )
        }
    }
}

/** Eyebrow, then the subtitle's language and the delay as the delay strip writes it (stage 1 header). */
@Composable
private fun SyncHeader(subtitleDelayMs: Int, selectedAddonSubtitle: Subtitle?) {
    val tokens = NuvioTheme.marquee.playerPanel
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = tokens.contentInset, bottom = tokens.contentInset),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PanelEyebrowText(text = stringResource(R.string.player_sync_line), modifier = Modifier.weight(1f))
        selectedAddonSubtitle?.let {
            Text(
                text = if (it.isFromPhone) {
                    stringResource(R.string.sub_phone_row)
                } else {
                    Subtitle.languageCodeToName(it.lang, stringResource(R.string.subtitle_language_unknown))
                },
                style = NuvioTheme.textStyles.caption,
                color = NuvioTheme.marquee.onImage3,
                maxLines = 1
            )
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = formatSubtitleDelay(subtitleDelayMs),
                style = NuvioTheme.textStyles.panelValueLarge,
                color = NuvioPrimitives.white
            )
        }
    }
}

/** Loading, error and empty states in the timeline's place, as-built copy (stage 6). */
@Composable
private fun SyncMessage(text: String, color: Color = NuvioPrimitives.white.copy(alpha = 0.8f), loading: Boolean = false) {
    // Focus held in the panel, so its Play/Pause handler sees the media keys here too.
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(50)
        try {
            focusRequester.requestFocus()
        } catch (_: Exception) {
            // Focus target may not be attached yet.
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = LaneHeight + 48.dp)
            .padding(horizontal = NuvioTheme.marquee.playerPanel.contentInset)
            .focusRequester(focusRequester)
            // Focus stays in the panel (PlayerScreen also keeps Skip Intro unfocusable under it).
            .focusProperties {
                up = FocusRequester.Cancel
                down = FocusRequester.Cancel
                left = FocusRequester.Cancel
                right = FocusRequester.Cancel
            }
            .focusable(),
        contentAlignment = Alignment.Center
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (loading) LoadingIndicator(modifier = Modifier.size(NuvioTheme.spacing.xl))
            Text(text = text, style = NuvioTheme.textStyles.bodyCompact, color = color)
        }
    }
}

@Composable
private fun SyncTimeline(
    sortedCues: List<SubtitleSyncCue>,
    nowMs: Long,
    subtitleDelayMs: Int,
    isPlaying: Boolean,
    statusMessage: String?,
    glow: () -> Color,
    onApply: (SubtitleSyncCue) -> Unit,
    onTogglePlayback: () -> Unit,
    onReplay: () -> Unit,
    onReset: () -> Unit
) {
    val tokens = NuvioTheme.marquee.playerPanel
    val laneFocusRequester = remember { FocusRequester() }
    val replayFocusRequester = remember { FocusRequester() }
    val followIndex = manualSyncNearestCueIndex(sortedCues, syncLineAnchorMs(nowMs, subtitleDelayMs))
    // Playing: focus follows the line nearest now (stage 2); paused: the user's pick, seeded in composition from the
    // line nearest now at the pause (no lagged frame on the old pick), stays until Left/Right.
    var pickedIndex by remember(sortedCues, isPlaying) { mutableIntStateOf(followIndex) }
    val focusIndex = if (isPlaying) followIndex else pickedIndex
    LaunchedEffect(sortedCues) {
        delay(50)
        try {
            laneFocusRequester.requestFocus()
        } catch (_: Exception) {
            // Focus target may not be attached yet.
        }
    }
    val focusCue = sortedCues.getOrNull(focusIndex)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage,
                    style = NuvioTheme.textStyles.caption,
                    color = SyncStatusColor,
                    modifier = Modifier.padding(start = tokens.contentInset, end = tokens.contentInset, bottom = 8.dp)
                )
            }
            if (focusCue != null) {
                FocusedLine(cue = focusCue, nowMs = nowMs, subtitleDelayMs = subtitleDelayMs, isPlaying = isPlaying)
            }
            SyncLane(
                sortedCues = sortedCues,
                focusIndex = focusIndex,
                nowMs = nowMs,
                subtitleDelayMs = subtitleDelayMs,
                isPlaying = isPlaying,
                glow = glow,
                modifier = Modifier
                    .padding(start = tokens.contentInset, end = tokens.contentInset, top = 12.dp, bottom = 6.dp)
                    .focusRequester(laneFocusRequester)
                    // Down goes to Replay 5 s (2D search from a full-width lane would pick the centre-nearer Reset);
                    // nothing above the lane belongs to the panel.
                    .focusProperties {
                        down = replayFocusRequester
                        up = FocusRequester.Cancel
                    }
                    .onKeyEvent { event ->
                        val native = event.nativeKeyEvent
                        when (native.keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (native.action == KeyEvent.ACTION_DOWN && !isPlaying) {
                                    val step = if (native.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                                    pickedIndex = (pickedIndex + step).coerceIn(0, sortedCues.lastIndex)
                                }
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                // On release, like a click: the press that opened Manual sync is swallowed upstream.
                                if (native.action == KeyEvent.ACTION_UP) {
                                    if (isPlaying) onTogglePlayback() else focusCue?.let(onApply)
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    .focusable()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = tokens.contentInset, end = tokens.contentInset, top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(tokens.smallButtonGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // The pills keep focus in the panel (PlayerScreen also keeps Skip Intro unfocusable under it).
                MarqueeGlassTextButton(
                    label = stringResource(R.string.subtitle_timing_replay),
                    onClick = onReplay,
                    height = tokens.smallButtonHeight,
                    horizontalPadding = tokens.smallButtonPadding,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall,
                    modifier = Modifier
                        .focusRequester(replayFocusRequester)
                        .focusProperties {
                            up = laneFocusRequester
                            down = FocusRequester.Cancel
                            left = FocusRequester.Cancel
                        }
                )
                MarqueeGlassTextButton(
                    label = stringResource(R.string.subtitle_delay_reset),
                    onClick = onReset,
                    height = tokens.smallButtonHeight,
                    horizontalPadding = tokens.smallButtonPadding,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall,
                    modifier = Modifier.focusProperties {
                        up = laneFocusRequester
                        down = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    }
                )
                Text(
                    text = stringResource(
                        when {
                            isPlaying -> R.string.subtitle_timing_hint_playing
                            !statusMessage.isNullOrBlank() -> R.string.subtitle_timing_hint_applied
                            else -> R.string.subtitle_timing_hint_paused
                        }
                    ),
                    style = NuvioTheme.textStyles.panelHelper,
                    color = NuvioTheme.marquee.onImage3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/** The focused line: its on-screen time, its text and what OK does (stage 1 `.fl`). */
@Composable
private fun FocusedLine(cue: SubtitleSyncCue, nowMs: Long, subtitleDelayMs: Int, isPlaying: Boolean) {
    val tokens = NuvioTheme.marquee.playerPanel
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .padding(horizontal = tokens.contentInset),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = formatManualSyncTimestamp((cue.startTimeMs + subtitleDelayMs).coerceAtLeast(0L)),
            style = NuvioTheme.textStyles.caption,
            color = NuvioPrimitives.white.copy(alpha = 0.6f),
            maxLines = 1
        )
        Text(
            text = sanitizeCuePreviewText(cue.text),
            style = NuvioTheme.textStyles.bodyCompact.copy(
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium
            ),
            color = NuvioPrimitives.white,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        val shiftMs = manualSyncShiftMs(nowMs, cue.startTimeMs, subtitleDelayMs)
        when {
            isPlaying -> SyncChip(text = stringResource(R.string.subtitle_timing_pause_to_pick), muted = true)
            // At the ±60 s clamp the shift can read 0 with the line still off: say so with the 0.0 s chip.
            manualSyncLinedUp(nowMs, cue.startTimeMs, subtitleDelayMs) -> SyncChip(
                text = stringResource(R.string.subtitle_timing_lined_up),
                icon = Icons.Filled.Check,
                color = SyncStatusColor
            )
            else -> {
                // Direction from the unclamped offset: at the ±60 s clamp shiftMs is 0 but the line is still off.
                val earlier = manualSyncOffsetMs(nowMs, cue.startTimeMs, subtitleDelayMs) > 0
                SyncChip(
                    text = stringResource(
                        if (earlier) R.string.subtitle_timing_moves_earlier else R.string.subtitle_timing_moves_later,
                        String.format(Locale.getDefault(), "%.1f", abs(shiftMs) / 1000f)
                    ),
                    icon = if (earlier) Icons.AutoMirrored.Filled.ArrowBack else Icons.AutoMirrored.Filled.ArrowForward
                )
            }
        }
    }
}

@Composable
private fun SyncChip(
    text: String,
    icon: ImageVector? = null,
    color: Color = NuvioPrimitives.white,
    muted: Boolean = false
) {
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = if (muted) 0.08f else 0.14f))
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        }
        Text(
            text = text,
            style = NuvioTheme.textStyles.panelPill,
            color = if (muted) NuvioTheme.marquee.onImage3 else color,
            maxLines = 1
        )
    }
}

/**
 * The 20 s lane (stage 1 `.tlane`): one-second ticks with relative labels every 5 s, the playhead with the clock,
 * one bar per line at its on-screen time (focused = white with the ambient glow), and while paused the arrow from
 * the focused line to where OK puts it.
 */
@Composable
private fun SyncLane(
    sortedCues: List<SubtitleSyncCue>,
    focusIndex: Int,
    nowMs: Long,
    subtitleDelayMs: Int,
    isPlaying: Boolean,
    glow: () -> Color,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val previews = remember(sortedCues) { sortedCues.map { sanitizeCuePreviewText(it.text) } }
    val styles = NuvioTheme.textStyles
    val barStyle = styles.panelHelper.copy(fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.85f))
    val focusedBarStyle = barStyle.copy(fontWeight = FontWeight.SemiBold, color = NuvioPrimitives.black)
    val rulerStyle = styles.caption.copy(fontSize = 10.sp, lineHeight = 12.sp, color = NuvioTheme.marquee.onImage3)
    val clockStyle = styles.caption.copy(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.SemiBold,
        color = NuvioPrimitives.black
    )
    val glowAlpha = NuvioTheme.marquee.osd.seekThumbGlowAlpha
    Canvas(modifier = modifier.fillMaxWidth().height(LaneHeight)) {
        val focusCue = sortedCues.getOrNull(focusIndex)
        val windowStart = manualSyncWindowStartMs(nowMs, focusCue?.let { it.startTimeMs + subtitleDelayMs })
        val windowEnd = windowStart + MANUAL_SYNC_WINDOW_MS
        val xOf = { timeMs: Long -> (timeMs - windowStart).toFloat() / MANUAL_SYNC_WINDOW_MS * size.width }

        drawRuler(nowMs, windowStart, windowEnd, xOf, textMeasurer, rulerStyle)

        val barTop = BarTop.toPx()
        val barHeight = BarHeight.toPx()
        val radius = CornerRadius(BarRadius.toPx())
        drawRoundRect(TrackFill, Offset(0f, barTop), Size(size.width, barHeight), radius)

        // Nothing paints into the panel's side padding: a scrolled window puts now, or the arrow's end, off the lane.
        // The vertical bounds stay open for the focused bar's ring and glow.
        clipRect(0f, -size.height, size.width, 2 * size.height) {
            // The playhead line sits under the bars, so a bar's text stays readable where it crosses now.
            val nowX = xOf(nowMs)
            val nowOnLane = nowMs in windowStart..windowEnd
            val pillHeight = PlayheadPillHeight.toPx()
            if (nowOnLane) {
                drawRect(
                    Color.White,
                    Offset(nowX - 1.dp.toPx(), pillHeight),
                    Size(2.dp.toPx(), TickBottom.toPx() - pillHeight)
                )
            }

            clipRect(0f, barTop, size.width, barTop + barHeight) {
                sortedCues.forEachIndexed { index, cue ->
                    if (index == focusIndex) return@forEachIndexed
                    val start = cue.startTimeMs + subtitleDelayMs
                    val end = cue.endTimeMs + subtitleDelayMs
                    if (end < windowStart || start > windowEnd) return@forEachIndexed
                    val left = xOf(start)
                    val span = manualSyncVisibleSpan(left, xOf(end), size.width) ?: return@forEachIndexed
                    val fill = if (nowMs in start until end) BarOnScreenFill else BarFill
                    drawRoundRect(fill, Offset(span.start, barTop), Size(span.endInclusive - span.start, barHeight), radius)
                    if (left >= 0f) drawRect(BarEdge, Offset(left, barTop), Size(1.dp.toPx(), barHeight))
                    drawBarText(textMeasurer, previews[index], barStyle, span, barTop, barHeight)
                }
            }

            val glowColor = glow()
            val span = focusCue?.let {
                manualSyncVisibleSpan(
                    xOf(it.startTimeMs + subtitleDelayMs),
                    xOf(it.endTimeMs + subtitleDelayMs),
                    size.width
                )
            }
            if (focusCue != null && span != null) {
                val left = span.start
                val width = span.endInclusive - span.start
                val ring = 2.dp.toPx()
                for ((spread, share) in THUMB_GLOW_LAYERS) {
                    val grow = ring + spread.toPx()
                    drawRoundRect(
                        glowColor.copy(alpha = glowAlpha * share),
                        Offset(left - grow, barTop - grow),
                        Size(width + 2 * grow, barHeight + 2 * grow),
                        CornerRadius(BarRadius.toPx() + grow)
                    )
                }
                drawRoundRect(
                    NuvioPrimitives.black,
                    Offset(left - ring / 2, barTop - ring / 2),
                    Size(width + ring, barHeight + ring),
                    CornerRadius(BarRadius.toPx() + ring / 2),
                    style = Stroke(ring)
                )
                drawRoundRect(NuvioPrimitives.white, Offset(left, barTop), Size(width, barHeight), radius)
                drawBarText(textMeasurer, previews[focusIndex], focusedBarStyle, span, barTop, barHeight)
            }
            if (focusCue != null && !isPlaying && !manualSyncLinedUp(nowMs, focusCue.startTimeMs, subtitleDelayMs)) {
                val start = focusCue.startTimeMs + subtitleDelayMs
                val shiftMs = manualSyncShiftMs(nowMs, focusCue.startTimeMs, subtitleDelayMs)
                if (shiftMs != 0) drawShiftArrow(fromX = xOf(start), toX = xOf(start + shiftMs), color = glowColor)
            }

            if (nowOnLane) {
                val clock = textMeasurer.measure(formatManualSyncTimestamp(nowMs), clockStyle)
                val pillWidth = clock.size.width + 12.dp.toPx()
                val pillLeft = (nowX - pillWidth / 2).coerceIn(0f, (size.width - pillWidth).coerceAtLeast(0f))
                drawRoundRect(
                    if (isPlaying) glowColor else NuvioPrimitives.white,
                    Offset(pillLeft, 0f),
                    Size(pillWidth, pillHeight),
                    CornerRadius(pillHeight / 2)
                )
                drawText(clock, topLeft = Offset(pillLeft + 6.dp.toPx(), (pillHeight - clock.size.height) / 2))
            }
        }
    }
}

private fun DrawScope.drawRuler(
    nowMs: Long,
    windowStart: Long,
    windowEnd: Long,
    xOf: (Long) -> Float,
    textMeasurer: TextMeasurer,
    style: TextStyle
) {
    // Ceiling, so a tick on the window's left edge (the −10 s label) draws too.
    val firstSecond = -Math.floorDiv(nowMs - windowStart, 1_000L)
    val lastSecond = Math.floorDiv(windowEnd - nowMs, 1_000L)
    val tickBottom = TickBottom.toPx()
    for (second in firstSecond..lastSecond) {
        val x = xOf(nowMs + second * 1_000L)
        val major = second % 5 == 0L
        val tick = (if (major) TickMajor else TickMinor).toPx()
        drawRect(
            if (major) TickMajorColor else TickMinorColor,
            Offset(x - 0.5.dp.toPx(), tickBottom - tick),
            Size(1.dp.toPx(), tick)
        )
        if (major && second != 0L) {
            val label = textMeasurer.measure(if (second > 0) "+$second s" else "\u2212${-second} s", style)
            val left = (x - label.size.width / 2f).coerceIn(0f, (size.width - label.size.width).coerceAtLeast(0f))
            drawText(label, topLeft = Offset(left, size.height - label.size.height))
        }
    }
}

private fun DrawScope.drawBarText(
    textMeasurer: TextMeasurer,
    text: String,
    style: TextStyle,
    span: ClosedFloatingPointRange<Float>,
    top: Float,
    height: Float
) {
    val inset = BarTextInset.toPx()
    val left = span.start
    val maxWidth = (span.endInclusive - span.start - 2 * inset).toInt()
    if (maxWidth < 12.dp.toPx()) return
    val layout = textMeasurer.measure(
        text,
        style,
        overflow = TextOverflow.Ellipsis,
        maxLines = 1,
        constraints = Constraints(maxWidth = maxWidth)
    )
    drawText(layout, topLeft = Offset(left + inset, top + (height - layout.size.height) / 2))
}

/** The move OK makes: a bar at the line's start, a line to its landing point, an arrowhead there. */
private fun DrawScope.drawShiftArrow(fromX: Float, toX: Float, color: Color) {
    val y = ArrowY.toPx()
    val stroke = 2.dp.toPx()
    val head = 6.dp.toPx()
    val direction = if (toX < fromX) -1f else 1f
    drawRect(color, Offset(minOf(fromX, toX), y - stroke / 2), Size(abs(toX - fromX), stroke))
    drawRect(color, Offset(fromX - stroke / 2, y - 5.dp.toPx()), Size(stroke, 10.dp.toPx()))
    val path = Path().apply {
        moveTo(toX + direction * head * 0.2f, y)
        lineTo(toX - direction * head, y - head * 0.8f)
        lineTo(toX - direction * head, y + head * 0.8f)
        close()
    }
    drawPath(path, color)
}

private fun sanitizeCuePreviewText(text: String): String {
    val cleaned = text
        .replace(ASS_OVERRIDE_TAG_REGEX, "")
        .replace("\\N", " ")
        .replace("\\n", " ")
        .replace("\n", " ")
        .replace(WHITESPACE_REGEX, " ")
        .trim()
    return if (cleaned.isNotBlank()) cleaned else text.trim()
}
